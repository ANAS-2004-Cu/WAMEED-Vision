package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.coordination.CoordinatedTaskDescriptor
import com.wameed.vision.core.coordination.TaskCoordinator
import com.wameed.vision.core.coordination.TaskState

/**
 * Application-layer command triggering a user-initiated voice dialogue turn (`FR-038..044`).
 */
data class VoiceTurnCommand(
    val sessionId: SessionId,
    val conversationId: CorrelationId,
    val chunkId: String,
    val captureTimeMonotonicMs: Long,
    val durationMs: Long,
    val userInitiated: Boolean = true,
    val transcriptSeedHint: String? = null,
    val responseDraft: String? = null,
    val deadlineMonotonicMs: Long? = null,
) : UseCaseCommand

/**
 * Pure domain/common summary emitted by [VoiceInteractionOrchestrator] without leaking transport contracts.
 */
data class VoiceTurnOutcomeSummary(
    val intentName: String,
    val languageName: String,
    val resolvedTarget: String?,
    val spoken: Boolean,
    val degradedTts: Boolean,
    val clarificationRequired: Boolean,
    val contextWasExpired: Boolean,
    val responseText: String,
)

/**
 * Stage runner port injected by `:app` bridging [VoiceTurnCommand] into `:features:voice`.
 */
fun interface VoiceTurnStageRunner {
    fun runTurn(command: VoiceTurnCommand): OperationOutcome<VoiceTurnOutcomeSummary>
}

/**
 * Application coordinator managing explicit voice interaction turns under
 * [PriorityClass.INTERACTIVE_FOREGROUND] (`FR-050`, `FR-065`).
 */
class VoiceInteractionOrchestrator(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val taskCoordinator: TaskCoordinator,
    private val stageRunner: VoiceTurnStageRunner,
) : ApplicationOrchestrator {

    fun processVoiceTurn(command: VoiceTurnCommand): OperationOutcome<VoiceTurnOutcomeSummary> {
        val nowMs = clock.monotonicMillis()
        val taskId = idGenerator.nextTaskId()
        val submitRes = taskCoordinator.submit(
            CoordinatedTaskDescriptor(
                taskId = taskId,
                sessionId = command.sessionId,
                priority = PriorityClass.INTERACTIVE_FOREGROUND,
                createdAtMonotonicMs = nowMs,
                deadlineMonotonicMs = command.deadlineMonotonicMs,
            ),
        )
        return when (submitRes) {
            is AppResult.Failure -> OperationOutcome.rejected(submitRes.error)
            is AppResult.Success -> executeVoiceTask(taskId, command)
        }
    }

    private fun executeVoiceTask(
        taskId: TaskId,
        command: VoiceTurnCommand,
    ): OperationOutcome<VoiceTurnOutcomeSummary> {
        val startRes = taskCoordinator.startTask(taskId)
        if (startRes is AppResult.Failure) {
            return OperationOutcome.failed(startRes.error)
        }
        val outcome = stageRunner.runTurn(command)
        return when (taskCoordinator.stateOf(taskId)) {
            TaskState.TIMED_OUT -> OperationOutcome.timedOut()
            TaskState.CANCELLATION_REQUESTED, TaskState.CANCELLED -> OperationOutcome.cancelled()
            else -> outcome
        }
    }
}
