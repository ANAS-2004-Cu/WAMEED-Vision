package com.wameed.vision.core.domain

import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness

/**
 * Explicit safety decision classification (`Phase 2 Detailed Technical Design v1.3`, `ADR-004`).
 *
 * Intentionally omits any boolean `isSafe` collapse so callers must handle hazards,
 * uncertainty, conflict, and stale/insufficient evidence explicitly (`FR-056`).
 */
enum class SafetyDecisionState {
    HAZARD_DETECTED,
    POTENTIAL_HAZARD,
    INSUFFICIENT_EVIDENCE,
    CONFLICTING_EVIDENCE,
    NO_HAZARD_OBSERVED_IN_VALID_REGION,
}

/**
 * Severity classification for detected or potential environmental hazards.
 */
enum class HazardSeverity {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL,
}

/**
 * Reference to supporting observation evidence backing a [SafetyDecisionRecord].
 */
data class EvidenceReference(
    val eventId: EventId,
    val source: String,
    val captureTimeMonotonicMs: Long,
) {
    init {
        require(source.isNotBlank()) { "EvidenceReference source must not be blank" }
    }
}

/**
 * Immutable safety evaluation record enforcing `FR-056` and `ADR-004` invariants:
 * - [SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION] CANNOT be constructed when
 *   `validity.freshness` is `UNKNOWN`, `STALE`, `CONFLICT`, or `INVALID`, or when
 *   `validity.completeness` is not `COMPLETE`.
 * - Never exposes an `isSafe: Boolean` collapse.
 */
data class SafetyDecisionRecord(
    val decisionState: SafetyDecisionState,
    val severity: HazardSeverity? = null,
    val evidenceRefs: List<EvidenceReference>,
    val reasonCodes: List<String>,
    val validity: EvidenceValidity,
    val validUntilMonotonicMs: Long,
) : DomainEntity {
    init {
        if (decisionState == SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION) {
            require(validity.freshness == Freshness.FRESH) {
                "NO_HAZARD_OBSERVED_IN_VALID_REGION requires FRESH evidence, got ${validity.freshness}"
            }
            require(validity.completeness == EvidenceCompleteness.COMPLETE) {
                "NO_HAZARD_OBSERVED_IN_VALID_REGION requires COMPLETE evidence, got ${validity.completeness}"
            }
            require(evidenceRefs.isNotEmpty()) {
                "NO_HAZARD_OBSERVED_IN_VALID_REGION requires at least one supporting EvidenceReference"
            }
        }
        if (decisionState == SafetyDecisionState.HAZARD_DETECTED) {
            require(severity != null) { "HAZARD_DETECTED requires explicit HazardSeverity" }
        }
    }

    /**
     * Re-evaluates whether this decision remains temporally valid at [nowMonotonicMs].
     * Expired records degrade to [SafetyDecisionState.INSUFFICIENT_EVIDENCE] rather than remaining valid.
     */
    fun evaluateAt(nowMonotonicMs: Long): SafetyDecisionRecord = when {
        nowMonotonicMs < validUntilMonotonicMs && validity.freshness == Freshness.FRESH -> this
        decisionState == SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION -> copy(
            decisionState = SafetyDecisionState.INSUFFICIENT_EVIDENCE,
            validity = validity.copy(freshness = Freshness.STALE),
            reasonCodes = (reasonCodes + "SAFETY_DECISION_EXPIRED").distinct(),
        )
        else -> this
    }
}
