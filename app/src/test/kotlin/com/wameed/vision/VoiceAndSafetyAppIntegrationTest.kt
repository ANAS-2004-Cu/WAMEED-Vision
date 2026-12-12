package com.wameed.vision

import android.Manifest
import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.adapters.airuntime.CpuReferenceRuntimeAdapter
import com.wameed.vision.adapters.airuntime.LiteRtObjectDetectorAdapter
import com.wameed.vision.adapters.airuntime.MlKitOfflineFaceDetectorAdapter
import com.wameed.vision.adapters.airuntime.MlKitOfflineOcrAdapter
import com.wameed.vision.core.application.VoiceInteractionOrchestrator
import com.wameed.vision.core.application.VoiceTurnCommand
import com.wameed.vision.core.application.VoiceTurnOutcomeSummary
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
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.NormalizedBoundingBox
import com.wameed.vision.core.contracts.perception.PerceptionBatchResult
import com.wameed.vision.core.contracts.platform.AudioCaptureGateway
import com.wameed.vision.core.contracts.platform.AudioCaptureState
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.ActivationMode
import com.wameed.vision.core.contracts.voice.AudioChunkInput
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import com.wameed.vision.core.contracts.voice.VoiceTurnRequest
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultEventRouter
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import com.wameed.vision.core.coordination.PrioritySpeechPolicyDispatcher
import com.wameed.vision.core.domain.SafetyDecisionRecord
import com.wameed.vision.features.spatialsafety.DefaultSafetySupervisor
import com.wameed.vision.features.spatialsafety.DefaultSpatialReasoningService
import com.wameed.vision.features.voice.MultiTurnDialogueStateMachine
import com.wameed.vision.features.voice.RuleBasedMultilingualIntentParser
import com.wameed.vision.features.voice.VoiceInteractionPipeline
import com.wameed.vision.features.voice.VoicePipelineCollaborators
import com.wameed.vision.features.voice.VoicePipelineEngines
import com.wameed.vision.presentation.DetectedBoxUiModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = WameedApplication::class)
class VoiceAndSafetyAppIntegrationTest {

