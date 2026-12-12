package com.wameed.vision

import com.wameed.vision.core.application.VoiceInteractionOrchestrator
import com.wameed.vision.core.application.VoiceTurnCommand
import com.wameed.vision.core.application.VoiceTurnOutcomeSummary
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceReference
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.platform.AudioCaptureGateway
import com.wameed.vision.core.contracts.platform.AudioCaptureState
import com.wameed.vision.core.contracts.voice.ActivationMode
import com.wameed.vision.core.contracts.voice.AudioChunkInput
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.VoiceTurnRequest
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultEventRouter
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import com.wameed.vision.core.coordination.PrioritySpeechPolicyDispatcher
import com.wameed.vision.core.domain.SafetyDecisionRecord
import com.wameed.vision.features.voice.MultiTurnDialogueStateMachine
import com.wameed.vision.features.voice.RuleBasedMultilingualIntentParser
import com.wameed.vision.features.voice.VoiceInteractionPipeline
import com.wameed.vision.features.voice.VoicePipelineCollaborators
import com.wameed.vision.features.voice.VoicePipelineEngines
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAndSafetyAppIntegrationTest {

    @Test
    fun `P2-INT-011 app voice orchestrator isolates unavailable Egyptian offline TTS without touching safety`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("appv")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
        val taskCoordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock),
            contextStore = store,
            bufferLeaseManager = DefaultBufferLeaseManager(4, clock, ids),
        )
        val tts = OfflineTtsFallbackAdapter(clock)
        assertEquals(TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE, tts.availabilityState.value)

        store.recordSafetyDecision(
            sessionId = sessionId,
            sourceId = "SafetySupervisor",
            sourceSequence = 1L,
            record = SafetyDecisionRecord(
                decisionState = SafetyDecisionState.HAZARD_DETECTED,
                severity = HazardSeverity.CRITICAL,
                evidenceRefs = listOf(EvidenceReference(EventId("saf-1"), "SafetySupervisor", 1_000L)),
                reasonCodes = listOf("STAIRS_DOWN"),
                validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, 1_000L, 5_000L),
                validUntilMonotonicMs = 5_000L,
            ),
        )

        val orchestrator = createVoiceOrchestrator(
            AppVoiceTestDeps(clock, ids, sessionId, speechPolicy, router, taskCoordinator, tts),
        )
        val outcome = orchestrator.processVoiceTurn(
            VoiceTurnCommand(sessionId, CorrelationId("conv-app"), "chk-1", 1_000L, 500L, true, "فين المفاتيح؟"),
        )

        assertEquals(ExecutionStatus.PARTIAL, outcome.executionStatus)
        assertTrue(outcome.value?.degradedTts == true)
        assertFalse(outcome.value?.spoken ?: true)
        assertEquals(SafetyDecisionState.HAZARD_DETECTED, store.currentSafetyDecision().decisionState)
    }

    private data class AppVoiceTestDeps(
        val clock: FakeClock,
        val ids: DeterministicIdGenerator,
        val sessionId: SessionId,
        val speechPolicy: PrioritySpeechPolicyDispatcher,
        val router: DefaultEventRouter,
        val taskCoordinator: DefaultTaskCoordinator,
        val tts: OfflineTtsFallbackAdapter,
    )

    private fun createVoiceOrchestrator(deps: AppVoiceTestDeps): VoiceInteractionOrchestrator {
        val pipeline = VoiceInteractionPipeline(
            clock = deps.clock,
            idGenerator = deps.ids,
            engines = VoicePipelineEngines(
                audioCaptureGateway = StubAudioGateway(deps.sessionId),
                vadEngine = OfflineReferenceVadAdapter(deps.ids),
                asrEngine = OfflineReferenceAsrAdapter(deps.ids),
                ttsEngine = deps.tts,
            ),
            collaborators = VoicePipelineCollaborators(
                intentParser = RuleBasedMultilingualIntentParser(),
                dialogueStateMachine = MultiTurnDialogueStateMachine(deps.clock, deps.ids),
                speechPolicy = deps.speechPolicy,
                eventRouter = deps.router,
            ),
        )
        return VoiceInteractionOrchestrator(deps.clock, deps.ids, deps.taskCoordinator) { cmd ->
            val res = pipeline.handleVoiceTurn(
                VoiceTurnRequest(
                    sessionId = cmd.sessionId,
                    conversationId = cmd.conversationId,
                    activationMode = ActivationMode.PUSH_TO_TALK,
                    audioChunk = AudioChunkInput(
                        chunkId = cmd.chunkId,
                        sessionId = cmd.sessionId,
                        activationMode = ActivationMode.PUSH_TO_TALK,
                        captureTimeMonotonicMs = cmd.captureTimeMonotonicMs,
                        durationMs = cmd.durationMs,
                        transcriptSeedHint = cmd.transcriptSeedHint,
                    ),
                    userInitiated = cmd.userInitiated,
                    responseDraft = cmd.responseDraft,
                ),
            )
            val summary = res.value?.let {
                VoiceTurnOutcomeSummary(
                    intentName = it.parsedIntent?.intentType?.name ?: "NO_SPEECH",
                    languageName = it.parsedIntent?.language?.name ?: "UNKNOWN_LANGUAGE",
                    resolvedTarget = it.turnState.referencedTargetLabel,
                    spoken = it.ttsOutcome?.spoken == true,
                    degradedTts = it.ttsOutcome?.availabilityState?.name?.startsWith("DEGRADED") == true,
                    clarificationRequired = it.parsedIntent?.requiresClarification == true,
                    contextWasExpired = it.contextWasExpired,
                    responseText = it.turnState.lastSpokenSummary.orEmpty(),
                )
            }
            OperationOutcome(res.executionStatus, summary, res.error)
        }
    }

    private class StubAudioGateway(private val sessionId: SessionId) : AudioCaptureGateway {
        private val state = MutableStateFlow(AudioCaptureState.IDLE)
        override val captureState: StateFlow<AudioCaptureState> = state.asStateFlow()
        override fun hasRecordPermission(): Boolean = true
        override fun startCapture(userInitiated: Boolean): AppResult<SessionId> {
            state.value = AudioCaptureState.CAPTURING
            return AppResult.Success(sessionId)
        }

        override fun stopCapture(reason: String): AppResult<Unit> {
            state.value = AudioCaptureState.IDLE
            return AppResult.Success(Unit)
        }

        override fun onPermissionRevoked() {
            state.value = AudioCaptureState.PERMISSION_DENIED
        }

        override fun onSystemInterrupted(reason: String) {
            state.value = AudioCaptureState.INTERRUPTED
        }
    }
}
