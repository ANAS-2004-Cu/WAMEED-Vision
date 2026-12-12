package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.coordination.CoordinatedTaskDescriptor
import com.wameed.vision.core.coordination.TaskCoordinator
import com.wameed.vision.core.coordination.TaskState
import com.wameed.vision.core.domain.SafetyDecisionRecord

/**
 * Inbound frame command entering [LiveAwarenessVerticalSliceCoordinator].
 */
data class AwarenessFrameCommand(
    val sessionId: SessionId,
    val bufferId: BufferId,
    val sourceSequence: Long,
    val captureTimeMonotonicMs: Long,
    val deadlineMonotonicMs: Long? = null,
) : UseCaseCommand

/**
 * Stage runner port injected by `:app` connecting perception -> spatial reasoning -> safety supervisor -> speech.
 */
fun interface AwarenessVerticalStageRunner {
    fun run(
        command: AwarenessFrameCommand,
        correlationId: CorrelationId,
    ): AppResult<SafetyDecisionRecord>
}

/**
 * Application-layer coordinator driving the `WP-05` live awareness vertical slice under
 * [PriorityClass.SAFETY_CRITICAL] (`FR-050`, `FR-061`, `P2-INT-001`).
 */
class LiveAwarenessVerticalSliceCoordinator(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val taskCoordinator: TaskCoordinator,
    private val contextStore: ContextStore,
    private val stageRunner: AwarenessVerticalStageRunner,
) : ApplicationOrchestrator {

    fun processLiveFrame(command: AwarenessFrameCommand): OperationOutcome<SafetyDecisionRecord> {
        val nowMs = clock.monotonicMillis()
        val taskId = idGenerator.nextTaskId()
        val correlationId = idGenerator.nextCorrelationId()

        val submitRes = taskCoordinator.submit(
            CoordinatedTaskDescriptor(
                taskId = taskId,
                sessionId = command.sessionId,
                priority = PriorityClass.SAFETY_CRITICAL,
                createdAtMonotonicMs = nowMs,
                deadlineMonotonicMs = command.deadlineMonotonicMs,
            ),
        )
        return when (submitRes) {
            is AppResult.Failure -> OperationOutcome.rejected(submitRes.error)
            is AppResult.Success -> executeStartedTask(taskId, correlationId, command)
        }
    }

    private fun executeStartedTask(
        taskId: com.wameed.vision.core.common.TaskId,
        correlationId: CorrelationId,
        command: AwarenessFrameCommand,
    ): OperationOutcome<SafetyDecisionRecord> {
        val startRes = taskCoordinator.startTask(taskId)
        if (startRes is AppResult.Failure) {
            return OperationOutcome.failed(startRes.error)
        }
        val stageResult = stageRunner.run(command, correlationId)
        val currentState = taskCoordinator.stateOf(taskId)
        if (currentState != TaskState.TIMED_OUT &&
            currentState != TaskState.CANCELLATION_REQUESTED &&
            currentState != TaskState.CANCELLED
        ) {
            taskCoordinator.completeTask(
                taskId = taskId,
                succeeded = stageResult is AppResult.Success,
                error = (stageResult as? AppResult.Failure)?.error,
            )
        }
        return when {
            currentState == TaskState.TIMED_OUT -> OperationOutcome.timedOut()
            currentState == TaskState.CANCELLATION_REQUESTED || currentState == TaskState.CANCELLED ->
                OperationOutcome.cancelled()
            stageResult is AppResult.Success -> OperationOutcome.completed(contextStore.currentSafetyDecision())
            else -> OperationOutcome.failed((stageResult as AppResult.Failure).error)
        }
    }
}
