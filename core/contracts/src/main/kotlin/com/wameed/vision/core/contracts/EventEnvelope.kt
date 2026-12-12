package com.wameed.vision.core.contracts

import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId

/**
 * Domain/evidence tag qualifying [DomainConfidence] so heterogeneous model scores
 * are never compared raw across distinct modalities (`Phase 2 Detailed Technical Design v1.3`, Sec. 3.3).
 */
enum class ConfidenceEvidenceType {
    OBJECT_DETECTION,
    DEPTH_ESTIMATE,
    WALKABLE_AREA,
    OCR_TEXT,
    FACE_RECOGNITION,
    OBJECT_RETRIEVAL,
    PLACE_RECOGNITION,
    INDOOR_LOCALIZATION,
    POSE_ESTIMATE,
    ASR_TRANSCRIPT,
    INTENT_CLASSIFICATION,
    SAFETY_FUSION,
}

/**
 * Typed confidence score explicitly scoped by [evidenceType].
 */
data class DomainConfidence(
    val evidenceType: ConfidenceEvidenceType,
    val score: Double,
    val calibrated: Boolean = false,
    val basisNote: String? = null,
) {
    init {
        require(!score.isNaN() && score in 0.0..1.0) {
            "DomainConfidence score must be in [0.0, 1.0], got $score"
        }
    }

    fun isComparableTo(other: DomainConfidence): Boolean = evidenceType == other.evidenceType

    fun requireComparableTo(other: DomainConfidence) {
        require(isComparableTo(other)) {
            "Cannot compare heterogeneous DomainConfidence scores: $evidenceType vs ${other.evidenceType}"
        }
    }
}

/**
 * Out-of-band reference to a large binary payload (e.g. pooled frame, audio PCM, or tensor)
 * managed by [BufferLeaseManager].
 */
data class PayloadReference(
    val bufferId: BufferId,
    val payloadType: String,
    val byteSize: Long? = null,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(payloadType.isNotBlank()) { "PayloadReference payloadType must not be blank" }
        if (byteSize != null) {
            require(byteSize >= 0L) { "PayloadReference byteSize must be non-negative" }
        }
    }
}

/**
 * Canonical cross-boundary event envelope (`Phase 2 Detailed Technical Design v1.3`, Sec. 4 & Appendix C.1).
 *
 * Strictly separates [status] (event-schema-specific status) from [com.wameed.vision.core.common.OperationOutcome.executionStatus].
 */
data class EventEnvelope<out T : ContractPayload>(
    val eventId: EventId,
    val schemaVersion: String,
    val eventType: String,
    val producer: String,
    val sessionId: SessionId,
    val taskId: TaskId? = null,
    val correlationId: CorrelationId,
    val parentTaskId: TaskId? = null,
    val captureTimeMonotonicMs: Long? = null,
    val producedAtMonotonicMs: Long,
    val producedAtWallClockMs: Long,
    val receivedAtMonotonicMs: Long? = null,
    val sourceSequence: Long,
    val coordinateFrame: CoordinateFrame = CoordinateFrame.UNKNOWN,
    val validity: EvidenceValidity? = null,
    val status: String,
    val domainConfidence: DomainConfidence? = null,
    val payload: T? = null,
    val payloadRef: PayloadReference? = null,
    val errorMetadata: DomainError? = null,
)
