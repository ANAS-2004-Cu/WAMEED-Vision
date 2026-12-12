package com.wameed.vision.features.perception

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.contracts.BufferLeaseManager
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.perception.DetectionFrameRequest
import com.wameed.vision.core.contracts.perception.ObjectDetectionService
import com.wameed.vision.core.contracts.perception.ObjectTrackingService
import com.wameed.vision.core.contracts.perception.PerceptionBatchResult
import com.wameed.vision.core.contracts.platform.CameraFrameMetadata
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.coordination.ContextUpdate
import com.wameed.vision.core.coordination.EventRouter

/**
 * Detection + tracking services executed together per leased live frame.
 */
data class PerceptionStageServices(
    val detectionService: ObjectDetectionService,
    val trackingService: ObjectTrackingService = TemporalObjectTracker(),
)

/**
 * Coordinates bounded live perception over leased camera frames (`FR-001..005`, `FR-061..066`, `ADR-011`):
 * 1. Acquires a read-only [BufferLeaseManager] lease for [CameraFrameMetadata.bufferId].
 * 2. Runs [ObjectDetectionService] and [ObjectTrackingService].
 * 3. Updates [ContextStore] (which rejects late/out-of-order batches per `P2-INT-009`).
 * 4. Releases the frame lease unconditionally in `finally`.
 * 5. Publishes `perception.batch.completed` via [EventRouter].
 */
class LivePerceptionPipeline(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val bufferLeaseManager: BufferLeaseManager,
    private val services: PerceptionStageServices,
    private val contextStore: ContextStore,
    private val eventRouter: EventRouter,
) {

    fun processFrame(
        frame: CameraFrameMetadata,
        correlationId: CorrelationId = idGenerator.nextCorrelationId(),
        features: Map<String, Double> = emptyMap(),
    ): AppResult<PerceptionBatchResult> {
        val leaseResult = bufferLeaseManager.acquireLease(frame.bufferId, CONSUMER_ID)
        return when (leaseResult) {
            is AppResult.Failure -> leaseResult
            is AppResult.Success -> try {
                runDetectionAndPublish(frame, correlationId, features)
            } finally {
                bufferLeaseManager.releaseLease(leaseResult.value.leaseId)
            }
        }
    }

    private fun runDetectionAndPublish(
        frame: CameraFrameMetadata,
        correlationId: CorrelationId,
        features: Map<String, Double>,
    ): AppResult<PerceptionBatchResult> {
        val detectOutcomeResult = services.detectionService.detect(
            DetectionFrameRequest(
                sessionId = frame.sessionId,
                bufferId = frame.bufferId,
                sourceSequence = frame.sourceSequence,
                captureTimeMonotonicMs = frame.captureTimeMonotonicMs,
                features = features,
            ),
        )
        return when (detectOutcomeResult) {
            is AppResult.Failure -> detectOutcomeResult
            is AppResult.Success -> trackCommitAndPublish(frame, correlationId, detectOutcomeResult.value)
        }
    }

    private fun trackCommitAndPublish(
        frame: CameraFrameMetadata,
        correlationId: CorrelationId,
        outcome: com.wameed.vision.core.contracts.perception.DetectionBatchOutcome,
    ): AppResult<PerceptionBatchResult> {
        val tracks = services.trackingService.updateTracks(
            sessionId = frame.sessionId,
            observations = outcome.detections,
            captureTimeMonotonicMs = frame.captureTimeMonotonicMs,
        )
        val producedNow = clock.monotonicMillis()
        val batch = PerceptionBatchResult(
            sessionId = frame.sessionId,
            bufferId = frame.bufferId,
            sourceSequence = frame.sourceSequence,
            captureTimeMonotonicMs = frame.captureTimeMonotonicMs,
            producedAtMonotonicMs = producedNow,
            validity = outcome.validity,
            detections = outcome.detections,
            tracks = tracks,
            isDegradedFallback = outcome.isDegradedFallback,
            degradedReason = outcome.degradedReason,
        )

        val validUntil = outcome.validity.validUntilMonotonicMs ?: (frame.captureTimeMonotonicMs + 1L)
        val contextRes = contextStore.putContext(
            ContextUpdate(
                key = CONTEXT_KEY_PERCEPTION_BATCH,
                sourceId = CONSUMER_ID,
                sessionId = frame.sessionId,
                sourceSequence = frame.sourceSequence,
                captureTimeMonotonicMs = frame.captureTimeMonotonicMs,
                validUntilMonotonicMs = validUntil,
                completeness = outcome.validity.completeness,
                value = batch,
                missingOrUncertainReasons = outcome.validity.missingOrUncertainReasons,
            ),
        )
        return when (contextRes) {
            is AppResult.Failure -> contextRes
            is AppResult.Success -> {
                publishBatchEvent(frame, correlationId, producedNow, outcome, batch)
                AppResult.Success(batch)
            }
        }
    }

    private fun publishBatchEvent(
        frame: CameraFrameMetadata,
        correlationId: CorrelationId,
        producedNow: Long,
        outcome: com.wameed.vision.core.contracts.perception.DetectionBatchOutcome,
        batch: PerceptionBatchResult,
    ) {
        eventRouter.publish(
            EventEnvelope(
                eventId = idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_TYPE_PERCEPTION_BATCH,
                producer = CONSUMER_ID,
                sessionId = frame.sessionId,
                correlationId = correlationId,
                captureTimeMonotonicMs = frame.captureTimeMonotonicMs,
                producedAtMonotonicMs = producedNow,
                producedAtWallClockMs = clock.wallClockMillis(),
                sourceSequence = frame.sourceSequence,
                coordinateFrame = CoordinateFrame.IMAGE_FRAME,
                validity = outcome.validity,
                status = if (outcome.isDegradedFallback) "DEGRADED" else "OBSERVED",
                payload = batch,
            ),
        )
    }

    companion object {
        const val CONSUMER_ID = "features.perception.live"
        const val CONTEXT_KEY_PERCEPTION_BATCH = "perception.latest_batch"
        const val EVENT_TYPE_PERCEPTION_BATCH = "perception.batch.completed"
    }
}
