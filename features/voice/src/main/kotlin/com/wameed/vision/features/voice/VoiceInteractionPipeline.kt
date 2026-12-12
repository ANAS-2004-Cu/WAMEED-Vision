package com.wameed.vision.features.voice

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.platform.AudioCaptureGateway
import com.wameed.vision.core.contracts.platform.AudioCaptureState
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.AsrEnginePort
import com.wameed.vision.core.contracts.voice.AsrTranscriptionResult
import com.wameed.vision.core.contracts.voice.DialogueIntentType
import com.wameed.vision.core.contracts.voice.DialogueTurnState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import com.wameed.vision.core.contracts.voice.VadEnginePort
import com.wameed.vision.core.contracts.voice.VadSegment
import com.wameed.vision.core.contracts.voice.VoiceInteractionCoordinatorPort
import com.wameed.vision.core.contracts.voice.VoiceTurnRequest
import com.wameed.vision.core.contracts.voice.VoiceTurnResult
import com.wameed.vision.core.coordination.EventRouter
import com.wameed.vision.core.coordination.SerializedSpeechPlaybackCoordinator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardware/model engine ports wired into [VoiceInteractionPipeline].
 */
data class VoicePipelineEngines(
    val audioCaptureGateway: AudioCaptureGateway,
    val vadEngine: VadEnginePort,
    val asrEngine: AsrEnginePort,
    val ttsEngine: TtsEnginePort,
)

/**
 * Pure coordination & NLP collaborators wired into [VoiceInteractionPipeline].
 */
data class VoicePipelineCollaborators(
    val intentParser: MultilingualIntentParser,
    val dialogueStateMachine: MultiTurnDialogueStateMachine,
    val speechPolicy: SpeechPolicyPort,
    val eventRouter: EventRouter? = null,
    val promotionExecutor: Executor = Executor { it.run() },
    val playbackCoordinator: SerializedSpeechPlaybackCoordinator? = null,
)

/**
 * Offline voice interaction pipeline orchestrating explicit capture -> VAD -> ASR ->
 * intent/language resolution -> multi-turn dialogue -> [SpeechPolicyPort] -> [TtsEnginePort]
 * (`FR-038..044`, `P2-INT-003`, `P2-INT-005`, `P2-INT-011`).
 */
