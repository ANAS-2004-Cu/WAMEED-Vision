package com.wameed.vision.core.common

/**
 * Abstraction for monotonic and wall-clock time queries so core logic remains deterministic and testable.
 */
interface Clock {
    /** Returns elapsed time in milliseconds from a monotonic time source. */
    fun monotonicMillis(): Long

    /** Returns current epoch time in milliseconds from a wall-clock source. */
    fun wallEpochMillis(): Long
}
