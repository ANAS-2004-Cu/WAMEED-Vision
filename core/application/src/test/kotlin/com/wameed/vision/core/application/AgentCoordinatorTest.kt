package com.wameed.vision.core.application

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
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
import java.util.concurrent.CancellationException
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

class AgentCoordinatorTest {

    @Test
    fun `handleQuery schedules interactive foreground task and returns grounded summary`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("agorch")
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock),
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        val agentCoordinator = AgentCoordinator(clock, ids, coordinator) { cmd ->
            OperationOutcome.completed(
                AgentQuerySummary(
                    executionStatus = ExecutionStatus.COMPLETED,
                    resolvedGoals = listOf("SEARCH_PERSONAL_OBJECT", "REQUEST_INDOOR_GUIDANCE"),
                    safetyState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
                    composedResponseText = "Keys found for ${cmd.profileIdValue}",
                    executedToolIds = listOf("memory.search_object", "navigation.guidance"),
                ),
            )
        }

        val res = runSuspend {
            agentCoordinator.handleQuery(
                AgentQueryCommand(
                    sessionId = SessionId("sess-agent"),
                    profileIdValue = "user-a",
                    queryText = "فين المفاتيح ووديني ليها",
                ),
            )
        }
        assertEquals(ExecutionStatus.COMPLETED, res.executionStatus)
        assertEquals(2, res.value?.resolvedGoals?.size)
    }

    @Test
    fun `handleQuery rejects expired deadline cleanly`() {
        val clock = FakeClock(initialMonotonicMs = 5_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("agorch2")
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock),
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        val agentCoordinator = AgentCoordinator(clock, ids, coordinator) {
            val emptySummary = AgentQuerySummary(
                ExecutionStatus.COMPLETED,
                emptyList(),
                SafetyDecisionState.INSUFFICIENT_EVIDENCE,
                "",
            )
            OperationOutcome.completed(emptySummary)
        }

        val res = runSuspend {
            agentCoordinator.handleQuery(
                AgentQueryCommand(
                    sessionId = SessionId("sess-agent"),
                    profileIdValue = "user-a",
                    queryText = "find wallet",
                    deadlineMonotonicMs = 4_000L,
                ),
            )
        }
        assertEquals(ExecutionStatus.REJECTED, res.executionStatus)
    }

    @Test
    fun `supports sequential agent queries and frees scheduler slots across failures and cancellation`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("agseq")
        val scheduler = DefaultResourceScheduler(clock)
        val coordinator = DefaultTaskCoordinator(
            clock = clock,
            scheduler = scheduler,
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        var mode = "OK"
        var lastCancelledId: com.wameed.vision.core.common.TaskId? = null
        val trackingIds = object : com.wameed.vision.core.common.IdGenerator {
            override fun nextId(): String = ids.nextId()
            override fun nextTaskId(): com.wameed.vision.core.common.TaskId =
                ids.nextTaskId().also { lastCancelledId = it }
        }
        val trackedCoordinator = AgentCoordinator(clock, trackingIds, coordinator) { cmd ->
            when (mode) {
                "CANCEL" -> throw CancellationException("cancelled")
                "THROW" -> error("agent crash")
                else -> OperationOutcome.completed(
                    AgentQuerySummary(
                        executionStatus = ExecutionStatus.COMPLETED,
                        resolvedGoals = listOf("READ_SCENE_PERCEPTION"),
                        safetyState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
                        composedResponseText = "ok-${cmd.queryText}",
                    ),
                )
            }
        }

        for (i in 1..6) {
            val res = runSuspend {
                trackedCoordinator.handleQuery(AgentQueryCommand(SessionId("sess-seq"), "user-a", "q-$i"))
            }
            assertEquals(ExecutionStatus.COMPLETED, res.executionStatus)
        }
        assertEquals(0, scheduler.activeTaskCount())

        mode = "THROW"
        assertThrows(IllegalStateException::class.java) {
            runSuspend {
                trackedCoordinator.handleQuery(AgentQueryCommand(SessionId("sess-seq"), "user-a", "q-throw"))
            }
        }
        assertEquals(TaskState.FAILED, coordinator.stateOf(lastCancelledId!!))
        assertEquals(0, scheduler.activeTaskCount())

        mode = "CANCEL"
        assertThrows(CancellationException::class.java) {
            runSuspend {
                trackedCoordinator.handleQuery(AgentQueryCommand(SessionId("sess-seq"), "user-a", "q-cancel"))
            }
        }
        assertEquals(0, scheduler.activeTaskCount())
        assertEquals(TaskState.CANCELLED, coordinator.stateOf(lastCancelledId!!))
    }

    @Test
    fun `agent coordinator surfaces cancellation cleanup failure via suppressed exception`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("ag-cf")
        val delegate = DefaultTaskCoordinator(
            clock = clock,
            scheduler = DefaultResourceScheduler(clock),
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        val failingCancelCoord = object : TaskCoordinator by delegate {
            override fun requestCancellation(taskId: TaskId, reasonCode: String): AppResult<TaskRecord> =
                AppResult.Failure(
                    DomainError(
                        errorCode = "CANCEL_CLEANUP_FAILED",
                        category = ErrorCategory.INTERNAL_ERROR,
                        recoverable = false,
                        retryable = false,
                        recommendedRecovery = RecoveryMechanism.ISOLATE,
                        taskId = taskId,
                        source = "FailingCoordinator",
                        occurredAtMonotonicMs = clock.monotonicMillis(),
                        diagnosticMessage = "Cancellation RPC failed",
                    ),
                )
        }
        val failingCancelAgent = AgentCoordinator(clock, ids, failingCancelCoord) {
            throw CancellationException("caller cancelled")
        }
        val thrownCancel = assertThrows(CancellationException::class.java) {
            runSuspend {
                failingCancelAgent.handleQuery(AgentQueryCommand(SessionId("sess-cf"), "u", "cancel"))
            }
        }
        assertEquals("caller cancelled", thrownCancel.message)
        assertTrue(thrownCancel.suppressed.any { it.message?.contains("CANCEL_CLEANUP_FAILED") == true })
    }

    @Test
    fun `agent coordinator prevents queued to admitted slot leak on startTask failure`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L, initialWallClockMs = 10_000L)
        val ids = DeterministicIdGenerator("ag-race")
        val raceScheduler = DefaultResourceScheduler(clock)
        val raceDelegate = DefaultTaskCoordinator(
            clock = clock,
            scheduler = raceScheduler,
            contextStore = DefaultContextStore(clock),
            bufferLeaseManager = DefaultBufferLeaseManager(2, clock, ids),
        )
        val blockers = (1..3).map { idx ->
            ids.nextTaskId().also { id ->
                raceDelegate.submit(
                    CoordinatedTaskDescriptor(
                        id,
                        SessionId("sess-race"),
                        PriorityClass.INTERACTIVE_FOREGROUND,
                        idx + 1L,
                    ),
                )
                raceDelegate.startTask(id)
            }
        }
        var racedId: TaskId? = null
        val raceCoord = object : TaskCoordinator by raceDelegate {
            override fun startTask(taskId: TaskId): AppResult<TaskRecord> {
                racedId = taskId
                val res = raceDelegate.startTask(taskId)
                raceDelegate.completeTask(blockers.first(), succeeded = true)
                return res
            }
        }
        var executed = false
        val raceAgent = AgentCoordinator(clock, ids, raceCoord) {
            executed = true
            OperationOutcome.completed(
                AgentQuerySummary(
                    ExecutionStatus.COMPLETED,
                    emptyList(),
                    SafetyDecisionState.INSUFFICIENT_EVIDENCE,
                    "",
                ),
            )
        }
        val raceOut = runSuspend {
            raceAgent.handleQuery(AgentQueryCommand(SessionId("sess-race"), "u", "test"))
        }
        assertFalse(executed)
        assertEquals(ExecutionStatus.FAILED, raceOut.executionStatus)
        assertEquals(TaskState.FAILED, raceDelegate.stateOf(racedId!!))
        assertEquals(2, raceScheduler.activeTaskCount())
        blockers.drop(1).forEach { raceDelegate.completeTask(it, succeeded = true) }
        assertEquals(0, raceScheduler.activeTaskCount())
    }

    private fun <T> runSuspend(block: suspend () -> T): T {
        var outcome: Result<T>? = null
        block.startCoroutine(
            object : Continuation<T> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<T>) {
                    outcome = result
                }
            },
        )
        return outcome!!.getOrThrow()
    }
}
