package com.wameed.vision.core.contracts

import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.IdempotencyKey
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId

/**
 * Marker for typed payloads carried inside an [EventEnvelope].
 */
interface ContractPayload

/**
 * Root marker for architectural port interfaces decoupling core logic from platform adapters.
 */
interface Port

/**
 * Marker for inbound port boundaries entering the core application.
 */
interface InboundPort : Port

/**
 * Marker for outbound port boundaries implemented by runtime, perception, storage, or output adapters.
 */
interface OutboundPort : Port

/**
 * Tracks side-effect execution keys to prevent duplicate execution on retries (`Phase 2`, Sec. 5).
 */
interface IdempotencyStore : Port {
    fun hasExecuted(key: IdempotencyKey): Boolean

    fun tryAcquire(key: IdempotencyKey, taskId: TaskId, nowMonotonicMs: Long): Boolean

    fun markCompleted(key: IdempotencyKey, nowMonotonicMs: Long)

    fun release(key: IdempotencyKey)
}

/**
 * Diagnostic record for late, invalid, or post-cancellation results isolated away from live context.
 */
data class IsolatedResultRecord(
    val taskId: TaskId?,
    val operationId: OperationId?,
    val sessionId: SessionId?,
    val reasonCode: String,
    val receivedAtMonotonicMs: Long,
    val payloadType: String?,
    val error: DomainError? = null,
)

/**
 * Sink capturing late native results, post-cancellation outputs, or schema-rejected envelopes
 * without contaminating `ContextStore` or triggering user-facing side effects (`P2-INT-019`, `P2-INT-024`).
 */
interface DeadLetterOrIsolatedResultSink : Port {
    fun isolate(record: IsolatedResultRecord)

    fun records(): List<IsolatedResultRecord>
}
