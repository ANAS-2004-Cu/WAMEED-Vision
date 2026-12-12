package com.wameed.vision.core.application

import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import com.wameed.vision.core.coordination.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class NavigationOrchestratorTest {

    @Test
    fun `requestGuidance executes navigation stage under interactive priority and preserves override flags`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("navorch")
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock),
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        val orchestrator = NavigationOrchestrator(clock, ids, coordinator) { cmd ->
            OperationOutcome.completed(
                NavigationGuidanceSummary(
                    placeId = cmd.placeId,
                    localizationStatusName = "LOCALIZED_CONFIRMED",
                    actionName = "HOLD_POSITION_SAFETY_OVERRIDE",
                    safetyApproved = false,
                    remainingStepsCount = 0,
                    safetyOverrideReason = "SAFETY_HAZARD_DETECTED",
                ),
            )
        }

        val outcome = orchestrator.requestGuidance(
            NavigationGuidanceCommand(
                sessionId = SessionId("sess-nav"),
                profileIdValue = "user-alpha",
                placeId = "place-home",
                destinationRegionId = "kitchen",
                observedLandmarks = listOf("hallway_door"),
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, outcome.executionStatus)
        assertEquals("HOLD_POSITION_SAFETY_OVERRIDE", outcome.value?.actionName)
        assertFalse(outcome.value?.safetyApproved ?: true)
    }

    @Test
    fun `requestGuidance rejects expired deadline cleanly`() {
        val clock = FakeClock(initialMonotonicMs = 5_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("navorch2")
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock),
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        val orchestrator = NavigationOrchestrator(clock, ids, coordinator) { cmd ->
            OperationOutcome.completed(
                NavigationGuidanceSummary(cmd.placeId, "LOCALIZATION_LOST", "RELOCALIZATION_REQUIRED", true, 0),
            )
        }

        val res = orchestrator.requestGuidance(
            NavigationGuidanceCommand(
                sessionId = SessionId("sess-nav"),
                profileIdValue = "user-alpha",
                placeId = "place-home",
                destinationRegionId = "kitchen",
                deadlineMonotonicMs = 4_000L,
            ),
        )
        assertEquals(ExecutionStatus.REJECTED, res.executionStatus)
    }

    @Test
    fun `supports sequential navigation guidance requests and frees slots on exception`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("navseq")
        var lastTaskId: TaskId? = null
        val trackingIds = object : IdGenerator {
            override fun nextId(): String = ids.nextId()
            override fun nextTaskId(): TaskId = ids.nextTaskId().also { lastTaskId = it }
        }
        val scheduler = DefaultResourceScheduler(clock)
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        var throwError = false
        val orchestrator = NavigationOrchestrator(clock, trackingIds, coordinator) { cmd ->
            if (throwError) error("route error")
            OperationOutcome.completed(
                NavigationGuidanceSummary(cmd.placeId, "LOCALIZED_CONFIRMED", "CONTINUE_STRAIGHT", true, 1),
            )
        }

        for (i in 1..6) {
            val out = orchestrator.requestGuidance(
                NavigationGuidanceCommand(SessionId("sess-nav"), "user-a", "place-$i", "kitchen"),
            )
            assertEquals(ExecutionStatus.COMPLETED, out.executionStatus)
            assertEquals(TaskState.COMPLETED, coordinator.stateOf(lastTaskId!!))
        }
        assertEquals(0, scheduler.activeTaskCount())

        throwError = true
        assertThrows(IllegalStateException::class.java) {
            orchestrator.requestGuidance(
                NavigationGuidanceCommand(SessionId("sess-nav"), "user-a", "place-err", "kitchen"),
            )
        }
        assertEquals(TaskState.FAILED, coordinator.stateOf(lastTaskId!!))
        assertEquals(0, scheduler.activeTaskCount())
    }
}
