package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.domain.EvidenceReference
import com.wameed.vision.core.domain.HazardSeverity
import com.wameed.vision.core.domain.SafetyDecisionRecord
import com.wameed.vision.core.domain.SafetyDecisionState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DefaultContextStoreAndFreshnessTest {

    @Test
    fun `P2-INT-009 late result arriving after newer result is rejected and never overwrites newer state`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("ctx")
        val sink = InMemoryIsolatedResultSink()
        val store = DefaultContextStore(clock = clock, isolatedResultSink = sink)
        val sessionId = ids.nextSessionId()
        store.startSession(sessionId)

        val newerResult = store.putContext(
            ContextUpdate(
                key = "nearest_obstacle",
                sourceId = "detector-primary",
                sessionId = sessionId,
                sourceSequence = 10L,
                captureTimeMonotonicMs = 950L,
                validUntilMonotonicMs = 2_000L,
                completeness = EvidenceCompleteness.COMPLETE,
                value = "stairs_1.2m",
            ),
        )
        assertTrue(newerResult is AppResult.Success)

        val lateBySeq = store.putContext(
            ContextUpdate(
                key = "nearest_obstacle",
                sourceId = "detector-primary",
                sessionId = sessionId,
                sourceSequence = 9L,
                captureTimeMonotonicMs = 960L,
                validUntilMonotonicMs = 2_100L,
                completeness = EvidenceCompleteness.COMPLETE,
                value = "clear_corridor",
            ),
        )
        assertTrue(lateBySeq is AppResult.Failure)
        assertEquals("STALE_OR_OUT_OF_ORDER_UPDATE", (lateBySeq as AppResult.Failure).error.errorCode)

        val lateByCapture = store.putContext(
            ContextUpdate(
                key = "nearest_obstacle",
                sourceId = "detector-primary",
                sessionId = sessionId,
                sourceSequence = 11L,
                captureTimeMonotonicMs = 900L,
                validUntilMonotonicMs = 2_100L,
                completeness = EvidenceCompleteness.COMPLETE,
                value = "old_ghost",
            ),
        )
        assertTrue(lateByCapture is AppResult.Failure)
        assertEquals("stairs_1.2m", store.getContext("nearest_obstacle")?.value)
        assertEquals(2, sink.records().size)
    }

    @Test
    fun `conflicting fresh context sources preserve CONFLICT state instead of overwriting`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("cfl")
        val store = DefaultContextStore(clock = clock)
        val sessionId = ids.nextSessionId()
        store.startSession(sessionId)

        store.putContext(
            ContextUpdate(
                key = "walkable_ahead",
                sourceId = "rgb-depth",
                sessionId = sessionId,
                sourceSequence = 1L,
                captureTimeMonotonicMs = 980L,
                validUntilMonotonicMs = 1_800L,
                completeness = EvidenceCompleteness.COMPLETE,
                value = "BLOCKED",
            ),
        )
        val conflictResult = store.putContext(
            ContextUpdate(
                key = "walkable_ahead",
                sourceId = "semantic-seg",
                sessionId = sessionId,
                sourceSequence = 2L,
                captureTimeMonotonicMs = 990L,
                validUntilMonotonicMs = 1_900L,
                completeness = EvidenceCompleteness.COMPLETE,
                value = "CANDIDATE",
            ),
        )

        assertTrue(conflictResult is AppResult.Success)
        val entry = store.getContext("walkable_ahead")!!
        assertEquals(Freshness.CONFLICT, entry.validity.freshness)
        assertEquals("BLOCKED", entry.conflictingValues["rgb-depth"])
        assertEquals("CANDIDATE", entry.conflictingValues["semantic-seg"])
    }

    @Test
    fun `conflicting fresh safety sources preserve CONFLICTING_EVIDENCE state`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("scfl")
        val store = DefaultContextStore(clock = clock)
        val sessionId = ids.nextSessionId()
        store.startSession(sessionId)

        val ref1 = EvidenceReference(EventId("e-1"), "rgb-depth", 980L)
        val ref2 = EvidenceReference(EventId("e-2"), "semantic-seg", 990L)
        store.recordSafetyDecision(
            sessionId = sessionId,
            sourceId = "rgb-depth",
            sourceSequence = 1L,
            record = SafetyDecisionRecord(
                decisionState = SafetyDecisionState.HAZARD_DETECTED,
                severity = HazardSeverity.HIGH,
                evidenceRefs = listOf(ref1),
                reasonCodes = listOf("DROP_OFF"),
                validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 980L, 1_800L),
                validUntilMonotonicMs = 1_800L,
            ),
        )
        val safetyConflict = store.recordSafetyDecision(
            sessionId = sessionId,
            sourceId = "semantic-seg",
            sourceSequence = 2L,
            record = SafetyDecisionRecord(
                decisionState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
                evidenceRefs = listOf(ref2),
                reasonCodes = listOf("CLEAR"),
                validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 990L, 1_900L),
                validUntilMonotonicMs = 1_900L,
            ),
        )
        assertTrue(safetyConflict is AppResult.Success)
        assertEquals(SafetyDecisionState.CONFLICTING_EVIDENCE, store.currentSafetyDecision().decisionState)
    }

    @Test
    fun `session change or stop immediately invalidates entries and rejects stale session writes`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("ses")
        val store = DefaultContextStore(clock = clock)
        val session1 = ids.nextSessionId()
        val session2 = ids.nextSessionId()

        store.startSession(session1)
        store.putContext(
            ContextUpdate(
                key = "scene_summary",
                sourceId = "perception",
                sessionId = session1,
                sourceSequence = 1L,
                captureTimeMonotonicMs = 990L,
                validUntilMonotonicMs = 2_000L,
                completeness = EvidenceCompleteness.COMPLETE,
                value = "hallway",
            ),
        )
        assertEquals("hallway", store.getContext("scene_summary")?.value)

        store.startSession(session2)
        assertNull(store.getContext("scene_summary"))

        val staleSessionWrite = store.putContext(
            ContextUpdate(
                key = "scene_summary",
                sourceId = "perception",
                sessionId = session1,
                sourceSequence = 2L,
                captureTimeMonotonicMs = 1_000L,
                validUntilMonotonicMs = 2_000L,
                completeness = EvidenceCompleteness.COMPLETE,
                value = "old_room",
            ),
        )
        assertTrue(staleSessionWrite is AppResult.Failure)
        assertEquals(ErrorCategory.DATA_ERROR, (staleSessionWrite as AppResult.Failure).error.category)

        store.stopSession(session2)
        assertNull(store.activeSessionId())
        assertEquals(SafetyDecisionState.INSUFFICIENT_EVIDENCE, store.currentSafetyDecision().decisionState)
    }
}
