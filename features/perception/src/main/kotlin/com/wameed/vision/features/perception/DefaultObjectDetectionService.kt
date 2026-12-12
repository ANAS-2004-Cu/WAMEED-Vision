package com.wameed.vision.features.perception

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.perception.DetectionBatchOutcome
import com.wameed.vision.core.contracts.perception.DetectionFrameRequest
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.NormalizedBoundingBox
import com.wameed.vision.core.contracts.perception.ObjectDetectionService
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import com.wameed.vision.core.contracts.runtime.ModelSessionHandle
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceInput
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.contracts.runtime.ServiceRuntimeAdapter

/**
 * Decodes engine-agnostic [RuntimeInferenceOutput] scores into typed [DetectedObjectObservation]s.
 */
fun interface DetectionOutputDecoder {
    fun decode(
        request: DetectionFrameRequest,
        output: RuntimeInferenceOutput,
    ): List<DetectedObjectObservation>
}

/**
 * Default decoder translating structured score keys (`obs_<idx>_*`) or default fallback features
 * into [CoordinateFrame.IMAGE_FRAME] observations without fabricating clear-path claims.
 */
class DefaultDetectionOutputDecoder : DetectionOutputDecoder {
    override fun decode(
        request: DetectionFrameRequest,
        output: RuntimeInferenceOutput,
    ): List<DetectedObjectObservation> {
        val count = (output.scores["detection_count"] ?: 0.0).toInt().coerceAtLeast(0)
        if (count == 0) return emptyList()
        return (0 until count).map { idx ->
            val categoryOrdinal = (output.scores["det_${idx}_category"] ?: 0.0).toInt()
                .coerceIn(0, HazardCategoryHint.entries.lastIndex)
            val category = HazardCategoryHint.entries[categoryOrdinal]
            val confidence = (output.scores["det_${idx}_confidence"] ?: DEFAULT_CONFIDENCE).coerceIn(0.0, 1.0)
            val left = (output.scores["det_${idx}_left"] ?: DEFAULT_LEFT).toFloat().coerceIn(0f, 1f)
            val top = (output.scores["det_${idx}_top"] ?: DEFAULT_TOP).toFloat().coerceIn(0f, 1f)
            val right = (output.scores["det_${idx}_right"] ?: DEFAULT_RIGHT).toFloat().coerceIn(left, 1f)
            val bottom = (output.scores["det_${idx}_bottom"] ?: DEFAULT_BOTTOM).toFloat().coerceIn(top, 1f)
            DetectedObjectObservation(
                observationId = "obs-${request.sourceSequence}-$idx",
                label = category.name.lowercase(),
                categoryHint = category,
                confidence = DomainConfidence(
                    evidenceType = ConfidenceEvidenceType.OBJECT_DETECTION,
                    score = confidence,
                    calibrated = !output.isDegradedFallback,
                    basisNote = output.executedEngine.name,
                ),
                boundingBox = NormalizedBoundingBox(left, top, right, bottom, CoordinateFrame.IMAGE_FRAME),
                captureTimeMonotonicMs = request.captureTimeMonotonicMs,
                sourceSequence = request.sourceSequence,
            )
        }
    }

    companion object {
        private const val DEFAULT_CONFIDENCE = 0.5
        private const val DEFAULT_LEFT = 0.35
        private const val DEFAULT_TOP = 0.35
        private const val DEFAULT_RIGHT = 0.65
        private const val DEFAULT_BOTTOM = 0.75
    }
}

/**
 * Perception detection service executing through a replaceable [ServiceRuntimeAdapter] (`ADR-005`).
 */
class DefaultObjectDetectionService(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val sessionEpochGuard: SessionEpochGuard,
    private val runtimeExecutor: (RuntimeInferenceInput) -> AppResult<RuntimeInferenceOutput>,
    private val decoder: DetectionOutputDecoder = DefaultDetectionOutputDecoder(),
    private val validityWindowMs: Long = DEFAULT_VALIDITY_WINDOW_MS,
) : ObjectDetectionService {

    constructor(
        clock: Clock,
        idGenerator: IdGenerator,
        sessionEpochGuard: SessionEpochGuard,
        runtimeAdapter: ServiceRuntimeAdapter,
        sessionProvider: () -> AppResult<ModelSessionHandle>,
    ) : this(
        clock = clock,
        idGenerator = idGenerator,
        sessionEpochGuard = sessionEpochGuard,
        runtimeExecutor = { input ->
            when (val session = sessionProvider()) {
                is AppResult.Success -> runtimeAdapter.execute(session.value, input)
                is AppResult.Failure -> session
            }
        },
    )

    override fun detect(request: DetectionFrameRequest): AppResult<DetectionBatchOutcome> {
        val nowMs = clock.monotonicMillis()
        if (!sessionEpochGuard.isSessionValid(request.sessionId)) {
            return AppResult.Failure(
                DomainError(
                    errorCode = "INVALID_DETECTION_SESSION",
                    category = ErrorCategory.DATA_ERROR,
                    recoverable = false,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.REJECT,
                    source = "DefaultObjectDetectionService",
                    occurredAtMonotonicMs = nowMs,
                    diagnosticMessage = "Rejected detection for invalid session '${request.sessionId}'",
                ),
            )
        }

        val input = RuntimeInferenceInput(
            operationId = idGenerator.nextOperationId(),
            bufferId = request.bufferId,
            features = request.features,
        )
        return when (val outputResult = runtimeExecutor(input)) {
            is AppResult.Failure -> outputResult
            is AppResult.Success -> {
                val output = outputResult.value
                val detections = decoder.decode(request, output)
                val validUntilMs = request.captureTimeMonotonicMs + validityWindowMs
                val freshness = if (nowMs < validUntilMs) Freshness.FRESH else Freshness.STALE
                val completeness = if (output.isDegradedFallback) {
                    EvidenceCompleteness.PARTIAL
                } else {
                    EvidenceCompleteness.COMPLETE
                }
                val reasons = listOfNotNull(output.fallbackReasonCode)
                AppResult.Success(
                    DetectionBatchOutcome(
                        detections = detections,
                        validity = EvidenceValidity(
                            freshness = freshness,
                            completeness = completeness,
                            captureTimeMonotonicMs = request.captureTimeMonotonicMs,
                            validUntilMonotonicMs = validUntilMs,
                            missingOrUncertainReasons = reasons,
                        ),
                        isDegradedFallback = output.isDegradedFallback,
                        degradedReason = output.fallbackReasonCode,
                    ),
                )
            }
        }
    }

    companion object {
        const val DEFAULT_VALIDITY_WINDOW_MS = 1_500L
    }
}
