package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SerializedSpeechPlaybackCoordinatorTest {

    @Test
    fun `asynchronous speech remains active until playback completion is reported`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("ser-async")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock)
        val tts = DeferredCompletionTtsEngine()
        val coordinator = SerializedSpeechPlaybackCoordinator(clock, dispatcher, tts)
        val dialogue = directive(ids, "async-dialogue", SpeechPriorityClass.USER_COMMAND_DIALOGUE, true)

        dispatcher.submit(dialogue)
        val accepted = coordinator.speakIfEligible(dialogue)

        assertTrue(accepted.spoken)
        assertEquals(SpeechMessageState.STARTED, dispatcher.messageStates().value[dialogue.messageId])
        assertEquals(dialogue.messageId, dispatcher.activeDirective().value?.messageId)

        tts.finish(dialogue.messageId)

        assertEquals(SpeechMessageState.COMPLETED, dispatcher.messageStates().value[dialogue.messageId])
        assertNull(dispatcher.activeDirective().value)
    }

    @Test
    fun `stale lower-priority directive preempted after initial check never enters TTS behind safety alert`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("ser-pre")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock, deduplicationWindowMs = 2_000L)
        val tts = RecordingOrderedTtsEngine()

        val dialogue = directive(ids, "d-low", SpeechPriorityClass.USER_COMMAND_DIALOGUE, interruptible = true)
        val alert = directive(ids, "s-crit", SpeechPriorityClass.CRITICAL_SAFETY_ALERT, interruptible = false)

        val lowerPausedLatch = CountDownLatch(1)
        val releaseLowerLatch = CountDownLatch(1)
        val coordinator = SerializedSpeechPlaybackCoordinator(clock, dispatcher, tts) { incoming ->
            if (incoming.messageId == dialogue.messageId) {
                lowerPausedLatch.countDown()
                assertTrue(releaseLowerLatch.await(2L, TimeUnit.SECONDS))
            }
        }

        // 1) Dialogue passes initial eligibility check -> STARTED, then pauses right before playbackLock
        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(dialogue) as AppResult.Success).value)
        val lowerExec = Executors.newSingleThreadExecutor()
        try {
            val lowerFuture = lowerExec.submit<TtsPlaybackOutcome> { coordinator.speakIfEligible(dialogue) }
            assertTrue(lowerPausedLatch.await(2L, TimeUnit.SECONDS))

            // 2) CRITICAL_SAFETY_ALERT preempts dialogue and executes TTS immediately without delay
            val alertSubmit = dispatcher.interruptActiveForCriticalAlert(alert)
            assertEquals(SpeechMessageState.STARTED, (alertSubmit as AppResult.Success).value)
            val alertOutcome = coordinator.speakIfEligible(alert)
            assertTrue(alertOutcome.spoken)
            assertEquals(SpeechMessageState.COMPLETED, dispatcher.messageStates().value[alert.messageId])

            // 3) Resume stale dialogue -> playbackLock rejects INTERRUPTED directive cleanly
            releaseLowerLatch.countDown()
            val staleOutcome = lowerFuture.get(2L, TimeUnit.SECONDS)
            assertFalse(staleOutcome.spoken)
            assertTrue(staleOutcome.interrupted)
            assertEquals(listOf(alert.messageId), tts.spokenMessageIds.toList())
            assertEquals(SpeechMessageState.INTERRUPTED, dispatcher.messageStates().value[dialogue.messageId])
            assertNull(dispatcher.activeDirective().value)
        } finally {
            lowerExec.shutdownNow()
        }
    }

    @Test
    fun `user interruption racing with pending playback blocks stale enqueue and executes stop cleanly`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("ser-int")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock, deduplicationWindowMs = 2_000L)
        val tts = RecordingOrderedTtsEngine()

        val dialogue = directive(ids, "d-int", SpeechPriorityClass.USER_COMMAND_DIALOGUE, interruptible = true)
        val pausedLatch = CountDownLatch(1)
        val releaseLatch = CountDownLatch(1)
        val coordinator = SerializedSpeechPlaybackCoordinator(clock, dispatcher, tts) { incoming ->
            if (incoming.messageId == dialogue.messageId) {
                pausedLatch.countDown()
                assertTrue(releaseLatch.await(2L, TimeUnit.SECONDS))
            }
        }

        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(dialogue) as AppResult.Success).value)
        val bg = Executors.newSingleThreadExecutor()
        try {
            val future = bg.submit<TtsPlaybackOutcome> { coordinator.speakIfEligible(dialogue) }
            assertTrue(pausedLatch.await(2L, TimeUnit.SECONDS))

            coordinator.interruptByUser("USER_STOP_COMMAND")
            assertEquals(listOf("USER_STOP_COMMAND"), tts.stopReasons.toList())
            assertEquals(SpeechMessageState.CANCELLED, dispatcher.messageStates().value[dialogue.messageId])

            releaseLatch.countDown()
            val outcome = future.get(2L, TimeUnit.SECONDS)
            assertFalse(outcome.spoken)
            assertTrue(tts.spokenMessageIds.isEmpty())
            assertNull(dispatcher.activeDirective().value)
        } finally {
            bg.shutdownNow()
        }
    }

    @Test
    fun `interruptByUser promotes queued HIGH_PRIORITY_SAFETY_UPDATE without dropping it`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("ser-hp")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock, deduplicationWindowMs = 2_000L)
        val tts = RecordingOrderedTtsEngine()
        val coordinator = SerializedSpeechPlaybackCoordinator(clock, dispatcher, tts)

        val dialogue = directive(ids, "d1", SpeechPriorityClass.USER_COMMAND_DIALOGUE, interruptible = false)
        val safetyUpdate = directive(ids, "h1", SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE, interruptible = false)

        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(dialogue) as AppResult.Success).value)
        assertEquals(SpeechMessageState.QUEUED, (dispatcher.submit(safetyUpdate) as AppResult.Success).value)

        coordinator.interruptByUser("barge_in")
        assertEquals(SpeechMessageState.CANCELLED, dispatcher.messageStates().value[dialogue.messageId])
        assertEquals(SpeechMessageState.STARTED, dispatcher.messageStates().value[safetyUpdate.messageId])
        assertEquals(safetyUpdate.messageId, dispatcher.activeDirective().value?.messageId)

        val safetyOutcome = coordinator.speakIfEligible(safetyUpdate)
        assertTrue(safetyOutcome.spoken)
        assertEquals(SpeechMessageState.COMPLETED, dispatcher.messageStates().value[safetyUpdate.messageId])
        assertNull(dispatcher.activeDirective().value)
    }

    private fun directive(
        ids: DeterministicIdGenerator,
        key: String,
        priority: SpeechPriorityClass,
        interruptible: Boolean,
    ): SpeechDirective = SpeechDirective(
        messageId = ids.nextOperationId(),
        correlationId = CorrelationId("corr-$key"),
        priorityClass = priority,
        interruptible = interruptible,
        deduplicationKey = key,
        textPayload = "Payload $key",
        createdAtMonotonicMs = 1_000L,
        validUntilMonotonicMs = 5_000L,
    )

    private class RecordingOrderedTtsEngine : TtsEnginePort {
        override val availabilityState: StateFlow<TtsAvailabilityState> =
            MutableStateFlow(TtsAvailabilityState.READY_VERIFIED_OFFLINE).asStateFlow()
        val spokenMessageIds = CopyOnWriteArrayList<OperationId>()
        val stopReasons = CopyOnWriteArrayList<String>()

        override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> {
            spokenMessageIds.add(directive.messageId)
            return AppResult.Success(
                TtsPlaybackOutcome(directive.messageId, availabilityState.value, spoken = true, interrupted = false),
            )
        }

        override fun stopImmediately(reason: String) {
            stopReasons.add(reason)
        }
    }

    private class DeferredCompletionTtsEngine : TtsEnginePort {
        override val availabilityState: StateFlow<TtsAvailabilityState> =
            MutableStateFlow(TtsAvailabilityState.READY_VERIFIED_OFFLINE).asStateFlow()
        private val callbacks = HashMap<OperationId, (TtsPlaybackOutcome) -> Unit>()

        override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> =
            AppResult.Success(TtsPlaybackOutcome(directive.messageId, availabilityState.value, true, false))

        override fun speak(
            directive: SpeechDirective,
            onPlaybackFinished: (TtsPlaybackOutcome) -> Unit,
        ): AppResult<TtsPlaybackOutcome> {
            callbacks[directive.messageId] = onPlaybackFinished
            return speak(directive)
        }

        fun finish(messageId: OperationId) {
            callbacks.remove(messageId)?.invoke(
                TtsPlaybackOutcome(messageId, availabilityState.value, spoken = true, interrupted = false),
            )
        }

        override fun stopImmediately(reason: String) = Unit
    }
}
