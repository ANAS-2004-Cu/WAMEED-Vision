package com.wameed.vision.core.application

import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import org.junit.jupiter.api.Assertions.assertEquals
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
}
