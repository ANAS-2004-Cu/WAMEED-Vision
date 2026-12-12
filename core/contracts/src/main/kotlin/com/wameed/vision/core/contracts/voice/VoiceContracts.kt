package com.wameed.vision.core.contracts.voice

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.InboundPort
import com.wameed.vision.core.contracts.OutboundPort
import com.wameed.vision.core.contracts.Port
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import kotlinx.coroutines.flow.StateFlow

/**
 * Spoken/recognized language classification (`FR-039`).
 */
enum class SpeechLanguageTag {
    EGYPTIAN_ARABIC,
    MODERN_STANDARD_ARABIC,
    ENGLISH,
    CODE_SWITCH_AR_EN,
    UNKNOWN_LANGUAGE,
}

/**
 * Explicit user-initiated activation modes (`Phase 3`, Sec. 6).
 *
 * Intentionally excludes unbounded always-on background microphone listening.
 */
enum class ActivationMode {
    PUSH_TO_TALK,
    EXPLICIT_VOICE_TRIGGER,
}

/**
 * Pure JVM audio chunk descriptor passed into [VadEnginePort] without leaking `AudioRecord` types.
 */
data class AudioChunkInput(
    val chunkId: String,
    val sessionId: SessionId,
    val activationMode: ActivationMode,
    val captureTimeMonotonicMs: Long,
    val durationMs: Long,
    val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    val rmsEnergy: Float = 0f,
    val samplesCount: Int = 0,
    val hasClippedBoundary: Boolean = false,
    val transcriptSeedHint: String? = null,
) : ContractPayload {
    init {
        require(chunkId.isNotBlank()) { "chunkId must not be blank" }
        require(durationMs >= 0L) { "durationMs must be non-negative" }
        require(sampleRateHz > 0) { "sampleRateHz must be positive" }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
    }
}

/**
 * Speech activity segment extracted by Voice Activity Detection (`Silero VAD` candidate boundary).
 */
data class VadSegment(
    val segmentId: OperationId,
    val sessionId: SessionId,
    val startMonotonicMs: Long,
    val endMonotonicMs: Long,
    val speechProbability: Float,
    val hasClippedOnsetOrOffset: Boolean,
    val activationMode: ActivationMode = ActivationMode.PUSH_TO_TALK,
    val audioHintTranscript: String? = null,
) : ContractPayload {
    init {
        require(endMonotonicMs >= startMonotonicMs) { "endMonotonicMs must be >= startMonotonicMs" }
        require(!speechProbability.isNaN() && speechProbability in 0f..1f) {
            "speechProbability must be in [0.0, 1.0]"
        }
    }
}

/**
 * Offline Voice Activity Detection contract (`ADR-005`, `P3-OD-04`).
 */
interface VadEnginePort : Port {
    fun detectSpeech(
        audioChunk: AudioChunkInput,
        captureTimeMonotonicMs: Long,
    ): AppResult<VadSegment?>
}

/**
 * Speech recognition output (`FR-038`, `FR-039`, `Phase 2`, Sec. 10.1).
 *
 * Strictly tagged as [isUntrustedUserText] `= true` so transcripts are never treated as
 * authoritative system instructions, and confidence is typed as [ConfidenceEvidenceType.ASR_TRANSCRIPT].
 */
data class AsrTranscriptionResult(
    val utteranceId: OperationId,
    val sessionId: SessionId,
    val rawTranscript: String,
    val detectedLanguage: SpeechLanguageTag,
    val confidence: DomainConfidence,
    val isCommandConstrained: Boolean,
    val isDegradedFallback: Boolean,
    val capturedAtMonotonicMs: Long,
    val validity: EvidenceValidity,
    val isUntrustedUserText: Boolean = true,
) : ContractPayload {
    init {
        require(confidence.evidenceType == ConfidenceEvidenceType.ASR_TRANSCRIPT) {
            "AsrTranscriptionResult confidence must be ConfidenceEvidenceType.ASR_TRANSCRIPT"
        }
        require(isUntrustedUserText) {
            "ASR transcripts must remain tagged as untrusted user text"
        }
    }
}

/**
 * Offline ASR boundary separating recognition from downstream intent resolution (`ADR-005`, `P3-OD-04`).
 */
interface AsrEnginePort : Port {
    fun transcribe(segment: VadSegment): AppResult<AsrTranscriptionResult>
}

/**
 * Canonical dialogue intents across Egyptian Arabic, MSA, English, and code-switched commands.
 */
