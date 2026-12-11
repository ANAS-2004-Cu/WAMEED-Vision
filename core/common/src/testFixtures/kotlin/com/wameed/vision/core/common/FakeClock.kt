package com.wameed.vision.core.common

import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic [Clock] test double with independently controllable monotonic and wall clocks.
 */
class FakeClock(
    initialMonotonicMs: Long = 1_000L,
    initialWallClockMs: Long = 1_700_000_000_000L,
) : Clock {
    private val monotonic = AtomicLong(initialMonotonicMs)
    private val wall = AtomicLong(initialWallClockMs)

    override fun monotonicMillis(): Long = monotonic.get()

    override fun wallClockMillis(): Long = wall.get()

    /** Advances monotonic clock by [deltaMs] and optionally advances wall clock by the same delta. */
    fun advanceBy(deltaMs: Long, advanceWallClock: Boolean = true) {
        require(deltaMs >= 0L) { "Monotonic clock cannot move backwards (deltaMs=$deltaMs)" }
        monotonic.addAndGet(deltaMs)
        if (advanceWallClock) {
            wall.addAndGet(deltaMs)
        }
    }

    /** Sets monotonic clock forward (or resets explicitly in tests). */
    fun setMonotonicMillis(valueMs: Long) {
        monotonic.set(valueMs)
    }

    /** Sets wall clock independently to verify monotonic vs wall-clock decoupling. */
    fun setWallClockMillis(valueMs: Long) {
        wall.set(valueMs)
    }
}
