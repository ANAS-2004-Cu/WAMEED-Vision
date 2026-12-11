package com.wameed.vision.core.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EvidenceValidityNormalizerTest {
    @Test
    fun `P2-INT-018 partial state decomposes orthogonally without false fresh or unknown promotion`() {
        // PARTIAL with missing timestamps -> UNKNOWN freshness + PARTIAL completeness (never FRESH)
        val missingTimestamps = EvidenceValidityNormalizer.decompose(
            legacyStatus = "PARTIAL",
            captureTimeMonotonicMs = null,
            validUntilMonotonicMs = null,
            monotonicNowMs = 1_000L,
        )
        assertEquals(Freshness.UNKNOWN, missingTimestamps.freshness)
        assertEquals(EvidenceCompleteness.PARTIAL, missingTimestamps.completeness)
        assertTrue(missingTimestamps.missingOrUncertainReasons.isNotEmpty())

        // PARTIAL with expired window -> STALE freshness + PARTIAL completeness (never FRESH or UNKNOWN)
        val expired = EvidenceValidityNormalizer.decompose(
            legacyStatus = "PARTIAL",
            captureTimeMonotonicMs = 500L,
            validUntilMonotonicMs = 900L,
            monotonicNowMs = 1_000L,
            missingOrUncertainReasons = listOf("DEPTH_OCCLUDED"),
        )
        assertEquals(Freshness.STALE, expired.freshness)
        assertEquals(EvidenceCompleteness.PARTIAL, expired.completeness)
        assertEquals(listOf("DEPTH_OCCLUDED"), expired.missingOrUncertainReasons)

        // PARTIAL with valid unexpired window -> FRESH freshness + PARTIAL completeness (never blindly UNKNOWN)
        val validPartial = EvidenceValidityNormalizer.decompose(
            legacyStatus = "PARTIAL",
            captureTimeMonotonicMs = 900L,
            validUntilMonotonicMs = 1_500L,
            monotonicNowMs = 1_000L,
            missingOrUncertainReasons = listOf("IMU_UNAVAILABLE"),
        )
        assertEquals(Freshness.FRESH, validPartial.freshness)
        assertEquals(EvidenceCompleteness.PARTIAL, validPartial.completeness)

        // Re-evaluating validPartial after expiration degrades to STALE while preserving PARTIAL completeness
        val afterExpiry = EvidenceValidityNormalizer.reevaluate(validPartial, monotonicNowMs = 1_500L)
        assertEquals(Freshness.STALE, afterExpiry.freshness)
        assertEquals(EvidenceCompleteness.PARTIAL, afterExpiry.completeness)

        // Stale or Unknown never promotes back to FRESH even if clock/timestamps appear valid later
        val nonPromotable = EvidenceValidityNormalizer.reevaluate(missingTimestamps, monotonicNowMs = 1_100L)
        assertEquals(Freshness.UNKNOWN, nonPromotable.freshness)
    }

    @Test
    fun `inverted or future capture timestamps produce INVALID freshness`() {
        val inverted = EvidenceValidityNormalizer.decompose(
            legacyStatus = "COMPLETE",
            captureTimeMonotonicMs = 1_200L,
            validUntilMonotonicMs = 1_100L,
            monotonicNowMs = 1_300L,
        )
        assertEquals(Freshness.INVALID, inverted.freshness)
        assertEquals(EvidenceCompleteness.COMPLETE, inverted.completeness)

        val futureCapture = EvidenceValidityNormalizer.decompose(
            legacyStatus = "PARTIAL",
            captureTimeMonotonicMs = 2_000L,
            validUntilMonotonicMs = 2_500L,
            monotonicNowMs = 1_500L,
        )
        assertEquals(Freshness.INVALID, futureCapture.freshness)
        assertEquals(EvidenceCompleteness.PARTIAL, futureCapture.completeness)
    }
}
