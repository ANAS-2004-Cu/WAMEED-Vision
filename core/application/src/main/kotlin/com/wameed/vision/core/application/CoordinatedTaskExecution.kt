package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.IdempotencyKey
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.coordination.CoordinatedTaskDescriptor
import com.wameed.vision.core.coordination.TaskCoordinator
import com.wameed.vision.core.coordination.TaskState
import com.wameed.vision.core.coordination.isCancelledRecord
import com.wameed.vision.core.coordination.isTerminalOrCancelling
import com.wameed.vision.core.coordination.isTimedOutRecord
import com.wameed.vision.core.coordination.withCleanupFailureDiagnostic
import java.util.concurrent.CancellationException

internal object CoordinatedTaskExecution {
    const val STAGE_EXCEPTION_CODE = "COORDINATED_STAGE_EXCEPTION"
}

internal data class CoordinatedTaskSpec(
    val sessionId: SessionId,
    val priority: PriorityClass,
    val deadlineMonotonicMs: Long? = null,
    val idempotencyKey: IdempotencyKey? = null,
    val source: String,
)

internal data class TaskFinalizationContext(
    val taskId: TaskId,
    val outcome: OperationOutcome<*>?,
    val completedNormally: Boolean,
    val cancelled: Boolean,
    val source: String,
    val nowMs: Long,
)

/**
 * Shared structured task lifecycle wrapper for `:core:application` orchestrators (`FR-050`, `FR-052`):
 * submits, starts, executes [block] inside `try/finally`, handles `startTask()` failures without
 * running [block], and guarantees every started task reaches an appropriate terminal state.
 */
internal inline fun <T> executeCoordinatedTask(
    clock: Clock,
    idGenerator: IdGenerator,
    taskCoordinator: TaskCoordinator,
    spec: CoordinatedTaskSpec,
    block: (TaskId) -> OperationOutcome<T>,
): OperationOutcome<T> {
    val nowMs = clock.monotonicMillis()
    val taskId = idGenerator.nextTaskId()
    val submitRes = taskCoordinator.submit(
        CoordinatedTaskDescriptor(
            taskId = taskId,
            sessionId = spec.sessionId,
            priority = spec.priority,
            createdAtMonotonicMs = nowMs,
            deadlineMonotonicMs = spec.deadlineMonotonicMs,
            idempotencyKey = spec.idempotencyKey,
        ),
    )
    if (submitRes is AppResult.Failure) {
        return OperationOutcome.rejected(submitRes.error)
    }
    val startRes = taskCoordinator.startTask(taskId)
    return if (startRes is AppResult.Failure) {
        handleCoordinatedStartFailure(taskCoordinator, taskId, startRes.error)
    } else {
        runStartedCoordinatedTask(clock, taskCoordinator, taskId, spec, block)
    }
}

internal inline fun <T> runStartedCoordinatedTask(
    clock: Clock,
    taskCoordinator: TaskCoordinator,
    taskId: TaskId,
    spec: CoordinatedTaskSpec,
    block: (TaskId) -> OperationOutcome<T>,
): OperationOutcome<T> {
    val blockResult = runCatching { block(taskId) }
    val thrown = blockResult.exceptionOrNull()
    val cancelled = thrown is CancellationException
    val outcome = blockResult.getOrNull()
    val cleanupFailure = finalizeCoordinatedTask(
        taskCoordinator = taskCoordinator,
        ctx = TaskFinalizationContext(
            taskId = taskId,
            outcome = outcome,
            completedNormally = thrown == null,
            cancelled = cancelled,
            source = spec.source,
            nowMs = clock.monotonicMillis(),
        ),
    )
    if (thrown != null) {
        if (cleanupFailure != null) {
            thrown.addSuppressed(
                IllegalStateException("${cleanupFailure.errorCode}: ${cleanupFailure.diagnosticMessage}"),
            )
        }
        throw thrown
    }

    val record = taskCoordinator.recordOf(taskId)
    return when {
        record.isTimedOutRecord() -> OperationOutcome.timedOut()
        record.isCancelledRecord() -> OperationOutcome.cancelled()
        cleanupFailure != null -> mergeCleanupFailure(outcome!!, cleanupFailure)
        else -> outcome!!
    }
}

internal fun <T> handleCoordinatedStartFailure(
    taskCoordinator: TaskCoordinator,
    taskId: TaskId,
    startError: DomainError,
): OperationOutcome<T> {
    val initialRecord = taskCoordinator.recordOf(taskId)
    var cleanupFailure: DomainError? = null
    if (initialRecord != null && !initialRecord.state.isTerminalOrCancelling()) {
        val completeRes = taskCoordinator.completeTask(taskId, succeeded = false, error = startError)
        if (completeRes is AppResult.Failure) {
            cleanupFailure = completeRes.error
        }
    }
    val finalRecord = taskCoordinator.recordOf(taskId)
    return when {
        finalRecord.isTimedOutRecord() -> OperationOutcome.timedOut()
        finalRecord.isCancelledRecord() -> OperationOutcome.cancelled()
        cleanupFailure != null -> OperationOutcome.failed(startError.withCleanupFailureDiagnostic(cleanupFailure))
        else -> OperationOutcome.failed(startError)
    }
}

internal fun finalizeCoordinatedTask(
    taskCoordinator: TaskCoordinator,
    ctx: TaskFinalizationContext,
): DomainError? {
    val currentState = taskCoordinator.stateOf(ctx.taskId)
    if (currentState.isTerminalOrCancelling()) return null

    val result = when {
        ctx.cancelled -> taskCoordinator.requestCancellation(ctx.taskId, "TASK_COROUTINE_CANCELLED")
        !ctx.completedNormally -> taskCoordinator.completeTask(
            taskId = ctx.taskId,
            succeeded = false,
            error = DomainError(
                errorCode = CoordinatedTaskExecution.STAGE_EXCEPTION_CODE,
                category = ErrorCategory.INTERNAL_ERROR,
                recoverable = false,
                retryable = false,
                recommendedRecovery = RecoveryMechanism.ISOLATE,
                taskId = ctx.taskId,
                source = ctx.source,
                occurredAtMonotonicMs = ctx.nowMs,
                diagnosticMessage = "Coordinated stage threw an unhandled exception",
            ),
        )
        ctx.outcome?.executionStatus == ExecutionStatus.TIMED_OUT -> taskCoordinator.timeoutTask(ctx.taskId)
        ctx.outcome?.executionStatus == ExecutionStatus.CANCELLED ->
            taskCoordinator.requestCancellation(ctx.taskId, "STAGE_REPORTED_CANCELLED")
        ctx.outcome?.executionStatus == ExecutionStatus.FAILED ||
            ctx.outcome?.executionStatus == ExecutionStatus.REJECTED ->
            taskCoordinator.completeTask(ctx.taskId, succeeded = false, error = ctx.outcome.error)
        else -> taskCoordinator.completeTask(ctx.taskId, succeeded = true, error = null)
    }
    return (result as? AppResult.Failure)?.error
}

private fun <T> mergeCleanupFailure(
    outcome: OperationOutcome<T>,
    cleanupFailure: DomainError,
): OperationOutcome<T> {
    val existingError = outcome.error
    return when {
        existingError != null -> outcome.copy(error = existingError.withCleanupFailureDiagnostic(cleanupFailure))
        outcome.executionStatus == ExecutionStatus.COMPLETED ||
            outcome.executionStatus == ExecutionStatus.PARTIAL -> OperationOutcome.failed(cleanupFailure)
        else -> outcome.copy(error = cleanupFailure)
    }
}
