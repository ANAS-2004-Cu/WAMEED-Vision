package com.wameed.vision.core.application

import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.coordination.TaskCoordinator

/**
 * Pure application-layer command requesting known-environment indoor guidance (`FR-012..018`).
 */
data class NavigationGuidanceCommand(
    val sessionId: SessionId,
    val profileIdValue: String,
    val placeId: String,
    val destinationRegionId: String,
    val observedLandmarks: List<String> = emptyList(),
    val deadlineMonotonicMs: Long? = null,
) : UseCaseCommand

/**
 * Pure domain/common outcome summary returned by [NavigationOrchestrator].
 */
data class NavigationGuidanceSummary(
    val placeId: String,
    val localizationStatusName: String,
    val actionName: String,
    val safetyApproved: Boolean,
    val remainingStepsCount: Int,
    val safetyOverrideReason: String? = null,
    val uncertaintyReasons: List<String> = emptyList(),
)

/**
 * Stage runner port injected by `:app` bridging [NavigationGuidanceCommand] into `:features:navigation`.
 */
fun interface NavigationStageRunner {
    fun evaluateStep(command: NavigationGuidanceCommand): OperationOutcome<NavigationGuidanceSummary>
}

/**
 * Application coordinator executing indoor navigation steps under [PriorityClass.INTERACTIVE_FOREGROUND]
 * while keeping Safety Supervisor override precedence intact (`ADR-004`).
 */
class NavigationOrchestrator(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val taskCoordinator: TaskCoordinator,
    private val stageRunner: NavigationStageRunner,
) : ApplicationOrchestrator {

    fun requestGuidance(command: NavigationGuidanceCommand): OperationOutcome<NavigationGuidanceSummary> =
        executeCoordinatedTask(
            clock = clock,
            idGenerator = idGenerator,
            taskCoordinator = taskCoordinator,
            spec = CoordinatedTaskSpec(
                sessionId = command.sessionId,
                priority = PriorityClass.INTERACTIVE_FOREGROUND,
                deadlineMonotonicMs = command.deadlineMonotonicMs,
                source = "NavigationOrchestrator",
            ),
        ) {
            stageRunner.evaluateStep(command)
        }
}
