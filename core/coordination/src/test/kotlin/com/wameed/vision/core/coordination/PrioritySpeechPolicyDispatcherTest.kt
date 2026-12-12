package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechDiscardListener
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.speech.SpeechPromotionListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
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

    @Test
    fun `completeIfActive clears only matching directive and promotes queued without clobbering preemption`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("cid")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock, deduplicationWindowMs = 2_000L)

        val alert1 = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-a1"),
            priorityClass = SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE,
            interruptible = true,
            deduplicationKey = "a1",
            textPayload = "Potential hazard ahead.",
            createdAtMonotonicMs = 1_000L,
            validUntilMonotonicMs = 5_000L,
            escalationRank = 1,
        )
        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(alert1) as AppResult.Success).value)

        // Higher-priority critical alert preempts alert1
        val alert2 = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-a2"),
            priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            interruptible = false,
            deduplicationKey = "a2",
            textPayload = "Immediate hazard ahead.",
            createdAtMonotonicMs = 1_100L,
            validUntilMonotonicMs = 5_000L,
            escalationRank = 4,
        )
        val preemptResult = dispatcher.interruptActiveForCriticalAlert(alert2) as AppResult.Success
        assertEquals(SpeechMessageState.STARTED, preemptResult.value)

        // Completing stale alert1 id must NOT clobber alert2
        assertEquals(false, dispatcher.completeIfActive(alert1.messageId))
        assertEquals(alert2.messageId, dispatcher.activeDirective().value?.messageId)

        // Queued normal dialogue waits while critical alert2 is active, then promotes when alert2 completes
        val dialogue = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-d1"),
            priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            interruptible = true,
            deduplicationKey = "d1",
            textPayload = "Checking environment.",
            createdAtMonotonicMs = 1_200L,
            validUntilMonotonicMs = 5_000L,
        )
        assertEquals(SpeechMessageState.QUEUED, (dispatcher.submit(dialogue) as AppResult.Success).value)
        assertEquals(true, dispatcher.completeIfActive(alert2.messageId))
        assertEquals(dialogue.messageId, dispatcher.activeDirective().value?.messageId)
        assertEquals(SpeechMessageState.STARTED, dispatcher.messageStates().value[dialogue.messageId])
    }

    @Test
    fun `cancelIfActive fences against mismatched ids and notifies promotion listener outside lock`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("sp-c")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock, deduplicationWindowMs = 2_000L)
        val promotedIds = mutableListOf<String>()
        var reentrantActiveObserved: String? = null
        val registration = dispatcher.registerPromotionListener(
            SpeechPromotionListener { promoted ->
                promotedIds.add(promoted.messageId.value)
                // Re-entering dispatcher proves lock is NOT held while notifying listener
                reentrantActiveObserved = dispatcher.activeDirective().value?.messageId?.value
            },
        )

        val critical = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-crit"),
            priorityClass = SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            interruptible = false,
            deduplicationKey = "hazard-edge",
            textPayload = "Edge ahead.",
            createdAtMonotonicMs = 1_000L,
            validUntilMonotonicMs = 5_000L,
        )
        val queuedDialogue = SpeechDirective(
            messageId = ids.nextOperationId(),
            correlationId = CorrelationId("c-dlg"),
            priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            interruptible = true,
            deduplicationKey = "dlg-after",
            textPayload = "Reading sign.",
            createdAtMonotonicMs = 1_100L,
            validUntilMonotonicMs = 5_000L,
        )

        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(critical) as AppResult.Success).value)
        assertEquals(SpeechMessageState.QUEUED, (dispatcher.submit(queuedDialogue) as AppResult.Success).value)

        // Mismatched messageId must not cancel active alert
        assertFalse(dispatcher.cancelIfActive(queuedDialogue.messageId))
        assertEquals(critical.messageId, dispatcher.activeDirective().value?.messageId)

        // Cancelling active critical alert marks it CANCELLED and promotes queued dialogue
        assertTrue(dispatcher.cancelIfActive(critical.messageId))
        assertEquals(SpeechMessageState.CANCELLED, dispatcher.messageStates().value[critical.messageId])
        assertEquals(listOf(queuedDialogue.messageId.value), promotedIds)
        assertEquals(queuedDialogue.messageId.value, reentrantActiveObserved)
        assertEquals(SpeechMessageState.STARTED, dispatcher.messageStates().value[queuedDialogue.messageId])

        // Closing registration stops subsequent notifications
        registration.close()
        assertTrue(dispatcher.completeIfActive(queuedDialogue.messageId))
        assertNull(dispatcher.activeDirective().value)
        assertEquals(1, promotedIds.size)
    }

    @Test
    fun `cancelIfActive default fails safely without clearing active or queued directives`() {
        val ids = DeterministicIdGenerator("sp-def")
        val d1 = SpeechDirective(
            ids.nextOperationId(), CorrelationId("c-1"), SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            true, "k1", "Text 1", 1_000L, 5_000L,
        )
        var bulkCancelInvoked = false
        val stubPort = object : SpeechPolicyPort {
            private val activeFlow = MutableStateFlow<SpeechDirective?>(d1)
            private val statesFlow = MutableStateFlow(mapOf(d1.messageId to SpeechMessageState.STARTED))
            override fun submit(directive: SpeechDirective) = AppResult.Success(SpeechMessageState.QUEUED)
            override fun interruptActiveForCriticalAlert(alertDirective: SpeechDirective) =
                AppResult.Success(SpeechMessageState.STARTED)
            override fun cancelNormalSpeechByUser() {
                bulkCancelInvoked = true
            }
            override fun markActiveCompleted() = Unit
            override fun messageStates(): StateFlow<Map<OperationId, SpeechMessageState>> = statesFlow.asStateFlow()
            override fun activeDirective(): StateFlow<SpeechDirective?> = activeFlow.asStateFlow()
        }

        assertFalse(stubPort.cancelIfActive(d1.messageId))
        assertFalse(bulkCancelInvoked)
        assertEquals(d1.messageId, stubPort.activeDirective().value?.messageId)
        assertEquals(SpeechMessageState.STARTED, stubPort.messageStates().value[d1.messageId])
    }

    @Test
    fun `cancelIfActive and queue discard listener notify outside lock without dropping queued items`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("sp-disc")
        val dispatcher = PrioritySpeechPolicyDispatcher(clock, deduplicationWindowMs = 2_000L)
        val discardedEvents = mutableListOf<Pair<OperationId, SpeechMessageState>>()
        dispatcher.registerDiscardListener(
            SpeechDiscardListener { directive, finalState ->
                discardedEvents.add(directive.messageId to finalState)
            },
        )

        val alert = SpeechDirective(
            ids.nextOperationId(), CorrelationId("c-al"), SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            false, "al", "Alert", 1_000L, 5_000L,
        )
        val expiringQueued = SpeechDirective(
            ids.nextOperationId(), CorrelationId("c-exp"), SpeechPriorityClass.AMBIENT_DESCRIPTION,
            true, "exp", "Face", 1_000L, 1_500L,
        )
        val survivingQueued = SpeechDirective(
            ids.nextOperationId(), CorrelationId("c-surv"), SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            true, "surv", "Answer", 1_100L, 5_000L,
        )

        assertEquals(SpeechMessageState.STARTED, (dispatcher.submit(alert) as AppResult.Success).value)
        assertEquals(SpeechMessageState.QUEUED, (dispatcher.submit(expiringQueued) as AppResult.Success).value)
        assertEquals(SpeechMessageState.QUEUED, (dispatcher.submit(survivingQueued) as AppResult.Success).value)

        clock.advanceBy(1_000L) // expiringQueued now past validUntil=1500
        assertTrue(dispatcher.cancelIfActive(alert.messageId))
        assertEquals(SpeechMessageState.CANCELLED, dispatcher.messageStates().value[alert.messageId])
        assertEquals(SpeechMessageState.EXPIRED, dispatcher.messageStates().value[expiringQueued.messageId])
        assertEquals(SpeechMessageState.STARTED, dispatcher.messageStates().value[survivingQueued.messageId])
        assertEquals(listOf(expiringQueued.messageId to SpeechMessageState.EXPIRED), discardedEvents)
        assertEquals(survivingQueued.messageId, dispatcher.activeDirective().value?.messageId)
    }
}
