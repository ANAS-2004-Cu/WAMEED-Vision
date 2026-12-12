package com.wameed.vision.adapters.airuntime

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.perception.OcrReadRequest
import com.wameed.vision.core.contracts.perception.OcrTextResult
import com.wameed.vision.core.contracts.perception.OnDemandOcrService
import java.util.concurrent.TimeUnit

/**
 * Bundled offline OCR adapter backed by ML Kit text recognition (`FR-010`, `SC-10`, `ADR-005`).
 *
 * Strictly tags extracted text with `isUntrustedContent = true` so downstream dialogue/agent
 * paths treat OCR snippets as untrusted content rather than system commands (`Phase 2`, Sec. 10.4).
 */
class MlKitOfflineOcrAdapter(
    private val clock: Clock,
    private val frameProvider: () -> YuvFramePixels?,
    private val timeoutMs: Long = DEFAULT_OCR_TIMEOUT_MS,
) : OnDemandOcrService {

    override fun readText(
        request: OcrReadRequest,
        features: Map<String, Double>,
    ): AppResult<OcrTextResult> {
        val nowMs = clock.monotonicMillis()
        val frame = frameProvider()
            ?: return AppResult.Success(degradedEmptyOcr(request, nowMs, "NO_STAGED_FRAME_FOR_OCR"))

        val recognized = runCatching {
            val nv21 = CocoLabelsCatalog.toNv21ByteArray(frame)
            val inputImage = InputImage.fromByteArray(
                nv21,
                frame.width,
                frame.height,
                frame.rotationDegrees,
                InputImage.IMAGE_FORMAT_NV21,
            )
            val client = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            try {
                Tasks.await(client.process(inputImage), timeoutMs, TimeUnit.MILLISECONDS).text.trim()
            } finally {
                client.close()
            }
        }.getOrNull()

        return if (recognized == null) {
            AppResult.Success(degradedEmptyOcr(request, nowMs, "MLKIT_OFFLINE_OCR_UNAVAILABLE"))
        } else {
            AppResult.Success(
                OcrTextResult(
                    requestId = request.requestId,
                    sessionId = request.sessionId,
                    textContent = recognized,
                    confidence = DomainConfidence(
                        evidenceType = ConfidenceEvidenceType.OCR_TEXT,
                        score = if (recognized.isEmpty()) EMPTY_CONFIDENCE else DEFAULT_OCR_CONFIDENCE,
                        calibrated = false,
                        basisNote = "mlkit_offline_on_demand",
                    ),
                    validity = EvidenceValidity(
                        freshness = Freshness.FRESH,
                        completeness = EvidenceCompleteness.COMPLETE,
                        captureTimeMonotonicMs = request.captureTimeMonotonicMs,
                        validUntilMonotonicMs = nowMs + OCR_TTL_MS,
                    ),
                    isUntrustedContent = true,
                    isDegradedFallback = false,
                ),
            )
        }
    }

    private fun degradedEmptyOcr(
        request: OcrReadRequest,
        nowMs: Long,
        reason: String,
    ): OcrTextResult = OcrTextResult(
        requestId = request.requestId,
        sessionId = request.sessionId,
        textContent = "",
        confidence = DomainConfidence(
            evidenceType = ConfidenceEvidenceType.OCR_TEXT,
            score = 0.0,
            calibrated = false,
            basisNote = reason,
        ),
        validity = EvidenceValidity(
            freshness = Freshness.UNKNOWN,
            completeness = EvidenceCompleteness.PARTIAL,
            captureTimeMonotonicMs = request.captureTimeMonotonicMs,
            validUntilMonotonicMs = nowMs + OCR_TTL_MS,
            missingOrUncertainReasons = listOf(reason),
        ),
        isUntrustedContent = true,
        isDegradedFallback = true,
    )

    companion object {
        const val DEFAULT_OCR_TIMEOUT_MS = 2_500L
        private const val OCR_TTL_MS = 5_000L
        private const val DEFAULT_OCR_CONFIDENCE = 0.80
        private const val EMPTY_CONFIDENCE = 0.15
    }
}
