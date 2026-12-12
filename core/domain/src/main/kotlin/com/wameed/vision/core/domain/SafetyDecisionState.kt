package com.wameed.vision.core.domain

import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness

typealias SafetyDecisionState = com.wameed.vision.core.common.SafetyDecisionState
typealias HazardSeverity = com.wameed.vision.core.common.HazardSeverity
typealias EvidenceReference = com.wameed.vision.core.common.EvidenceReference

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
