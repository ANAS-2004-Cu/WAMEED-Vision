package com.wameed.vision.core.contracts.perception

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.EvidenceValidity
import com.wameed.vision.core.contracts.Port

/**
 * Normalized `[0f, 1f]` 2D bounding box in [CoordinateFrame.IMAGE_FRAME].
 */
data class NormalizedBoundingBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val coordinateFrame: CoordinateFrame = CoordinateFrame.IMAGE_FRAME,
) {
    init {
        require(coordinateFrame == CoordinateFrame.IMAGE_FRAME) {
            "NormalizedBoundingBox must use CoordinateFrame.IMAGE_FRAME, got $coordinateFrame"
        }
        require(left in 0f..1f && right in 0f..1f && left <= right) {
            "Invalid horizontal bounds: [$left, $right]"
        }
        require(top in 0f..1f && bottom in 0f..1f && top <= bottom) {
            "Invalid vertical bounds: [$top, $bottom]"
        }
    }

    fun centerX(): Float = (left + right) / 2f

    fun centerY(): Float = (top + bottom) / 2f

    fun width(): Float = right - left

    fun height(): Float = bottom - top

    fun area(): Float = width() * height()

    fun iou(other: NormalizedBoundingBox): Float {
        val interLeft = maxOf(left, other.left)
        val interTop = maxOf(top, other.top)
        val interRight = minOf(right, other.right)
        val interBottom = minOf(bottom, other.bottom)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        val interArea = interW * interH
        val unionArea = area() + other.area() - interArea
        return if (unionArea <= 0f) 0f else interArea / unionArea
    }
}

/**
 * Semantic hazard category cue extracted by perception detectors (`FR-002`, `FR-008`).
 */
enum class HazardCategoryHint {
    GENERAL_OBSTACLE,
    PERSON,
    STAIRS_UP,
    STAIRS_DOWN,
    DROP_OFF_EDGE,
    DOOR,
    OVERHEAD_OBSTACLE,
    GLASS_BARRIER,
    MOVING_VEHICLE_OR_CART,
    UNKNOWN_CATEGORY,
}

/**
 * Single frame-scoped object detection observation (`FR-002`, `FR-003`).
 */
data class DetectedObjectObservation(
    val observationId: String,
    val label: String,
    val categoryHint: HazardCategoryHint,
    val confidence: DomainConfidence,
    val boundingBox: NormalizedBoundingBox,
    val captureTimeMonotonicMs: Long,
    val sourceSequence: Long,
) {
    init {
        require(observationId.isNotBlank()) { "observationId must not be blank" }
        require(label.isNotBlank()) { "label must not be blank" }
        require(sourceSequence >= 0L) { "sourceSequence must be non-negative" }
    }
}

/**
 * Multi-frame temporal association cue (`FR-004`, `FR-009`, `SC-04`).
 *
 * Explicitly tagged as temporal context — NEVER authoritative safety truth on its own.
 */
data class TrackedObjectState(
    val trackId: String,
    val latestObservation: DetectedObjectObservation,
    val velocityNormalizedPerSecX: Float,
    val velocityNormalizedPerSecY: Float,
    val isMoving: Boolean?,
    val trackAgeFrames: Int,
    val trackingStabilityNote: String = "TEMPORAL_CONTEXT_ONLY_NOT_SAFETY_TRUTH",
) {
    init {
        require(trackId.isNotBlank()) { "trackId must not be blank" }
        require(trackAgeFrames >= 1) { "trackAgeFrames must be >= 1" }
    }
}

/**
 * Output of running detection on a single camera frame before/after tracking.
 */
data class DetectionBatchOutcome(
    val detections: List<DetectedObjectObservation>,
    val validity: EvidenceValidity,
    val isDegradedFallback: Boolean,
    val degradedReason: String? = null,
)

/**
 * Complete perception batch payload emitted for downstream spatial reasoning (`FR-001..005`, `FR-062`).
 */
data class PerceptionBatchResult(
    val sessionId: SessionId,
    val bufferId: BufferId,
    val sourceSequence: Long,
    val captureTimeMonotonicMs: Long,
    val producedAtMonotonicMs: Long,
    val validity: EvidenceValidity,
    val detections: List<DetectedObjectObservation>,
    val tracks: List<TrackedObjectState>,
    val isDegradedFallback: Boolean,
    val degradedReason: String? = null,
) : ContractPayload

/**
 * Explicit on-demand snapshot OCR request (`FR-010`, `SC-10`).
 */
data class OcrReadRequest(
    val requestId: OperationId,
    val sessionId: SessionId,
    val bufferId: BufferId,
    val captureTimeMonotonicMs: Long,
    val requestedAtMonotonicMs: Long,
)

/**
 * On-demand OCR output strictly marked as **untrusted content** (`Phase 2`, Sec. 10.4).
 */
data class OcrTextResult(
    val requestId: OperationId,
    val sessionId: SessionId,
    val textContent: String,
    val confidence: DomainConfidence,
    val validity: EvidenceValidity,
    val isUntrustedContent: Boolean = true,
    val isDegradedFallback: Boolean = false,
) : ContractPayload {
    init {
        require(isUntrustedContent) {
            "OcrTextResult MUST remain tagged as untrusted content (never system instructions)"
        }
    }
}

/**
 * Frame detection request passed into [ObjectDetectionService].
 */
data class DetectionFrameRequest(
    val sessionId: SessionId,
    val bufferId: BufferId,
    val sourceSequence: Long,
    val captureTimeMonotonicMs: Long,
    val features: Map<String, Double> = emptyMap(),
)

/**
 * Perception detection port (`ADR-005`).
 */
interface ObjectDetectionService : Port {
    fun detect(request: DetectionFrameRequest): AppResult<DetectionBatchOutcome>
}

/**
 * Temporal multi-frame object tracking port (`FR-004`, `FR-009`).
 */
interface ObjectTrackingService : Port {
    fun updateTracks(
        sessionId: SessionId,
        observations: List<DetectedObjectObservation>,
        captureTimeMonotonicMs: Long,
    ): List<TrackedObjectState>

    fun resetSession(sessionId: SessionId)
}

/**
 * On-demand snapshot OCR port (`FR-010`, `SC-10`).
 */
interface OnDemandOcrService : Port {
    fun readText(
        request: OcrReadRequest,
        features: Map<String, Double> = emptyMap(),
    ): AppResult<OcrTextResult>
}
