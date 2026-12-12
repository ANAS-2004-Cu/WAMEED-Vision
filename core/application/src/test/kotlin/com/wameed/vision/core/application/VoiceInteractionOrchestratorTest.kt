package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.coordination.CoordinatedTaskDescriptor
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import com.wameed.vision.core.coordination.TaskCoordinator
import com.wameed.vision.core.coordination.TaskRecord
import com.wameed.vision.core.coordination.TaskState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceInteractionOrchestratorTest {

    @Test
    fun `orchestrator dispatches voice turn under INTERACTIVE_FOREGROUND and returns summary`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("voc")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock),
            contextStore = store,
            bufferLeaseManager = DefaultBufferLeaseManager(4, clock, ids),
        )
        val orchestrator = VoiceInteractionOrchestrator(clock, ids, coordinator) { cmd ->
            OperationOutcome.completed(
                VoiceTurnOutcomeSummary(
                    intentName = "FIND_PERSONAL_OBJECT",
                    languageName = "EGYPTIAN_ARABIC",
                    resolvedTarget = "keys",
                    spoken = false,
                    degradedTts = true,
                    clarificationRequired = false,
                    contextWasExpired = false,
                    responseText = "Searching stored observations for keys (${cmd.chunkId}).",
                ),
            )
        }
        val outcome = orchestrator.processVoiceTurn(
            VoiceTurnCommand(sessionId, CorrelationId("conv-1"), "chk-1", 1_000L, 400L),
        )
        assertEquals(ExecutionStatus.COMPLETED, outcome.executionStatus)
        assertEquals("keys", outcome.value?.resolvedTarget)
    }

    @Test
    fun `supports more than three sequential voice turns and releases slots on exception`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("voc-seq")
        var lastTaskId: TaskId? = null
        val trackingIds = object : IdGenerator {
            override fun nextId(): String = ids.nextId()
            override fun nextTaskId(): TaskId = ids.nextTaskId().also { lastTaskId = it }
        }
        val sessionId = trackingIds.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val scheduler = DefaultResourceScheduler(clock)
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = store,
            bufferLeaseManager = DefaultBufferLeaseManager(4, clock, ids),
        )
        var shouldThrow = false
        val orchestrator = VoiceInteractionOrchestrator(clock, trackingIds, coordinator) { cmd ->
            if (shouldThrow) error("voice stage crash")
            OperationOutcome.completed(
                VoiceTurnOutcomeSummary(
                    intentName = "DESCRIBE_ENVIRONMENT",
                    languageName = "EGYPTIAN_ARABIC",
                    resolvedTarget = null,
                    spoken = true,
                    degradedTts = false,
                    clarificationRequired = false,
                    contextWasExpired = false,
                    responseText = "Turn ${cmd.chunkId}",
                ),
            )
        }

        for (i in 1..6) {
            val outcome = orchestrator.processVoiceTurn(
                VoiceTurnCommand(sessionId, CorrelationId("conv-seq"), "chk-$i", 1_000L + i, 300L),
            )
            assertEquals(ExecutionStatus.COMPLETED, outcome.executionStatus)
            assertEquals(TaskState.COMPLETED, coordinator.stateOf(lastTaskId!!))
        }
        assertEquals(0, scheduler.activeTaskCount())

        shouldThrow = true
        assertThrows(IllegalStateException::class.java) {
            orchestrator.processVoiceTurn(
                VoiceTurnCommand(sessionId, CorrelationId("conv-seq"), "chk-boom", 2_000L, 300L),
            )
        }
        assertEquals(TaskState.FAILED, coordinator.stateOf(lastTaskId!!))
        assertEquals(0, scheduler.activeTaskCount())
    }

    @Test
    fun `handles startTask failure without invoking runner or leaking queued ghost slots`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("voc-sat")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val scheduler = DefaultResourceScheduler(clock)
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = store,
            bufferLeaseManager = DefaultBufferLeaseManager(4, clock, ids),
        )
        var runnerInvokedOnSaturation = false
        val blockers = (1..3).map { idx ->
            ids.nextTaskId().also { id ->
                coordinator.submit(
                    CoordinatedTaskDescriptor(id, sessionId, PriorityClass.INTERACTIVE_FOREGROUND, 2_000L + idx),
                )
                coordinator.startTask(id)
            }
        }
        val gatedOrchestrator = VoiceInteractionOrchestrator(clock, ids, coordinator) {
            runnerInvokedOnSaturation = true
            OperationOutcome.completed(
                VoiceTurnOutcomeSummary("STOP_SPEAKING", "ENGLISH", null, false, false, false, false, "stop"),
            )
        }
        val failedStart = gatedOrchestrator.processVoiceTurn(
            VoiceTurnCommand(sessionId, CorrelationId("conv-sat"), "chk-sat", 3_000L, 300L),
        )
        assertEquals(ExecutionStatus.FAILED, failedStart.executionStatus)
        assertEquals("INVALID_TASK_START", failedStart.error?.errorCode)
        assertFalse(runnerInvokedOnSaturation)

        blockers.forEach { coordinator.completeTask(it, succeeded = true) }
        assertEquals(0, scheduler.activeTaskCount())
        val recovered = gatedOrchestrator.processVoiceTurn(
            VoiceTurnCommand(sessionId, CorrelationId("conv-rec"), "chk-rec", 4_000L, 300L),
        )
        assertEquals(ExecutionStatus.COMPLETED, recovered.executionStatus)
        assertEquals(TaskState.COMPLETED, coordinator.recordOf(blockers.first())?.state)
        assertEquals(0, scheduler.activeTaskCount())
    }

    @Test
    fun `queued to admitted promotion during startTask failure does not leak scheduler slot`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("voc-race")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val scheduler = DefaultResourceScheduler(clock)
        val delegate = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = store,
            bufferLeaseManager = DefaultBufferLeaseManager(4, clock, ids),
        )
        val blockers = (1..3).map { idx ->
            ids.nextTaskId().also { id ->
                delegate.submit(
                    CoordinatedTaskDescriptor(id, sessionId, PriorityClass.INTERACTIVE_FOREGROUND, 1_000L + idx),
                )
                delegate.startTask(id)
            }
        }

        var racedTaskId: TaskId? = null
        // Simulates another worker finishing a blocker right after startTask() failed on QUEUED state,
        // promoting this task from QUEUED -> ADMITTED before handleCoordinatedStartFailure runs.
        val racingCoordinator = object : TaskCoordinator by delegate {
            override fun startTask(taskId: TaskId): AppResult<TaskRecord> {
                racedTaskId = taskId
                val startFailure = delegate.startTask(taskId)
                delegate.completeTask(blockers.first(), succeeded = true)
                return startFailure
            }
        }
        var runnerInvoked = false
        val orchestrator = VoiceInteractionOrchestrator(clock, ids, racingCoordinator) {
            runnerInvoked = true
            OperationOutcome.completed(
                VoiceTurnOutcomeSummary("STOP_SPEAKING", "ENGLISH", null, false, false, false, false, "stop"),
            )
        }

        val outcome = orchestrator.processVoiceTurn(
            VoiceTurnCommand(sessionId, CorrelationId("conv-race"), "chk-race", 2_000L, 300L),
        )
        assertFalse(runnerInvoked)
        assertEquals(ExecutionStatus.FAILED, outcome.executionStatus)
        assertEquals(TaskState.FAILED, delegate.stateOf(racedTaskId!!))
        assertEquals(TaskState.RUNNING, delegate.stateOf(blockers[1]))
        assertEquals(2, scheduler.activeTaskCount())

        blockers.drop(1).forEach { delegate.completeTask(it, succeeded = true) }
        assertEquals(0, scheduler.activeTaskCount())
    }

    @Test
    fun `surfaces completeTask failure without discarding cleanup error or masking original failure`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("voc-cf")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val scheduler = DefaultResourceScheduler(clock)
        val delegate = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = store,
            bufferLeaseManager = DefaultBufferLeaseManager(4, clock, ids),
        )
        val failingCompleteCoordinator = object : TaskCoordinator by delegate {
            override fun completeTask(
                taskId: TaskId,
                succeeded: Boolean,
                error: DomainError?,
            ): AppResult<TaskRecord> = AppResult.Failure(
                DomainError(
                    errorCode = "COORDINATOR_COMPLETE_FAILED",
                    category = ErrorCategory.INTERNAL_ERROR,
                    recoverable = false,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.ISOLATE,
                    taskId = taskId,
                    source = "FailingTaskCoordinator",
                    occurredAtMonotonicMs = clock.monotonicMillis(),
                    diagnosticMessage = "Simulated completeTask failure",
                ),
            )
        }

        // Case 1: stage succeeded, completeTask failed -> must NOT return COMPLETED silently
        val successStageOrch = VoiceInteractionOrchestrator(clock, ids, failingCompleteCoordinator) {
            OperationOutcome.completed(
                VoiceTurnOutcomeSummary("READ_TEXT_OCR", "ENGLISH", null, true, false, false, false, "ok"),
            )
        }
        val cleanFail = successStageOrch.processVoiceTurn(
            VoiceTurnCommand(sessionId, CorrelationId("conv-cf1"), "chk-1", 1_000L, 300L),
        )
        assertEquals(ExecutionStatus.FAILED, cleanFail.executionStatus)
        assertEquals("COORDINATOR_COMPLETE_FAILED", cleanFail.error?.errorCode)

        // Case 2: stage returned primary DomainError, completeTask failed -> preserve primary + attach cleanup
        val primaryErr = DomainError(
            errorCode = "ASR_STAGE_FAILED",
            category = ErrorCategory.RUNTIME_ERROR,
            recoverable = true,
            retryable = false,
            recommendedRecovery = RecoveryMechanism.RETRY,
            source = "VoiceTest",
            occurredAtMonotonicMs = 1_100L,
            diagnosticMessage = "Primary ASR error",
        )
        val failedStageOrch = VoiceInteractionOrchestrator(clock, ids, failingCompleteCoordinator) {
            OperationOutcome.failed(primaryErr)
        }
        val preservedPrimary = failedStageOrch.processVoiceTurn(
            VoiceTurnCommand(sessionId, CorrelationId("conv-cf2"), "chk-2", 1_100L, 300L),
        )
        assertEquals(ExecutionStatus.FAILED, preservedPrimary.executionStatus)
        assertEquals("ASR_STAGE_FAILED", preservedPrimary.error?.errorCode)
        assertTrue(preservedPrimary.error?.diagnosticMessage?.contains("COORDINATOR_COMPLETE_FAILED") == true)

        // Case 3: stage threw RuntimeException, completeTask failed -> exception not masked, cleanup suppressed
        val throwingStageOrch = VoiceInteractionOrchestrator(clock, ids, failingCompleteCoordinator) {
            error("original stage crash")
        }
        val thrown = assertThrows(IllegalStateException::class.java) {
            throwingStageOrch.processVoiceTurn(
                VoiceTurnCommand(sessionId, CorrelationId("conv-cf3"), "chk-3", 1_200L, 300L),
            )
        }
        assertEquals("original stage crash", thrown.message)
        assertTrue(thrown.suppressed.any { it.message?.contains("COORDINATOR_COMPLETE_FAILED") == true })
    }

    @Test
    fun `preserves TIMED_OUT outcome when CANCELLATION_REQUESTED carries timeout error`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("voc-to")
        val sessionId = ids.nextSessionId()
        val store = DefaultContextStore(clock).also { it.startSession(sessionId) }
        val leaseManager = DefaultBufferLeaseManager(4, clock, ids)
        val scheduler = DefaultResourceScheduler(clock)
        val coordinator = DefaultTaskCoordinator(clock, scheduler, store, leaseManager)

        val bufferId = ids.nextBufferId()
        leaseManager.allocate(
            BufferDescriptor(bufferId, sessionId, BufferPoolKind.LIVE_FRAME, 512L, 1_000L, 3_000L, 1L),
        )
        leaseManager.publish(bufferId)
        val lease = (leaseManager.acquireLease(bufferId, "voice-asr") as AppResult.Success).value
        val workId = ids.nextOperationId()

        var capturedTaskId: TaskId? = null
        val trackingIds = object : IdGenerator {
            override fun nextId(): String = ids.nextId()
            override fun nextTaskId(): TaskId = ids.nextTaskId().also { capturedTaskId = it }
        }
        val orchestrator = VoiceInteractionOrchestrator(clock, trackingIds, coordinator) {
            val tid = capturedTaskId!!
            assertTrue(coordinator.attachNativeWork(tid, lease, workId) is AppResult.Success)
            assertTrue(coordinator.timeoutTask(tid) is AppResult.Success)
            OperationOutcome.completed(
                VoiceTurnOutcomeSummary("READ_TEXT_OCR", "ENGLISH", null, true, false, false, false, "late"),
            )
        }

        val outcome = orchestrator.processVoiceTurn(
            VoiceTurnCommand(sessionId, CorrelationId("conv-to"), "chk-to", 1_000L, 400L),
        )
        assertEquals(TaskState.CANCELLATION_REQUESTED, coordinator.stateOf(capturedTaskId!!))
        assertEquals(ExecutionStatus.TIMED_OUT, outcome.executionStatus)

        assertTrue(coordinator.confirmNativeWorkCompleted(capturedTaskId!!, workId) is AppResult.Success)
        leaseManager.releaseLease(lease.leaseId)
        assertEquals(TaskState.TIMED_OUT, coordinator.stateOf(capturedTaskId!!))
        assertEquals(0, scheduler.activeTaskCount())
    }
}