enum class DialogueIntentType {
    DESCRIBE_ENVIRONMENT,
    CHECK_OBSTACLES_AHEAD,
    READ_TEXT_OCR,
    FIND_PERSONAL_OBJECT,
    RECOGNIZE_PERSON,
    WHERE_AM_I_PLACE,
    FOLLOW_UP_PRONOUN_QUERY,
    CORRECTION_OR_NEGATION,
    STOP_SPEAKING,
    REPEAT_LAST,
    CLARIFICATION_NEEDED,
    UNKNOWN_INTENT,
}

/**
 * Resolved intent & extracted slots separated from ASR text accuracy (`Phase 2`, Sec. 10.1).
 */
data class ParsedVoiceIntent(
    val intentType: DialogueIntentType,
    val language: SpeechLanguageTag,
    val slots: Map<String, String>,
    val intentConfidence: DomainConfidence,
    val requiresClarification: Boolean,
    val clarificationPromptKey: String? = null,
) : ContractPayload {
    init {
        require(intentConfidence.evidenceType == ConfidenceEvidenceType.INTENT_CLASSIFICATION) {
            "ParsedVoiceIntent confidence must be ConfidenceEvidenceType.INTENT_CLASSIFICATION"
        }
    }
}

/**
 * Bounded multi-turn dialogue state carrying TTL-enforced conversational context (`FR-041`, `SC-11`).
 */
data class DialogueTurnState(
    val turnId: OperationId,
    val conversationId: CorrelationId,
    val activeTopic: DialogueIntentType?,
    val referencedTargetLabel: String?,
    val lastSpokenSummary: String?,
    val turnValidity: EvidenceValidity,
    val turnCount: Int,
) : ContractPayload {
    init {
        require(turnCount >= 0) { "turnCount must be non-negative" }
    }
}

/**
 * Explicit offline TTS availability status (`P3-OD-05`).
 *
 * Prevents pretending an Egyptian offline voice is available before physical verification.
 */
enum class TtsAvailabilityState {
    READY_VERIFIED_OFFLINE,
    DEGRADED_FALLBACK_VOICE,
    DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE,
    UNAVAILABLE,
}

/**
 * Outcome of attempting local speech playback (`P2-INT-011`).
 */
data class TtsPlaybackOutcome(
    val messageId: OperationId,
    val availabilityState: TtsAvailabilityState,
    val spoken: Boolean,
    val interrupted: Boolean,
    val failureError: DomainError? = null,
) : ContractPayload

/**
 * Offline TTS playback boundary (`ADR-005`, `FR-040`, `P2-INT-011`, `P3-OD-05`).
 */
interface TtsEnginePort : OutboundPort {
    val availabilityState: StateFlow<TtsAvailabilityState>

    fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome>

    /**
     * Starts playback and reports terminal playback state. Implementations without asynchronous
     * completion reporting retain the synchronous behavior through this default implementation.
     */
    fun speak(
        directive: SpeechDirective,
        onPlaybackFinished: (TtsPlaybackOutcome) -> Unit,
    ): AppResult<TtsPlaybackOutcome> = speak(directive).also { result ->
        when (result) {
            is AppResult.Success -> onPlaybackFinished(result.value)
            is AppResult.Failure -> onPlaybackFinished(
                TtsPlaybackOutcome(
                    messageId = directive.messageId,
                    availabilityState = availabilityState.value,
                    spoken = false,
                    interrupted = false,
                    failureError = result.error,
                ),
            )
        }
    }

    fun stopImmediately(reason: String)
}

/**
 * Explicit user-initiated voice turn request entering [VoiceInteractionCoordinatorPort].
 */
data class VoiceTurnRequest(
    val sessionId: SessionId,
    val conversationId: CorrelationId,
    val activationMode: ActivationMode,
    val audioChunk: AudioChunkInput,
    val userInitiated: Boolean = true,
    val responseDraft: String? = null,
) : ContractPayload

/**
 * Complete result of a coordinated voice dialogue turn.
 */
data class VoiceTurnResult(
    val turnState: DialogueTurnState,
    val transcript: AsrTranscriptionResult?,
    val parsedIntent: ParsedVoiceIntent?,
    val speechState: SpeechMessageState?,
    val ttsOutcome: TtsPlaybackOutcome?,
    val contextWasExpired: Boolean = false,
) : ContractPayload

/**
 * Inbound port coordinating user-triggered voice capture -> ASR -> dialogue -> TTS (`FR-038..044`).
 */
interface VoiceInteractionCoordinatorPort : InboundPort {
    fun handleVoiceTurn(request: VoiceTurnRequest): OperationOutcome<VoiceTurnResult>

    fun interruptByUser(reason: String = "USER_BARGE_IN")
}
