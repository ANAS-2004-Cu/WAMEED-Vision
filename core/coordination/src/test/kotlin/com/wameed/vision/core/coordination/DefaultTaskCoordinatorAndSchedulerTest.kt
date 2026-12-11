package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.IdempotencyKey
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferLeaseState
import com.wameed.vision.core.contracts.BufferPoolKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DefaultTaskCoordinatorAndSchedulerTest {

    @Test
    fun `P2-INT-024 timeout with active native work retains EXPIRED buffer and isolates late native result`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("p24")
        val sink = InMemoryIsolatedResultSink()
        val contextStore = DefaultContextStore(clock = clock, isolatedResultSink = sink)
        val leaseManager = DefaultBufferLeaseManager(capacity = 4, clock = clock, idGenerator = ids)
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock = clock),
            contextStore = contextStore,
            bufferLeaseManager = leaseManager,
            isolatedResultSink = sink,
        )

        val sessionId = ids.nextSessionId()
        contextStore.startSession(sessionId)

        val bufferId = ids.nextBufferId()
        leaseManager.allocate(
            BufferDescriptor(bufferId, sessionId, BufferPoolKind.LIVE_FRAME, 1024L, 1_000L, 1_500L, 1L),
        )
        leaseManager.publish(bufferId)
        val lease = (leaseManager.acquireLease(bufferId, "depth-worker") as AppResult.Success).value

        val taskId = ids.nextTaskId()
        val workId = ids.nextOperationId()
        coordinator.submit(
            CoordinatedTaskDescriptor(taskId, sessionId, PriorityClass.INTERACTIVE_FOREGROUND, 1_000L, 1_400L),
        )
        coordinator.startTask(taskId)
        assertTrue(coordinator.attachNativeWork(taskId, lease, workId) is AppResult.Success)

        clock.advanceBy(600L)
        val timeoutResult = (coordinator.timeoutTask(taskId) as AppResult.Success).value
        leaseManager.expireDueBuffers()
        leaseManager.releaseLease(lease.leaseId)

        assertEquals(TaskState.CANCELLATION_REQUESTED, timeoutResult.state)
        assertEquals(CancellationState.CANCEL_REQUESTED, timeoutResult.cancellationState)
        assertEquals(BufferLeaseState.EXPIRED, leaseManager.stateOf(bufferId))

        val lateDelivery = coordinator.deliverContextResult(
            taskId = taskId,
            update = ContextUpdate(
                key = "depth_map",
                sourceId = "depth-native",
                sessionId = sessionId,
                sourceSequence = 1L,
                captureTimeMonotonicMs = 1_000L,
                validUntilMonotonicMs = 2_000L,
                completeness = EvidenceCompleteness.COMPLETE,
                value = "late_depth_payload",
                taskId = taskId,
            ),
        )
        assertEquals(ExecutionStatus.TIMED_OUT, lateDelivery.executionStatus)
        assertNull(contextStore.getContext("depth_map"))
        assertEquals("POST_CANCEL_OR_TIMEOUT_LATE_RESULT", sink.records().single().reasonCode)

        val confirmedTask = (coordinator.confirmNativeWorkCompleted(taskId, workId) as AppResult.Success).value
        assertEquals(TaskState.TIMED_OUT, confirmedTask.state)
        assertEquals(CancellationState.CANCELLED_CONFIRMED, confirmedTask.cancellationState)
        assertEquals(BufferLeaseState.RELEASED, leaseManager.stateOf(bufferId))
    }

    @Test
    fun `scheduler throttles optional and background under CRITICAL pressure while admitting safety`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("sch")
        val scheduler = DefaultResourceScheduler(
            clock = clock,
            maxConcurrentTasks = 2,
            safetyReservedSlots = 1,
            agingStepMs = 50L,
        )
        val contextStore = DefaultContextStore(clock = clock)
        val leaseManager = DefaultBufferLeaseManager(capacity = 4, clock = clock, idGenerator = ids)
        val coordinator = DefaultTaskCoordinator(clock, scheduler, contextStore, leaseManager)
        val sessionId = ids.nextSessionId()

        scheduler.setResourceState(SystemResourceState.CRITICAL)
        val optionalTask = CoordinatedTaskDescriptor(
            ids.nextTaskId(), sessionId, PriorityClass.OPTIONAL_ENHANCEMENT, 1_000L,
        )
        val backgroundTask = CoordinatedTaskDescriptor(
            ids.nextTaskId(), sessionId, PriorityClass.BACKGROUND_USEFUL, 1_000L,
        )
        val safetyTask = CoordinatedTaskDescriptor(
            ids.nextTaskId(), sessionId, PriorityClass.SAFETY_CRITICAL, 1_000L,
        )

        assertTrue(coordinator.submit(optionalTask) is AppResult.Failure)
        assertEquals(TaskState.REJECTED, coordinator.stateOf(optionalTask.taskId))
        assertTrue(coordinator.submit(backgroundTask) is AppResult.Failure)
        assertEquals(TaskState.REJECTED, coordinator.stateOf(backgroundTask.taskId))

        val safetySubmit = coordinator.submit(safetyTask)
        assertTrue(safetySubmit is AppResult.Success)
        assertEquals(TaskState.ADMITTED, (safetySubmit as AppResult.Success).value.state)
    }

    @Test
    fun `scheduler aging prevents starvation without overriding safety critical tier`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("age")
        val scheduler = DefaultResourceScheduler(
            clock = clock,
            maxConcurrentTasks = 2,
            safetyReservedSlots = 1,
            agingStepMs = 50L,
        )
        val sessionId = ids.nextSessionId()
        val safetyTask = CoordinatedTaskDescriptor(ids.nextTaskId(), sessionId, PriorityClass.SAFETY_CRITICAL, 2_000L)
        val oldBackground = CoordinatedTaskDescriptor(
            ids.nextTaskId(), sessionId, PriorityClass.BACKGROUND_USEFUL, 1_000L,
        )
        val freshOptional = CoordinatedTaskDescriptor(
            ids.nextTaskId(), sessionId, PriorityClass.OPTIONAL_ENHANCEMENT, 2_000L,
        )
        clock.setMonotonicMillis(2_500L)

        val chosen = scheduler.selectNextCandidate(listOf(freshOptional, oldBackground), clock.monotonicMillis())
        assertEquals(oldBackground.taskId, chosen?.taskId)
        assertTrue(
            scheduler.effectivePriorityScore(safetyTask, clock.monotonicMillis()) >
                scheduler.effectivePriorityScore(oldBackground, clock.monotonicMillis()),
        )
    }

    @Test
    fun `idempotency guard prevents duplicate side effect execution for the same key`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("idem")
        val guard = IdempotencyGuard(InMemoryIdempotencyStore(), clock)
        val key = IdempotencyKey("save-object-view-1")
        var executions = 0

        val first = guard.executeOnce(key, ids.nextTaskId()) {
            executions++
            AppResult.Success("saved")
        }
        assertTrue((first as AppResult.Success).value.executed)

        val duplicate = guard.executeOnce(key, ids.nextTaskId()) {
            executions++
            AppResult.Success("saved-again")
        }
        assertFalse((duplicate as AppResult.Success).value.executed)
        assertEquals(1, executions)

        val retryKey = IdempotencyKey("save-retry-2")
        val failed = guard.executeOnce(retryKey, ids.nextTaskId()) {
            AppResult.Failure(
                DomainError(
                    errorCode = "TRANSIENT_IO",
                    category = ErrorCategory.RUNTIME_ERROR,
                    recoverable = true,
                    retryable = true,
                    recommendedRecovery = RecoveryMechanism.RETRY,
                    source = "test",
                    occurredAtMonotonicMs = clock.monotonicMillis(),
                    diagnosticMessage = "transient",
                ),
            )
        }
        assertTrue(failed is AppResult.Failure)
        val recovered = guard.executeOnce(retryKey, ids.nextTaskId()) {
            executions++
            AppResult.Success("recovered")
        }
        assertTrue((recovered as AppResult.Success).value.executed)
        assertEquals(2, executions)
    }
}
