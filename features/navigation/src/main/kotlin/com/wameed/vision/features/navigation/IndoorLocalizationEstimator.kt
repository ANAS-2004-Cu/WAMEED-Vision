package com.wameed.vision.features.navigation

import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.memory.Place
import com.wameed.vision.core.contracts.memory.PlaceMatchOutcome
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.navigation.CoordinateTransformApproval
import com.wameed.vision.core.contracts.navigation.LocalizationEstimationRequest
import com.wameed.vision.core.contracts.navigation.LocalizationStatus
import com.wameed.vision.core.contracts.navigation.UserLocalizationEstimate
import com.wameed.vision.core.contracts.platform.MotionSample
import com.wameed.vision.core.contracts.platform.Quaternion
import com.wameed.vision.core.contracts.platform.SensorSampleReliability
import kotlin.math.atan2

/**
 * Estimates known-environment localization from saved [Place] cues, landmark matches,
 * transform calibration gates, and inertial sensor caveats (`FR-012`, `FR-034`, `FR-035`, `AT-06`).
 */
class IndoorLocalizationEstimator(
    private val freshnessWindowMs: Long = DEFAULT_FRESHNESS_WINDOW_MS,
) {

    private data class RegionResolution(
        val regionId: String?,
        val nearestAnchorId: String?,
        val ambiguous: Boolean,
        val observedMismatch: Boolean,
    )

    private data class EstimationState(
        val status: LocalizationStatus,
        val freshness: Freshness,
        val completeness: EvidenceCompleteness,
        val score: Double,
        val reasons: List<String>,
        val regionId: String?,
        val nearestAnchorId: String?,
    )

    fun estimate(request: LocalizationEstimationRequest): UserLocalizationEstimate {
        val place = request.knownPlace ?: request.placeMatchOutcome?.matchedPlace
        val resolution = place?.let { resolveRegionByLandmarks(it, request.observedLandmarks) }
        val (sensorReasons, headingDeg) = collectSensorAndTransformNotes(
            request.motionSample,
            request.coordinateTransform,
        )
        val frame = if (request.coordinateTransform.isCalibrated) {
            CoordinateFrame.LOCAL_WORLD_FRAME
        } else {
            CoordinateFrame.UNKNOWN
        }
        val state = evaluateState(request, place, resolution, sensorReasons)
        return UserLocalizationEstimate(
            sessionId = request.sessionId,
            placeId = place?.placeId ?: request.placeId,
            mapVersionId = place?.currentMapVersion?.mapVersionId,
            regionId = state.regionId,
            nearestAnchorId = state.nearestAnchorId,
            status = state.status,
            confidence = DomainConfidence(
                evidenceType = ConfidenceEvidenceType.INDOOR_LOCALIZATION,
                score = state.score.coerceIn(0.0, 1.0),
                calibrated = request.coordinateTransform.isCalibrated,
            ),
            headingDegrees = headingDeg,
            headingIsDeviceOnlyNotWalkingDirection = true,
            coordinateFrame = frame,
            validity = EvidenceValidity(
                freshness = state.freshness,
                completeness = state.completeness,
                captureTimeMonotonicMs = request.nowMonotonicMs,
                validUntilMonotonicMs = request.nowMonotonicMs + freshnessWindowMs,
                missingOrUncertainReasons = state.reasons.distinct(),
            ),
            uncertaintyReasons = state.reasons.distinct(),
        )
    }

    private fun evaluateState(
        request: LocalizationEstimationRequest,
        place: Place?,
        resolution: RegionResolution?,
        sensorReasons: List<String>,
    ): EstimationState {
        val failure = evaluateFailureState(request, place, resolution, sensorReasons)
        if (failure != null) return failure

        val outcome = request.placeMatchOutcome
        val sensorUnreliable = request.motionSample?.let {
            it.reliability != SensorSampleReliability.VALID_CALIBRATED
        } == true
        val degraded = !request.coordinateTransform.isCalibrated || sensorUnreliable
        val rawScore = outcome?.confidence?.score ?: if (degraded) DEGRADED_DEFAULT_SCORE else CONFIRMED_DEFAULT_SCORE
        return EstimationState(
            status = if (degraded) LocalizationStatus.LOCALIZED_DEGRADED else LocalizationStatus.LOCALIZED_CONFIRMED,
            freshness = Freshness.FRESH,
            completeness = if (degraded) EvidenceCompleteness.PARTIAL else EvidenceCompleteness.COMPLETE,
            score = if (degraded) rawScore.coerceAtMost(DEGRADED_CAP_SCORE) else rawScore,
            reasons = sensorReasons,
            regionId = resolution?.regionId,
            nearestAnchorId = resolution?.nearestAnchorId,
        )
    }

    private fun evaluateFailureState(
        request: LocalizationEstimationRequest,
        place: Place?,
        resolution: RegionResolution?,
        sensorReasons: List<String>,
    ): EstimationState? {
        val outcome = request.placeMatchOutcome
        val ambiguousOutcome = outcome?.matchState == RetrievalMatchState.MULTIPLE_MATCHES ||
            outcome?.ambiguityNote?.contains("AMBIGUOUS", ignoreCase = true) == true
        return when {
            request.unverifiedFloorTransitionDetected -> lossState(
                LocalizationStatus.FLOOR_TRANSITION_UNCERTAIN,
                Freshness.INVALID,
                EvidenceCompleteness.PARTIAL,
                0.0,
                sensorReasons + "UNVERIFIED_FLOOR_TRANSITION",
            )
            isStaleOutcome(outcome, request.nowMonotonicMs) -> lossState(
                LocalizationStatus.LOCALIZATION_LOST,
                Freshness.STALE,
                EvidenceCompleteness.PARTIAL,
                0.0,
                sensorReasons + "STALE_PLACE_LOCALIZATION_EVIDENCE",
            )
            ambiguousOutcome || resolution?.ambiguous == true -> lossState(
                LocalizationStatus.AMBIGUOUS_CORRIDOR,
                Freshness.CONFLICT,
                EvidenceCompleteness.PARTIAL,
                outcome?.confidence?.score ?: AMBIGUOUS_FALLBACK_SCORE,
                sensorReasons + "AMBIGUOUS_SIMILAR_CORRIDORS",
            )
            place == null && outcome?.matchState == RetrievalMatchState.NO_MATCH -> lossState(
                LocalizationStatus.UNMAPPED_ENVIRONMENT,
                Freshness.UNKNOWN,
                EvidenceCompleteness.NOT_ASSESSED,
                0.0,
                sensorReasons + "UNMAPPED_ENVIRONMENT",
            )
            place == null || resolution?.observedMismatch == true -> lossState(
                LocalizationStatus.LOCALIZATION_LOST,
                Freshness.UNKNOWN,
                EvidenceCompleteness.PARTIAL,
                0.0,
                sensorReasons + "MISSING_OR_UNMATCHED_LANDMARKS",
            )
            else -> null
        }
    }

    private fun lossState(
        status: LocalizationStatus,
        freshness: Freshness,
        completeness: EvidenceCompleteness,
        score: Double,
        reasons: List<String>,
    ): EstimationState = EstimationState(
        status = status,
        freshness = freshness,
        completeness = completeness,
        score = score,
        reasons = reasons,
        regionId = null,
        nearestAnchorId = null,
    )

    private fun isStaleOutcome(outcome: PlaceMatchOutcome?, nowMs: Long): Boolean {
        if (outcome == null) return false
        val freshnessBad = outcome.validity.freshness == Freshness.STALE ||
            outcome.validity.freshness == Freshness.INVALID
        val expired = outcome.validity.validUntilMonotonicMs?.let { it < nowMs } == true
        return freshnessBad || expired
    }

    private fun resolveRegionByLandmarks(place: Place, observedLandmarks: List<String>): RegionResolution {
        val normalizedObserved = observedLandmarks.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        val regions = place.regions
        return if (regions.isEmpty()) {
            RegionResolution(regionId = null, nearestAnchorId = null, ambiguous = false, observedMismatch = true)
        } else if (normalizedObserved.isEmpty()) {
            val defaultRegion = regions.first()
            val anchorId = place.anchors.firstOrNull { it.regionId == defaultRegion.regionId }?.anchorId
            RegionResolution(defaultRegion.regionId, anchorId, ambiguous = false, observedMismatch = false)
        } else {
            val ranked = regions.map { reg ->
                val labels = reg.landmarks.mapTo(HashSet()) { it.label.lowercase() }
                reg to normalizedObserved.count { it in labels }
            }.filter { it.second > 0 }.sortedByDescending { it.second }
            val top = ranked.firstOrNull()
            val tied = ranked.size > 1 && ranked[1].second == top?.second
            val anchor = top?.let { t -> place.anchors.firstOrNull { it.regionId == t.first.regionId }?.anchorId }
            RegionResolution(
                regionId = if (tied) null else top?.first?.regionId,
                nearestAnchorId = if (tied) null else anchor,
                ambiguous = tied,
                observedMismatch = top == null,
            )
        }
    }

    private fun collectSensorAndTransformNotes(
        motionSample: MotionSample?,
        transform: CoordinateTransformApproval,
    ): Pair<List<String>, Float?> {
        val notes = mutableListOf<String>()
        if (!transform.isCalibrated) {
            notes.add("UNCALIBRATED_COORDINATE_TRANSFORM")
            transform.calibrationCaveat?.takeIf { it.isNotBlank() }?.let(notes::add)
        }
        val heading = motionSample?.let { sample ->
            notes.add("DEVICE_HEADING_NOT_WALKING_DIRECTION")
            if (sample.reliability == SensorSampleReliability.MAGNETIC_DISTURBANCE_SUSPECTED) {
                notes.add("INDOOR_MAGNETIC_DISTURBANCE_SUSPECTED")
            } else if (sample.reliability != SensorSampleReliability.VALID_CALIBRATED) {
                notes.add("IMU_SAMPLE_${sample.reliability.name}")
            }
            sample.rotationVector?.let(::quaternionToDeviceYawDegrees)
        }
        return notes to heading
    }

    private fun quaternionToDeviceYawDegrees(q: Quaternion): Float {
        val siny = YAW_FACTOR * (q.w * q.z + q.x * q.y).toDouble()
        val cosy = 1.0 - YAW_FACTOR * (q.y * q.y + q.z * q.z).toDouble()
        val deg = Math.toDegrees(atan2(siny, cosy))
        val normalized = ((deg % FULL_CIRCLE_DEGREES) + FULL_CIRCLE_DEGREES) % FULL_CIRCLE_DEGREES
        return normalized.toFloat()
    }

    companion object {
        const val DEFAULT_FRESHNESS_WINDOW_MS = 3_000L
        private const val AMBIGUOUS_FALLBACK_SCORE = 0.45
        private const val DEGRADED_DEFAULT_SCORE = 0.65
        private const val DEGRADED_CAP_SCORE = 0.72
        private const val CONFIRMED_DEFAULT_SCORE = 0.88
        private const val YAW_FACTOR = 2.0
        private const val FULL_CIRCLE_DEGREES = 360.0
    }
}
