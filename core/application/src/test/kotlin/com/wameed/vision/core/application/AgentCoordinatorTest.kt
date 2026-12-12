package com.wameed.vision.core.application

import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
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
