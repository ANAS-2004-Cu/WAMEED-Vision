package com.wameed.vision.core.common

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
 * Reference to supporting observation evidence backing a safety decision or alert.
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
 * Explicit walkable-surface classification preventing silent assumptions about unverified regions.
 */
enum class WalkableAreaState {
    OBSERVED_CANDIDATE,
    OBSERVED_BLOCKED,
    OBSERVED_HAZARD,
    UNKNOWN,
    CONFLICTING,
    STALE,
}

/**
 * Classifies the physical calibration level of a depth estimate (`FR-007`, `P3-OD-02`).
 *
 * [RELATIVE_DEPTH] MUST NEVER be exposed as metric meters.
 */
enum class DepthEstimateType {
    RELATIVE_DEPTH,
    SCALED_DEPTH,
    METRIC_DEPTH,
    UNKNOWN_DEPTH,
}

/**
 * Type-safe depth representation enforcing that [DepthEstimateType.RELATIVE_DEPTH] cannot expose
 * metric distances in meters (`AT-02`, `FR-007`).
 */
sealed interface DepthEstimate {
    val estimateType: DepthEstimateType

    /** Uncalibrated ordinal/inverse-depth estimate; strictly non-metric. */
    data class Relative(
        val relativeScore: Double,
        val orderingNote: String = "ordinal_only",
    ) : DepthEstimate {
        override val estimateType: DepthEstimateType = DepthEstimateType.RELATIVE_DEPTH

        init {
            require(!relativeScore.isNaN()) { "relativeScore must not be NaN" }
        }
    }

    /** Weakly scaled depth estimate without full metric calibration guarantee. */
    data class Scaled(
        val scaledUnits: Double,
        val scaleReferenceCode: String,
    ) : DepthEstimate {
        override val estimateType: DepthEstimateType = DepthEstimateType.SCALED_DEPTH

        init {
            require(!scaledUnits.isNaN() && scaledUnits >= 0.0) {
                "scaledUnits must be non-negative and non-NaN"
            }
            require(scaleReferenceCode.isNotBlank()) { "scaleReferenceCode must not be blank" }
        }
    }

    /** Calibrated metric distance estimate with explicit uncertainty bounds in meters. */
    data class Metric(
        val distanceMeters: Double,
        val uncertaintyMeters: Double,
    ) : DepthEstimate {
        override val estimateType: DepthEstimateType = DepthEstimateType.METRIC_DEPTH

        init {
            require(!distanceMeters.isNaN() && distanceMeters >= 0.0) {
                "distanceMeters must be non-negative and non-NaN"
            }
            require(!uncertaintyMeters.isNaN() && uncertaintyMeters >= 0.0) {
                "uncertaintyMeters must be non-negative and non-NaN"
            }
        }
    }

    /** Depth unavailable or rejected due to occlusion, low light, or invalid evidence. */
    data class Unknown(
        val reasonCode: String,
    ) : DepthEstimate {
        override val estimateType: DepthEstimateType = DepthEstimateType.UNKNOWN_DEPTH

        init {
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }
}

/**
 * Returns calibrated metric distance in meters ONLY when the estimate is [DepthEstimateType.METRIC_DEPTH].
 */
fun DepthEstimate.metricMetersOrNull(): Double? =
    (this as? DepthEstimate.Metric)?.distanceMeters
