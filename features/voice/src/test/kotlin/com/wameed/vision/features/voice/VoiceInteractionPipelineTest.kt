package com.wameed.vision.features.voice

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceReference
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.platform.AudioCaptureGateway
import com.wameed.vision.core.contracts.platform.AudioCaptureState
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.ActivationMode
import com.wameed.vision.core.contracts.voice.AsrEnginePort
import com.wameed.vision.core.contracts.voice.AsrTranscriptionResult
import com.wameed.vision.core.contracts.voice.AudioChunkInput
import com.wameed.vision.core.contracts.voice.DialogueIntentType
import com.wameed.vision.core.contracts.voice.SpeechLanguageTag
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import com.wameed.vision.core.contracts.voice.VadEnginePort
import com.wameed.vision.core.contracts.voice.VadSegment
import com.wameed.vision.core.contracts.voice.VoiceTurnRequest
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultEventRouter
import com.wameed.vision.core.coordination.PrioritySpeechPolicyDispatcher
import com.wameed.vision.core.domain.SafetyDecisionRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceInteractionPipelineTest {

    @Test
    fun `SC-11 and AT-07 multi-turn multilingual dialogue resolves pronouns corrections code-switch and expires TTL`() {
        val h = createHarness()
        val convId = CorrelationId("conv-1")

        // Turn 1: Egyptian Arabic
        val t1 = h.pipeline.handleVoiceTurn(h.turnRequest(convId, "فين المفاتيح؟")).value!!
        assertEquals(DialogueIntentType.FIND_PERSONAL_OBJECT, t1.parsedIntent?.intentType)
        assertEquals("keys", t1.turnState.referencedTargetLabel)
        assertEquals(SpeechLanguageTag.EGYPTIAN_ARABIC, t1.parsedIntent?.language)
        assertEquals(ConfidenceEvidenceType.ASR_TRANSCRIPT, t1.transcript?.confidence?.evidenceType)
        assertEquals(ConfidenceEvidenceType.INTENT_CLASSIFICATION, t1.parsedIntent?.intentConfidence?.evidenceType)

        // Turn 2: Follow-up pronoun
        h.clock.advanceBy(1_000L)
        val t2 = h.pipeline.handleVoiceTurn(h.turnRequest(convId, "طب هي كانت فين آخر مرة؟")).value!!
        assertEquals("keys", t2.turnState.referencedTargetLabel)
        assertEquals(2, t2.turnState.turnCount)

        // Turn 3: Correction / Negation
        h.clock.advanceBy(1_000L)
        val t3 = h.pipeline.handleVoiceTurn(h.turnRequest(convId, "لا قصدي المحفظة")).value!!
        assertEquals("wallet", t3.turnState.referencedTargetLabel)

        // Turn 4: Code-switch Arabic + English
        h.clock.advanceBy(1_000L)
        val t4 = h.pipeline.handleVoiceTurn(h.turnRequest(convId, "فين الـ laptop بتاعي")).value!!
        assertEquals(SpeechLanguageTag.CODE_SWITCH_AR_EN, t4.parsedIntent?.language)
        assertEquals("laptop", t4.turnState.referencedTargetLabel)

        // MSA & English quick checks
        val msa = h.parser.parse(asrResult(h, "ماذا أمامي"))
        assertEquals(DialogueIntentType.DESCRIBE_ENVIRONMENT, msa.intentType)
        val en = h.parser.parse(asrResult(h, "read this"))
        assertEquals(DialogueIntentType.READ_TEXT_OCR, en.intentType)

        // Turn 5: Context expires after TTL -> never leaks laptop as current
        h.clock.advanceBy(MultiTurnDialogueStateMachine.DEFAULT_CONTEXT_TTL_MS + 500L)
        val expiredTurn = h.pipeline.handleVoiceTurn(h.turnRequest(convId, "where is it?")).value!!
        assertTrue(expiredTurn.contextWasExpired)
        assertTrue(expiredTurn.parsedIntent?.intentType == DialogueIntentType.FOLLOW_UP_PRONOUN_QUERY)
        assertEquals(true, expiredTurn.turnState.turnValidity.freshness == Freshness.STALE)
        assertNull(expiredTurn.turnState.referencedTargetLabel)
    }

    @Test
    fun `AT-07 noise gibberish and low ASR confidence reject cleanly without false activation`() {
        val h = createHarness()
        val convId = CorrelationId("conv-noise")

        val noiseTurn = h.pipeline.handleVoiceTurn(h.turnRequest(convId, "hmm static noise")).value!!
        assertEquals(DialogueIntentType.UNKNOWN_INTENT, noiseTurn.parsedIntent?.intentType)
        assertNull(noiseTurn.ttsOutcome)

        val lowConfidenceIntent = h.parser.parse(asrResult(h, "find my keys", confidence = 0.20))
        assertEquals(DialogueIntentType.UNKNOWN_INTENT, lowConfidenceIntent.intentType)
        assertFalse(lowConfidenceIntent.requiresClarification)
    }

    @Test
    fun `FR-042 user barge-in cancels normal dialogue without cancelling critical safety alert`() {
        val h = createHarness()
        val safetyAlert = SpeechDirective(
            messageId = OperationId("saf-alert"),
            correlationId = CorrelationId("saf-1"),
            priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            interruptible = false,
            deduplicationKey = "stairs-1",
            textPayload = "Stairs ahead.",
            createdAtMonotonicMs = 1_000L,
            validUntilMonotonicMs = 5_000L,
        )
        h.speechPolicy.submit(safetyAlert)
        h.pipeline.interruptByUser("USER_STOP_COMMAND")
        assertEquals("USER_STOP_COMMAND", h.tts.lastStoppedReason)
        assertEquals(SpeechMessageState.STARTED, h.speechPolicy.messageStates().value[safetyAlert.messageId])
        h.speechPolicy.markActiveCompleted()

        // Explicit user stop spoken turn
        val convId = CorrelationId("conv-stop")
        val stopTurn = h.pipeline.handleVoiceTurn(h.turnRequest(convId, "اسكت")).value!!
        assertEquals(DialogueIntentType.STOP_SPEAKING, stopTurn.parsedIntent?.intentType)
        assertEquals(SpeechMessageState.CANCELLED, stopTurn.speechState)
    }

    @Test
    fun `P2-INT-005 microphone permission revocation during dialogue aborts cleanly with PERMISSION_ERROR`() {
        val h = createHarness(revokePermissionAfterAsr = true)
        val outcome = h.pipeline.handleVoiceTurn(h.turnRequest(CorrelationId("conv-perm"), "فين المفاتيح؟"))
        assertEquals(ExecutionStatus.FAILED, outcome.executionStatus)
        assertEquals(ErrorCategory.PERMISSION_ERROR, outcome.error?.category)
        assertEquals("MICROPHONE_REVOKED_DURING_DIALOGUE", outcome.error?.errorCode)
    }

    @Test
    fun `P2-INT-011 TTS failure is isolated and never alters safety supervisor decision`() {
        val h = createHarness(ttsAvailability = TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE)
        val contextStore = DefaultContextStore(h.clock).also { it.startSession(h.sessionId) }
        val safetyRecord = SafetyDecisionRecord(
            decisionState = SafetyDecisionState.HAZARD_DETECTED,
            severity = HazardSeverity.CRITICAL,
            evidenceRefs = listOf(EvidenceReference(EventId("ev-1"), "safety", 1_000L)),
            reasonCodes = listOf("DROP_OFF_EDGE"),
            validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 1_000L, 5_000L),
            validUntilMonotonicMs = 5_000L,
        )
        contextStore.recordSafetyDecision(h.sessionId, "safety", 1L, safetyRecord)

        val outcome = h.pipeline.handleVoiceTurn(h.turnRequest(CorrelationId("conv-tts"), "what is in front of me"))
        assertEquals(ExecutionStatus.PARTIAL, outcome.executionStatus)
        assertEquals(
            TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE,
            outcome.value?.ttsOutcome?.availabilityState,
        )
        assertFalse(outcome.value?.ttsOutcome?.spoken ?: true)
        assertEquals("TTS_EGYPTIAN_OFFLINE_VOICE_UNAVAILABLE", outcome.error?.errorCode)
        assertEquals(SafetyDecisionState.HAZARD_DETECTED, contextStore.currentSafetyDecision().decisionState)
        assertEquals(HazardSeverity.CRITICAL, contextStore.currentSafetyDecision().severity)
    }

    private fun asrResult(
        h: TestHarness,
        text: String,
        confidence: Double = 0.88,
    ): AsrTranscriptionResult = AsrTranscriptionResult(
        utteranceId = h.ids.nextOperationId(),
        sessionId = h.sessionId,
        rawTranscript = text,
        detectedLanguage = SpeechLanguageTag.UNKNOWN_LANGUAGE,
        confidence = DomainConfidence(ConfidenceEvidenceType.ASR_TRANSCRIPT, confidence),
        isCommandConstrained = true,
        isDegradedFallback = false,
        capturedAtMonotonicMs = h.clock.monotonicMillis(),
        validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, h.clock.monotonicMillis(), 5_000L),
    )

    private fun createHarness(
        ttsAvailability: TtsAvailabilityState = TtsAvailabilityState.READY_VERIFIED_OFFLINE,
        revokePermissionAfterAsr: Boolean = false,
    ): TestHarness {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("vp")
        val sessionId = ids.nextSessionId()
        val audio = FakeAudioGateway(sessionId)
        val parser = RuleBasedMultilingualIntentParser()
        val dialogue = MultiTurnDialogueStateMachine(clock, ids)
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
        val tts = FakeTtsEngine(clock, ttsAvailability)
        val asr = object : AsrEnginePort {
            override fun transcribe(segment: VadSegment): AppResult<AsrTranscriptionResult> {
                if (revokePermissionAfterAsr) audio.onPermissionRevoked()
                return AppResult.Success(
                    AsrTranscriptionResult(
                        utteranceId = ids.nextOperationId(),
                        sessionId = segment.sessionId,
                        rawTranscript = segment.audioHintTranscript.orEmpty(),
                        detectedLanguage = SpeechLanguageTag.UNKNOWN_LANGUAGE,
                        confidence = DomainConfidence(ConfidenceEvidenceType.ASR_TRANSCRIPT, 0.90),
                        isCommandConstrained = true,
                        isDegradedFallback = false,
                        capturedAtMonotonicMs = segment.startMonotonicMs,
                        validity = EvidenceValidity(
                            Freshness.FRESH,
                            EvidenceCompleteness.COMPLETE,
                            segment.startMonotonicMs,
                            segment.endMonotonicMs + 5_000L,
                        ),
                    ),
                )
            }
        }
        val vad = object : VadEnginePort {
            override fun detectSpeech(
                audioChunk: AudioChunkInput,
                captureTimeMonotonicMs: Long,
            ): AppResult<VadSegment?> = AppResult.Success(
                VadSegment(
                    ids.nextOperationId(),
                    audioChunk.sessionId,
                    captureTimeMonotonicMs,
                    captureTimeMonotonicMs + audioChunk.durationMs,
                    0.9f,
                    false,
                    audioChunk.activationMode,
                    audioChunk.transcriptSeedHint,
                ),
            )
        }
        val pipeline = VoiceInteractionPipeline(
            clock = clock,
            idGenerator = ids,
            engines = VoicePipelineEngines(audio, vad, asr, tts),
            collaborators = VoicePipelineCollaborators(parser, dialogue, speechPolicy, router),
        )
        return TestHarness(clock, ids, sessionId, parser, speechPolicy, tts, pipeline)
    }

    private fun TestHarness.turnRequest(convId: CorrelationId, hint: String): VoiceTurnRequest = VoiceTurnRequest(
        sessionId = sessionId,
        conversationId = convId,
        activationMode = ActivationMode.PUSH_TO_TALK,
        audioChunk = AudioChunkInput(
            chunkId = "chk-${ids.nextOperationId().value}",
            sessionId = sessionId,
            activationMode = ActivationMode.PUSH_TO_TALK,
            captureTimeMonotonicMs = clock.monotonicMillis(),
            durationMs = 400L,
            rmsEnergy = 0.25f,
            transcriptSeedHint = hint,
        ),
    )

    private data class TestHarness(
        val clock: FakeClock,
        val ids: DeterministicIdGenerator,
        val sessionId: SessionId,
        val parser: RuleBasedMultilingualIntentParser,
        val speechPolicy: PrioritySpeechPolicyDispatcher,
        val tts: FakeTtsEngine,
        val pipeline: VoiceInteractionPipeline,
    )

    private class FakeAudioGateway(private val sessionId: SessionId) : AudioCaptureGateway {
        private var permitted = true
        private val state = MutableStateFlow(AudioCaptureState.IDLE)
        override val captureState: StateFlow<AudioCaptureState> = state.asStateFlow()
        override fun hasRecordPermission(): Boolean = permitted
        override fun startCapture(userInitiated: Boolean): AppResult<SessionId> {
            state.value = AudioCaptureState.CAPTURING
            return AppResult.Success(sessionId)
        }

        override fun stopCapture(reason: String): AppResult<Unit> {
            state.value = AudioCaptureState.IDLE
            return AppResult.Success(Unit)
        }

        override fun onPermissionRevoked() {
            permitted = false
            state.value = AudioCaptureState.PERMISSION_DENIED
        }

        override fun onSystemInterrupted(reason: String) {
            state.value = AudioCaptureState.INTERRUPTED
        }
    }

    private class FakeTtsEngine(
        private val clock: FakeClock,
        availability: TtsAvailabilityState,
    ) : TtsEnginePort {
        override val availabilityState: StateFlow<TtsAvailabilityState> = MutableStateFlow(availability).asStateFlow()
        var lastStoppedReason: String? = null
            private set

        override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> {
            val state = availabilityState.value
            return if (state == TtsAvailabilityState.READY_VERIFIED_OFFLINE) {
                AppResult.Success(TtsPlaybackOutcome(directive.messageId, state, spoken = true, interrupted = false))
            } else {
                AppResult.Failure(
                    DomainError(
                        errorCode = "TTS_EGYPTIAN_OFFLINE_VOICE_UNAVAILABLE",
                        category = ErrorCategory.RESOURCE_ERROR,
                        recoverable = true,
                        retryable = false,
                        recommendedRecovery = RecoveryMechanism.DEGRADE,
                        operationId = directive.messageId,
                        source = "FakeTtsEngine",
                        occurredAtMonotonicMs = clock.monotonicMillis(),
                        diagnosticMessage = "Offline Egyptian voice unavailable",
                    ),
                )
            }
        }

        override fun stopImmediately(reason: String) {
            lastStoppedReason = reason
        }
    }
}
