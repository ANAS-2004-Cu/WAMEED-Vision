package com.wameed.vision.core.contracts

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.LeaseId
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId

/**
 * Pool classification separating continuous bounded live frames from on-demand snapshot leases (`ADR-009`).
 */
enum class BufferPoolKind {
    LIVE_FRAME,
    SNAPSHOT_FRAME,
    AUDIO_PCM,
    TENSOR,
}

/**
 * Categorized buffer drop/rejection telemetry reasons.
 */
enum class BufferDropReason {
    POOL_EXHAUSTED,
    SUPERSEDED_LATEST_FRAME,
    EXPIRED_BEFORE_CONSUME,
    REJECTED_INVALID_BUFFER,
    SESSION_CLOSED,
}

/**
 * Immutable metadata describing a pooled buffer slot.
 */
data class BufferDescriptor(
    val bufferId: BufferId,
    val sessionId: SessionId,
    val poolKind: BufferPoolKind,
    val byteSize: Long,
    val captureTimeMonotonicMs: Long,
    val validUntilMonotonicMs: Long,
    val sourceSequence: Long,
    val coordinateFrame: CoordinateFrame = CoordinateFrame.IMAGE_FRAME,
) {
    init {
        require(byteSize >= 0L) { "byteSize must be non-negative" }
        require(validUntilMonotonicMs >= captureTimeMonotonicMs) {
            "validUntilMonotonicMs must be >= captureTimeMonotonicMs"
        }
        require(sourceSequence >= 0L) { "sourceSequence must be non-negative" }
    }
}

/**
 * Read-only reference-counted consumer lease token issued for a published buffer.
 */
data class LeaseToken(
    val leaseId: LeaseId,
    val bufferId: BufferId,
    val consumerId: String,
    val acquiredAtMonotonicMs: Long,
    val validUntilMonotonicMs: Long,
    val isReadOnly: Boolean = true,
) {
    init {
        require(consumerId.isNotBlank()) { "consumerId must not be blank" }
    }
}

/**
 * Tracks in-flight native/JNI work attached to a [LeaseToken].
 *
 * A buffer in [BufferLeaseState.EXPIRED] MUST NOT transition to [BufferLeaseState.RELEASED]
 * until every attached [NativeWorkToken] confirms completion (`P2-INT-024`).
 */
data class NativeWorkToken(
    val workId: OperationId,
    val taskId: TaskId,
    val bufferId: BufferId,
    val leaseId: LeaseId,
    val startedAtMonotonicMs: Long,
)

/**
 * Snapshot telemetry exported by [BufferLeaseManager].
 */
data class BufferPoolMetrics(
    val capacity: Int,
    val highWaterMark: Int,
    val activeAllocatedCount: Int,
    val outstandingLeaseCount: Int,
    val maxLeaseAgeMs: Long,
    val dropCountsByReason: Map<BufferDropReason, Long>,
)

/**
 * Observable lifecycle record for a managed buffer slot.
 */
data class BufferRecord(
    val descriptor: BufferDescriptor,
    val state: BufferLeaseState,
    val activeLeaseCount: Int,
    val activeNativeWorkCount: Int,
    val allocatedAtMonotonicMs: Long,
    val publishedAtMonotonicMs: Long? = null,
    val expiredAtMonotonicMs: Long? = null,
    val releasedAtMonotonicMs: Long? = null,
)

/**
 * Boundary contract managing bounded buffer allocation, reference-counted multi-consumer leases,
 * native work pins, TTL expiration, and single structured cleanup (`ADR-011`, `P2-INT-024`).
 */
interface BufferLeaseManager : Port {
    fun allocate(descriptor: BufferDescriptor): AppResult<BufferRecord>

    fun publish(bufferId: BufferId): AppResult<BufferRecord>

    fun acquireLease(bufferId: BufferId, consumerId: String): AppResult<LeaseToken>

    fun attachNativeWork(leaseId: LeaseId, taskId: TaskId, workId: OperationId): AppResult<NativeWorkToken>

    fun confirmNativeWorkCompleted(workId: OperationId): AppResult<BufferRecord>

    fun releaseLease(leaseId: LeaseId): AppResult<BufferRecord>

    fun expire(bufferId: BufferId): AppResult<BufferRecord>

    fun expireDueBuffers(): List<BufferRecord>

    fun invalidateSession(sessionId: SessionId): List<BufferRecord>

    fun stateOf(bufferId: BufferId): BufferLeaseState?

    fun recordOf(bufferId: BufferId): BufferRecord?

    fun metrics(): BufferPoolMetrics
}
