package com.wameed.vision.adapters.android

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidSystemTtsAdapterTest {

    @Test
    fun `long TTS input is split at whitespace without dropping text`() {
        val source = "احذر من العائق القريب. ".repeat(40)
        val chunks = AndroidSystemTtsAdapter.splitForTts(source, maxLength = 64)

        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 64 })
        assertEquals(source, chunks.joinToString(separator = ""))
    }

    @Test
    fun `tts stays honestly degraded until offline arabic or fallback voice initializes`() {
        val clock = FakeClock(initialMonotonicMs = T_NOW)
        var capturedFlush = false
        var initCallback: ((TtsAvailabilityState) -> Unit)? = null
        var playbackCompletion: ((String, Boolean, Boolean) -> Unit)? = null
        val backend = object : SystemTtsBackend {
            override fun initialize(onReady: (TtsAvailabilityState) -> Unit) {
                initCallback = onReady
            }

            override fun setSpeechRate(rate: Float) = Unit

            override fun speak(text: String, utteranceId: String, flushQueue: Boolean): Boolean {
                capturedFlush = flushQueue
                return true
            }

            override fun stop() = Unit
            override fun shutdown() = Unit
            override fun setPlaybackCompletionListener(listener: (String, Boolean, Boolean) -> Unit) {
                playbackCompletion = listener
            }
        }

        val adapter = AndroidSystemTtsAdapter(clock, backend)
        assertEquals(TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE, adapter.availabilityState.value)

        val alertDirective = SpeechDirective(
            messageId = OperationId("msg-1"),
            correlationId = CorrelationId("corr-1"),
            priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            interruptible = false,
            deduplicationKey = "stairs",
            textPayload = "احذر سلم",
            createdAtMonotonicMs = T_NOW,
        )
        assertTrue(adapter.speak(alertDirective) is AppResult.Failure)

        initCallback?.invoke(TtsAvailabilityState.READY_VERIFIED_OFFLINE)
        assertEquals(TtsAvailabilityState.READY_VERIFIED_OFFLINE, adapter.availabilityState.value)

        val spokenRes = adapter.speak(alertDirective)
        assertTrue(spokenRes is AppResult.Success)
        assertTrue(capturedFlush)

        var completed: TtsPlaybackOutcome? = null
        assertTrue(adapter.speak(alertDirective) { completed = it } is AppResult.Success)
        assertEquals(null, completed)
        playbackCompletion?.invoke(alertDirective.messageId.value, true, false)
        assertTrue(completed?.spoken == true)
        assertTrue(completed?.interrupted == false)

        adapter.stopImmediately("barge_in")
        assertEquals("barge_in", adapter.lastStoppedReason)
    }

    companion object {
        private const val T_NOW = 2_000L
    }
}
