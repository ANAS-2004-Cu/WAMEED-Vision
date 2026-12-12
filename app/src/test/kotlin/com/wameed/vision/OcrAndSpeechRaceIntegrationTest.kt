package com.wameed.vision

import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.adapters.airuntime.CpuReferenceRuntimeAdapter
import com.wameed.vision.adapters.airuntime.LiteRtObjectDetectorAdapter
import com.wameed.vision.adapters.airuntime.MlKitOfflineFaceDetectorAdapter
import com.wameed.vision.adapters.airuntime.MlKitOfflineOcrAdapter
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultEventRouter
import com.wameed.vision.core.coordination.PrioritySpeechPolicyDispatcher
import com.wameed.vision.core.coordination.SerializedSpeechPlaybackCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = WameedApplication::class)
class OcrAndSpeechRaceIntegrationTest {

    @Test
    fun `triggerOnDemandOcr routes speech through SpeechPolicyPort and completes cleanly`() {
        val h = OcrTestHarness("ocr-ok")
        val bridge = h.createBridge()
        var callbackSummary: String? = null

        bridge.triggerOnDemandOcr { callbackSummary = it }

        assertEquals("No legible text observed offline", callbackSummary)
        val spoken = h.tts.spokenDirectives.single()
        assertEquals(SpeechPriorityClass.USER_COMMAND_DIALOGUE, spoken.priorityClass)
        assertTrue(spoken.interruptible)
        assertTrue(spoken.validUntilMonotonicMs != null)
        assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[spoken.messageId])
        assertNull(h.speechPolicy.activeDirective().value)
    }

    @Test
    fun `triggerOnDemandOcr queues behind active CRITICAL_SAFETY_ALERT and is interrupted cleanly by user`() {
        val h = OcrTestHarness("ocr-queue")
        val bg = Executors.newSingleThreadExecutor()
        val ocrPromotedLatch = CountDownLatch(1)
        val countingExec = Executor { runnable ->
            bg.execute {
                runnable.run()
                ocrPromotedLatch.countDown()
            }
        }
        try {
            val bridge = h.createBridge(promotionExecutor = countingExec)
            val alert = SpeechDirective(
                messageId = OperationId("ocr-crit-1"),
                correlationId = CorrelationId("corr-crit"),
                priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
                interruptible = false,
                deduplicationKey = "crit-ocr",
                textPayload = "Hazard ahead",
                createdAtMonotonicMs = 1_000L,
                validUntilMonotonicMs = 10_000L,
            )
            assertEquals(SpeechMessageState.STARTED, (h.speechPolicy.submit(alert) as AppResult.Success).value)

            var summary: String? = null
            bridge.triggerOnDemandOcr { summary = it }
            assertEquals("No legible text observed offline", summary)
            val queuedOcrId = h.speechPolicy.messageStates().value.entries
                .first { it.key != alert.messageId && it.value == SpeechMessageState.QUEUED }
                .key
            assertTrue(h.tts.spokenDirectives.isEmpty())

            // Alert finishes -> queued OCR promotes & speaks on promotionExecutor
            assertTrue(h.speechPolicy.completeIfActive(alert.messageId))
            assertTrue(ocrPromotedLatch.await(2L, TimeUnit.SECONDS))
            assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[queuedOcrId])
            assertEquals(listOf(queuedOcrId), h.tts.spokenDirectives.map { it.messageId })
            assertNull(h.speechPolicy.activeDirective().value)

            // User interruption clears queued OCR without speaking
            h.clock.advanceBy(3_000L)
            val alert2 = alert.copy(messageId = OperationId("ocr-crit-2"), deduplicationKey = "crit-ocr-2")
            assertEquals(SpeechMessageState.STARTED, (h.speechPolicy.submit(alert2) as AppResult.Success).value)
            bridge.triggerOnDemandOcr { }
            val queuedOcr2Id = h.speechPolicy.messageStates().value.entries
                .first { it.value == SpeechMessageState.QUEUED }
                .key
            h.playbackCoordinator.interruptByUser("user_stop")
            assertEquals(SpeechMessageState.CANCELLED, h.speechPolicy.messageStates().value[queuedOcr2Id])
            assertEquals(1, h.tts.spokenDirectives.size)
        } finally {
            bg.shutdownNow()
        }
    }

    @Test
    fun `triggerOnDemandOcr paused before playbackLock cannot enqueue after CRITICAL_SAFETY_ALERT preemption`() {
        val pausedOcrLatch = CountDownLatch(1)
        val releaseOcrLatch = CountDownLatch(1)
        val ocrDoneLatch = CountDownLatch(1)
        val h = OcrTestHarness("ocr-race") { incoming ->
            if (incoming.priorityClass == SpeechPriorityClass.USER_COMMAND_DIALOGUE) {
                pausedOcrLatch.countDown()
                releaseOcrLatch.await(2L, TimeUnit.SECONDS)
            }
        }
        val bg = Executors.newSingleThreadExecutor()
        try {
            val bridge = h.createBridge(
                promotionExecutor = Executor { r ->
                    bg.execute {
                        r.run()
                        ocrDoneLatch.countDown()
                    }
                },
            )
            bridge.triggerOnDemandOcr { }
            assertTrue(pausedOcrLatch.await(2L, TimeUnit.SECONDS))

            val ocrId = h.speechPolicy.activeDirective().value!!.messageId
            val safetyAlert = SpeechDirective(
                messageId = OperationId("ocr-preempt-crit"),
                correlationId = CorrelationId("corr-preempt"),
                priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
                interruptible = false,
                deduplicationKey = "preempt-key",
                textPayload = "Immediate hazard",
                createdAtMonotonicMs = h.clock.monotonicMillis(),
                validUntilMonotonicMs = h.clock.monotonicMillis() + 5_000L,
            )
            assertEquals(
                SpeechMessageState.STARTED,
                (h.speechPolicy.interruptActiveForCriticalAlert(safetyAlert) as AppResult.Success).value,
            )
            assertTrue(h.playbackCoordinator.speakIfEligible(safetyAlert).spoken)

            releaseOcrLatch.countDown()
            assertTrue(ocrDoneLatch.await(2L, TimeUnit.SECONDS))
            assertEquals(listOf(safetyAlert.messageId), h.tts.spokenDirectives.map { it.messageId })
            assertEquals(SpeechMessageState.INTERRUPTED, h.speechPolicy.messageStates().value[ocrId])
            assertEquals(SpeechMessageState.COMPLETED, h.speechPolicy.messageStates().value[safetyAlert.messageId])
            assertNull(h.speechPolicy.activeDirective().value)
        } finally {
            bg.shutdownNow()
        }
    }

    @Test
    fun `triggerOnDemandOcr isolates TTS failure and exception cleanly without leaving active stuck`() {
        val h = OcrTestHarness("ocr-fail")
        val bridge = h.createBridge()

        h.tts.setAvailability(TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE)
        var summary1: String? = null
        bridge.triggerOnDemandOcr { summary1 = it }
        assertEquals("No legible text observed offline", summary1)
        val failedId = h.speechPolicy.messageStates().value.keys.single()
        assertEquals(SpeechMessageState.CANCELLED, h.speechPolicy.messageStates().value[failedId])
        assertNull(h.speechPolicy.activeDirective().value)

        h.clock.advanceBy(3_000L)
        h.tts.setAvailability(TtsAvailabilityState.READY_VERIFIED_OFFLINE)
        h.tts.throwOnSpeak = true
        bridge.triggerOnDemandOcr { }
        val excId = h.speechPolicy.messageStates().value.keys.first { it != failedId }
        assertEquals(SpeechMessageState.CANCELLED, h.speechPolicy.messageStates().value[excId])
        assertNull(h.speechPolicy.activeDirective().value)
    }

    private class OcrTestHarness(
        prefix: String,
        beforeAcquireLockHook: (SpeechDirective) -> Unit = {},
    ) {
        val app: WameedApplication = ApplicationProvider.getApplicationContext()
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator(prefix)
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val tts = TestTtsEngine(clock)
        val playbackCoordinator = SerializedSpeechPlaybackCoordinator(clock, speechPolicy, tts, beforeAcquireLockHook)

        fun createBridge(promotionExecutor: Executor = Executor { it.run() }): LivePipelineRuntimeBridge {
            DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
            val face = MlKitOfflineFaceDetectorAdapter(clock, { null })
            val faceHelper = LiveConsentedFaceHelper(
                clock, ids, face, app.peopleMemoryService, app.consentRegistry,
            )
            return LivePipelineRuntimeBridge(
                RuntimeBridgeDeps(
                    clock = clock,
                    idGenerator = ids,
                    contextStore = store,
                    speechPolicy = speechPolicy,
                    sensorGateway = app.sensorGateway,
                    deviceResourceProfiler = app.deviceResourceProfiler,
                    liteRtDetector = LiteRtObjectDetectorAdapter(app, clock, ids),
                    cpuFallbackAdapter = CpuReferenceRuntimeAdapter(clock, ids),
                    ocrAdapter = MlKitOfflineOcrAdapter(clock, { null }),
                    faceHelper = faceHelper,
                    ttsEngine = tts,
                    executionConsole = app.executionConsole,
                    accessibilityStateHolder = app.accessibilityStateHolder,
                    promotionExecutor = promotionExecutor,
                    playbackCoordinator = playbackCoordinator,
                ),
            )
        }
    }

    private class TestTtsEngine(private val clock: FakeClock) : TtsEnginePort {
        private val state = MutableStateFlow(TtsAvailabilityState.READY_VERIFIED_OFFLINE)
        override val availabilityState: StateFlow<TtsAvailabilityState> = state.asStateFlow()
        val spokenDirectives = CopyOnWriteArrayList<SpeechDirective>()
        @Volatile var throwOnSpeak: Boolean = false

        fun setAvailability(next: TtsAvailabilityState) {
            state.value = next
        }

        override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> {
            if (throwOnSpeak) error("OCR TTS boom")
            val cur = state.value
            return if (cur == TtsAvailabilityState.READY_VERIFIED_OFFLINE) {
                spokenDirectives.add(directive)
                AppResult.Success(TtsPlaybackOutcome(directive.messageId, cur, spoken = true, interrupted = false))
            } else {
                AppResult.Failure(
                    DomainError(
                        errorCode = "TTS_UNAVAILABLE",
                        category = ErrorCategory.RESOURCE_ERROR,
                        recoverable = true,
                        retryable = false,
                        recommendedRecovery = RecoveryMechanism.DEGRADE,
                        operationId = directive.messageId,
                        source = "TestTtsEngine",
                        occurredAtMonotonicMs = clock.monotonicMillis(),
                        diagnosticMessage = "TTS unavailable",
                    ),
                )
            }
        }

        override fun stopImmediately(reason: String) = Unit
    }
}
