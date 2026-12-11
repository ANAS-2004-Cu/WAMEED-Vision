package com.wameed.vision.adapters.android

import android.os.SystemClock
import com.wameed.vision.core.common.Clock

/**
 * Android platform [Clock] backed by [SystemClock.elapsedRealtime] for monotonic time
 * and [System.currentTimeMillis] for wall-clock audit timestamps.
 */
class AndroidClock : Clock {
    override fun monotonicMillis(): Long = SystemClock.elapsedRealtime()

    override fun wallClockMillis(): Long = System.currentTimeMillis()
}
