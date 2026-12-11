package com.wameed.vision.core.contracts

/**
 * Structural/sensor coverage axis of an observation or multi-modal evidence bundle.
 *
 * Values: `COMPLETE`, `PARTIAL`, `NOT_ASSESSED`.
 */
typealias EvidenceCompleteness = com.wameed.vision.core.common.EvidenceCompleteness

/**
 * Composite validity metadata pairing orthogonal [Freshness] and [EvidenceCompleteness] axes.
 */
typealias EvidenceValidity = com.wameed.vision.core.common.EvidenceValidity

/**
 * Decomposes legacy or composite status representations into orthogonal [Freshness] and
 * [EvidenceCompleteness] (`P2-INT-018`).
 *
 * Invariants:
 * - `PARTIAL` NEVER promotes blindly to `FRESH` or `UNKNOWN` without evaluating
 *   `captureTimeMonotonicMs`, `validUntilMonotonicMs`, and `monotonicNowMs`.
 * - Missing timestamps always yield [Freshness.UNKNOWN].
 * - Expired timestamps (`monotonicNowMs >= validUntilMonotonicMs`) always yield [Freshness.STALE].
 * - Inverted or future-capture timestamps yield [Freshness.INVALID].
 */
object EvidenceValidityNormalizer {

    fun decompose(
        legacyStatus: String,
        captureTimeMonotonicMs: Long?,
        validUntilMonotonicMs: Long?,
        monotonicNowMs: Long,
        missingOrUncertainReasons: List<String> = emptyList(),
    ): EvidenceValidity {
        val normalizedToken = legacyStatus.trim().uppercase()
        val completeness = when (normalizedToken) {
            "COMPLETE" -> EvidenceCompleteness.COMPLETE
            "PARTIAL" -> EvidenceCompleteness.PARTIAL
            else -> EvidenceCompleteness.NOT_ASSESSED
        }

        val freshness = when (normalizedToken) {
            "CONFLICT" -> Freshness.CONFLICT
            "INVALID" -> Freshness.INVALID
            "STALE", "EXPIRED" -> Freshness.STALE
            "UNKNOWN" -> Freshness.UNKNOWN
            "PARTIAL", "COMPLETE", "FRESH" -> evaluateTimestamps(
                captureTimeMonotonicMs = captureTimeMonotonicMs,
                validUntilMonotonicMs = validUntilMonotonicMs,
                monotonicNowMs = monotonicNowMs,
            )
            else -> Freshness.INVALID
        }

        val hasMissingTimestamps = captureTimeMonotonicMs == null || validUntilMonotonicMs == null
        val reasons = if (
            freshness == Freshness.UNKNOWN &&
            missingOrUncertainReasons.isEmpty() &&
            hasMissingTimestamps
        ) {
            listOf("MISSING_VALIDITY_TIMESTAMPS")
        } else {
            missingOrUncertainReasons
        }

        return EvidenceValidity(
            freshness = freshness,
            completeness = completeness,
            captureTimeMonotonicMs = captureTimeMonotonicMs,
            validUntilMonotonicMs = validUntilMonotonicMs,
            missingOrUncertainReasons = reasons,
        )
    }

    /**
     * Re-evaluates an existing [EvidenceValidity] at a later [monotonicNowMs].
     * Non-fresh states (`STALE`, `UNKNOWN`, `CONFLICT`, `INVALID`) never promote back to `FRESH`.
     */
    fun reevaluate(
        validity: EvidenceValidity,
        monotonicNowMs: Long,
    ): EvidenceValidity {
        if (validity.freshness != Freshness.FRESH) {
            return validity
        }
        val recomputedFreshness = evaluateTimestamps(
            captureTimeMonotonicMs = validity.captureTimeMonotonicMs,
            validUntilMonotonicMs = validity.validUntilMonotonicMs,
            monotonicNowMs = monotonicNowMs,
        )
        return if (recomputedFreshness == validity.freshness) {
            validity
        } else {
            validity.copy(freshness = recomputedFreshness)
        }
    }

    private fun evaluateTimestamps(
        captureTimeMonotonicMs: Long?,
        validUntilMonotonicMs: Long?,
        monotonicNowMs: Long,
    ): Freshness = when {
        captureTimeMonotonicMs == null || validUntilMonotonicMs == null -> Freshness.UNKNOWN
        validUntilMonotonicMs < captureTimeMonotonicMs || captureTimeMonotonicMs > monotonicNowMs -> Freshness.INVALID
        validUntilMonotonicMs <= monotonicNowMs -> Freshness.STALE
        else -> Freshness.FRESH
    }
}
