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

    fun requestGuidance(command: NavigationGuidanceCommand): OperationOutcome<NavigationGuidanceSummary> {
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
            is AppResult.Success -> runNavigationTask(taskId, command)
        }
    }

    private fun runNavigationTask(
        taskId: TaskId,
        command: NavigationGuidanceCommand,
    ): OperationOutcome<NavigationGuidanceSummary> {
        val startRes = taskCoordinator.startTask(taskId)
        if (startRes is AppResult.Failure) {
            return OperationOutcome.failed(startRes.error)
        }
        val outcome = stageRunner.evaluateStep(command)
        return when (taskCoordinator.stateOf(taskId)) {
            TaskState.TIMED_OUT -> OperationOutcome.timedOut()
            TaskState.CANCELLATION_REQUESTED, TaskState.CANCELLED -> OperationOutcome.cancelled()
            else -> outcome
        }
    }
}
