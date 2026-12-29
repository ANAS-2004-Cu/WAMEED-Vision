package com.wameed.vision

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort

/** Speaks app messages in Arabic, or in English when the device has no offline Arabic voice. */
internal class SpokenAnnouncer(
    private val tts: TtsEnginePort,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) {
    fun say(
        arabic: String,
        english: String,
        priority: SpeechPriorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
    ): Boolean {
        val text = when (tts.availabilityState.value) {
            TtsAvailabilityState.READY_VERIFIED_OFFLINE -> arabic
            TtsAvailabilityState.DEGRADED_FALLBACK_VOICE -> english
            TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE,
            TtsAvailabilityState.UNAVAILABLE,
            -> return false
        }
        val nowMs = clock.monotonicMillis()
        val directive = SpeechDirective(
            messageId = idGenerator.nextOperationId(),
            correlationId = idGenerator.nextCorrelationId(),
            priorityClass = priority,
            interruptible = true,
            deduplicationKey = "announce-$nowMs",
            textPayload = text,
            createdAtMonotonicMs = nowMs,
        )
        return tts.speak(directive) is AppResult.Success
    }
}
