package com.wameed.vision.core.contracts.spatial

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DepthEstimate
import com.wameed.vision.core.common.EvidenceReference
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.WalkableAreaState
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.perception.NormalizedBoundingBox
import com.wameed.vision.core.contracts.EvidenceValidity
import com.wameed.vision.core.contracts.Port
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.PerceptionBatchResult
import com.wameed.vision.core.contracts.platform.MotionSample

/**
 * Evidence modality classification (`Phase 2`, Sec. 8).
 */
enum class EvidenceKind {
    OBJECT,
    DEPTH,
    FREE_SPACE,
    MOTION,
    GROUND,
    EDGE,
    POSE,
    LANDMARK,
}

/**
 * Coarse user-relative direction derived from explicit coordinate frame mapping (`FR-011`).
 */
enum class RelativeDirection {
    CENTER_AHEAD,
    SLIGHT_LEFT,
    LEFT,
    SLIGHT_RIGHT,
    RIGHT,
    OVERHEAD,
    GROUND_LEVEL,
    UNKNOWN_DIRECTION,
}

/**
 * Qualitative proximity classification preventing uncalibrated metric distance promises (`AT-02`).
 */
enum class ProximityBand {
    IMMEDIATE_CONTACT_RISK,
    NEAR,
    MID_RANGE,
    FAR,
    UNKNOWN_PROXIMITY,
}

/**
 * Fused spatial hazard candidate output by [SpatialReasoningService].
 */
data class SpatialHazardCandidate(
    val candidateId: String,
    val evidenceKinds: Set<EvidenceKind>,
    val categoryHint: HazardCategoryHint,
    val direction: RelativeDirection,
    val proximityBand: ProximityBand,
    val depthEstimate: DepthEstimate,
    val isDynamicMoving: Boolean?,
    val coordinateFrame: CoordinateFrame,
    val validity: EvidenceValidity,
    val confidence: DomainConfidence,
    val uncertaintyReasons: List<String> = emptyList(),
    /** Where the object was in the picture, when it came from a camera detection. */
    val boundingBox: NormalizedBoundingBox? = null,
)

/**
 * Walkable-surface estimate explicitly decoupled from clear-path confirmation (`FR-006`, `FR-056`).
 */
data class WalkableAreaAssessment(
    val state: WalkableAreaState,
    val validity: EvidenceValidity,
    val confidence: DomainConfidence? = null,
    val caveats: List<String> = emptyList(),
)

/**
 * Optional depth/walkable side-channel signals fed to [SpatialReasoningService] when cadenced (`FR-063`, `FR-064`).
 */
data class OptionalSpatialSignals(
    val depthByObservationId: Map<String, DepthEstimate> = emptyMap(),
    val depthValidity: EvidenceValidity? = null,
    val walkableAreaState: WalkableAreaState? = null,
    val walkableValidity: EvidenceValidity? = null,
    val walkableConfidence: DomainConfidence? = null,
)

/**
 * Output of [SpatialReasoningService] consumed by [SafetySupervisorService] (`ADR-004`).
 */
data class SpatialFrameAssessment(
    val sessionId: SessionId,
    val sourceSequence: Long,
    val captureTimeMonotonicMs: Long,
    val validity: EvidenceValidity,
    val hazardCandidates: List<SpatialHazardCandidate>,
    val walkableArea: WalkableAreaAssessment,
    val sensorHeadingReliable: Boolean,
) : ContractPayload

/**
 * Preventive safety directive issued by [SafetySupervisorService] (`ADR-004`, `FR-056..058`).
 *
 * Intentionally omits any `isSafe: Boolean`.
 */
data class SafetyAlertDirective(
    val alertId: OperationId,
    val correlationId: CorrelationId,
    val decisionState: SafetyDecisionState,
    val severity: HazardSeverity,
    val direction: RelativeDirection,
    val proximityBand: ProximityBand,
    val reasonCodes: List<String>,
    val evidenceRefs: List<EvidenceReference>,
    val validity: EvidenceValidity,
    val validUntilMonotonicMs: Long,
    val userGuidanceKey: String,
    val primaryCandidateId: String? = null,
) : ContractPayload

/**
 * Spatial reasoning boundary converting perception + optional motion/depth cues into spatial candidates.
 */
interface SpatialReasoningService : Port {
    fun assess(
        perceptionBatch: PerceptionBatchResult,
        motionSample: MotionSample? = null,
        optionalSignals: OptionalSpatialSignals = OptionalSpatialSignals(),
    ): AppResult<SpatialFrameAssessment>
}

/**
 * Sole preventive safety decision authority (`ADR-004`), independent of Agent/LLM reasoning.
 */
interface SafetySupervisorService : Port {
    fun evaluate(
        assessment: SpatialFrameAssessment,
        correlationId: CorrelationId,
    ): AppResult<SafetyAlertDirective>
}
