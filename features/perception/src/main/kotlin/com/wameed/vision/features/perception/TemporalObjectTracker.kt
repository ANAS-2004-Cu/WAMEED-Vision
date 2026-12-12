package com.wameed.vision.features.perception

import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.perception.ObjectTrackingService
import com.wameed.vision.core.contracts.perception.TrackedObjectState
import kotlin.math.hypot

/**
 * Multi-frame temporal object tracker (`FR-004`, `FR-009`, `FR-062`, `SC-04`).
 *
 * Associates detections across consecutive frames via IoU + category affinity, estimates
 * normalized image-plane velocity, and marks tracks explicitly as non-safety temporal cues.
 */
class TemporalObjectTracker(
    private val minAssociationIou: Float = DEFAULT_MIN_IOU,
    private val movingSpeedThresholdPerSec: Float = DEFAULT_MOVING_THRESHOLD_PER_SEC,
) : ObjectTrackingService {

    private data class PriorTrack(
        val trackId: String,
        val observation: DetectedObjectObservation,
        val ageFrames: Int,
    )

    private val lock = Any()
    private var activeSession: SessionId? = null
    private var trackCounter = 0L
    private var priorTracks = mutableListOf<PriorTrack>()

    override fun updateTracks(
        sessionId: SessionId,
        observations: List<DetectedObjectObservation>,
        captureTimeMonotonicMs: Long,
    ): List<TrackedObjectState> = synchronized(lock) {
        if (activeSession != sessionId) {
            activeSession = sessionId
            priorTracks.clear()
            trackCounter = 0L
        }

        val matchedPriorIndices = HashSet<Int>()
        val nextPrior = mutableListOf<PriorTrack>()
        val results = mutableListOf<TrackedObjectState>()

        for (obs in observations) {
            val matchIndex = findBestMatch(obs, matchedPriorIndices)
            if (matchIndex != null) {
                matchedPriorIndices.add(matchIndex)
                val prior = priorTracks[matchIndex]
                val state = buildUpdatedTrack(prior, obs, captureTimeMonotonicMs)
                nextPrior.add(PriorTrack(prior.trackId, obs, prior.ageFrames + 1))
                results.add(state)
            } else {
                trackCounter++
                val newTrackId = "trk-$trackCounter"
                nextPrior.add(PriorTrack(newTrackId, obs, 1))
                results.add(
                    TrackedObjectState(
                        trackId = newTrackId,
                        latestObservation = obs,
                        velocityNormalizedPerSecX = 0f,
                        velocityNormalizedPerSecY = 0f,
                        isMoving = null,
                        trackAgeFrames = 1,
                        trackingStabilityNote = "TEMPORAL_CONTEXT_ONLY_NOT_SAFETY_TRUTH",
                    ),
                )
            }
        }

        priorTracks = nextPrior
        results
    }

    override fun resetSession(sessionId: SessionId) {
        synchronized(lock) {
            if (activeSession == sessionId) {
                activeSession = null
                priorTracks.clear()
                trackCounter = 0L
            }
        }
    }

    private fun findBestMatch(obs: DetectedObjectObservation, used: Set<Int>): Int? {
        var bestIdx: Int? = null
        var bestIou = minAssociationIou
        for ((idx, prior) in priorTracks.withIndex()) {
            if (idx in used || prior.observation.categoryHint != obs.categoryHint) continue
            val iou = prior.observation.boundingBox.iou(obs.boundingBox)
            if (iou >= bestIou) {
                bestIou = iou
                bestIdx = idx
            }
        }
        return bestIdx
    }

    private fun buildUpdatedTrack(
        prior: PriorTrack,
        obs: DetectedObjectObservation,
        captureTimeMonotonicMs: Long,
    ): TrackedObjectState {
        val dtSec = (captureTimeMonotonicMs - prior.observation.captureTimeMonotonicMs) / MS_PER_SEC
        val vx = if (dtSec > 0f) (obs.boundingBox.centerX() - prior.observation.boundingBox.centerX()) / dtSec else 0f
        val vy = if (dtSec > 0f) (obs.boundingBox.centerY() - prior.observation.boundingBox.centerY()) / dtSec else 0f
        val areaDeltaRate = if (dtSec > 0f) {
            (obs.boundingBox.area() - prior.observation.boundingBox.area()) / dtSec
        } else {
            0f
        }
        val speed = hypot(vx.toDouble(), vy.toDouble()).toFloat()
        val moving = if (dtSec <= 0f) {
            null
        } else {
            speed >= movingSpeedThresholdPerSec || kotlin.math.abs(areaDeltaRate) >= movingSpeedThresholdPerSec
        }

        return TrackedObjectState(
            trackId = prior.trackId,
            latestObservation = obs,
            velocityNormalizedPerSecX = vx,
            velocityNormalizedPerSecY = vy,
            isMoving = moving,
            trackAgeFrames = prior.ageFrames + 1,
            trackingStabilityNote = "TEMPORAL_CONTEXT_ONLY_NOT_SAFETY_TRUTH",
        )
    }

    companion object {
        const val DEFAULT_MIN_IOU = 0.20f
        const val DEFAULT_MOVING_THRESHOLD_PER_SEC = 0.08f
        private const val MS_PER_SEC = 1_000f
    }
}
