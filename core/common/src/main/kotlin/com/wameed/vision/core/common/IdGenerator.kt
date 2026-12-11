package com.wameed.vision.core.common

/** Unique identifier for an event envelope used for deduplication and tracing. */
@JvmInline
value class EventId(val value: String) {
    init {
        require(value.isNotBlank()) { "EventId must not be blank" }
    }

    override fun toString(): String = value
}

/** Unique identifier for an active awareness or interaction session. */
@JvmInline
value class SessionId(val value: String) {
    init {
        require(value.isNotBlank()) { "SessionId must not be blank" }
    }

    override fun toString(): String = value
}

/** Unique identifier for a coordinated task lifecycle. */
@JvmInline
value class TaskId(val value: String) {
    init {
        require(value.isNotBlank()) { "TaskId must not be blank" }
    }

    override fun toString(): String = value
}

/** End-to-end correlation identifier linking a user or frame trigger to downstream outputs. */
@JvmInline
value class CorrelationId(val value: String) {
    init {
        require(value.isNotBlank()) { "CorrelationId must not be blank" }
    }

    override fun toString(): String = value
}

/** Unique identifier for a single operation or tool invocation. */
@JvmInline
value class OperationId(val value: String) {
    init {
        require(value.isNotBlank()) { "OperationId must not be blank" }
    }

    override fun toString(): String = value
}

/** Deterministic key preventing duplicate side-effect execution across retries. */
@JvmInline
value class IdempotencyKey(val value: String) {
    init {
        require(value.isNotBlank()) { "IdempotencyKey must not be blank" }
    }

    override fun toString(): String = value
}

/** Unique identifier for a pooled or zero-copy frame/tensor buffer. */
@JvmInline
value class BufferId(val value: String) {
    init {
        require(value.isNotBlank()) { "BufferId must not be blank" }
    }

    override fun toString(): String = value
}

/** Unique identifier for a consumer lease token on a [BufferId]. */
@JvmInline
value class LeaseId(val value: String) {
    init {
        require(value.isNotBlank()) { "LeaseId must not be blank" }
    }

    override fun toString(): String = value
}

/**
 * Abstraction for generating opaque correlation, event, task, and lease identifiers.
 */
fun interface IdGenerator {
    /** Produces a new unique identifier string. */
    fun nextId(): String

    fun nextEventId(): EventId = EventId(nextId())

    fun nextSessionId(): SessionId = SessionId(nextId())

    fun nextTaskId(): TaskId = TaskId(nextId())

    fun nextCorrelationId(): CorrelationId = CorrelationId(nextId())

    fun nextOperationId(): OperationId = OperationId(nextId())

    fun nextIdempotencyKey(): IdempotencyKey = IdempotencyKey(nextId())

    fun nextBufferId(): BufferId = BufferId(nextId())

    fun nextLeaseId(): LeaseId = LeaseId(nextId())
}
