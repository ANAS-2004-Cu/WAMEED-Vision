package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechDiscardListener
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.speech.SpeechPromotionListener
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CopyOnWriteArrayList

internal object SpeechPolicyHelpers {
    data class DedupEntry(
        val spokenAtMonotonicMs: Long,
        val escalationRank: Int,
    )

    data class QueuePromotionResult(
        val promoted: SpeechDirective?,
        val discarded: List<Pair<SpeechDirective, SpeechMessageState>>,
    )

    fun notifyListeners(
        promotionListeners: CopyOnWriteArrayList<SpeechPromotionListener>,
        discardListeners: CopyOnWriteArrayList<SpeechDiscardListener>,
        result: QueuePromotionResult,
    ) {
        for ((directive, finalState) in result.discarded) {
            discardListeners.forEach { it.onDirectiveDiscarded(directive, finalState) }
        }
        val promoted = result.promoted ?: return
        promotionListeners.forEach { it.onDirectivePromoted(promoted) }
    }

    fun isSuppressedDuplicate(
        recentByDedupKey: Map<String, DedupEntry>,
        deduplicationWindowMs: Long,
        directive: SpeechDirective,
        nowMs: Long,
    ): Boolean {
        val prior = recentByDedupKey[directive.deduplicationKey] ?: return false
        val withinWindow = (nowMs - prior.spokenAtMonotonicMs) < deduplicationWindowMs
        return withinWindow && directive.escalationRank <= prior.escalationRank
    }

    fun shouldPreempt(incoming: SpeechDirective, current: SpeechDirective): Boolean {
        val criticalPreemptsNonCritical = incoming.priorityClass == SpeechPriorityClass.CRITICAL_SAFETY_ALERT &&
            current.priorityClass != SpeechPriorityClass.CRITICAL_SAFETY_ALERT
        val escalationPreempts = incoming.priorityClass.ordinal < current.priorityClass.ordinal &&
            current.interruptible
        return criticalPreemptsNonCritical || escalationPreempts
    }

    fun isDirectiveExpired(directive: SpeechDirective, nowMs: Long): Boolean {
        val validUntil = directive.validUntilMonotonicMs
        return validUntil != null && nowMs >= validUntil
    }

    data class SnapshotSink(
        val states: MutableMap<OperationId, SpeechMessageState>,
        val statesFlow: MutableStateFlow<Map<OperationId, SpeechMessageState>>,
        val activeFlow: MutableStateFlow<SpeechDirective?>,
    )

    fun recordStateSnapshot(
        sink: SnapshotSink,
        active: SpeechDirective?,
        id: OperationId,
        state: SpeechMessageState,
    ): AppResult<SpeechMessageState> {
        sink.states[id] = state
        sink.statesFlow.value = sink.states.toMap()
        sink.activeFlow.value = active
        return AppResult.Success(state)
    }
}
