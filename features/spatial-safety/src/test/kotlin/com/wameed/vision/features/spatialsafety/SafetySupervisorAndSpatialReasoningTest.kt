package com.wameed.vision.features.spatialsafety

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DepthEstimateType
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.WalkableAreaState
import com.wameed.vision.core.common.metricMetersOrNull
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.NormalizedBoundingBox
import com.wameed.vision.core.contracts.perception.PerceptionBatchResult
import com.wameed.vision.core.contracts.perception.TrackedObjectState
import com.wameed.vision.core.contracts.spatial.OptionalSpatialSignals
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.PrioritySpeechPolicyDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SafetySupervisorAndSpatialReasoningTest {

    @Test
    fun `persistent hazard speaks once and speaks again after disappearance and reappearance`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("event")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val policy = PrioritySpeechPolicyDispatcher(clock)
        val reasoning = DefaultSpatialReasoningService(clock, ids)
        val supervisor = DefaultSafetySupervisor(clock, ids, store, policy)

        fun trackedFrame(
            sequence: Long,
            hasHazard: Boolean,
            completeness: EvidenceCompleteness = EvidenceCompleteness.COMPLETE,
        ): com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment {
            val now = clock.monotonicMillis()
            val observation = DetectedObjectObservation(
                observationId = "obs-$sequence",
                label = "person",
                categoryHint = HazardCategoryHint.PERSON,
                confidence = DomainConfidence(ConfidenceEvidenceType.OBJECT_DETECTION, 0.95, calibrated = true),
                boundingBox = NormalizedBoundingBox(0.3f, 0.1f, 0.7f, 0.95f, CoordinateFrame.IMAGE_FRAME),
                captureTimeMonotonicMs = now,
                sourceSequence = sequence,
            )
            val batch = batchWith(
                ids,
                sessionId,
                sequence,
                EvidenceValidity(Freshness.FRESH, completeness, now, now + 500L),
                if (hasHazard) listOf(observation) else emptyList(),
            ).copy(
                tracks = if (hasHazard) listOf(
                    TrackedObjectState("trk-stable", observation, 0f, 0f, false, sequence.toInt()),
                ) else emptyList(),
            )
            return (reasoning.assess(batch) as AppResult.Success).value
        }

        val first = trackedFrame(1L, hasHazard = true)
        assertEquals("cand-trk-stable", first.hazardCandidates.single().candidateId)
        supervisor.evaluate(first, CorrelationId("event-1"))
        val initialAlert = policy.activeDirective().value!!

        clock.advanceBy(100L)
        supervisor.evaluate(trackedFrame(2L, hasHazard = true), CorrelationId("event-2"))
        assertEquals(initialAlert.messageId, policy.activeDirective().value?.messageId)

        clock.advanceBy(100L)
        supervisor.evaluate(
            trackedFrame(3L, hasHazard = false, completeness = EvidenceCompleteness.PARTIAL),
            CorrelationId("event-partial"),
        )
        clock.advanceBy(100L)
        supervisor.evaluate(trackedFrame(4L, hasHazard = true), CorrelationId("event-4"))
        assertEquals(initialAlert.messageId, policy.activeDirective().value?.messageId)
        policy.completeIfActive(initialAlert.messageId)

        clock.advanceBy(100L)
        supervisor.evaluate(trackedFrame(5L, hasHazard = false), CorrelationId("event-clear"))
        clock.advanceBy(100L)
        supervisor.evaluate(trackedFrame(6L, hasHazard = true), CorrelationId("event-return"))
        assertTrue(policy.activeDirective().value!!.deduplicationKey.endsWith("_E2"))
    }

    private fun batchWith(
        ids: DeterministicIdGenerator,
        sessionId: com.wameed.vision.core.common.SessionId,
        sequence: Long,
        validity: EvidenceValidity,
        detections: List<DetectedObjectObservation>,
    ): PerceptionBatchResult {
        val ts = validity.captureTimeMonotonicMs ?: 1_000L
        return PerceptionBatchResult(
            sessionId = sessionId,
            bufferId = ids.nextBufferId(),
            sourceSequence = sequence,
            captureTimeMonotonicMs = ts,
            producedAtMonotonicMs = ts,
            validity = validity,
            detections = detections,
            tracks = emptyList(),
            isDegradedFallback = validity.completeness == EvidenceCompleteness.PARTIAL,
        )
    }

    @Test
    fun `stairs down hazard interrupts ongoing dialogue speech and uses relative depth safely`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("saf")
        val sessionId = ids.nextSessionId()
        val contextStore = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val reasoning = DefaultSpatialReasoningService(clock, ids)
        val supervisor = DefaultSafetySupervisor(clock, ids, contextStore, speechPolicy)

        // Active user dialogue in progress
        val dialogue = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("dlg-1"),
            priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            interruptible = true,
            deduplicationKey = "dlg-item",
            textPayload = "Your keys were last seen on the desk.",
            createdAtMonotonicMs = 1_000L,
            validUntilMonotonicMs = 5_000L,
        )
        speechPolicy.submit(dialogue)

        // Stairs going down detected near center
        clock.advanceBy(50L)
        val stairsObs = DetectedObjectObservation(
            observationId = "obs-1",
            label = "stairs_down",
            categoryHint = HazardCategoryHint.STAIRS_DOWN,
            confidence = DomainConfidence(ConfidenceEvidenceType.OBJECT_DETECTION, 0.90, calibrated = true),
            boundingBox = NormalizedBoundingBox(0.25f, 0.45f, 0.75f, 0.90f, CoordinateFrame.IMAGE_FRAME),
            captureTimeMonotonicMs = 1_050L,
            sourceSequence = 1L,
        )
        val batch = batchWith(
            ids, sessionId, 1L,
            EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 1_050L, 1_550L),
            listOf(stairsObs),
        )
        val assessment = (reasoning.assess(batch) as AppResult.Success).value
        assertEquals(DepthEstimateType.RELATIVE_DEPTH, assessment.hazardCandidates.single().depthEstimate.estimateType)
        assertNull(assessment.hazardCandidates.single().depthEstimate.metricMetersOrNull())

        val alert = (supervisor.evaluate(assessment, CorrelationId("c-stairs")) as AppResult.Success).value
        assertEquals(SafetyDecisionState.HAZARD_DETECTED, alert.decisionState)
        assertEquals(HazardSeverity.CRITICAL, alert.severity)
        assertEquals(SpeechMessageState.INTERRUPTED, speechPolicy.messageStates().value[dialogue.messageId])
        assertEquals(SpeechPriorityClass.CRITICAL_SAFETY_ALERT, speechPolicy.activeDirective().value?.priorityClass)
    }

    @Test
    fun `empty detections yield NO_HAZARD_OBSERVED_IN_VALID_REGION only when fresh and complete`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("clr")
        val sessionId = ids.nextSessionId()
        val contextStore = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val reasoning = DefaultSpatialReasoningService(clock, ids)
        val supervisor = DefaultSafetySupervisor(clock, ids, contextStore, speechPolicy)

        // Fresh & Complete -> NO_HAZARD_OBSERVED_IN_VALID_REGION (never isSafe boolean)
        val freshBatch = batchWith(
            ids, sessionId, 1L,
            EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 1_000L, 1_500L),
            emptyList(),
        )
        val freshAssessment = (reasoning.assess(freshBatch) as AppResult.Success).value
        val clearDirective = (supervisor.evaluate(freshAssessment, CorrelationId("c-1")) as AppResult.Success).value
        assertEquals(SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION, clearDirective.decisionState)

        // Partial completeness with empty detections -> INSUFFICIENT_EVIDENCE (FR-056)
        clock.advanceBy(10L)
        val partialBatch = batchWith(
            ids, sessionId, 2L,
            EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.PARTIAL, 1_010L, 1_510L, listOf("DEGRADED_MODEL")),
            emptyList(),
        )
        val partialAssessment = (reasoning.assess(partialBatch) as AppResult.Success).value
        val partialDirective = (supervisor.evaluate(partialAssessment, CorrelationId("c-2")) as AppResult.Success).value
        assertEquals(SafetyDecisionState.INSUFFICIENT_EVIDENCE, partialDirective.decisionState)

        // Stale evidence -> INSUFFICIENT_EVIDENCE
        clock.advanceBy(600L)
        val staleBatch = batchWith(
            ids, sessionId, 3L,
            EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 1_020L, 1_520L),
            emptyList(),
        )
        val staleAssessment = (reasoning.assess(staleBatch) as AppResult.Success).value
        val staleDirective = (supervisor.evaluate(staleAssessment, CorrelationId("c-3")) as AppResult.Success).value
        assertEquals(SafetyDecisionState.INSUFFICIENT_EVIDENCE, staleDirective.decisionState)
    }

    @Test
    fun `conflicting walkable and obstacle evidence preserves CONFLICTING_EVIDENCE`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("cfl")
        val sessionId = ids.nextSessionId()
        val contextStore = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val supervisor = DefaultSafetySupervisor(clock, ids, contextStore, PrioritySpeechPolicyDispatcher(clock))
        val reasoning = DefaultSpatialReasoningService(clock, ids)

        val obstacle = DetectedObjectObservation(
            observationId = "obs-blk",
            label = "barrier",
            categoryHint = HazardCategoryHint.GENERAL_OBSTACLE,
            confidence = DomainConfidence(ConfidenceEvidenceType.OBJECT_DETECTION, 0.85, calibrated = true),
            boundingBox = NormalizedBoundingBox(0.30f, 0.30f, 0.70f, 0.80f),
            captureTimeMonotonicMs = 1_000L,
            sourceSequence = 1L,
        )
        val batch = batchWith(
            ids, sessionId, 1L,
            EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 1_000L, 1_500L),
            listOf(obstacle),
        )
        val assessment = (
            reasoning.assess(
                perceptionBatch = batch,
                optionalSignals = OptionalSpatialSignals(walkableAreaState = WalkableAreaState.OBSERVED_CANDIDATE),
            ) as AppResult.Success
            ).value
        assertTrue(assessment.walkableArea.state == WalkableAreaState.CONFLICTING)

        val directive = (supervisor.evaluate(assessment, CorrelationId("c-cfl")) as AppResult.Success).value
        assertEquals(SafetyDecisionState.CONFLICTING_EVIDENCE, directive.decisionState)
    }
}
