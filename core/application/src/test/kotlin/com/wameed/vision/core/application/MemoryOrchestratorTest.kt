package com.wameed.vision.core.application

import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import com.wameed.vision.core.coordination.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class MemoryOrchestratorTest {

    @Test
    fun `executeMemoryQuery schedules interactive foreground task and returns summary`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("memorch")
        val scheduler = DefaultResourceScheduler(clock)
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        val orchestrator = MemoryOrchestrator(clock, ids, coordinator) { cmd ->
            OperationOutcome.completed(
                MemorySearchSummary(
                    domain = cmd.domain,
                    matchStateName = "UNIQUE_MATCH",
                    matchedId = "obj-keys-1",
                    matchedLabel = "House Keys",
                    confidenceScore = 0.91,
                ),
            )
        }

        val res = orchestrator.executeMemoryQuery(
            MemorySearchCommand(
                sessionId = SessionId("sess-1"),
                profileIdValue = "user-a",
                domain = MemoryQueryDomain.OBJECT_MEMORY,
                queryText = "keys",
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, res.executionStatus)
        assertEquals("obj-keys-1", res.value?.matchedId)
    }

    @Test
    fun `executeMemoryQuery rejects expired deadline cleanly`() {
        val clock = FakeClock(initialMonotonicMs = 5_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("memorch")
        val scheduler = DefaultResourceScheduler(clock)
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        val orchestrator = MemoryOrchestrator(clock, ids, coordinator) {
            OperationOutcome.completed(
                MemorySearchSummary(MemoryQueryDomain.OBJECT_MEMORY, "NO_MATCH", null, null, 0.0),
            )
        }

        val res = orchestrator.executeMemoryQuery(
            MemorySearchCommand(
                sessionId = SessionId("sess-1"),
                profileIdValue = "user-a",
                domain = MemoryQueryDomain.OBJECT_MEMORY,
                queryText = "wallet",
                deadlineMonotonicMs = 4_000L,
            ),
        )
        assertEquals(ExecutionStatus.REJECTED, res.executionStatus)
    }

    @Test
    fun `supports sequential memory searches and releases slots after stage failure or exception`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("memseq")
        var lastTaskId: TaskId? = null
        val trackingIds = object : IdGenerator {
            override fun nextId(): String = ids.nextId()
            override fun nextTaskId(): TaskId = ids.nextTaskId().also { lastTaskId = it }
        }
        val scheduler = DefaultResourceScheduler(clock)
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        var failNext = false
        val orchestrator = MemoryOrchestrator(clock, trackingIds, coordinator) { cmd ->
            if (failNext) error("storage boom")
            OperationOutcome.completed(
                MemorySearchSummary(cmd.domain, "NO_MATCH", null, null, 0.0),
            )
        }

        for (i in 1..6) {
            val res = orchestrator.executeMemoryQuery(
                MemorySearchCommand(SessionId("sess-1"), "user-a", MemoryQueryDomain.OBJECT_MEMORY, "q-$i"),
            )
            assertEquals(ExecutionStatus.COMPLETED, res.executionStatus)
            assertEquals(TaskState.COMPLETED, coordinator.stateOf(lastTaskId!!))
        }
        assertEquals(0, scheduler.activeTaskCount())

        failNext = true
        assertThrows(IllegalStateException::class.java) {
            orchestrator.executeMemoryQuery(
                MemorySearchCommand(SessionId("sess-1"), "user-a", MemoryQueryDomain.OBJECT_MEMORY, "q-boom"),
            )
        }
        assertEquals(TaskState.FAILED, coordinator.stateOf(lastTaskId!!))
        assertEquals(0, scheduler.activeTaskCount())
    }
}
