package com.wameed.vision.core.domain

/**
 * Explicit safety decision state representation.
 *
 * Intentionally omits any boolean `isSafe` collapse so callers must handle uncertainty,
 * degraded operation, and insufficient evidence explicitly.
 */
sealed interface SafetyDecisionState : DomainEntity {
    val confidenceBasis: ConfidenceBasis

    data class Clear(
        override val confidenceBasis: ConfidenceBasis,
    ) : SafetyDecisionState

    data class Caution(
        override val confidenceBasis: ConfidenceBasis,
        val reasonCode: String,
    ) : SafetyDecisionState

    data class HazardDetected(
        override val confidenceBasis: ConfidenceBasis,
        val severity: HazardSeverity,
        val reasonCode: String,
    ) : SafetyDecisionState

    data class Indeterminate(
        override val confidenceBasis: ConfidenceBasis,
        val blockerCode: String,
    ) : SafetyDecisionState
}

/**
 * Severity classification for detected environmental hazards.
 */
enum class HazardSeverity {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL,
}

/**
 * Explicit evidentiary basis supporting a [SafetyDecisionState].
 */
enum class ConfidenceBasis {
    SUFFICIENT_FRESH_EVIDENCE,
    PARTIAL_EVIDENCE,
    STALE_OR_DEGRADED,
    NO_EVIDENCE,
}
