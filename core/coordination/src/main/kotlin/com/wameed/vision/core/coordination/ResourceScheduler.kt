package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.contracts.BufferLeaseState

/**
 * Arbitrates bounded compute, memory, and buffer-lease budgets across concurrent pipelines.
 */
interface ResourceScheduler {
    fun requestLease(
        resourceKey: String,
        leaseDurationMillis: Long,
    ): AppResult<BufferLease>

    fun releaseLease(leaseId: String): AppResult<BufferLeaseState>
}

/**
 * Time-bounded resource lease descriptor issued by [ResourceScheduler].
 */
data class BufferLease(
    val leaseId: String,
    val resourceKey: String,
    val state: BufferLeaseState,
    val expiresAtMonotonicMillis: Long,
)
