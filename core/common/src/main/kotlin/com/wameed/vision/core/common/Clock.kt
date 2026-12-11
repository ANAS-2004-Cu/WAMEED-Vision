package com.wameed.vision.core.common

/**
 * Abstraction for monotonic and wall-clock time queries so core logic remains deterministic and testable.
 *
 * Use [monotonicMillis] for durations, TTLs, deadlines, and freshness expiration.
 * Use [wallClockMillis] strictly for human-facing audit timestamps and display metadata.
 */
interface Clock {
    /** Returns elapsed time in milliseconds from a monotonic time source. */
    fun monotonicMillis(): Long

    /** Returns current epoch time in milliseconds from a wall-clock source for audit/display only. */
    fun wallClockMillis(): Long
}
