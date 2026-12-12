package com.wameed.vision.adapters.android

import android.annotation.TargetApi
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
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
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.voice.AsrEnginePort
import com.wameed.vision.core.contracts.voice.AsrTranscriptionResult
import com.wameed.vision.core.contracts.voice.SpeechLanguageTag
import com.wameed.vision.core.contracts.voice.VadSegment
import java.util.concurrent.atomic.AtomicReference

/**
 * Push-to-Talk offline [AsrEnginePort] backed by Android's [SpeechRecognizer]
 * configured with [RecognizerIntent.EXTRA_PREFER_OFFLINE] (`FR-038`, `FR-039`, `ADR-005`).
 *
 * Strictly requires explicit user Push-to-Talk invocation and `RECORD_AUDIO` permission
 * (no always-on background microphone listening), and marks every transcript as untrusted user text.
 */
class AndroidOfflineSpeechRecognizerAdapter(
    context: Context,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) : AsrEnginePort {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val latestTranscriptRef = AtomicReference<String?>(null)
    @Volatile
    private var recognizer: SpeechRecognizer? = null

    fun hasAudioPermission(): Boolean = ContextCompat.checkSelfPermission(
        appContext,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    fun startPushToTalkRecognition(
        onRecognized: (String) -> Unit,
        onError: (DomainError) -> Unit,
    ) {
        val nowMs = clock.monotonicMillis()
        when {
            !hasAudioPermission() -> onError(
                asrError("RECORD_AUDIO_PERMISSION_DENIED", ErrorCategory.PERMISSION_ERROR, nowMs),
            )
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> onError(
                asrError("ON_DEVICE_ASR_API_UNAVAILABLE", ErrorCategory.RESOURCE_ERROR, nowMs),
            )
            else -> {
                mainHandler.post {
                    if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
                        onError(asrError("ON_DEVICE_ASR_UNAVAILABLE", ErrorCategory.RESOURCE_ERROR, nowMs))
                    } else {
                        launchSpeechRecognizer(onRecognized, onError)
                    }
                }
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private fun launchSpeechRecognizer(
        onRecognized: (String) -> Unit,
        onError: (DomainError) -> Unit,
    ) {
        val sr = recognizer ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext).also { recognizer = it }
        sr.setRecognitionListener(createListener(onRecognized, onError))
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_ASR_RESULTS)
        }
        runCatching { sr.startListening(intent) }.onFailure { err ->
            onError(
                asrError(
                    err.message ?: "SPEECH_RECOGNIZER_START_FAILED",
                    ErrorCategory.RUNTIME_ERROR,
                    clock.monotonicMillis(),
                ),
            )
        }
    }

    fun stopPushToTalkRecognition() {
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
        }
    }

    fun destroy() {
        mainHandler.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    override fun transcribe(segment: VadSegment): AppResult<AsrTranscriptionResult> {
        val transcript = segment.audioHintTranscript?.takeIf { it.isNotBlank() }
            ?: latestTranscriptRef.getAndSet(null).orEmpty()
        val detectedLang = detectLanguageTag(transcript)
        val hasText = transcript.isNotBlank()
        return AppResult.Success(
            AsrTranscriptionResult(
                utteranceId = idGenerator.nextOperationId(),
                sessionId = segment.sessionId,
                rawTranscript = transcript,
                detectedLanguage = detectedLang,
                confidence = DomainConfidence(
                    evidenceType = ConfidenceEvidenceType.ASR_TRANSCRIPT,
                    score = if (hasText) DEFAULT_CONFIDENCE else EMPTY_CONFIDENCE,
                    calibrated = false,
                    basisNote = if (hasText) "android_offline_asr" else "empty_transcript",
                ),
                isCommandConstrained = true,
                isDegradedFallback = !hasText,
                capturedAtMonotonicMs = segment.startMonotonicMs,
                validity = EvidenceValidity(
                    freshness = Freshness.FRESH,
                    completeness = if (hasText) EvidenceCompleteness.COMPLETE else EvidenceCompleteness.PARTIAL,
                    captureTimeMonotonicMs = segment.startMonotonicMs,
                    validUntilMonotonicMs = segment.endMonotonicMs + ASR_VALIDITY_WINDOW_MS,
                    missingOrUncertainReasons = if (hasText) emptyList() else listOf("NO_OFFLINE_ASR_UTTERANCE"),
                ),
            ),
        )
    }

    private fun createListener(
        onRecognized: (String) -> Unit,
        onError: (DomainError) -> Unit,
    ): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
            onError(asrError("ANDROID_ASR_ERROR_$error", ErrorCategory.RUNTIME_ERROR, clock.monotonicMillis()))
        }

        override fun onResults(results: Bundle?) {
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val best = matches.firstOrNull().orEmpty().trim()
            if (best.isNotEmpty()) {
                latestTranscriptRef.set(best)
                onRecognized(best)
            } else {
                onError(asrError("EMPTY_ASR_RESULT", ErrorCategory.DATA_ERROR, clock.monotonicMillis()))
            }
        }
    }

    private fun detectLanguageTag(text: String): SpeechLanguageTag {
        if (text.isBlank()) return SpeechLanguageTag.UNKNOWN_LANGUAGE
        val hasArabic = text.any { it in '\u0600'..'\u06FF' }
        val hasLatin = text.any { it in 'a'..'z' || it in 'A'..'Z' }
        return when {
            hasArabic && hasLatin -> SpeechLanguageTag.CODE_SWITCH_AR_EN
            hasArabic -> SpeechLanguageTag.EGYPTIAN_ARABIC
            hasLatin -> SpeechLanguageTag.ENGLISH
            else -> SpeechLanguageTag.UNKNOWN_LANGUAGE
        }
    }

    private fun asrError(code: String, category: ErrorCategory, nowMs: Long): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = true,
        retryable = true,
        recommendedRecovery = RecoveryMechanism.RETRY,
        source = "AndroidOfflineSpeechRecognizerAdapter",
        occurredAtMonotonicMs = nowMs,
        diagnosticMessage = "Offline ASR status: $code",
    )

    companion object {
        private const val MAX_ASR_RESULTS = 3
        private const val DEFAULT_CONFIDENCE = 0.85
        private const val EMPTY_CONFIDENCE = 0.10
        private const val ASR_VALIDITY_WINDOW_MS = 5_000L
    }
}
