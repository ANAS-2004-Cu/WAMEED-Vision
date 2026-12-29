package com.wameed.vision

import com.wameed.vision.core.common.Clock

/** What the user must be told about the assistant itself: silence must never be mistaken for "all clear". */
internal enum class AwarenessHealth(val arabic: String, val english: String) {
    STARTING("", ""),
    OK("المساعد شغال", "Assistant is running"),
    NO_FRAMES("الكاميرا مش شغالة، متعتمدش عليا", "Camera is not working, do not rely on me"),
    LENS_COVERED("الكاميرا متغطية أو الدنيا ضلمة", "The camera is covered or it is too dark"),
    DETECTOR_UNAVAILABLE("كشف العوائق مش شغال، متعتمدش عليا", "Obstacle detection is not working"),
}

/** Tracks camera liveness, lens coverage, and detector availability for the running session. */
internal class AwarenessHealthMonitor(private val clock: Clock) {

    @Volatile
    private var startedAtMs = 0L

    @Volatile
    private var lastFrameMs: Long? = null

    @Volatile
    var lensCovered: Boolean = false
        private set

    @Volatile
    var detectorAvailable: Boolean = true

    fun reset() {
        startedAtMs = clock.monotonicMillis()
        lastFrameMs = null
        lensCovered = false
    }

    fun onFrame() {
        lastFrameMs = clock.monotonicMillis()
    }

    /** Samples the luma plane; an almost black image means a covered lens or no usable light. */
    fun onLumaPlane(yBytes: ByteArray) {
        if (yBytes.isEmpty()) return
        var sum = 0L
        var samples = 0
        for (i in yBytes.indices step LUMA_SAMPLE_STRIDE) {
            sum += yBytes[i].toInt() and BYTE_MASK
            samples++
        }
        lensCovered = sum / samples < DARK_LUMA_THRESHOLD
    }

    fun status(): AwarenessHealth {
        val now = clock.monotonicMillis()
        val last = lastFrameMs
        return when {
            last == null && now - startedAtMs < STARTUP_GRACE_MS -> AwarenessHealth.STARTING
            last == null || now - last > FRAME_STALL_MS -> AwarenessHealth.NO_FRAMES
            !detectorAvailable -> AwarenessHealth.DETECTOR_UNAVAILABLE
            lensCovered -> AwarenessHealth.LENS_COVERED
            else -> AwarenessHealth.OK
        }
    }

    private companion object {
        const val STARTUP_GRACE_MS = 5_000L
        const val FRAME_STALL_MS = 3_000L
        const val LUMA_SAMPLE_STRIDE = 97
        const val BYTE_MASK = 0xFF
        const val DARK_LUMA_THRESHOLD = 24L
    }
}
