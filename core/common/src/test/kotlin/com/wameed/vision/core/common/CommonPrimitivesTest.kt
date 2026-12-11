package com.wameed.vision.core.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class CommonPrimitivesTest {
    @Test
    fun `fake clock decouples monotonic and wall clock advances`() {
        val clock = FakeClock(initialMonotonicMs = 5_000L, initialWallClockMs = 1_700_000_000_000L)
        assertEquals(5_000L, clock.monotonicMillis())
        assertEquals(1_700_000_000_000L, clock.wallClockMillis())

        clock.advanceBy(250L, advanceWallClock = false)
        assertEquals(5_250L, clock.monotonicMillis())
        assertEquals(1_700_000_000_000L, clock.wallClockMillis())

        clock.setWallClockMillis(1_699_000_000_000L)
        assertEquals(5_250L, clock.monotonicMillis())
        assertEquals(1_699_000_000_000L, clock.wallClockMillis())
    }

    @Test
    fun `typed identifiers reject blank values and deterministic generator produces sequential ids`() {
        val generator = DeterministicIdGenerator(prefix = "wameed")
        assertEquals(EventId("wameed-1"), generator.nextEventId())
        assertEquals(SessionId("wameed-2"), generator.nextSessionId())
        assertEquals(TaskId("wameed-3"), generator.nextTaskId())
        assertEquals(CorrelationId("wameed-4"), generator.nextCorrelationId())
        assertEquals(OperationId("wameed-5"), generator.nextOperationId())
        assertEquals(IdempotencyKey("wameed-6"), generator.nextIdempotencyKey())
        assertEquals(BufferId("wameed-7"), generator.nextBufferId())
        assertEquals(LeaseId("wameed-8"), generator.nextLeaseId())

        assertThrows(IllegalArgumentException::class.java) { EventId("  ") }
        assertThrows(IllegalArgumentException::class.java) { LeaseId("") }
    }
}
