package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.ErrorCategory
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Deterministic, thread-safe [SpeechPolicyPort] enforcing critical safety preemption (`P2-INT-003`),
 * anti-flooding deduplication with escalation override (`FR-043`, `AT-12`), and strict
 * monotonic expiry gating (`FR-066`).
 */
class PrioritySpeechPolicyDispatcher(
    private val clock: Clock,
    private val deduplicationWindowMs: Long = DEFAULT_DEDUP_WINDOW_MS,
) : SpeechPolicyPort {

    private val lock = Any()
    private val states = LinkedHashMap<OperationId, SpeechMessageState>()
    private val queue = ArrayList<SpeechDirective>()
    private val recentByDedupKey = HashMap<String, SpeechPolicyHelpers.DedupEntry>()
    private var active: SpeechDirective? = null

    private val _statesFlow = MutableStateFlow<Map<OperationId, SpeechMessageState>>(emptyMap())
    private val _activeFlow = MutableStateFlow<SpeechDirective?>(null)
    private val snapshotSink = SpeechPolicyHelpers.SnapshotSink(states, _statesFlow, _activeFlow)
    private val promotionListeners = CopyOnWriteArrayList<SpeechPromotionListener>()
    private val discardListeners = CopyOnWriteArrayList<SpeechDiscardListener>()

    override fun registerPromotionListener(listener: SpeechPromotionListener): AutoCloseable {
        promotionListeners.add(listener)
        return AutoCloseable { promotionListeners.remove(listener) }
    }

    override fun registerDiscardListener(listener: SpeechDiscardListener): AutoCloseable {
        discardListeners.add(listener)
        return AutoCloseable { discardListeners.remove(listener) }
    }

    override fun submit(directive: SpeechDirective): AppResult<SpeechMessageState> {
        val nowMs = clock.monotonicMillis()
        synchronized(lock) {
            return when {
                SpeechPolicyHelpers.isDirectiveExpired(directive, nowMs) ->
                    SpeechPolicyHelpers.recordStateSnapshot(
                        snapshotSink, active, directive.messageId, SpeechMessageState.EXPIRED,
                    )
                SpeechPolicyHelpers.isSuppressedDuplicate(recentByDedupKey, deduplicationWindowMs, directive, nowMs) ->
                    SpeechPolicyHelpers.recordStateSnapshot(
                        snapshotSink, active, directive.messageId, SpeechMessageState.CANCELLED,
                    )
                else -> dispatchValidatedDirective(directive, nowMs)
            }
        }
    }

    override fun interruptActiveForCriticalAlert(alertDirective: SpeechDirective): AppResult<SpeechMessageState> {
        val nowMs = clock.monotonicMillis()
        return if (alertDirective.priorityClass != SpeechPriorityClass.CRITICAL_SAFETY_ALERT) {
            AppResult.Failure(
                CoordinationErrors.build(
                    code = "CRITICAL_ALERT_PRIORITY_REQUIRED",
                    category = ErrorCategory.INPUT_ERROR,
                    source = "PrioritySpeechPolicyDispatcher",
                    nowMs = nowMs,
                    message = "interruptActiveForCriticalAlert requires CRITICAL_SAFETY_ALERT",
                ),
            )
        } else {
            synchronized(lock) {
                when {
                    SpeechPolicyHelpers.isDirectiveExpired(alertDirective, nowMs) ->
                        SpeechPolicyHelpers.recordStateSnapshot(
                            snapshotSink, active, alertDirective.messageId, SpeechMessageState.EXPIRED,
                        )
                    SpeechPolicyHelpers.isSuppressedDuplicate(
                        recentByDedupKey,
                        deduplicationWindowMs,
                        alertDirective,
                        nowMs,
                    ) ->
                        SpeechPolicyHelpers.recordStateSnapshot(
                            snapshotSink, active, alertDirective.messageId, SpeechMessageState.CANCELLED,
                        )
                    else -> {
                        active?.let { current ->
                            if (current.messageId != alertDirective.messageId) {
                                states[current.messageId] = SpeechMessageState.INTERRUPTED
                            }
                        }
                        startDirective(alertDirective, nowMs)
                    }
                }
            }
        }
    }

    private fun dispatchValidatedDirective(
        directive: SpeechDirective,
        nowMs: Long,
    ): AppResult<SpeechMessageState> {
        val current = active
        return when {
            current == null -> startDirective(directive, nowMs)
            SpeechPolicyHelpers.shouldPreempt(incoming = directive, current = current) -> {
                states[current.messageId] = SpeechMessageState.INTERRUPTED
                startDirective(directive, nowMs)
            }
            else -> {
                queue.add(directive)
                SpeechPolicyHelpers.recordStateSnapshot(
                    snapshotSink, active, directive.messageId, SpeechMessageState.QUEUED,
                )
            }
        }
    }

    override fun cancelNormalSpeechByUser() {
        val nowMs = clock.monotonicMillis()
        val transition = synchronized(lock) {
            val cancelledQueued = ArrayList<Pair<SpeechDirective, SpeechMessageState>>()
            val current = active
            if (current != null && current.priorityClass.ordinal >= SpeechPriorityClass.USER_COMMAND_DIALOGUE.ordinal) {
                states[current.messageId] = SpeechMessageState.CANCELLED
                active = null
            }
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val queued = iterator.next()
                if (queued.priorityClass.ordinal >= SpeechPriorityClass.USER_COMMAND_DIALOGUE.ordinal) {
                    states[queued.messageId] = SpeechMessageState.CANCELLED
                    cancelledQueued.add(queued to SpeechMessageState.CANCELLED)
                    iterator.remove()
                }
            }
            promoteNextAndPublishLocked(nowMs, cancelledQueued)
        }
        SpeechPolicyHelpers.notifyListeners(promotionListeners, discardListeners, transition)
    }

    override fun markActiveCompleted() {
        val nowMs = clock.monotonicMillis()
        val transition = synchronized(lock) {
            active?.let { current ->
                states[current.messageId] = SpeechMessageState.COMPLETED
                active = null
            }
            promoteNextAndPublishLocked(nowMs)
        }
        SpeechPolicyHelpers.notifyListeners(promotionListeners, discardListeners, transition)
    }

    override fun completeIfActive(messageId: OperationId): Boolean =
        finishActiveIfMatches(messageId, SpeechMessageState.COMPLETED)

    override fun cancelIfActive(messageId: OperationId): Boolean =
        finishActiveIfMatches(messageId, SpeechMessageState.CANCELLED)

    override fun messageStates(): StateFlow<Map<OperationId, SpeechMessageState>> = _statesFlow.asStateFlow()

    override fun activeDirective(): StateFlow<SpeechDirective?> = _activeFlow.asStateFlow()

    private fun finishActiveIfMatches(
        messageId: OperationId,
        terminalState: SpeechMessageState,
    ): Boolean {
        val nowMs = clock.monotonicMillis()
        var matched = false
        val transition = synchronized(lock) {
            val current = active
            if (current != null && current.messageId == messageId) {
                matched = true
                states[current.messageId] = terminalState
                active = null
                promoteNextAndPublishLocked(nowMs)
            } else {
                SpeechPolicyHelpers.QueuePromotionResult(promoted = null, discarded = emptyList())
            }
        }
        SpeechPolicyHelpers.notifyListeners(promotionListeners, discardListeners, transition)
        return matched
    }

    private fun startDirective(directive: SpeechDirective, nowMs: Long): AppResult<SpeechMessageState> {
        active = directive
        recentByDedupKey[directive.deduplicationKey] =
            SpeechPolicyHelpers.DedupEntry(nowMs, directive.escalationRank)
        return SpeechPolicyHelpers.recordStateSnapshot(
            snapshotSink, active, directive.messageId, SpeechMessageState.STARTED,
        )
    }

    private fun promoteNextAndPublishLocked(
        nowMs: Long,
        discarded: MutableList<Pair<SpeechDirective, SpeechMessageState>> = ArrayList(),
    ): SpeechPolicyHelpers.QueuePromotionResult {
        var promoted: SpeechDirective? = null
        val expIter = queue.iterator()
        while (expIter.hasNext()) {
            val item = expIter.next()
            if (SpeechPolicyHelpers.isDirectiveExpired(item, nowMs)) {
                states[item.messageId] = SpeechMessageState.EXPIRED
                discarded.add(item to SpeechMessageState.EXPIRED)
                expIter.remove()
            }
        }
        if (active == null && queue.isNotEmpty()) {
            queue.sortWith(
                compareBy<SpeechDirective> { it.priorityClass.ordinal }
                    .thenByDescending { it.escalationRank }
                    .thenBy { it.createdAtMonotonicMs },
            )
            while (queue.isNotEmpty() && promoted == null) {
                val candidate = queue.removeAt(0)
                val isDup = SpeechPolicyHelpers.isSuppressedDuplicate(
                    recentByDedupKey,
                    deduplicationWindowMs,
                    candidate,
                    nowMs,
                )
                if (isDup) {
                    states[candidate.messageId] = SpeechMessageState.CANCELLED
                    discarded.add(candidate to SpeechMessageState.CANCELLED)
                } else {
                    active = candidate
                    recentByDedupKey[candidate.deduplicationKey] =
                        SpeechPolicyHelpers.DedupEntry(nowMs, candidate.escalationRank)
                    states[candidate.messageId] = SpeechMessageState.STARTED
                    promoted = candidate
                }
            }
        }
        _statesFlow.value = states.toMap()
        _activeFlow.value = active
        return SpeechPolicyHelpers.QueuePromotionResult(promoted = promoted, discarded = discarded)
    }

    companion object {
        const val DEFAULT_DEDUP_WINDOW_MS = 2_000L
    }
}
