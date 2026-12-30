package com.wameed.vision.features.spatialsafety

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DepthEstimate
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.WalkableAreaState
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EvidenceValidityNormalizer
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.NormalizedBoundingBox
import com.wameed.vision.core.contracts.perception.PerceptionBatchResult
import com.wameed.vision.core.contracts.perception.TrackedObjectState
import com.wameed.vision.core.contracts.platform.MotionSample
import com.wameed.vision.core.contracts.platform.SensorSampleReliability
import com.wameed.vision.core.contracts.spatial.EvidenceKind
import com.wameed.vision.core.contracts.spatial.OptionalSpatialSignals
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment
import com.wameed.vision.core.contracts.spatial.SpatialHazardCandidate
import com.wameed.vision.core.contracts.spatial.SpatialReasoningService
import com.wameed.vision.core.contracts.spatial.WalkableAreaAssessment
import com.wameed.vision.core.coordination.EventRouter

/**
 * Fuses [PerceptionBatchResult], optional [MotionSample], and optional depth/walkable signals
 * into [SpatialFrameAssessment] (`FR-003`, `FR-006..008`, `FR-011`, `ADR-004`).
 *
 * Enforces explicit coordinate-frame mapping, relative-depth non-metric safety (`AT-02`),
 * and conflict preservation when walkable-area and obstacle cues disagree.
 */
