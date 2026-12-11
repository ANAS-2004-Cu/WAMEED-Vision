package com.wameed.vision.core.contracts

/**
 * Temporal validity state of an event or evidence artifact evaluated against monotonic time.
 */
enum class Freshness {
    FRESH,
    AGING,
    STALE,
    EXPIRED,
}

/**
 * Explicit monotonic freshness metadata attached to contract envelopes.
 */
data class FreshnessMetadata(
    val capturedAtMonotonicMillis: Long,
    val maxValidAgeMillis: Long,
    val state: Freshness,
)
