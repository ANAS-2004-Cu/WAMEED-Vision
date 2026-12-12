package com.wameed.vision.core.application

import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
}
