package com.wameed.vision.core.contracts.navigation

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.Port
import com.wameed.vision.core.contracts.memory.Place
import com.wameed.vision.core.contracts.memory.PlaceMatchOutcome
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.platform.MotionSample
import com.wameed.vision.core.contracts.spatial.SafetyAlertDirective
import com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment
import com.wameed.vision.core.contracts.speech.SpeechDirective

/**
 * Known-environment indoor localization confidence & failure classification (`FR-012`, `AT-06`).
 */
enum class LocalizationStatus {
    LOCALIZED_CONFIRMED,
    LOCALIZED_DEGRADED,
    AMBIGUOUS_CORRIDOR,
    FLOOR_TRANSITION_UNCERTAIN,
    LOCALIZATION_LOST,
    UNMAPPED_ENVIRONMENT,
}

/**
 * Explicit coordinate frame transform verification gate (`Phase 2`, Sec. 8.2).
 *
 * Uncalibrated transforms must never project camera/device observations into metric world claims.
 */
data class CoordinateTransformApproval(
    val sourceFrame: CoordinateFrame,
    val targetFrame: CoordinateFrame,
    val isCalibrated: Boolean,
    val calibrationCaveat: String? = null,
) : ContractPayload

/**
 * Typed indoor localization snapshot tagged with explicit frame and device-heading caveats (`P3-OD-14`).
 */
data class UserLocalizationEstimate(
    val sessionId: SessionId,
    val placeId: String? = null,
    val mapVersionId: String? = null,
    val regionId: String? = null,
    val nearestAnchorId: String? = null,
    val status: LocalizationStatus,
    val confidence: DomainConfidence,
    val headingDegrees: Float? = null,
    val headingIsDeviceOnlyNotWalkingDirection: Boolean = true,
    val coordinateFrame: CoordinateFrame,
    val validity: EvidenceValidity,
    val uncertaintyReasons: List<String> = emptyList(),
) : ContractPayload {
    init {
        require(confidence.evidenceType == ConfidenceEvidenceType.INDOOR_LOCALIZATION) {
            "UserLocalizationEstimate confidence must use ConfidenceEvidenceType.INDOOR_LOCALIZATION"
        }
    }
}

/**
 * High-level step/safety-gated guidance instruction (`FR-016..018`).
 */
enum class GuidanceActionType {
    CONTINUE_STRAIGHT_IN_CORRIDOR,
    TURN_LEFT_AT_LANDMARK,
    TURN_RIGHT_AT_LANDMARK,
    APPROACHING_DESTINATION,
    ARRIVED_AT_DESTINATION,
    HOLD_POSITION_UNCERTAIN_LOCATION,
    HOLD_POSITION_SAFETY_OVERRIDE,
    RELOCALIZATION_REQUIRED,
}

/**
 * Single landmark-anchored step along a known [Place] region graph (`FR-013`, `FR-015`).
 */
data class NavigationStep(
    val stepIndex: Int,
    val fromRegionId: String,
    val toRegionId: String,
    val targetLandmarkLabel: String? = null,
    val transitionHint: String,
    val proposedAction: GuidanceActionType,
) : ContractPayload

/**
 * Typed request for indoor localization estimation within a known environment.
 */
data class LocalizationEstimationRequest(
    val sessionId: SessionId,
    val placeId: String? = null,
    val knownPlace: Place? = null,
    val placeMatchOutcome: PlaceMatchOutcome? = null,
    val observedLandmarks: List<String> = emptyList(),
    val motionSample: MotionSample? = null,
    val coordinateTransform: CoordinateTransformApproval,
    val unverifiedFloorTransitionDetected: Boolean = false,
    val nowMonotonicMs: Long,
) : ContractPayload

/**
 * Inbound navigation guidance request pairing place graph context with live safety state (`ADR-004`).
 */
data class NavigationGuidanceRequest(
    val sessionId: SessionId,
    val profileId: UserProfileId,
    val placeId: String,
    val destinationRegionId: String,
    val placeMatchOutcome: PlaceMatchOutcome? = null,
    val knownPlace: Place? = placeMatchOutcome?.matchedPlace,
    val observedLandmarks: List<String> = emptyList(),
    val motionSample: MotionSample? = null,
    val latestSafetyDirective: SafetyAlertDirective? = null,
    val latestSpatialAssessment: SpatialFrameAssessment? = null,
    val coordinateTransform: CoordinateTransformApproval,
    val blockedRegionIds: Set<String> = emptySet(),
    val unverifiedFloorTransitionDetected: Boolean = false,
    val nowMonotonicMs: Long,
) : ContractPayload

/**
 * Safety-gated navigation guidance decision separating route proposal from safety authority (`WP-08`).
 */
data class NavigationGuidanceDecision(
    val placeId: String,
    val mapVersionId: String? = null,
    val localization: UserLocalizationEstimate,
    val action: GuidanceActionType,
    val remainingSteps: List<NavigationStep>,
    val safetyApproved: Boolean,
    val safetyOverrideReason: String? = null,
    val spokenGuidanceDirective: SpeechDirective? = null,
    val validity: EvidenceValidity,
) : ContractPayload

/**
 * Known-environment indoor localization and safety-gated navigation boundary (`FR-012..018`, `AT-06`).
 */
interface IndoorNavigationPort : Port {
    fun estimateLocalization(request: LocalizationEstimationRequest): AppResult<UserLocalizationEstimate>

    fun evaluateGuidance(request: NavigationGuidanceRequest): AppResult<NavigationGuidanceDecision>

    fun invalidateStaleLocalization(sessionId: SessionId, reason: String)
}
