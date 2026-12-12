package com.wameed.vision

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
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.voice.AsrEnginePort
import com.wameed.vision.core.contracts.voice.AsrTranscriptionResult
import com.wameed.vision.core.contracts.voice.AudioChunkInput
import com.wameed.vision.core.contracts.voice.SpeechLanguageTag
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import com.wameed.vision.core.contracts.voice.VadEnginePort
import com.wameed.vision.core.contracts.voice.VadSegment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Honest default offline TTS adapter reporting [TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE]
 * until an offline Egyptian Arabic voice is verified on the target device (`P3-OD-05`).
 *
 * Isolates playback unavailability cleanly so upstream safety decisions remain unaffected (`P2-INT-011`).
 */
class OfflineTtsFallbackAdapter(
    private val clock: Clock,
    initialAvailability: TtsAvailabilityState = TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE,
) : TtsEnginePort {

    private val _availabilityState = MutableStateFlow(initialAvailability)
    override val availabilityState: StateFlow<TtsAvailabilityState> = _availabilityState.asStateFlow()

    @Volatile
    var lastStoppedReason: String? = null
        private set

    override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> {
        val currentAvailability = _availabilityState.value
        return when (currentAvailability) {
            TtsAvailabilityState.READY_VERIFIED_OFFLINE,
            TtsAvailabilityState.DEGRADED_FALLBACK_VOICE,
            -> AppResult.Success(
                TtsPlaybackOutcome(
                    messageId = directive.messageId,
                    availabilityState = currentAvailability,
                    spoken = true,
                    interrupted = false,
                ),
            )
            TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE,
            TtsAvailabilityState.UNAVAILABLE,
            -> AppResult.Failure(
                DomainError(
                    errorCode = "TTS_EGYPTIAN_OFFLINE_VOICE_UNAVAILABLE",
                    category = ErrorCategory.RESOURCE_ERROR,
                    recoverable = true,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.DEGRADE,
                    operationId = directive.messageId,
                    source = "OfflineTtsFallbackAdapter",
                    occurredAtMonotonicMs = clock.monotonicMillis(),
                    diagnosticMessage = "No offline Egyptian Arabic TTS voice verified on device (P3-OD-05)",
                ),
            )
        }
    }

    override fun stopImmediately(reason: String) {
        lastStoppedReason = reason
    }
}

/**
 * Deterministic CPU-baseline VAD placeholder adapter decoupling Silero-VAD (`P3-OD-04`).
 */
class OfflineReferenceVadAdapter(
    private val idGenerator: IdGenerator,
) : VadEnginePort {
    override fun detectSpeech(
        audioChunk: AudioChunkInput,
        captureTimeMonotonicMs: Long,
    ): AppResult<VadSegment?> {
        val hasEnergy = audioChunk.rmsEnergy >= MIN_SPEECH_RMS || !audioChunk.transcriptSeedHint.isNullOrBlank()
        if (!hasEnergy) {
            return AppResult.Success(null)
        }
        return AppResult.Success(
            VadSegment(
                segmentId = idGenerator.nextOperationId(),
                sessionId = audioChunk.sessionId,
                startMonotonicMs = captureTimeMonotonicMs,
                endMonotonicMs = captureTimeMonotonicMs + audioChunk.durationMs,
                speechProbability = DEFAULT_VAD_PROBABILITY,
                hasClippedOnsetOrOffset = audioChunk.hasClippedBoundary,
                activationMode = audioChunk.activationMode,
                audioHintTranscript = audioChunk.transcriptSeedHint,
            ),
        )
    }

    companion object {
        private const val MIN_SPEECH_RMS = 0.05f
        private const val DEFAULT_VAD_PROBABILITY = 0.85f
    }
}

/**
 * Deterministic offline ASR placeholder adapter decoupling Whisper/sherpa-onnx (`P3-OD-04`).
 */
class OfflineReferenceAsrAdapter(
    private val idGenerator: IdGenerator,
) : AsrEnginePort {
    override fun transcribe(segment: VadSegment): AppResult<AsrTranscriptionResult> {
        val text = segment.audioHintTranscript.orEmpty()
        return AppResult.Success(
            AsrTranscriptionResult(
                utteranceId = idGenerator.nextOperationId(),
                sessionId = segment.sessionId,
                rawTranscript = text,
                detectedLanguage = SpeechLanguageTag.UNKNOWN_LANGUAGE,
                confidence = DomainConfidence(
                    evidenceType = ConfidenceEvidenceType.ASR_TRANSCRIPT,
                    score = if (text.isBlank()) EMPTY_ASR_SCORE else DEFAULT_ASR_SCORE,
                    calibrated = false,
                    basisNote = "CPU_REFERENCE_SEED",
                ),
                isCommandConstrained = true,
                isDegradedFallback = true,
                capturedAtMonotonicMs = segment.startMonotonicMs,
                validity = EvidenceValidity(
                    freshness = Freshness.FRESH,
                    completeness = EvidenceCompleteness.PARTIAL,
                    captureTimeMonotonicMs = segment.startMonotonicMs,
                    validUntilMonotonicMs = segment.endMonotonicMs + ASR_VALIDITY_WINDOW_MS,
                    missingOrUncertainReasons = listOf("UNPINNED_CANDIDATE_ASR_P3_OD_04"),
                ),
            ),
        )
    }

    companion object {
        private const val EMPTY_ASR_SCORE = 0.10
        private const val DEFAULT_ASR_SCORE = 0.85
        private const val ASR_VALIDITY_WINDOW_MS = 5_000L
    }
}