    @Test
    fun `P2-INT-011 app voice orchestrator isolates unavailable Egyptian offline TTS without touching safety`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("appv")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
        val scheduler = DefaultResourceScheduler(clock)
        val taskCoordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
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
        assertNull(speechPolicy.activeDirective().value)
        assertEquals(0, scheduler.activeTaskCount())
    }

    @Test
    fun `normal voice interaction succeeds repeatedly after critical safety alert and failed tts`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("vsl")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
        val scheduler = DefaultResourceScheduler(clock)
        val taskCoordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = store,
            bufferLeaseManager = DefaultBufferLeaseManager(4, clock, ids),
        )
        val recordingTts = RecordingTtsEngine(clock)
        val harness = IntegrationHarness(
            app, clock, ids, sessionId, store, speechPolicy, router, taskCoordinator, recordingTts,
        )
        val bridge = createTestBridge(harness)
        val orchestrator = createVoiceOrchestratorWithEngine(harness)

        // 1) Active critical safety alert runs through SafetySupervisor + LivePipelineRuntimeBridge (TTS succeeds)
        emitPersonHazardAndAssertActive(harness, seq = 1L)
        bridge.maybeSpeakSafetyDirective()
        assertEquals(1, recordingTts.spokenTexts.size)
        assertNull(speechPolicy.activeDirective().value)

        // 2) Failed TTS during critical safety alert must STILL release SpeechPolicy active directive
        clock.advanceBy(3_000L)
        recordingTts.setAvailability(TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE)
        emitPersonHazardAndAssertActive(harness, seq = 2L)
        bridge.maybeSpeakSafetyDirective()
        assertNull(speechPolicy.activeDirective().value)

        // 3) Re-enable TTS and run 5 sequential voice turns -> none are blocked by stuck alert or leaked tasks
        recordingTts.setAvailability(TtsAvailabilityState.READY_VERIFIED_OFFLINE)
        for (turn in 1..5) {
            clock.advanceBy(500L)
            val voiceRes = orchestrator.processVoiceTurn(
                VoiceTurnCommand(
                    sessionId = sessionId,
                    conversationId = CorrelationId("conv-after"),
                    chunkId = "chk-$turn",
                    captureTimeMonotonicMs = clock.monotonicMillis(),
                    durationMs = 400L,
                    userInitiated = true,
                    transcriptSeedHint = "فين المفاتيح؟",
                ),
            )
            assertEquals(ExecutionStatus.COMPLETED, voiceRes.executionStatus)
            assertTrue(voiceRes.value?.spoken == true)
        }
        assertEquals(6, recordingTts.spokenTexts.size)
        assertNull(speechPolicy.activeDirective().value)
        assertEquals(0, scheduler.activeTaskCount())
    }

    @Test
    fun `maybeSpeakSafetyDirective does not clear active directive owned by another component`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("own")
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
        val tts = RecordingTtsEngine(clock)
        val bridge = createTestBridge(
            IntegrationHarness(app, clock, ids, sessionId, store, speechPolicy, router, taskCoordinator, tts),
        )

        val dialogue = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("conv-other"),
            priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            interruptible = true,
            deduplicationKey = "other-component-dialogue",
            textPayload = "Active dialogue in progress",
            createdAtMonotonicMs = 1_000L,
            validUntilMonotonicMs = 5_000L,
        )
        assertEquals(SpeechMessageState.STARTED, (speechPolicy.submit(dialogue) as AppResult.Success).value)

        bridge.maybeSpeakSafetyDirective()

        assertEquals(dialogue.messageId, speechPolicy.activeDirective().value?.messageId)
        assertEquals(SpeechMessageState.STARTED, speechPolicy.messageStates().value[dialogue.messageId])
        assertTrue(tts.spokenTexts.isEmpty())
    }

    @Test
    fun `queued USER_COMMAND_DIALOGUE promotes after CRITICAL_SAFETY_ALERT, speaks, and completes cleanly`() {
        val alertInTtsLatch = CountDownLatch(1)
        val releaseAlertLatch = CountDownLatch(1)
        val dialogueDeliveredLatch = CountDownLatch(1)
        val h = newTestHarness("qpromo", grantMic = true)
        (h.tts as RecordingTtsEngine).apply {
            pauseOnPriority = SpeechPriorityClass.CRITICAL_SAFETY_ALERT
            onPausedInSpeak = alertInTtsLatch
            releasePauseLatch = releaseAlertLatch
        }
        val bgWorker = Executors.newSingleThreadExecutor()
        val promotionBg = Executors.newSingleThreadExecutor()
        try {
            val countingExecutor = Executor { runnable ->
                promotionBg.execute {
                    runnable.run()
                    dialogueDeliveredLatch.countDown()
                }
            }
            val bridge = createTestBridge(h)
            val orchestrator = createVoiceOrchestratorWithEngine(h, countingExecutor)

            emitPersonHazardAndAssertActive(h, seq = 1L)
            val alertId = h.speechPolicy.activeDirective().value!!.messageId
            val alertFuture = bgWorker.submit { bridge.maybeSpeakSafetyDirective() }
            assertTrue(alertInTtsLatch.await(2L, TimeUnit.SECONDS))

            val voiceOutcome = orchestrator.processVoiceTurn(
                VoiceTurnCommand(h.sessionId, CorrelationId("conv-q"), "chk-q", 1_000L, 400L, true, "فين المفاتيح؟"),
            )
            assertEquals(ExecutionStatus.COMPLETED, voiceOutcome.executionStatus)
            assertFalse(voiceOutcome.value?.spoken ?: true)
            val dialogueId = h.speechPolicy.messageStates().value.entries
                .first { it.key != alertId && it.value == SpeechMessageState.QUEUED }
                .key

            releaseAlertLatch.countDown()
            alertFuture.get(2L, TimeUnit.SECONDS)
            assertTrue(dialogueDeliveredLatch.await(2L, TimeUnit.SECONDS))

            assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[alertId])
            assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[dialogueId])
            assertTrue(h.tts.spokenDirectives.any { it.messageId == dialogueId })
            assertNull(h.speechPolicy.activeDirective().value)
        } finally {
            bgWorker.shutdownNow()
            promotionBg.shutdownNow()
        }
    }

    @Test
    fun `maybeSpeakSafetyDirective handles TTS exception and cooldown skip cleanly`() {
        val h = newTestHarness("saf-exc")
        val tts = h.tts as RecordingTtsEngine
        val bridge = createTestBridge(h)

        tts.throwOnSpeak = true
        emitPersonHazardAndAssertActive(h, seq = 1L)
        val thrownAlertId = h.speechPolicy.activeDirective().value!!.messageId
        bridge.maybeSpeakSafetyDirective()
        assertNull(h.speechPolicy.activeDirective().value)
        assertEquals(SpeechMessageState.CANCELLED, h.speechPolicy.messageStates().value[thrownAlertId])

        tts.throwOnSpeak = false
        h.clock.advanceBy(3_000L)
        emitPersonHazardAndAssertActive(h, seq = 2L)
        val spokenAlert = h.speechPolicy.activeDirective().value!!
        bridge.maybeSpeakSafetyDirective()
        assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[spokenAlert.messageId])

        h.clock.advanceBy(500L) // within 2500ms SPEECH_COOLDOWN_MS
        val dupId = h.ids.nextOperationId()
        val dup = spokenAlert.copy(
            messageId = dupId,
            escalationRank = spokenAlert.escalationRank + 1,
            createdAtMonotonicMs = h.clock.monotonicMillis(),
            validUntilMonotonicMs = h.clock.monotonicMillis() + 5_000L,
        )
        assertEquals(
            SpeechMessageState.STARTED,
            (h.speechPolicy.interruptActiveForCriticalAlert(dup) as AppResult.Success).value,
        )
        val spokenBefore = tts.spokenTexts.size
        bridge.maybeSpeakSafetyDirective()
        assertEquals(spokenBefore, tts.spokenTexts.size)
        assertEquals(SpeechMessageState.CANCELLED, h.speechPolicy.messageStates().value[dupId])
        assertNull(h.speechPolicy.activeDirective().value)
    }

    @Test
    fun `maybeSpeakSafetyDirective cancels active safety directive on NO_HAZARD transition`() {
        val h = newTestHarness("saf-clear")
        val tts = h.tts as RecordingTtsEngine
        val bridge = createTestBridge(h)
        val clearNow = h.clock.monotonicMillis()

        val staleAlert = SpeechDirective(
            messageId = h.ids.nextOperationId(),
            correlationId = CorrelationId("saf-nohaz"),
            priorityClass = SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE,
            interruptible = true,
            deduplicationKey = "nohaz-key",
            textPayload = "Old caution",
            createdAtMonotonicMs = clearNow,
            validUntilMonotonicMs = clearNow + 5_000L,
        )
        assertEquals(SpeechMessageState.STARTED, (h.speechPolicy.submit(staleAlert) as AppResult.Success).value)
        val clearValidity = EvidenceValidity(
            Freshness.FRESH,
            EvidenceCompleteness.COMPLETE,
            clearNow,
            clearNow + 5_000L,
        )
        h.store.recordSafetyDecision(
            sessionId = h.sessionId,
            sourceId = "SafetySupervisor",
            sourceSequence = 1L,
            record = SafetyDecisionRecord(
                decisionState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
                severity = null,
                evidenceRefs = listOf(EvidenceReference(EventId("saf-clear"), "SafetySupervisor", clearNow)),
                reasonCodes = listOf("NO_HAZARD_IN_FRAME"),
                validity = clearValidity,
                validUntilMonotonicMs = clearNow + 5_000L,
            ),
        )
        bridge.maybeSpeakSafetyDirective()
        assertTrue(tts.spokenTexts.isEmpty())
        assertEquals(SpeechMessageState.CANCELLED, h.speechPolicy.messageStates().value[staleAlert.messageId])
        assertNull(h.speechPolicy.activeDirective().value)
    }

    @Test
    fun `announceFaceIfCooldownElapsed uses AMBIENT_DESCRIPTION and expires queued duplicates`() {
        val h = newTestHarness("face-amb")
        val tts = h.tts as RecordingTtsEngine
        val bridge = createTestBridge(h)
        val faceBox = registeredFaceBox("Omar")

        bridge.announceFaceIfCooldownElapsed(faceBox)
        val spokenFace = tts.spokenDirectives.single()
        assertEquals(SpeechPriorityClass.AMBIENT_DESCRIPTION, spokenFace.priorityClass)
        assertTrue(spokenFace.interruptible)
        assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[spokenFace.messageId])
        assertNull(h.speechPolicy.activeDirective().value)

        bridge.announceFaceIfCooldownElapsed(faceBox)
        assertEquals(1, tts.spokenDirectives.size)

        h.clock.advanceBy(6_000L)
        val activeDlg = SpeechDirective(
            messageId = h.ids.nextOperationId(),
            correlationId = CorrelationId("dlg-active"),
            priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            interruptible = true,
            deduplicationKey = "dlg-active-key",
            textPayload = "User dialogue",
            createdAtMonotonicMs = h.clock.monotonicMillis(),
            validUntilMonotonicMs = h.clock.monotonicMillis() + 10_000L,
        )
        assertEquals(SpeechMessageState.STARTED, (h.speechPolicy.submit(activeDlg) as AppResult.Success).value)
        bridge.announceFaceIfCooldownElapsed(faceBox)
        bridge.announceFaceIfCooldownElapsed(faceBox)
        val queuedFaces = h.speechPolicy.messageStates().value.filter { it.value == SpeechMessageState.QUEUED }
        assertEquals(0, queuedFaces.size)

        h.clock.advanceBy(5_000L)
        assertTrue(h.speechPolicy.completeIfActive(activeDlg.messageId))
        assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[activeDlg.messageId])
        bridge.visibleRegisteredFaces.clear()
        bridge.announceFaceIfCooldownElapsed(faceBox)
        assertEquals(2, tts.spokenDirectives.size)
        assertNull(h.speechPolicy.activeDirective().value)
    }

    @Test
    fun `announceFaceIfCooldownElapsed is preempted by CRITICAL_SAFETY_ALERT without clearing alert`() {
        val h = newTestHarness("face-pre")
        val tts = h.tts as RecordingTtsEngine
        val faceBox = registeredFaceBox("Omar")
        val faceInTts = CountDownLatch(1)
        val releaseFace = CountDownLatch(1)
        val faceFinished = CountDownLatch(1)
        tts.pauseOnPriority = SpeechPriorityClass.AMBIENT_DESCRIPTION
        tts.onPausedInSpeak = faceInTts
        tts.releasePauseLatch = releaseFace
        val promoBg = Executors.newSingleThreadExecutor()
        try {
            val asyncBridge = createTestBridge(
                h,
                Executor { runnable ->
                    promoBg.execute {
                        runnable.run()
                        faceFinished.countDown()
                    }
                },
            )
            asyncBridge.announceFaceIfCooldownElapsed(faceBox)
            assertTrue(faceInTts.await(2L, TimeUnit.SECONDS))
            val activeFaceId = h.speechPolicy.activeDirective().value!!.messageId

            emitPersonHazardAndAssertActive(h, seq = 10L)
            val criticalAlertId = h.speechPolicy.activeDirective().value!!.messageId
            assertEquals(SpeechMessageState.INTERRUPTED, h.speechPolicy.messageStates().value[activeFaceId])
            assertEquals(SpeechMessageState.STARTED, h.speechPolicy.messageStates().value[criticalAlertId])

            releaseFace.countDown()
            assertTrue(faceFinished.await(2L, TimeUnit.SECONDS))
            assertEquals(criticalAlertId, h.speechPolicy.activeDirective().value?.messageId)

            tts.pauseOnPriority = null
            asyncBridge.maybeSpeakSafetyDirective()
            assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[criticalAlertId])
            assertNull(h.speechPolicy.activeDirective().value)
        } finally {
            promoBg.shutdownNow()
        }
    }

    private fun newTestHarness(prefix: String, grantMic: Boolean = false): IntegrationHarness {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        if (grantMic) {
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        }
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator(prefix)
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
        return IntegrationHarness(
            app, clock, ids, sessionId, store, speechPolicy, router, taskCoordinator, RecordingTtsEngine(clock),
        )
    }

    private fun registeredFaceBox(name: String): DetectedBoxUiModel = DetectedBoxUiModel(
        label = name,
        confidencePercent = 94,
        leftNormalized = 0.2f,
        topNormalized = 0.2f,
        rightNormalized = 0.5f,
        bottomNormalized = 0.6f,
        directionLabel = "أمامك",
        proximityLabel = "NEAR",
        isCriticalHazard = false,
        approximateDistanceLabel = "قريب",
        isFaceBox = true,
        isRegisteredFace = true,
    )

    private fun emitPersonHazardAndAssertActive(h: IntegrationHarness, seq: Long) {
        val nowMs = h.clock.monotonicMillis()
        val spatial = DefaultSpatialReasoningService(h.clock, h.ids, h.router)
        val supervisor = DefaultSafetySupervisor(h.clock, h.ids, h.store, h.speechPolicy, h.router)
        val assessment = (
            spatial.assess(
                PerceptionBatchResult(
                    sessionId = h.sessionId,
                    bufferId = h.ids.nextBufferId(),
                    sourceSequence = seq,
                    captureTimeMonotonicMs = nowMs,
                    producedAtMonotonicMs = nowMs + 10L,
                    validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, nowMs, nowMs + 5_000L),
                    detections = listOf(
                        DetectedObjectObservation(
                            observationId = "obs-$seq",
                            label = "person",
                            categoryHint = HazardCategoryHint.PERSON,
                            confidence = DomainConfidence(ConfidenceEvidenceType.OBJECT_DETECTION, 0.90),
                            boundingBox = NormalizedBoundingBox(0.3f, 0.1f, 0.7f, 0.95f, CoordinateFrame.IMAGE_FRAME),
                            captureTimeMonotonicMs = nowMs,
                            sourceSequence = seq,
                        ),
                    ),
                    tracks = emptyList(),
                    isDegradedFallback = false,
                ),
                motionSample = null,
            ) as AppResult.Success
            ).value
        assertTrue(supervisor.evaluate(assessment, h.ids.nextCorrelationId()) is AppResult.Success)
        assertTrue(h.speechPolicy.activeDirective().value != null)
    }

    private data class IntegrationHarness(
        val app: WameedApplication,
        val clock: FakeClock,
        val ids: DeterministicIdGenerator,
        val sessionId: SessionId,
        val store: DefaultContextStore,
        val speechPolicy: PrioritySpeechPolicyDispatcher,
        val router: DefaultEventRouter,
        val taskCoordinator: DefaultTaskCoordinator,
        val tts: TtsEnginePort,
    )

    private data class AppVoiceTestDeps(
        val clock: FakeClock,
        val ids: DeterministicIdGenerator,
        val sessionId: SessionId,
        val speechPolicy: PrioritySpeechPolicyDispatcher,
        val router: DefaultEventRouter,
        val taskCoordinator: DefaultTaskCoordinator,
        val tts: TtsEnginePort,
    )

    private fun createVoiceOrchestrator(
        deps: AppVoiceTestDeps,
        promotionExecutor: Executor = Executor { it.run() },
    ): VoiceInteractionOrchestrator {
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
                promotionExecutor = promotionExecutor,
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

    private fun createVoiceOrchestratorWithEngine(
        h: IntegrationHarness,
        promotionExecutor: Executor = Executor { it.run() },
    ): VoiceInteractionOrchestrator =
        createVoiceOrchestrator(
            AppVoiceTestDeps(h.clock, h.ids, h.sessionId, h.speechPolicy, h.router, h.taskCoordinator, h.tts),
            promotionExecutor = promotionExecutor,
        )

    private fun createTestBridge(
        h: IntegrationHarness,
        promotionExecutor: Executor = Executor { it.run() },
    ): LivePipelineRuntimeBridge {
        val liteRt = LiteRtObjectDetectorAdapter(h.app, h.clock, h.ids)
        val ocr = MlKitOfflineOcrAdapter(h.clock, { null })
        val face = MlKitOfflineFaceDetectorAdapter(h.clock, { null })
        val faceHelper = LiveConsentedFaceHelper(h.clock, h.ids, face, h.app.peopleMemoryService, h.app.consentRegistry)
        return LivePipelineRuntimeBridge(
            RuntimeBridgeDeps(
                clock = h.clock,
                idGenerator = h.ids,
                contextStore = h.store,
                speechPolicy = h.speechPolicy,
                sensorGateway = h.app.sensorGateway,
                deviceResourceProfiler = h.app.deviceResourceProfiler,
                liteRtDetector = liteRt,
                cpuFallbackAdapter = CpuReferenceRuntimeAdapter(h.clock, h.ids),
                ocrAdapter = ocr,
                faceHelper = faceHelper,
                ttsEngine = h.tts,
                executionConsole = h.app.executionConsole,
                accessibilityStateHolder = h.app.accessibilityStateHolder,
                promotionExecutor = promotionExecutor,
            ),
        )
    }

    private class RecordingTtsEngine(private val clock: FakeClock) : TtsEnginePort {
        private val state = MutableStateFlow(TtsAvailabilityState.READY_VERIFIED_OFFLINE)
        override val availabilityState: StateFlow<TtsAvailabilityState> = state.asStateFlow()
        val spokenTexts = CopyOnWriteArrayList<String>()
        val spokenDirectives = CopyOnWriteArrayList<SpeechDirective>()
        @Volatile var throwOnSpeak: Boolean = false
        @Volatile var pauseOnPriority: SpeechPriorityClass? = null
        @Volatile var onPausedInSpeak: CountDownLatch? = null
        @Volatile var releasePauseLatch: CountDownLatch? = null

        fun setAvailability(next: TtsAvailabilityState) {
            state.value = next
        }

        override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> {
            if (throwOnSpeak) error("Simulated TTS engine failure")
            if (pauseOnPriority == directive.priorityClass) {
                onPausedInSpeak?.countDown()
                releasePauseLatch?.await(2L, TimeUnit.SECONDS)
            }
            val cur = state.value
            return if (cur == TtsAvailabilityState.READY_VERIFIED_OFFLINE ||
                cur == TtsAvailabilityState.DEGRADED_FALLBACK_VOICE
            ) {
                spokenTexts.add(directive.textPayload)
                spokenDirectives.add(directive)
                AppResult.Success(TtsPlaybackOutcome(directive.messageId, cur, spoken = true, interrupted = false))
            } else {
                AppResult.Failure(
                    DomainError(
                        errorCode = "TTS_EGYPTIAN_OFFLINE_VOICE_UNAVAILABLE",
                        category = ErrorCategory.RESOURCE_ERROR,
                        recoverable = true,
                        retryable = false,
                        recommendedRecovery = RecoveryMechanism.DEGRADE,
                        operationId = directive.messageId,
                        source = "RecordingTtsEngine",
                        occurredAtMonotonicMs = clock.monotonicMillis(),
                        diagnosticMessage = "TTS unavailable",
                    ),
                )
            }
        }

        override fun stopImmediately(reason: String) = Unit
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
