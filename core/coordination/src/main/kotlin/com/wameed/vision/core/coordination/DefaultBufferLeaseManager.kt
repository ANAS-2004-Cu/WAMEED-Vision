package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.LeaseId
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferDropReason
import com.wameed.vision.core.contracts.BufferLeaseManager
import com.wameed.vision.core.contracts.BufferLeaseState
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.contracts.BufferPoolMetrics
import com.wameed.vision.core.contracts.BufferRecord
import com.wameed.vision.core.contracts.LeaseToken
import com.wameed.vision.core.contracts.NativeWorkToken

/**
 * Thread-safe deterministic [BufferLeaseManager] enforcing `ALLOCATED -> PUBLISHED -> LEASED -> EXPIRED -> RELEASED`,
 * reference-counted multi-consumer read leases, native work pinning (`P2-INT-024`),
 * bounded latest-frame replacement (`ADR-009`), and single idempotent structured release (`ADR-011`).
 */
class DefaultBufferLeaseManager(
    private val capacity: Int,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
) : BufferLeaseManager {

    init {
        require(capacity > 0) { "Buffer pool capacity must be > 0, got $capacity" }
    }

    private data class TrackedLease(val token: LeaseToken, var released: Boolean = false)
    private data class TrackedNativeWork(val token: NativeWorkToken, var completed: Boolean = false)

    private val lock = Any()
    private val slots = LinkedHashMap<BufferId, BufferSlot>()
    private val leases = HashMap<LeaseId, TrackedLease>()
    private val nativeWorks = HashMap<OperationId, TrackedNativeWork>()
    private val dropCounts = HashMap<BufferDropReason, Long>()
    private var highWaterMark: Int = 0

    override fun allocate(descriptor: BufferDescriptor): AppResult<BufferRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            expireDueBuffersInternal(nowMs)
            pruneReleasedHistory()
            val existing = slots[descriptor.bufferId]
            when {
                existing != null && existing.state != BufferLeaseState.RELEASED -> {
                    dropCounts[BufferDropReason.REJECTED_INVALID_BUFFER] =
                        (dropCounts[BufferDropReason.REJECTED_INVALID_BUFFER] ?: 0L) + 1L
                    leaseFailure("DUPLICATE_BUFFER_ID", "Buffer '${descriptor.bufferId}' already active", nowMs)
                }
                !ensurePoolCapacityFor(descriptor, nowMs) -> {
                    dropCounts[BufferDropReason.POOL_EXHAUSTED] =
                        (dropCounts[BufferDropReason.POOL_EXHAUSTED] ?: 0L) + 1L
                    leaseFailure("BUFFER_POOL_EXHAUSTED", "Buffer pool at capacity ($capacity)", nowMs)
                }
                else -> {
                    val slot = BufferSlot(descriptor, nowMs)
                    slots[descriptor.bufferId] = slot
                    val activeCount = slots.values.count { it.state != BufferLeaseState.RELEASED }
                    if (activeCount > highWaterMark) {
                        highWaterMark = activeCount
                    }
                    AppResult.Success(slot.toRecord())
                }
            }
        }
    }

    override fun publish(bufferId: BufferId): AppResult<BufferRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val slot = slots[bufferId]
            when {
                slot == null -> leaseFailure("UNKNOWN_BUFFER", "Unknown buffer '$bufferId'", nowMs)
                slot.state != BufferLeaseState.ALLOCATED -> leaseFailure(
                    "INVALID_PUBLISH_TRANSITION",
                    "Cannot publish buffer '$bufferId' from state ${slot.state}",
                    nowMs,
                )
                else -> {
                    slot.state = BufferLeaseState.PUBLISHED
                    slot.publishedAtMonotonicMs = nowMs
                    AppResult.Success(slot.toRecord())
                }
            }
        }
    }

    override fun acquireLease(bufferId: BufferId, consumerId: String): AppResult<LeaseToken> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val slot = slots[bufferId]
            when {
                slot == null -> leaseFailure("UNKNOWN_BUFFER", "Unknown buffer '$bufferId'", nowMs)
                slot.descriptor.validUntilMonotonicMs <= nowMs && slot.state != BufferLeaseState.RELEASED -> {
                    slot.expireAt(nowMs)
                    dropCounts[BufferDropReason.EXPIRED_BEFORE_CONSUME] =
                        (dropCounts[BufferDropReason.EXPIRED_BEFORE_CONSUME] ?: 0L) + 1L
                    leaseFailure("BUFFER_EXPIRED", "Buffer '$bufferId' TTL expired before lease acquisition", nowMs)
                }
                slot.state != BufferLeaseState.PUBLISHED && slot.state != BufferLeaseState.LEASED -> leaseFailure(
                    "BUFFER_NOT_LEASEABLE",
                    "Buffer '$bufferId' cannot be leased in state ${slot.state}",
                    nowMs,
                )
                else -> {
                    val token = LeaseToken(
                        leaseId = idGenerator.nextLeaseId(),
                        bufferId = bufferId,
                        consumerId = consumerId,
                        acquiredAtMonotonicMs = nowMs,
                        validUntilMonotonicMs = slot.descriptor.validUntilMonotonicMs,
                        isReadOnly = true,
                    )
                    slot.activeLeases.add(token.leaseId)
                    slot.state = BufferLeaseState.LEASED
                    leases[token.leaseId] = TrackedLease(token)
                    AppResult.Success(token)
                }
            }
        }
    }

    override fun attachNativeWork(leaseId: LeaseId, taskId: TaskId, workId: OperationId): AppResult<NativeWorkToken> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val trackedLease = leases[leaseId]
            val slot = trackedLease?.let { slots[it.token.bufferId] }
            val existingWork = nativeWorks[workId]
            when {
                trackedLease == null || trackedLease.released ->
                    leaseFailure("INVALID_OR_RELEASED_LEASE", "Lease '$leaseId' is not active", nowMs)
                slot == null ->
                    leaseFailure("UNKNOWN_BUFFER", "Unknown buffer '${trackedLease.token.bufferId}'", nowMs)
                slot.state == BufferLeaseState.EXPIRED || slot.state == BufferLeaseState.RELEASED ->
                    leaseFailure("BUFFER_EXPIRED_FOR_NATIVE_WORK", "Buffer in state ${slot.state}", nowMs)
                existingWork != null -> AppResult.Success(existingWork.token)
                else -> {
                    val token = NativeWorkToken(workId, taskId, slot.descriptor.bufferId, leaseId, nowMs)
                    slot.activeNativeWork.add(workId)
                    nativeWorks[workId] = TrackedNativeWork(token)
                    AppResult.Success(token)
                }
            }
        }
    }

    override fun confirmNativeWorkCompleted(workId: OperationId): AppResult<BufferRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val tracked = nativeWorks[workId]
            val slot = tracked?.let { slots[it.token.bufferId] }
            when {
                tracked == null -> leaseFailure("UNKNOWN_NATIVE_WORK", "Unknown native work '$workId'", nowMs)
                slot == null -> leaseFailure("UNKNOWN_BUFFER", "Unknown buffer '${tracked.token.bufferId}'", nowMs)
                else -> {
                    if (!tracked.completed) {
                        tracked.completed = true
                        slot.activeNativeWork.remove(workId)
                        slot.expireAt(nowMs, onlyIfAlreadyExpired = true)
                    }
                    AppResult.Success(slot.toRecord())
                }
            }
        }
    }

    override fun releaseLease(leaseId: LeaseId): AppResult<BufferRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val tracked = leases[leaseId]
            val slot = tracked?.let { slots[it.token.bufferId] }
            when {
                tracked == null -> leaseFailure("UNKNOWN_LEASE", "Unknown lease '$leaseId'", nowMs)
                slot == null -> leaseFailure("UNKNOWN_BUFFER", "Unknown buffer '${tracked.token.bufferId}'", nowMs)
                else -> {
                    if (!tracked.released) {
                        tracked.released = true
                        slot.activeLeases.remove(leaseId)
                        if (slot.state == BufferLeaseState.LEASED && slot.activeLeases.isEmpty()) {
                            when {
                                slot.descriptor.validUntilMonotonicMs <= nowMs -> slot.expireAt(nowMs)
                                slot.activeNativeWork.isEmpty() -> slot.state = BufferLeaseState.PUBLISHED
                            }
                        } else {
                            slot.expireAt(nowMs, onlyIfAlreadyExpired = true)
                        }
                    }
                    AppResult.Success(slot.toRecord())
                }
            }
        }
    }

    override fun expire(bufferId: BufferId): AppResult<BufferRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val slot = slots[bufferId]
            if (slot == null) {
                leaseFailure("UNKNOWN_BUFFER", "Unknown buffer '$bufferId'", nowMs)
            } else {
                slot.expireAt(nowMs)
                AppResult.Success(slot.toRecord())
            }
        }
    }

    override fun expireDueBuffers(): List<BufferRecord> =
        synchronized(lock) { expireDueBuffersInternal(clock.monotonicMillis()) }

    override fun invalidateSession(sessionId: SessionId): List<BufferRecord> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val affected = mutableListOf<BufferRecord>()
            for (slot in slots.values) {
                if (slot.descriptor.sessionId == sessionId && slot.state != BufferLeaseState.RELEASED) {
                    val hadNoConsumers = slot.activeLeases.isEmpty() && slot.activeNativeWork.isEmpty()
                    slot.expireAt(nowMs)
                    if (hadNoConsumers) {
                        dropCounts[BufferDropReason.SESSION_CLOSED] =
                            (dropCounts[BufferDropReason.SESSION_CLOSED] ?: 0L) + 1L
                    }
                    affected.add(slot.toRecord())
                }
            }
            affected
        }
    }

    override fun stateOf(bufferId: BufferId): BufferLeaseState? =
        synchronized(lock) { slots[bufferId]?.state }

    override fun recordOf(bufferId: BufferId): BufferRecord? =
        synchronized(lock) { slots[bufferId]?.toRecord() }

    override fun metrics(): BufferPoolMetrics {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val activeAllocated = slots.values.count { it.state != BufferLeaseState.RELEASED }
            val activeLeases = leases.values.filter { !it.released }
            val maxAge = activeLeases.maxOfOrNull { (nowMs - it.token.acquiredAtMonotonicMs).coerceAtLeast(0L) } ?: 0L
            BufferPoolMetrics(
                capacity = capacity,
                highWaterMark = highWaterMark,
                activeAllocatedCount = activeAllocated,
                outstandingLeaseCount = activeLeases.size,
                maxLeaseAgeMs = maxAge,
                dropCountsByReason = dropCounts.toMap(),
            )
        }
    }

    private fun ensurePoolCapacityFor(incoming: BufferDescriptor, nowMs: Long): Boolean {
        val activeCount = slots.values.count { it.state != BufferLeaseState.RELEASED }
        val supersedingCandidate = if (activeCount >= capacity && incoming.poolKind == BufferPoolKind.LIVE_FRAME) {
            slots.values.firstOrNull { slot ->
                slot.descriptor.poolKind == BufferPoolKind.LIVE_FRAME &&
                    slot.state == BufferLeaseState.PUBLISHED &&
                    slot.activeLeases.isEmpty() &&
                    slot.activeNativeWork.isEmpty()
            }
        } else {
            null
        }
        return when {
            activeCount < capacity -> true
            supersedingCandidate != null -> {
                supersedingCandidate.expireAt(nowMs)
                dropCounts[BufferDropReason.SUPERSEDED_LATEST_FRAME] =
                    (dropCounts[BufferDropReason.SUPERSEDED_LATEST_FRAME] ?: 0L) + 1L
                true
            }
            else -> false
        }
    }

    /** Keeps only recent released buffers so a long walk does not grow memory frame by frame. */
    private fun pruneReleasedHistory() {
        if (slots.size <= MAX_RETAINED_SLOTS) return
        val stale = slots.entries
            .filter { it.value.state == BufferLeaseState.RELEASED }
            .take(slots.size - MAX_RETAINED_SLOTS)
            .map { it.key }
        stale.forEach(slots::remove)
        leases.values.removeAll { it.released && it.token.bufferId !in slots }
        nativeWorks.values.removeAll { it.completed }
    }

    private fun expireDueBuffersInternal(nowMs: Long): List<BufferRecord> {
        val updated = mutableListOf<BufferRecord>()
        for (slot in slots.values) {
            val isLiveAndDue = slot.state != BufferLeaseState.RELEASED &&
                slot.state != BufferLeaseState.EXPIRED &&
                slot.descriptor.validUntilMonotonicMs <= nowMs
            if (isLiveAndDue) {
                slot.expireAt(nowMs)
                updated.add(slot.toRecord())
            }
        }
        return updated
    }

    private companion object {
        const val MAX_RETAINED_SLOTS = 64
    }
}
