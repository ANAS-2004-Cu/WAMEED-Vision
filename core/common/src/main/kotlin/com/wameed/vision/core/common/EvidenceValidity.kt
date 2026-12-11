package com.wameed.vision.core.common

/**
 * Temporal validity axis of an observation, event, or evidence artifact evaluated strictly
 * against monotonic time (`Phase 2 Detailed Technical Design v1.3`, Sec. 3.2-3.3).
 *
 * Orthogonal to [EvidenceCompleteness]; NEVER substitute [EvidenceCompleteness.PARTIAL]
 * for [FRESH] or [STALE].
 */
enum class Freshness {
    /** Valid within `[captureTimeMonotonicMs, validUntilMonotonicMs)` at evaluation time. */
    FRESH,

    /** Temporal validity window expired (`monotonicNowMs >= validUntilMonotonicMs`). */
    STALE,

    /** Missing required capture/expiration timestamps or not yet established. */
    UNKNOWN,

    /** Two or more valid, fresh evidence sources disagree on the same context key. */
    CONFLICT,

    /** Malformed timestamps, inverted validity window, or explicitly invalidated evidence. */
    INVALID,
}

/**
 * Structural/sensor coverage axis of an observation or multi-modal evidence bundle.
 *
 * Orthogonal to [Freshness].
 */
enum class EvidenceCompleteness {
    /** All required modalities/signals for the operation were observed. */
    COMPLETE,

    /** Some expected signals/modalities are missing, occluded, or degraded. */
    PARTIAL,

    /** Completeness was not evaluated or cannot be determined for this payload. */
    NOT_ASSESSED,
}

/**
 * Composite validity metadata pairing orthogonal [freshness] and [completeness] axes
 * with explicit monotonic timestamps and uncertainty/missingness reason codes.
 */
data class EvidenceValidity(
    val freshness: Freshness,
    val completeness: EvidenceCompleteness,
    val captureTimeMonotonicMs: Long?,
    val validUntilMonotonicMs: Long?,
    val missingOrUncertainReasons: List<String> = emptyList(),
)
