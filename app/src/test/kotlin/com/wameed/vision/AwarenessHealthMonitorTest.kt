package com.wameed.vision

import com.wameed.vision.core.common.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Test

class AwarenessHealthMonitorTest {

    @Test
    fun `silence from the camera is reported instead of being treated as a clear path`() {
        val clock = FakeClock(initialMonotonicMs = START_MS)
        val monitor = AwarenessHealthMonitor(clock).also { it.reset() }
        assertEquals(AwarenessHealth.STARTING, monitor.status())

        clock.advanceBy(LONG_WAIT_MS)
        assertEquals(AwarenessHealth.NO_FRAMES, monitor.status())

        monitor.onFrame()
        assertEquals(AwarenessHealth.OK, monitor.status())

        monitor.onLumaPlane(ByteArray(PLANE_SIZE))
        assertEquals(AwarenessHealth.LENS_COVERED, monitor.status())

        monitor.detectorAvailable = false
        assertEquals(AwarenessHealth.DETECTOR_UNAVAILABLE, monitor.status())

        clock.advanceBy(LONG_WAIT_MS)
        assertEquals(AwarenessHealth.NO_FRAMES, monitor.status())
    }

    private companion object {
        const val START_MS = 1_000L
        const val LONG_WAIT_MS = 6_000L
        const val PLANE_SIZE = 4_096
    }
}
