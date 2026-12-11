package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.LeaseId
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferLeaseState
import com.wameed.vision.core.contracts.BufferRecord

internal class BufferSlot(
    val descriptor: BufferDescriptor,
    val allocatedAtMonotonicMs: Long,
) {
    var state: BufferLeaseState = BufferLeaseState.ALLOCATED
    var publishedAtMonotonicMs: Long? = null
    var expiredAtMonotonicMs: Long? = null
    var releasedAtMonotonicMs: Long? = null
    val activeLeases: MutableSet<LeaseId> = LinkedHashSet()
    val activeNativeWork: MutableSet<OperationId> = LinkedHashSet()

    fun toRecord(): BufferRecord = BufferRecord(
        descriptor = descriptor,
        state = state,
        activeLeaseCount = activeLeases.size,
        activeNativeWorkCount = activeNativeWork.size,
        allocatedAtMonotonicMs = allocatedAtMonotonicMs,
        publishedAtMonotonicMs = publishedAtMonotonicMs,
        expiredAtMonotonicMs = expiredAtMonotonicMs,
        releasedAtMonotonicMs = releasedAtMonotonicMs,
    )

    fun expireAt(nowMs: Long, onlyIfAlreadyExpired: Boolean = false) {
        if (state == BufferLeaseState.RELEASED) {
            return
        }
        if (!onlyIfAlreadyExpired && state != BufferLeaseState.EXPIRED) {
            state = BufferLeaseState.EXPIRED
            expiredAtMonotonicMs = nowMs
        }
        if (state == BufferLeaseState.EXPIRED && activeLeases.isEmpty() && activeNativeWork.isEmpty()) {
            state = BufferLeaseState.RELEASED
            releasedAtMonotonicMs = nowMs
        }
    }
}

internal fun <T> leaseFailure(code: String, message: String, nowMs: Long): AppResult<T> = AppResult.Failure(
    CoordinationErrors.build(
        code = code,
        category = ErrorCategory.RESOURCE_ERROR,
        source = "DefaultBufferLeaseManager",
        nowMs = nowMs,
        message = message,
    ),
)
