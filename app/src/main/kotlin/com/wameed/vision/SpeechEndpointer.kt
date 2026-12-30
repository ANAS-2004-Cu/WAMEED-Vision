package com.wameed.vision

import kotlin.math.sqrt

/** Decides from 100 ms PCM chunks when the user finished speaking a command. */
internal class SpeechEndpointer {
    private var chunks = 0
    private var silentAfterSpeech = 0
    private var noiseFloor = Float.MAX_VALUE

    var heardSpeech = false
        private set

    /** Returns true when recording should stop. */
    fun accept(samples: ShortArray, length: Int): Boolean {
        var sum = 0.0
        for (i in 0 until length) sum += samples[i].toDouble() * samples[i]
        val rms = if (length > 0) sqrt(sum / length).toFloat() else 0f
        chunks++
        noiseFloor = minOf(noiseFloor, rms)
        val loud = rms >= maxOf(MIN_SPEECH_RMS, noiseFloor * NOISE_RATIO)
        if (loud) {
            heardSpeech = true
            silentAfterSpeech = 0
        } else if (heardSpeech) {
            silentAfterSpeech++
        }
        return silentAfterSpeech >= END_SILENCE_CHUNKS ||
            (!heardSpeech && chunks >= NO_SPEECH_CHUNKS) ||
            chunks >= MAX_CHUNKS
    }

    private companion object {
        const val MIN_SPEECH_RMS = 160f
        const val NOISE_RATIO = 2.5f
        const val END_SILENCE_CHUNKS = 9
        const val NO_SPEECH_CHUNKS = 35
        const val MAX_CHUNKS = 60
    }
}
