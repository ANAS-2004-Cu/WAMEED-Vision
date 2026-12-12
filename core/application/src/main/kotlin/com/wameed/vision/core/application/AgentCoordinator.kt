package com.wameed.vision.core.application

import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.IdempotencyKey
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.coordination.TaskCoordinator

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

    suspend fun handleQuery(command: AgentQueryCommand): OperationOutcome<AgentQuerySummary> =
        executeCoordinatedTask(
            clock = clock,
            idGenerator = idGenerator,
            taskCoordinator = taskCoordinator,
            spec = CoordinatedTaskSpec(
                sessionId = command.sessionId,
                priority = PriorityClass.INTERACTIVE_FOREGROUND,
                deadlineMonotonicMs = command.deadlineMonotonicMs,
                idempotencyKey = command.idempotencyKey,
                source = "AgentCoordinator",
            ),
        ) {
            stageRunner.runAgent(command)
        }
}
