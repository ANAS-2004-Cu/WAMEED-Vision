package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PrioritySpeechPolicyDispatcherTest {

    @Test
    fun `P2-INT-003 critical safety alert interrupts active dialogue speech immediately`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("sp")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock, deduplicationWindowMs = 2_000L)

        val dialogue = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-1"),
            priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            interruptible = true,
            deduplicationKey = "dialogue-scene",
            textPayload = "You are in a hallway with doors on the left.",
            createdAtMonotonicMs = 1_000L,
            validUntilMonotonicMs = 5_000L,
        )
        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(dialogue) as AppResult.Success).value)

        val alert = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-2"),
            priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            interruptible = false,
            deduplicationKey = "hazard-stairs-down-ahead",
            textPayload = "Caution: stairs going down immediately ahead.",
            createdAtMonotonicMs = 1_100L,
            validUntilMonotonicMs = 2_000L,
            escalationRank = 4,
        )
        val alertResult = dispatcher.interruptActiveForCriticalAlert(alert)
        assertEquals(SpeechMessageState.STARTED, (alertResult as AppResult.Success).value)
        assertEquals(SpeechMessageState.INTERRUPTED, dispatcher.messageStates().value[dialogue.messageId])
        assertEquals(alert.messageId, dispatcher.activeDirective().value?.messageId)
    }

    @Test
    fun `expired directives never speak and duplicate alerts suppress unless escalated`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("dedup")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock, deduplicationWindowMs = 2_000L)

        // Expired directive -> EXPIRED without speaking
        val expired = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-exp"),
            priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            interruptible = false,
            deduplicationKey = "old-hazard",
            textPayload = "Stale hazard",
            createdAtMonotonicMs = 500L,
            validUntilMonotonicMs = 1_000L,
        )
        assertEquals(SpeechMessageState.EXPIRED, (dispatcher.submit(expired) as AppResult.Success).value)
        assertNull(dispatcher.activeDirective().value)

        // First alert starts
        val first = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-1"),
            priorityClass = SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE,
            interruptible = true,
            deduplicationKey = "obstacle-center",
            textPayload = "Obstacle near center.",
            createdAtMonotonicMs = 1_000L,
            validUntilMonotonicMs = 2_500L,
            escalationRank = 2,
        )
        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(first) as AppResult.Success).value)
        dispatcher.markActiveCompleted()

        // Same key & same rank within dedup window -> suppressed (CANCELLED)
        clock.advanceBy(500L)
        val duplicate = first.copy(messageId = ids.nextOperationId(), createdAtMonotonicMs = 1_500L)
        assertEquals(SpeechMessageState.CANCELLED, (dispatcher.submit(duplicate) as AppResult.Success).value)

        // Escalated rank within dedup window -> spoken!
        val escalated = first.copy(
            messageId = ids.nextOperationId(),
            priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            escalationRank = 4,
            createdAtMonotonicMs = 1_600L,
            validUntilMonotonicMs = 3_000L,
        )
        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(escalated) as AppResult.Success).value)
    }
}
