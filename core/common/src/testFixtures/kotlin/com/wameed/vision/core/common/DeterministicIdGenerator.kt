package com.wameed.vision.core.common

import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic sequential [IdGenerator] for unit, contract, and integration tests.
 */
class DeterministicIdGenerator(
    private val prefix: String = "id",
    startIndex: Long = 1L,
) : IdGenerator {
    private val sequence = AtomicLong(startIndex)

    override fun nextId(): String = "$prefix-${sequence.getAndIncrement()}"

    fun reset(nextIndex: Long = 1L) {
        sequence.set(nextIndex)
    }
}
