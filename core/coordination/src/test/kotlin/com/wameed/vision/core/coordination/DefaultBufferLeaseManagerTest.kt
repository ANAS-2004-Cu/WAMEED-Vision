package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferDropReason
import com.wameed.vision.core.contracts.BufferLeaseState
import com.wameed.vision.core.contracts.BufferPoolKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DefaultBufferLeaseManagerTest {

    @Test
    fun `three concurrent consumers release out of order after expiry and double release is safe`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("buf")
        val manager = DefaultBufferLeaseManager(capacity = 2, clock = clock, idGenerator = ids)
        val sessionId = ids.nextSessionId()
        val bufferId = ids.nextBufferId()

        val allocated = (
            manager.allocate(
                BufferDescriptor(
                    bufferId = bufferId,
                    sessionId = sessionId,
                    poolKind = BufferPoolKind.SNAPSHOT_FRAME,
                    byteSize = 4096L,
                    captureTimeMonotonicMs = 1_000L,
                    validUntilMonotonicMs = 1_500L,
                    sourceSequence = 1L,
                ),
            ) as AppResult.Success
            ).value
        assertEquals(BufferLeaseState.ALLOCATED, allocated.state)

        val published = (manager.publish(bufferId) as AppResult.Success).value
        assertEquals(BufferLeaseState.PUBLISHED, published.state)

        // 3 concurrent consumers acquire read-only leases
        val lease1 = (manager.acquireLease(bufferId, "detector") as AppResult.Success).value
        val lease2 = (manager.acquireLease(bufferId, "depth") as AppResult.Success).value
        val lease3 = (manager.acquireLease(bufferId, "ocr") as AppResult.Success).value
        assertTrue(lease1.isReadOnly && lease2.isReadOnly && lease3.isReadOnly)
        assertEquals(BufferLeaseState.LEASED, manager.stateOf(bufferId))
        assertEquals(3, manager.metrics().outstandingLeaseCount)

        // TTL expires mid-flight -> EXPIRED (blocks new consumers, retains buffer for active 3 consumers)
        clock.advanceBy(600L)
        manager.expireDueBuffers()
        assertEquals(BufferLeaseState.EXPIRED, manager.stateOf(bufferId))
        assertTrue(manager.acquireLease(bufferId, "late-consumer") is AppResult.Failure)

        // Consumers release out of order: 2nd, 3rd, then 1st
        val afterSecond = (manager.releaseLease(lease2.leaseId) as AppResult.Success).value
        assertEquals(BufferLeaseState.EXPIRED, afterSecond.state)
        assertEquals(2, afterSecond.activeLeaseCount)

        val afterThird = (manager.releaseLease(lease3.leaseId) as AppResult.Success).value
        assertEquals(BufferLeaseState.EXPIRED, afterThird.state)
        assertEquals(1, afterThird.activeLeaseCount)

        // Double-releasing lease2 must be idempotent and MUST NOT prematurely release buffer!
        val duplicateRelease = (manager.releaseLease(lease2.leaseId) as AppResult.Success).value
        assertEquals(BufferLeaseState.EXPIRED, duplicateRelease.state)
        assertEquals(1, duplicateRelease.activeLeaseCount)

        // Final release transitions EXPIRED -> RELEASED
        val afterFirst = (manager.releaseLease(lease1.leaseId) as AppResult.Success).value
        assertEquals(BufferLeaseState.RELEASED, afterFirst.state)
        assertEquals(0, afterFirst.activeLeaseCount)
        assertEquals(0, manager.metrics().outstandingLeaseCount)
        assertEquals(0, manager.metrics().activeAllocatedCount)
        assertEquals(1, manager.metrics().highWaterMark)
    }

    @Test
    fun `bounded live frame pool supersedes unleased frames and reports telemetry`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("live")
        val manager = DefaultBufferLeaseManager(capacity = 1, clock = clock, idGenerator = ids)
        val sessionId = ids.nextSessionId()

        val frame1 = ids.nextBufferId()
        manager.allocate(
            BufferDescriptor(
                bufferId = frame1,
                sessionId = sessionId,
                poolKind = BufferPoolKind.LIVE_FRAME,
                byteSize = 2048L,
                captureTimeMonotonicMs = 1_000L,
                validUntilMonotonicMs = 2_000L,
                sourceSequence = 1L,
            ),
        )
        manager.publish(frame1)

        // Frame 2 arrives for LIVE_FRAME capacity=1 -> supersedes unleased frame 1
        val frame2 = ids.nextBufferId()
        val alloc2 = manager.allocate(
            BufferDescriptor(
                bufferId = frame2,
                sessionId = sessionId,
                poolKind = BufferPoolKind.LIVE_FRAME,
                byteSize = 2048L,
                captureTimeMonotonicMs = 1_033L,
                validUntilMonotonicMs = 2_033L,
                sourceSequence = 2L,
            ),
        )
        assertTrue(alloc2 is AppResult.Success)
        assertEquals(BufferLeaseState.RELEASED, manager.stateOf(frame1))
        assertEquals(1L, manager.metrics().dropCountsByReason[BufferDropReason.SUPERSEDED_LATEST_FRAME])
    }
}
