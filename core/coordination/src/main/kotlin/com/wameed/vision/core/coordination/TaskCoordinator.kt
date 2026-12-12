package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.IdempotencyKey
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.contracts.IdempotencyStore
import com.wameed.vision.core.contracts.LeaseToken
import com.wameed.vision.core.contracts.NativeWorkToken

/**
 * Full lifecycle states for a coordinated task (`Phase 2`, Sec. 6 & Appendix C.3).
 */
enum class TaskState {
    CREATED,
    QUEUED,
    ADMITTED,
    RUNNING,
    CANCELLATION_REQUESTED,
    CANCELLED,
    COMPLETED,
    PARTIAL,
    FAILED,
    TIMED_OUT,
    REJECTED,
}

/**
 * Explicit native cancellation handshake separating caller request from confirmed native exit.
 */
enum class CancellationState {
    NONE,
    CANCEL_REQUESTED,
    CANCELLED_CONFIRMED,
}

/**
 * Descriptor for a coordinated execution unit managed by [TaskCoordinator].
 */
data class CoordinatedTaskDescriptor(
    val taskId: TaskId,
    val sessionId: SessionId,
    val priority: PriorityClass,
    val createdAtMonotonicMs: Long,
    val deadlineMonotonicMs: Long? = null,
    val idempotencyKey: IdempotencyKey? = null,
)

/**
 * Snapshot record of a task managed by [TaskCoordinator].
 */
data class TaskRecord(
    val descriptor: CoordinatedTaskDescriptor,
    val state: TaskState,
    val cancellationState: CancellationState,
    val attachedNativeWorkIds: Set<OperationId>,
    val lastTransitionMonotonicMs: Long,
    val terminalError: DomainError? = null,
)

/**
 * Outcome of an idempotency-guarded side effect.
 */
data class IdempotentExecution<out T>(
    val executed: Boolean,
    val value: T?,
)

/**
 * Prevents duplicate execution of side-effecting operations sharing an [IdempotencyKey].
 */
class IdempotencyGuard(
    private val store: IdempotencyStore,
    private val clock: Clock,
) {
    fun <T> executeOnce(
        key: IdempotencyKey,
        taskId: TaskId,
        action: () -> AppResult<T>,
    ): AppResult<IdempotentExecution<T>> {
        val nowMs = clock.monotonicMillis()
        if (store.hasExecuted(key) || !store.tryAcquire(key, taskId, nowMs)) {
            return AppResult.Success(IdempotentExecution(executed = false, value = null))
        }
        return when (val result = action()) {
            is AppResult.Success -> {
                store.markCompleted(key, clock.monotonicMillis())
                AppResult.Success(IdempotentExecution(executed = true, value = result.value))
            }
            is AppResult.Failure -> {
                store.release(key)
                result
            }
        }
    }
}

/**
 * Coordinates task lifecycle, admission, deadlines, native cancellation fencing (`P2-INT-024`),
 * and safe context delivery.
 */
interface TaskCoordinator {
    fun submit(descriptor: CoordinatedTaskDescriptor): AppResult<TaskRecord>

    fun startTask(taskId: TaskId): AppResult<TaskRecord>

    fun attachNativeWork(taskId: TaskId, lease: LeaseToken, workId: OperationId): AppResult<NativeWorkToken>

    fun requestCancellation(taskId: TaskId, reasonCode: String = "USER_OR_PREEMPTION_CANCEL"): AppResult<TaskRecord>

    fun timeoutTask(taskId: TaskId): AppResult<TaskRecord>

    fun confirmNativeWorkCompleted(taskId: TaskId, workId: OperationId): AppResult<TaskRecord>

    fun completeTask(
        taskId: TaskId,
        succeeded: Boolean,
        error: DomainError? = null,
    ): AppResult<TaskRecord> = AppResult.Failure(
        taskDomainError("COMPLETE_UNSUPPORTED", ErrorCategory.INTERNAL_ERROR, taskId, 0L),
    )

    fun <T : Any> deliverContextResult(taskId: TaskId, update: ContextUpdate<T>): OperationOutcome<ContextEntry<T>>

    fun stateOf(taskId: TaskId): TaskState?

    fun recordOf(taskId: TaskId): TaskRecord?
}

internal fun taskDomainError(
    code: String,
    category: ErrorCategory,
    taskId: TaskId,
    nowMs: Long,
): DomainError = CoordinationErrors.build(
    code = code,
    category = category,
    source = "DefaultTaskCoordinator",
    nowMs = nowMs,
    message = "Task '$taskId' lifecycle status: $code",
).copy(taskId = taskId)
