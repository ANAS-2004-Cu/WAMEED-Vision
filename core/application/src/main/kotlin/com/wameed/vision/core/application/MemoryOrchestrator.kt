package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.coordination.CoordinatedTaskDescriptor
import com.wameed.vision.core.coordination.TaskCoordinator
import com.wameed.vision.core.coordination.TaskState

/**
 * Pure application-layer domain selector for memory queries (`FR-022..037`).
 */
enum class MemoryQueryDomain {
    OBJECT_MEMORY,
    PEOPLE_MEMORY,
    PLACE_MEMORY,
}

/**
 * Inbound application command requesting personal object, people, or place retrieval.
 */
data class MemorySearchCommand(
    val sessionId: SessionId,
    val profileIdValue: String,
    val domain: MemoryQueryDomain,
    val queryText: String,
    val deadlineMonotonicMs: Long? = null,
) : UseCaseCommand

/**
 * Pure domain/common outcome summary returned by [MemoryOrchestrator].
 */
data class MemorySearchSummary(
    val domain: MemoryQueryDomain,
    val matchStateName: String,
    val matchedId: String?,
    val matchedLabel: String?,
    val confidenceScore: Double,
    val fallbackDescription: String? = null,
    val lastSeenDescription: String? = null,
    val abstentionReason: String? = null,
)

/**
 * Stage runner port injected by `:app` bridging [MemorySearchCommand] into `:features:memory`.
 */
fun interface MemoryStageRunner {
    fun runQuery(command: MemorySearchCommand): OperationOutcome<MemorySearchSummary>
}

/**
 * Application coordinator executing memory queries under [PriorityClass.INTERACTIVE_FOREGROUND]
 * with admission control and task-lifecycle enforcement (`FR-050`, `FR-052`).
 */
class MemoryOrchestrator(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val taskCoordinator: TaskCoordinator,
    private val stageRunner: MemoryStageRunner,
) : ApplicationOrchestrator {

    fun executeMemoryQuery(command: MemorySearchCommand): OperationOutcome<MemorySearchSummary> {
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
            is AppResult.Success -> runMemoryTask(taskId, command)
        }
    }

    private fun runMemoryTask(
        taskId: TaskId,
        command: MemorySearchCommand,
    ): OperationOutcome<MemorySearchSummary> {
        val startRes = taskCoordinator.startTask(taskId)
        if (startRes is AppResult.Failure) {
            return OperationOutcome.failed(startRes.error)
        }
        val outcome = stageRunner.runQuery(command)
        return when (taskCoordinator.stateOf(taskId)) {
            TaskState.TIMED_OUT -> OperationOutcome.timedOut()
            TaskState.CANCELLATION_REQUESTED, TaskState.CANCELLED -> OperationOutcome.cancelled()
            else -> outcome
        }
    }
}
