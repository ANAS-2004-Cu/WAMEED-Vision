package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Deterministic, thread-safe [SpeechPolicyPort] enforcing critical safety preemption (`P2-INT-003`),
 * anti-flooding deduplication with escalation override (`FR-043`, `AT-12`), and strict
 * monotonic expiry gating (`FR-066`).
 */
class PrioritySpeechPolicyDispatcher(
    private val clock: Clock,
    private val deduplicationWindowMs: Long = DEFAULT_DEDUP_WINDOW_MS,
) : SpeechPolicyPort {

    private data class DedupEntry(
        val spokenAtMonotonicMs: Long,
        val escalationRank: Int,
    )

    private val lock = Any()
    private val states = LinkedHashMap<OperationId, SpeechMessageState>()
    private val queue = ArrayList<SpeechDirective>()
    private val recentByDedupKey = HashMap<String, DedupEntry>()
    private var active: SpeechDirective? = null

    private val _statesFlow = MutableStateFlow<Map<OperationId, SpeechMessageState>>(emptyMap())
    private val _activeFlow = MutableStateFlow<SpeechDirective?>(null)

    override fun submit(directive: SpeechDirective): AppResult<SpeechMessageState> {
        val nowMs = clock.monotonicMillis()
        synchronized(lock) {
            releaseExpiredActive(nowMs)
            return when {
                isExpired(directive, nowMs) -> recordState(directive.messageId, SpeechMessageState.EXPIRED)
                isSuppressedDuplicate(directive, nowMs) ->
                    recordState(directive.messageId, SpeechMessageState.CANCELLED)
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
                releaseExpiredActive(nowMs)
                when {
                    isExpired(alertDirective, nowMs) ->
                        recordState(alertDirective.messageId, SpeechMessageState.EXPIRED)
                    isSuppressedDuplicate(alertDirective, nowMs) ->
                        recordState(alertDirective.messageId, SpeechMessageState.CANCELLED)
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
            shouldPreempt(incoming = directive, current = current) -> {
                states[current.messageId] = SpeechMessageState.INTERRUPTED
                startDirective(directive, nowMs)
            }
            else -> {
                queue.add(directive)
                recordState(directive.messageId, SpeechMessageState.QUEUED)
            }
        }
    }

    override fun cancelNormalSpeechByUser() {
        val nowMs = clock.monotonicMillis()
        synchronized(lock) {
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
                    iterator.remove()
                }
            }
            promoteNextQueued(nowMs)
            publishSnapshots()
        }
    }

    override fun markActiveCompleted() {
        val nowMs = clock.monotonicMillis()
        synchronized(lock) {
            active?.let { current ->
                states[current.messageId] = SpeechMessageState.COMPLETED
                active = null
            }
            promoteNextQueued(nowMs)
            publishSnapshots()
        }
    }

    override fun messageStates(): StateFlow<Map<OperationId, SpeechMessageState>> = _statesFlow.asStateFlow()

    override fun activeDirective(): StateFlow<SpeechDirective?> = _activeFlow.asStateFlow()

    private fun startDirective(directive: SpeechDirective, nowMs: Long): AppResult<SpeechMessageState> {
        active = directive
        recentByDedupKey[directive.deduplicationKey] = DedupEntry(nowMs, directive.escalationRank)
        return recordState(directive.messageId, SpeechMessageState.STARTED)
    }

    /** An expired directive must never keep blocking newer speech when no completion callback arrives. */
    private fun releaseExpiredActive(nowMs: Long) {
        val current = active ?: return
        if (isExpired(current, nowMs)) {
            states[current.messageId] = SpeechMessageState.EXPIRED
            active = null
            promoteNextQueued(nowMs)
        }
    }

    private fun promoteNextQueued(nowMs: Long) {
        if (active != null) return
        queue.sortWith(
            compareBy<SpeechDirective> { it.priorityClass.ordinal }
                .thenByDescending { it.escalationRank }
                .thenBy { it.createdAtMonotonicMs },
        )
        while (queue.isNotEmpty()) {
            val candidate = queue.removeAt(0)
            when {
                isExpired(candidate, nowMs) -> states[candidate.messageId] = SpeechMessageState.EXPIRED
                isSuppressedDuplicate(candidate, nowMs) -> states[candidate.messageId] = SpeechMessageState.CANCELLED
                else -> {
                    active = candidate
                    recentByDedupKey[candidate.deduplicationKey] = DedupEntry(nowMs, candidate.escalationRank)
                    states[candidate.messageId] = SpeechMessageState.STARTED
                    return
                }
            }
        }
    }

    private fun shouldPreempt(incoming: SpeechDirective, current: SpeechDirective): Boolean {
        val criticalPreemptsNonCritical = incoming.priorityClass == SpeechPriorityClass.CRITICAL_SAFETY_ALERT &&
            current.priorityClass != SpeechPriorityClass.CRITICAL_SAFETY_ALERT
        val escalationPreempts = incoming.priorityClass.ordinal < current.priorityClass.ordinal &&
            current.interruptible
        return criticalPreemptsNonCritical || escalationPreempts
    }

    private fun isExpired(directive: SpeechDirective, nowMs: Long): Boolean {
        val validUntil = directive.validUntilMonotonicMs
        return validUntil != null && nowMs >= validUntil
    }

    private fun isSuppressedDuplicate(directive: SpeechDirective, nowMs: Long): Boolean {
        val prior = recentByDedupKey[directive.deduplicationKey] ?: return false
        val withinWindow = (nowMs - prior.spokenAtMonotonicMs) < deduplicationWindowMs
        return withinWindow && directive.escalationRank <= prior.escalationRank
    }

    private fun recordState(id: OperationId, state: SpeechMessageState): AppResult<SpeechMessageState> {
        states[id] = state
        publishSnapshots()
        return AppResult.Success(state)
    }

    private fun publishSnapshots() {
        val oldest = states.keys.iterator()
        while (states.size > MAX_TRACKED_STATES && oldest.hasNext()) {
            oldest.next()
            oldest.remove()
        }
        _statesFlow.value = states.toMap()
        _activeFlow.value = active
    }

    companion object {
        const val DEFAULT_DEDUP_WINDOW_MS = 2_000L
        private const val MAX_TRACKED_STATES = 128
    }
}
