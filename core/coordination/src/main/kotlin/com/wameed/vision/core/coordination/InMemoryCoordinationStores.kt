package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.IdempotencyKey
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.contracts.DeadLetterOrIsolatedResultSink
import com.wameed.vision.core.contracts.IdempotencyStore
import com.wameed.vision.core.contracts.IsolatedResultRecord
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Thread-safe in-memory [IdempotencyStore] tracking acquired and completed side-effect keys.
 */
class InMemoryIdempotencyStore : IdempotencyStore {
    private enum class EntryState {
        IN_FLIGHT,
        COMPLETED,
    }

    private data class Entry(
        val taskId: TaskId,
        val state: EntryState,
        val updatedAtMonotonicMs: Long,
    )

    private val entries = ConcurrentHashMap<IdempotencyKey, Entry>()

    override fun hasExecuted(key: IdempotencyKey): Boolean =
        entries[key]?.state == EntryState.COMPLETED

    override fun tryAcquire(key: IdempotencyKey, taskId: TaskId, nowMonotonicMs: Long): Boolean =
        entries.putIfAbsent(key, Entry(taskId, EntryState.IN_FLIGHT, nowMonotonicMs)) == null

    override fun markCompleted(key: IdempotencyKey, nowMonotonicMs: Long) {
        entries.compute(key) { _, existing ->
            Entry(
                taskId = existing?.taskId ?: TaskId("unknown"),
                state = EntryState.COMPLETED,
                updatedAtMonotonicMs = nowMonotonicMs,
            )
        }
    }

    override fun release(key: IdempotencyKey) {
        entries.remove(key)
    }
}

/**
 * Thread-safe bounded in-memory [DeadLetterOrIsolatedResultSink] preserving late,
 * post-cancellation, or schema-invalid outputs for diagnostics without contaminating `ContextStore`.
 */
class InMemoryIsolatedResultSink(
    private val maxEntries: Int = DEFAULT_MAX_ISOLATED_RECORDS,
) : DeadLetterOrIsolatedResultSink {
    private val stored = CopyOnWriteArrayList<IsolatedResultRecord>()
    private val lock = Any()

    override fun isolate(record: IsolatedResultRecord) {
        synchronized(lock) {
            if (stored.size >= maxEntries) {
                stored.removeAt(0)
            }
            stored.add(record)
        }
    }

    override fun records(): List<IsolatedResultRecord> = stored.toList()

    companion object {
        const val DEFAULT_MAX_ISOLATED_RECORDS = 256
    }
}
