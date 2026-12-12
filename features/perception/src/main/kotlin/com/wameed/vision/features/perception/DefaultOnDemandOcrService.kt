package com.wameed.vision.features.perception

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.perception.OcrReadRequest
import com.wameed.vision.core.contracts.perception.OcrTextResult
import com.wameed.vision.core.contracts.perception.OnDemandOcrService
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceInput
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput

/**
 * Decodes OCR engine output into recognized text and confidence.
 */
fun interface OcrTextDecoder {
    fun decode(output: RuntimeInferenceOutput): Pair<String, Double>
}

/**
 * On-demand snapshot OCR service (`FR-010`, `SC-10`).
 *
 * All recognized text is strictly emitted with `isUntrustedContent = true` (`Phase 2`, Sec. 10.4).
 */
class DefaultOnDemandOcrService(
    private val clock: Clock,
    private val sessionEpochGuard: SessionEpochGuard,
    private val runtimeExecutor: (RuntimeInferenceInput) -> AppResult<RuntimeInferenceOutput>,
    private val decoder: OcrTextDecoder = OcrTextDecoder { output ->
        val score = (output.scores["ocr_confidence"] ?: DEFAULT_OCR_CONFIDENCE).coerceIn(0.0, 1.0)
        val hasText = (output.scores["ocr_char_count"] ?: 0.0) > 0.0
        val text = if (hasText) "UNTRUSTED_SNAPSHOT_TEXT" else ""
        text to score
    },
    private val validityWindowMs: Long = DEFAULT_OCR_VALIDITY_MS,
) : OnDemandOcrService {

    override fun readText(
        request: OcrReadRequest,
        features: Map<String, Double>,
    ): AppResult<OcrTextResult> {
        val nowMs = clock.monotonicMillis()
        if (!sessionEpochGuard.isSessionValid(request.sessionId)) {
            return AppResult.Failure(
                DomainError(
                    errorCode = "INVALID_OCR_SESSION",
                    category = ErrorCategory.DATA_ERROR,
                    recoverable = false,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.REJECT,
                    source = "DefaultOnDemandOcrService",
                    occurredAtMonotonicMs = nowMs,
                    diagnosticMessage = "Rejected OCR for invalid session '${request.sessionId}'",
                ),
            )
        }

        val input = RuntimeInferenceInput(
            operationId = request.requestId,
            bufferId = request.bufferId,
            features = features,
        )
        return when (val outputRes = runtimeExecutor(input)) {
            is AppResult.Failure -> outputRes
            is AppResult.Success -> {
                val output = outputRes.value
                val (text, confidence) = decoder.decode(output)
                val validUntil = request.captureTimeMonotonicMs + validityWindowMs
                val freshness = if (nowMs < validUntil) Freshness.FRESH else Freshness.STALE
                val completeness = if (output.isDegradedFallback) {
                    EvidenceCompleteness.PARTIAL
                } else {
                    EvidenceCompleteness.COMPLETE
                }
                AppResult.Success(
                    OcrTextResult(
                        requestId = request.requestId,
                        sessionId = request.sessionId,
                        textContent = text,
                        confidence = DomainConfidence(
                            evidenceType = ConfidenceEvidenceType.OCR_TEXT,
                            score = confidence,
                            calibrated = false,
                        ),
                        validity = EvidenceValidity(
                            freshness = freshness,
                            completeness = completeness,
                            captureTimeMonotonicMs = request.captureTimeMonotonicMs,
                            validUntilMonotonicMs = validUntil,
                            missingOrUncertainReasons = listOfNotNull(output.fallbackReasonCode),
                        ),
                        isUntrustedContent = true,
                        isDegradedFallback = output.isDegradedFallback,
                    ),
                )
            }
        }
    }

    companion object {
        const val DEFAULT_OCR_VALIDITY_MS = 5_000L
        private const val DEFAULT_OCR_CONFIDENCE = 0.75
    }
}
