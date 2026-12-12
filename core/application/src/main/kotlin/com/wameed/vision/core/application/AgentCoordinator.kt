package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.IdempotencyKey
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.coordination.CoordinatedTaskDescriptor
import com.wameed.vision.core.coordination.TaskCoordinator
import com.wameed.vision.core.coordination.TaskState

/**
 * Pure application-layer command entering `:features:agent` (`FR-044..052`).
 */
data class AgentQueryCommand(
    val sessionId: SessionId,
    val profileIdValue: String,
    val queryText: String,
    val isUntrustedSource: Boolean = false,
    val untrustedOcrSnippets: List<String> = emptyList(),
    val idempotencyKey: IdempotencyKey? = null,
    val deadlineMonotonicMs: Long? = null,
) : UseCaseCommand

/**
 * Grounded application summary produced by [AgentCoordinator] without exposing contracts or Safety bypasses.
 */
data class AgentQuerySummary(
    val executionStatus: ExecutionStatus,
    val resolvedGoals: List<String>,
    val safetyState: SafetyDecisionState,
    val composedResponseText: String,
    val warnings: List<String> = emptyList(),
    val executedToolIds: List<String> = emptyList(),
)

/**
 * Stage runner port injected by `:app` bridging [AgentQueryCommand] into `:features:agent`.
 */
fun interface AgentStageRunner {
    suspend fun runAgent(command: AgentQueryCommand): OperationOutcome<AgentQuerySummary>
}

/**
 * Coordinates multi-system Agent requests under [PriorityClass.INTERACTIVE_FOREGROUND]
 * without altering `ResourceScheduler` safety reservations or `SafetySupervisor` authority (`ADR-004`).
 */
class AgentCoordinator(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val taskCoordinator: TaskCoordinator,
    private val stageRunner: AgentStageRunner,
) : ApplicationOrchestrator {

    suspend fun handleQuery(command: AgentQueryCommand): OperationOutcome<AgentQuerySummary> {
        val nowMs = clock.monotonicMillis()
        val taskId = idGenerator.nextTaskId()
        val submitRes = taskCoordinator.submit(
            CoordinatedTaskDescriptor(
                taskId = taskId,
                sessionId = command.sessionId,
                priority = PriorityClass.INTERACTIVE_FOREGROUND,
                createdAtMonotonicMs = nowMs,
                deadlineMonotonicMs = command.deadlineMonotonicMs,
                idempotencyKey = command.idempotencyKey,
            ),
        )
        return when (submitRes) {
            is AppResult.Failure -> OperationOutcome.rejected(submitRes.error)
            is AppResult.Success -> runAgentTask(taskId, command)
        }
    }

    private suspend fun runAgentTask(
        taskId: TaskId,
        command: AgentQueryCommand,
    ): OperationOutcome<AgentQuerySummary> {
        val startRes = taskCoordinator.startTask(taskId)
        if (startRes is AppResult.Failure) {
            return OperationOutcome.failed(startRes.error)
        }
        val outcome = stageRunner.runAgent(command)
        return when (taskCoordinator.stateOf(taskId)) {
            TaskState.TIMED_OUT -> OperationOutcome.timedOut()
            TaskState.CANCELLATION_REQUESTED, TaskState.CANCELLED -> OperationOutcome.cancelled()
            else -> outcome
        }
    }
}
