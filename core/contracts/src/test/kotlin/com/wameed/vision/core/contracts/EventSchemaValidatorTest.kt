package com.wameed.vision.core.contracts

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.FakeClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EventSchemaValidatorTest {
    private data class DummyPayload(val note: String) : ContractPayload

    @Test
    fun `P2-INT-019 rejects unknown or disallowed event status and unsupported schemaVersion without crashing`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("val")
        val registry = EventSchemaRegistry.withDefaultSchemas()
        val validator = EventValidator(registry, clock)

        val validEnvelope = EventEnvelope(
            eventId = ids.nextEventId(),
            schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
            eventType = "perception.detection.result",
            producer = "detector-cpu",
            sessionId = ids.nextSessionId(),
            taskId = ids.nextTaskId(),
            correlationId = ids.nextCorrelationId(),
            captureTimeMonotonicMs = 950L,
            producedAtMonotonicMs = 1_000L,
            producedAtWallClockMs = clock.wallClockMillis(),
            sourceSequence = 1L,
            coordinateFrame = CoordinateFrame.CAMERA_OPTICAL_FRAME,
            validity = EvidenceValidity(
                freshness = Freshness.FRESH,
                completeness = EvidenceCompleteness.COMPLETE,
                captureTimeMonotonicMs = 950L,
                validUntilMonotonicMs = 1_500L,
            ),
            status = "OBSERVED",
            payload = DummyPayload("chair"),
        )
        assertTrue(validator.validate(validEnvelope) is AppResult.Success)

        // Unknown / disallowed event.status must return Failure(DATA_ERROR), never crash or treat as success
        val disallowedStatus = validEnvelope.copy(eventId = ids.nextEventId(), status = "MYSTERY_SUCCESS")
        val statusResult = validator.validate(disallowedStatus)
        assertTrue(statusResult is AppResult.Failure)
        val statusErr = (statusResult as AppResult.Failure).error
        assertEquals(ErrorCategory.DATA_ERROR, statusErr.category)
        assertEquals("DISALLOWED_EVENT_STATUS", statusErr.errorCode)

        // Unsupported schemaVersion must return Failure(DATA_ERROR)
        val badVersion = validEnvelope.copy(eventId = ids.nextEventId(), schemaVersion = "99.0.0")
        val versionResult = validator.validate(badVersion)
        assertTrue(versionResult is AppResult.Failure)
        val versionErr = (versionResult as AppResult.Failure).error
        assertEquals(ErrorCategory.DATA_ERROR, versionErr.category)
        assertEquals("UNSUPPORTED_SCHEMA_VERSION", versionErr.errorCode)

        // Unknown eventType must return Failure(DATA_ERROR)
        val unknownType = validEnvelope.copy(eventId = ids.nextEventId(), eventType = "unknown.topic")
        val typeResult = validator.validate(unknownType)
        assertTrue(typeResult is AppResult.Failure)
        assertEquals("UNKNOWN_EVENT_TYPE", (typeResult as AppResult.Failure).error.errorCode)
    }
}
