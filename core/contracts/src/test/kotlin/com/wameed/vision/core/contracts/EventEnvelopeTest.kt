package com.wameed.vision.core.contracts

import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EventEnvelopeTest {
    private data class TestPayload(val label: String) : ContractPayload

    @Test
    fun `envelope preserves provenance validity coordinate frame and typed confidence`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 1_700_000_000_000L)
        val ids = DeterministicIdGenerator(prefix = "evt")

        val validity = EvidenceValidity(
            freshness = Freshness.FRESH,
            completeness = EvidenceCompleteness.COMPLETE,
            captureTimeMonotonicMs = 950L,
            validUntilMonotonicMs = 1_450L,
        )
        val confidence = DomainConfidence(
            evidenceType = ConfidenceEvidenceType.OBJECT_DETECTION,
            score = 0.87,
            calibrated = true,
            basisNote = "primary-cpu-baseline",
        )

        val envelope = EventEnvelope(
            eventId = ids.nextEventId(),
            schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
            eventType = "perception.detection.result",
            producer = "test-producer",
            sessionId = ids.nextSessionId(),
            taskId = ids.nextTaskId(),
            correlationId = CorrelationId("corr-1"),
            captureTimeMonotonicMs = 950L,
            producedAtMonotonicMs = clock.monotonicMillis(),
            producedAtWallClockMs = clock.wallClockMillis(),
            sourceSequence = 1L,
            coordinateFrame = CoordinateFrame.DEVICE_FRAME,
            validity = validity,
            status = "OBSERVED",
            domainConfidence = confidence,
            payload = TestPayload("ok"),
        )

        assertEquals(Freshness.FRESH, envelope.validity?.freshness)
        assertEquals(EvidenceCompleteness.COMPLETE, envelope.validity?.completeness)
        assertEquals(CoordinateFrame.DEVICE_FRAME, envelope.coordinateFrame)
        assertEquals("OBSERVED", envelope.status)
        assertEquals("ok", envelope.payload?.label)

        // Separate execution outcome from envelope status
        val outcome = OperationOutcome.completed(envelope.payload)
        assertEquals(ExecutionStatus.COMPLETED, outcome.executionStatus)
    }

    @Test
    fun `domain confidence rejects cross-modality raw comparison`() {
        val detectionConf = DomainConfidence(ConfidenceEvidenceType.OBJECT_DETECTION, 0.90)
        val otherDetectionConf = DomainConfidence(ConfidenceEvidenceType.OBJECT_DETECTION, 0.75)
        val depthConf = DomainConfidence(ConfidenceEvidenceType.DEPTH_ESTIMATE, 0.80)

        assertTrue(detectionConf.isComparableTo(otherDetectionConf))
        assertFalse(detectionConf.isComparableTo(depthConf))
        assertThrows(IllegalArgumentException::class.java) {
            detectionConf.requireComparableTo(depthConf)
        }
    }
}