class DefaultSpatialReasoningService(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val eventRouter: EventRouter? = null,
) : SpatialReasoningService {

    override fun assess(
        perceptionBatch: PerceptionBatchResult,
        motionSample: MotionSample?,
        optionalSignals: OptionalSpatialSignals,
    ): AppResult<SpatialFrameAssessment> {
        val nowMs = clock.monotonicMillis()
        val evaluatedValidity = EvidenceValidityNormalizer.reevaluate(perceptionBatch.validity, nowMs)
        val trackByObsId = perceptionBatch.tracks.associateBy { it.latestObservation.observationId }

        val candidates = perceptionBatch.detections.map { obs ->
            buildHazardCandidate(obs, trackByObsId[obs.observationId], optionalSignals, motionSample, evaluatedValidity)
        }

        val walkable = assessWalkableArea(candidates, evaluatedValidity, optionalSignals, nowMs)
        val finalValidity = if (walkable.state == WalkableAreaState.CONFLICTING) {
            evaluatedValidity.copy(
                freshness = Freshness.CONFLICT,
                missingOrUncertainReasons = (evaluatedValidity.missingOrUncertainReasons + "WALKABLE_CONFLICT")
                    .distinct(),
            )
        } else {
            evaluatedValidity
        }
        val headingReliable = motionSample != null &&
            motionSample.reliability == SensorSampleReliability.VALID_CALIBRATED &&
            !motionSample.authoritativeHeadingClaimed

        val assessment = SpatialFrameAssessment(
            sessionId = perceptionBatch.sessionId,
            sourceSequence = perceptionBatch.sourceSequence,
            captureTimeMonotonicMs = perceptionBatch.captureTimeMonotonicMs,
            validity = finalValidity,
            hazardCandidates = candidates,
            walkableArea = walkable,
            sensorHeadingReliable = headingReliable,
        )

        publishAssessmentEvent(assessment, nowMs)
        return AppResult.Success(assessment)
    }

    private fun buildHazardCandidate(
        obs: DetectedObjectObservation,
        track: TrackedObjectState?,
        optionalSignals: OptionalSpatialSignals,
        motionSample: MotionSample?,
        evaluatedValidity: EvidenceValidity,
    ): SpatialHazardCandidate {
        val heightRatio = obs.boundingBox.height().toDouble().coerceIn(0.0, 1.0)
        val depth = optionalSignals.depthByObservationId[obs.observationId]
            ?: DepthEstimate.Relative(
                relativeScore = heightRatio,
                orderingNote = "تقدير هندسي تقريبي",
            )
        val direction = mapDirection(obs.categoryHint, obs.boundingBox)
        val proximity = mapProximity(obs.boundingBox, depth)
        val evidenceKinds = buildSet {
            add(EvidenceKind.OBJECT)
            if (depth !is DepthEstimate.Unknown) add(EvidenceKind.DEPTH)
            if (track?.isMoving != null) add(EvidenceKind.MOTION)
            if (obs.categoryHint in GROUND_OR_EDGE_CATEGORIES) add(EvidenceKind.EDGE)
        }
        val reasons = buildList {
            addAll(evaluatedValidity.missingOrUncertainReasons)
            if (depth is DepthEstimate.Relative) add("UNCALIBRATED_RELATIVE_DEPTH_ONLY")
            if (depth is DepthEstimate.Unknown) add("DEPTH_UNAVAILABLE")
            if (motionSample == null) add("NO_IMU_MOTION_SAMPLE")
        }.distinct()

        return SpatialHazardCandidate(
            candidateId = "cand-${obs.observationId}",
            evidenceKinds = evidenceKinds,
            categoryHint = obs.categoryHint,
            direction = direction,
            proximityBand = proximity,
            depthEstimate = depth,
            isDynamicMoving = track?.isMoving,
            coordinateFrame = CoordinateFrame.IMAGE_FRAME,
            validity = evaluatedValidity,
            confidence = obs.confidence,
            uncertaintyReasons = reasons,
            boundingBox = obs.boundingBox,
        )
    }

    private fun assessWalkableArea(
        candidates: List<SpatialHazardCandidate>,
        batchValidity: EvidenceValidity,
        signals: OptionalSpatialSignals,
        nowMs: Long,
    ): WalkableAreaAssessment {
        val incomingState = signals.walkableAreaState
        val incomingValidity = signals.walkableValidity?.let {
            EvidenceValidityNormalizer.reevaluate(it, nowMs)
        } ?: batchValidity

        val centerBlockingHazard = candidates.any { cand ->
            cand.direction in CENTER_DIRECTIONS &&
                cand.proximityBand in setOf(ProximityBand.IMMEDIATE_CONTACT_RISK, ProximityBand.NEAR)
        }
        val resolvedState = when {
            incomingValidity.freshness == Freshness.STALE -> WalkableAreaState.STALE
            incomingState == WalkableAreaState.OBSERVED_CANDIDATE && centerBlockingHazard ->
                WalkableAreaState.CONFLICTING
            incomingState != null -> incomingState
            centerBlockingHazard -> WalkableAreaState.OBSERVED_BLOCKED
            else -> WalkableAreaState.UNKNOWN
        }
        return WalkableAreaAssessment(
            state = resolvedState,
            validity = incomingValidity,
            confidence = signals.walkableConfidence,
            caveats = listOf("WALKABLE_STATE_IS_NOT_SAFE_PATH_GUARANTEE"),
        )
    }

    private fun mapDirection(
        category: HazardCategoryHint,
        box: NormalizedBoundingBox,
    ): RelativeDirection = when {
        category in GROUND_OR_EDGE_CATEGORIES && box.bottom >= GROUND_BOTTOM_THRESHOLD ->
            RelativeDirection.GROUND_LEVEL
        category == HazardCategoryHint.OVERHEAD_OBSTACLE && box.top <= OVERHEAD_TOP_THRESHOLD ->
            RelativeDirection.OVERHEAD
        else -> when {
            box.centerX() < LEFT_BOUND -> RelativeDirection.LEFT
            box.centerX() < SLIGHT_LEFT_BOUND -> RelativeDirection.SLIGHT_LEFT
            box.centerX() <= SLIGHT_RIGHT_BOUND -> RelativeDirection.CENTER_AHEAD
            box.centerX() <= RIGHT_BOUND -> RelativeDirection.SLIGHT_RIGHT
            else -> RelativeDirection.RIGHT
        }
    }

    private fun mapProximity(box: NormalizedBoundingBox, depth: DepthEstimate): ProximityBand = when (depth) {
        is DepthEstimate.Metric -> when {
            depth.distanceMeters <= METRIC_IMMEDIATE_M -> ProximityBand.IMMEDIATE_CONTACT_RISK
            depth.distanceMeters <= METRIC_NEAR_M -> ProximityBand.NEAR
            depth.distanceMeters <= METRIC_MID_M -> ProximityBand.MID_RANGE
            else -> ProximityBand.FAR
        }
        is DepthEstimate.Unknown -> ProximityBand.UNKNOWN_PROXIMITY
        is DepthEstimate.Relative, is DepthEstimate.Scaled -> {
            val heightRatio = box.height()
            when {
                heightRatio >= HEIGHT_IMMEDIATE_THRESHOLD ||
                    (box.bottom >= BOTTOM_IMMEDIATE_THRESHOLD && heightRatio >= HEIGHT_MID_THRESHOLD) ->
                    ProximityBand.IMMEDIATE_CONTACT_RISK
                heightRatio >= HEIGHT_NEAR_THRESHOLD -> ProximityBand.NEAR
                heightRatio >= HEIGHT_MID_THRESHOLD -> ProximityBand.MID_RANGE
                else -> ProximityBand.FAR
            }
        }
    }

    private fun publishAssessmentEvent(assessment: SpatialFrameAssessment, nowMs: Long) {
        val status = when {
            assessment.validity.freshness == Freshness.CONFLICT -> "CONFLICT"
            assessment.validity.freshness != Freshness.FRESH -> "INSUFFICIENT_EVIDENCE"
            assessment.validity.completeness == EvidenceCompleteness.PARTIAL -> "DEGRADED"
            else -> "ASSESSED"
        }
        eventRouter?.publish(
            EventEnvelope(
                eventId = idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_TYPE_SPATIAL_ASSESSMENT,
                producer = PRODUCER_ID,
                sessionId = assessment.sessionId,
                correlationId = CorrelationId("spatial-${assessment.sourceSequence}"),
                captureTimeMonotonicMs = assessment.captureTimeMonotonicMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = clock.wallClockMillis(),
                sourceSequence = assessment.sourceSequence,
                coordinateFrame = CoordinateFrame.IMAGE_FRAME,
                validity = assessment.validity,
                status = status,
                payload = assessment,
            ),
        )
    }

    companion object {
        const val PRODUCER_ID = "features.spatialsafety.reasoning"
        const val EVENT_TYPE_SPATIAL_ASSESSMENT = "spatial.assessment.updated"
        private val GROUND_OR_EDGE_CATEGORIES = setOf(
            HazardCategoryHint.STAIRS_DOWN,
            HazardCategoryHint.STAIRS_UP,
            HazardCategoryHint.DROP_OFF_EDGE,
        )
        private val CENTER_DIRECTIONS = setOf(
            RelativeDirection.CENTER_AHEAD,
            RelativeDirection.SLIGHT_LEFT,
            RelativeDirection.SLIGHT_RIGHT,
            RelativeDirection.GROUND_LEVEL,
        )
        private const val GROUND_BOTTOM_THRESHOLD = 0.60f
        private const val OVERHEAD_TOP_THRESHOLD = 0.40f
        private const val LEFT_BOUND = 0.25f
        private const val SLIGHT_LEFT_BOUND = 0.42f
        private const val SLIGHT_RIGHT_BOUND = 0.58f
        private const val RIGHT_BOUND = 0.75f
        private const val METRIC_IMMEDIATE_M = 0.8
        private const val METRIC_NEAR_M = 1.8
        private const val METRIC_MID_M = 3.5
        private const val HEIGHT_IMMEDIATE_THRESHOLD = 0.65f
        private const val BOTTOM_IMMEDIATE_THRESHOLD = 0.92f
        private const val HEIGHT_NEAR_THRESHOLD = 0.40f
        private const val HEIGHT_MID_THRESHOLD = 0.20f
    }
}
