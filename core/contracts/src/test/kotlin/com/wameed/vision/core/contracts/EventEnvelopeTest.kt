package com.wameed.vision.core.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EventEnvelopeTest {
    private data class TestPayload(val label: String) : ContractPayload

    @Test
    fun `envelope preserves provenance freshness completeness and coordinate frame`() {
        val envelope = EventEnvelope(
            eventId = "evt-1",
            correlationId = "corr-1",
            producerId = "test-producer",
            timestampMonotonicMillis = 1_000L,
            freshness = FreshnessMetadata(
                capturedAtMonotonicMillis = 950L,
                maxValidAgeMillis = 500L,
                state = Freshness.FRESH,
            ),
            completeness = EvidenceCompleteness.COMPLETE,
            coordinateFrame = CoordinateFrame.DEVICE_BODY_3D,
            payload = TestPayload("ok"),
        )

        assertEquals(Freshness.FRESH, envelope.freshness.state)
        assertEquals(EvidenceCompleteness.COMPLETE, envelope.completeness)
        assertEquals(CoordinateFrame.DEVICE_BODY_3D, envelope.coordinateFrame)
        assertEquals("ok", envelope.payload.label)
    }
}