class VoiceInteractionPipeline(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val engines: VoicePipelineEngines,
    private val collaborators: VoicePipelineCollaborators,
) : VoiceInteractionCoordinatorPort {

    private data class VoiceEventSpec<T : com.wameed.vision.core.contracts.ContractPayload>(
        val sessionId: SessionId,
        val correlationId: CorrelationId,
        val eventType: String,
        val status: String,
        val captureTimeMs: Long,
        val nowMs: Long,
        val validity: EvidenceValidity?,
        val payload: T?,
        val errorMetadata: DomainError? = null,
    )

    private val sequenceCounter = AtomicLong(0L)
    private val pendingQueuedDialogue = ConcurrentHashMap<OperationId, SessionId>()
    private val resolvedPlaybackCoordinator = collaborators.playbackCoordinator ?: SerializedSpeechPlaybackCoordinator(
        clock = clock,
        speechPolicy = collaborators.speechPolicy,
        ttsEngine = engines.ttsEngine,
    )

    internal val pendingQueuedCount: Int
        get() = pendingQueuedDialogue.size

    init {
        collaborators.speechPolicy.registerPromotionListener { promoted ->
            val sessionId = pendingQueuedDialogue.remove(promoted.messageId) ?: return@registerPromotionListener
            collaborators.promotionExecutor.execute {
                invokeTtsSafely(promoted, sessionId, clock.monotonicMillis())
            }
        }
        collaborators.speechPolicy.registerDiscardListener { discarded, _ ->
            pendingQueuedDialogue.remove(discarded.messageId)
        }
    }

    override fun handleVoiceTurn(request: VoiceTurnRequest): OperationOutcome<VoiceTurnResult> {
        val nowMs = clock.monotonicMillis()
        val preflightError = checkMicActivationAndPermission(request, nowMs)
        return if (preflightError != null) {
            OperationOutcome.failed(preflightError)
        } else {
            executeCaptureAndTurn(request, nowMs)
        }
    }

    override fun interruptByUser(reason: String) {
        resolvedPlaybackCoordinator.interruptByUser(reason)
        val states = collaborators.speechPolicy.messageStates().value
        pendingQueuedDialogue.keys.removeIf { states[it] in TERMINAL_SPEECH_STATES }
    }

    private fun checkMicActivationAndPermission(request: VoiceTurnRequest, nowMs: Long): DomainError? {
        if (!request.userInitiated) {
            return voiceError(
                code = "ALWAYS_ON_MIC_FORBIDDEN",
                category = ErrorCategory.PERMISSION_ERROR,
                nowMs = nowMs,
                message = "Microphone capture requires explicit user activation",
            )
        }
        val state = engines.audioCaptureGateway.captureState.value
        val permitted = engines.audioCaptureGateway.hasRecordPermission() &&
            state != AudioCaptureState.PERMISSION_DENIED
        return if (!permitted) {
            engines.audioCaptureGateway.onPermissionRevoked()
            publishVoiceEvent(
                VoiceEventSpec(
                    sessionId = request.sessionId,
                    correlationId = request.conversationId,
                    eventType = EVENT_TYPE_UTTERANCE,
                    status = "PERMISSION_DENIED",
                    captureTimeMs = nowMs,
                    nowMs = nowMs,
                    validity = EvidenceValidity(Freshness.UNKNOWN, EvidenceCompleteness.NOT_ASSESSED, nowMs, nowMs),
                    payload = null as AsrTranscriptionResult?,
                ),
            )
            voiceError(
                code = "MICROPHONE_PERMISSION_DENIED",
                category = ErrorCategory.PERMISSION_ERROR,
                nowMs = nowMs,
                message = "Microphone permission revoked or denied",
            )
        } else {
            null
        }
    }

    private fun executeCaptureAndTurn(request: VoiceTurnRequest, nowMs: Long): OperationOutcome<VoiceTurnResult> {
        var startedHere = false
        if (engines.audioCaptureGateway.captureState.value == AudioCaptureState.IDLE) {
            when (val startRes = engines.audioCaptureGateway.startCapture(userInitiated = true)) {
                is AppResult.Failure -> return OperationOutcome.failed(startRes.error)
                is AppResult.Success -> startedHere = true
            }
        }
        return try {
            runVadAsrDialogueAndSpeech(request, nowMs)
        } finally {
            if (startedHere && engines.audioCaptureGateway.captureState.value == AudioCaptureState.CAPTURING) {
                engines.audioCaptureGateway.stopCapture("TURN_COMPLETED")
            }
        }
    }

    private fun runVadAsrDialogueAndSpeech(request: VoiceTurnRequest, nowMs: Long): OperationOutcome<VoiceTurnResult> =
        when (val vadResult = engines.vadEngine.detectSpeech(request.audioChunk, nowMs)) {
            is AppResult.Failure -> OperationOutcome.failed(vadResult.error)
            is AppResult.Success -> {
                val segment = vadResult.value
                if (segment == null) {
                    handleNoSpeech(request, nowMs)
                } else {
                    transcribeAndAdvanceDialogue(request, segment, nowMs)
                }
            }
        }

    private fun transcribeAndAdvanceDialogue(
        request: VoiceTurnRequest,
        segment: VadSegment,
        nowMs: Long,
    ): OperationOutcome<VoiceTurnResult> = when (val asrResult = engines.asrEngine.transcribe(segment)) {
        is AppResult.Failure -> OperationOutcome.failed(asrResult.error)
        is AppResult.Success -> {
            val midRevocation = checkMidTurnPermissionRevocation(request, segment, nowMs)
            if (midRevocation != null) {
                OperationOutcome.failed(midRevocation)
            } else {
                finalizeIntentDialogueAndSpeech(request, asrResult.value, nowMs)
            }
        }
    }

    private fun handleNoSpeech(request: VoiceTurnRequest, nowMs: Long): OperationOutcome<VoiceTurnResult> {
        val unknown = EvidenceValidity(Freshness.UNKNOWN, EvidenceCompleteness.NOT_ASSESSED, nowMs, nowMs)
        publishVoiceEvent(
            VoiceEventSpec(
                sessionId = request.sessionId,
                correlationId = request.conversationId,
                eventType = EVENT_TYPE_UTTERANCE,
                status = "NO_SPEECH",
                captureTimeMs = nowMs,
                nowMs = nowMs,
                validity = unknown,
                payload = null as AsrTranscriptionResult?,
            ),
        )
        val prior = collaborators.dialogueStateMachine.currentState(request.conversationId) ?: DialogueTurnState(
            turnId = idGenerator.nextOperationId(),
            conversationId = request.conversationId,
            activeTopic = null,
            referencedTargetLabel = null,
            lastSpokenSummary = null,
            turnValidity = unknown,
            turnCount = 0,
        )
        return OperationOutcome.completed(VoiceTurnResult(prior, null, null, null, null))
    }

    private fun checkMidTurnPermissionRevocation(
        request: VoiceTurnRequest,
        segment: VadSegment,
        nowMs: Long,
    ): DomainError? {
        val revoked = !engines.audioCaptureGateway.hasRecordPermission() ||
            engines.audioCaptureGateway.captureState.value == AudioCaptureState.PERMISSION_DENIED ||
            engines.audioCaptureGateway.captureState.value == AudioCaptureState.INTERRUPTED
        return if (revoked) {
            interruptByUser("MIC_PERMISSION_REVOKED")
            publishVoiceEvent(
                VoiceEventSpec(
                    sessionId = request.sessionId,
                    correlationId = request.conversationId,
                    eventType = EVENT_TYPE_UTTERANCE,
                    status = "PERMISSION_DENIED",
                    captureTimeMs = nowMs,
                    nowMs = nowMs,
                    validity = EvidenceValidity(Freshness.UNKNOWN, EvidenceCompleteness.NOT_ASSESSED, nowMs, nowMs),
                    payload = null as AsrTranscriptionResult?,
                ),
            )
            voiceError(
                code = "MICROPHONE_REVOKED_DURING_DIALOGUE",
                category = ErrorCategory.PERMISSION_ERROR,
                nowMs = nowMs,
                message = "Microphone permission revoked after segment '${segment.segmentId}'",
            )
        } else {
            null
        }
    }

    private fun finalizeIntentDialogueAndSpeech(
        request: VoiceTurnRequest,
        transcript: AsrTranscriptionResult,
        nowMs: Long,
    ): OperationOutcome<VoiceTurnResult> {
        val utteranceStatus = if (transcript.isDegradedFallback) "PARTIAL" else "RECOGNIZED"
        publishVoiceEvent(
            VoiceEventSpec(
                sessionId = request.sessionId,
                correlationId = request.conversationId,
                eventType = EVENT_TYPE_UTTERANCE,
                status = utteranceStatus,
                captureTimeMs = transcript.capturedAtMonotonicMs,
                nowMs = nowMs,
                validity = transcript.validity,
                payload = transcript,
            ),
        )

        val parsed = collaborators.intentParser.parse(transcript)
        val resolution = collaborators.dialogueStateMachine.resolveTurn(
            conversationId = request.conversationId,
            parsedIntent = parsed,
            customResponseDraft = request.responseDraft,
        )

        return if (parsed.intentType == DialogueIntentType.STOP_SPEAKING) {
            interruptByUser("USER_STOP_COMMAND")
            publishDialogueStatus(request, resolution, "CANCELLED", nowMs)
            OperationOutcome.completed(
                VoiceTurnResult(
                    turnState = resolution.turnState,
                    transcript = transcript,
                    parsedIntent = parsed,
                    speechState = SpeechMessageState.CANCELLED,
                    ttsOutcome = null,
                    contextWasExpired = resolution.contextWasExpired,
                ),
            )
        } else if (parsed.intentType == DialogueIntentType.UNKNOWN_INTENT || resolution.responseText.isBlank()) {
            val status = if (resolution.contextWasExpired) "EXPIRED_CONTEXT" else "UNKNOWN_INTENT"
            publishDialogueStatus(request, resolution, status, nowMs)
            OperationOutcome.completed(
                VoiceTurnResult(resolution.turnState, transcript, parsed, null, null, resolution.contextWasExpired),
            )
        } else {
            dispatchDialogueSpeechAndTts(request, transcript, parsed, resolution, nowMs)
        }
    }

    private fun publishDialogueStatus(
        request: VoiceTurnRequest,
        resolution: DialogueResolutionResult,
        status: String,
        nowMs: Long,
    ) {
        publishVoiceEvent(
            VoiceEventSpec(
                sessionId = request.sessionId,
                correlationId = request.conversationId,
                eventType = EVENT_TYPE_DIALOGUE_TURN,
                status = status,
                captureTimeMs = nowMs,
                nowMs = nowMs,
                validity = resolution.turnState.turnValidity,
                payload = resolution.turnState,
            ),
        )
    }

    private fun dispatchDialogueSpeechAndTts(
        request: VoiceTurnRequest,
        transcript: AsrTranscriptionResult,
        parsed: com.wameed.vision.core.contracts.voice.ParsedVoiceIntent,
        resolution: DialogueResolutionResult,
        nowMs: Long,
    ): OperationOutcome<VoiceTurnResult> {
        val directive = SpeechDirective(
            messageId = idGenerator.nextOperationId(),
            correlationId = request.conversationId,
            priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            interruptible = true,
            deduplicationKey = "voice:${request.conversationId}:${resolution.turnState.turnId}",
            textPayload = resolution.responseText,
            createdAtMonotonicMs = nowMs,
            validUntilMonotonicMs = nowMs + SPEECH_VALIDITY_WINDOW_MS,
        )
        val preSubmitStates = collaborators.speechPolicy.messageStates().value
        pendingQueuedDialogue.keys.removeIf { preSubmitStates[it] in TERMINAL_SPEECH_STATES }
        pendingQueuedDialogue[directive.messageId] = request.sessionId
        val submitRes = collaborators.speechPolicy.submit(directive)
        val speechState = (submitRes as? AppResult.Success)?.value
        if (speechState != SpeechMessageState.QUEUED) {
            pendingQueuedDialogue.remove(directive.messageId)
        }
        var ttsOutcome: TtsPlaybackOutcome? = null

        if (speechState == SpeechMessageState.STARTED) {
            ttsOutcome = invokeTtsSafely(directive, request.sessionId, nowMs)
        }

        val turnStatus = when {
            resolution.contextWasExpired -> "EXPIRED_CONTEXT"
            resolution.requiresClarification -> "CLARIFICATION_REQUESTED"
            speechState == SpeechMessageState.INTERRUPTED || ttsOutcome?.interrupted == true -> "INTERRUPTED"
            else -> "RESPONDED"
        }
        publishVoiceEvent(
            VoiceEventSpec(
                sessionId = request.sessionId,
                correlationId = request.conversationId,
                eventType = EVENT_TYPE_DIALOGUE_TURN,
                status = turnStatus,
                captureTimeMs = nowMs,
                nowMs = nowMs,
                validity = resolution.turnState.turnValidity,
                payload = resolution.turnState,
            ),
        )

        val result = VoiceTurnResult(
            turnState = resolution.turnState,
            transcript = transcript,
            parsedIntent = parsed,
            speechState = collaborators.speechPolicy.messageStates().value[directive.messageId] ?: speechState,
            ttsOutcome = ttsOutcome,
            contextWasExpired = resolution.contextWasExpired,
        )
        val ttsFailure = ttsOutcome?.failureError
        return if (ttsFailure != null) {
            OperationOutcome.partial(result, ttsFailure)
        } else {
            OperationOutcome.completed(result)
        }
    }

    /**
     * Isolates [TtsEnginePort] failures so upstream safety evaluations are never canceled (`P2-INT-011`).
     */
    private fun invokeTtsSafely(
        directive: SpeechDirective,
        sessionId: SessionId,
        nowMs: Long,
    ): TtsPlaybackOutcome {
        val outcome = resolvedPlaybackCoordinator.speakIfEligible(directive)
        val statusToken = when {
            outcome.failureError != null -> "FAILED"
            outcome.interrupted -> "INTERRUPTED"
            outcome.spoken && outcome.availabilityState.name.startsWith("DEGRADED") -> "DEGRADED_FALLBACK"
            outcome.spoken -> "SPOKEN"
            else -> "UNAVAILABLE"
        }
        publishVoiceEvent(
            VoiceEventSpec(
                sessionId = sessionId,
                correlationId = directive.correlationId,
                eventType = EVENT_TYPE_TTS_STATUS,
                status = statusToken,
                captureTimeMs = nowMs,
                nowMs = nowMs,
                validity = null,
                payload = outcome,
                errorMetadata = outcome.failureError,
            ),
        )
        return outcome
    }

    private fun <T : com.wameed.vision.core.contracts.ContractPayload> publishVoiceEvent(spec: VoiceEventSpec<T>) {
        val router = collaborators.eventRouter ?: return
        router.publish(
            EventEnvelope(
                eventId = idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = spec.eventType,
                producer = PRODUCER_ID,
                sessionId = spec.sessionId,
                correlationId = spec.correlationId,
                captureTimeMonotonicMs = spec.captureTimeMs,
                producedAtMonotonicMs = spec.nowMs,
                producedAtWallClockMs = clock.wallClockMillis(),
                sourceSequence = sequenceCounter.incrementAndGet(),
                coordinateFrame = CoordinateFrame.UNKNOWN,
                validity = spec.validity,
                status = spec.status,
                payload = spec.payload,
                errorMetadata = spec.errorMetadata,
            ),
        )
    }

    private fun voiceError(
        code: String,
        category: ErrorCategory,
        nowMs: Long,
        message: String,
    ): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = true,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.DEGRADE,
        source = PRODUCER_ID,
        occurredAtMonotonicMs = nowMs,
        diagnosticMessage = message,
    )

    companion object {
        const val PRODUCER_ID = "features.voice.pipeline"
        const val EVENT_TYPE_UTTERANCE = "voice.utterance.recognized"
        const val EVENT_TYPE_DIALOGUE_TURN = "voice.dialogue.turn.completed"
        const val EVENT_TYPE_TTS_STATUS = "voice.tts.status.changed"
        private const val SPEECH_VALIDITY_WINDOW_MS = 10_000L
        private val TERMINAL_SPEECH_STATES = setOf(
            SpeechMessageState.CANCELLED,
            SpeechMessageState.EXPIRED,
            SpeechMessageState.COMPLETED,
            SpeechMessageState.INTERRUPTED,
        )
    }
}
