package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceReference
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import com.wameed.vision.core.domain.SafetyDecisionRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LiveAwarenessVerticalSliceCoordinatorTest {

    @Test
    fun `coordinator executes live awareness slice under SAFETY_CRITICAL priority and records decision`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("app")
        val sessionId = ids.nextSessionId()
        val contextStore = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val leaseManager = DefaultBufferLeaseManager(4, clock, ids)
        val taskCoordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock),
            contextStore = contextStore,
            bufferLeaseManager = leaseManager,
        )

        val coordinator = LiveAwarenessVerticalSliceCoordinator(
            clock = clock,
            idGenerator = ids,
            taskCoordinator = taskCoordinator,
            contextStore = contextStore,
        ) { command, _ ->
            val record = SafetyDecisionRecord(
                decisionState = SafetyDecisionState.HAZARD_DETECTED,
                severity = HazardSeverity.CRITICAL,
                evidenceRefs = listOf(EvidenceReference(EventId("evt-1"), "safety-supervisor", 1_000L)),
                reasonCodes = listOf("STAIRS_DOWN"),
                validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 1_000L, 1_500L),
                validUntilMonotonicMs = 1_500L,
            )
            contextStore.recordSafetyDecision(command.sessionId, "safety-supervisor", command.sourceSequence, record)
        }

        val outcome = coordinator.processLiveFrame(
            AwarenessFrameCommand(sessionId, ids.nextBufferId(), 1L, 1_000L, 1_400L),
        )
        assertEquals(ExecutionStatus.COMPLETED, outcome.executionStatus)
        assertEquals(SafetyDecisionState.HAZARD_DETECTED, outcome.value?.decisionState)
    }
}
