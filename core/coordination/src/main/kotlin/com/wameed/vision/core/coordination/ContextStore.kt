package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.domain.SafetyDecisionRecord
import kotlinx.coroutines.flow.StateFlow

/**
 * Snapshot stored in [ContextStore] for an arbitrary typed coordination key.
 */
data class ContextEntry<out T>(
    val key: String,
    val sessionId: SessionId,
    val sourceId: String,
    val sourceSequence: Long,
    val captureTimeMonotonicMs: Long,
    val validUntilMonotonicMs: Long,
    val validity: EvidenceValidity,
    val value: T,
    val conflictingValues: Map<String, @UnsafeVariance T> = emptyMap(),
)

/**
 * Input update descriptor submitted to [ContextStore.putContext].
 */
data class ContextUpdate<out T : Any>(
    val key: String,
    val sourceId: String,
    val sessionId: SessionId,
    val sourceSequence: Long,
    val captureTimeMonotonicMs: Long,
    val validUntilMonotonicMs: Long,
    val completeness: EvidenceCompleteness,
    val value: T,
    val taskId: TaskId? = null,
    val missingOrUncertainReasons: List<String> = emptyList(),
)

/**
 * Bounded, session-scoped coordination state snapshot store enforcing freshness,
 * monotonic sequence/timestamp ordering (`P2-INT-009`), and explicit conflict preservation.
 */
interface ContextStore {
    val safetyDecisionFlow: StateFlow<SafetyDecisionRecord>

    fun startSession(sessionId: SessionId)

    fun stopSession(sessionId: SessionId)

    fun activeSessionId(): SessionId?

    fun <T : Any> putContext(update: ContextUpdate<T>): AppResult<ContextEntry<T>>

    fun getContext(key: String): ContextEntry<*>?

    fun recordSafetyDecision(
        sessionId: SessionId,
        sourceId: String,
        sourceSequence: Long,
        record: SafetyDecisionRecord,
        taskId: TaskId? = null,
    ): AppResult<SafetyDecisionRecord>

    fun currentSafetyDecision(): SafetyDecisionRecord
}
