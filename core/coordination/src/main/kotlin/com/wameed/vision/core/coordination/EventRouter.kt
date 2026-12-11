package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.EventEnvelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow

/**
 * Explicit bounded queue policy per event channel (`ADR-002`, `ADR-009`).
 */
data class ChannelPolicy(
    val capacity: Int,
    val onBufferOverflow: BufferOverflow,
) {
    init {
        require(capacity > 0) { "Channel capacity must be > 0, got $capacity" }
    }
}

/**
 * Telemetry snapshot exported by [EventRouter].
 */
data class EventRouterMetrics(
    val totalPublished: Long,
    val totalDroppedAsDuplicate: Long,
    val totalRejectedInvalid: Long,
    val totalRejectedBackpressure: Long,
    val totalDispatched: Long,
)

/**
 * Routes typed [EventEnvelope] instances across decoupled core boundaries without runtime coupling.
 */
interface EventRouter {
    fun <T : ContractPayload> publish(envelope: EventEnvelope<T>): AppResult<Unit>

    suspend fun <T : ContractPayload> publishSuspending(envelope: EventEnvelope<T>): AppResult<Unit>

    fun <T : ContractPayload> subscribe(
        eventType: String,
        payloadType: Class<T>,
        consumerId: String,
        handler: (EventEnvelope<T>) -> Unit,
    ): AppResult<SubscriptionHandle>

    fun channelFlow(eventType: String): Flow<EventEnvelope<*>>

    fun dispatchPending(eventType: String): Int

    fun startDispatchLoop(scope: CoroutineScope, eventType: String): Job

    fun metrics(): EventRouterMetrics
}

/**
 * Disposable registration handle returned by [EventRouter.subscribe].
 */
fun interface SubscriptionHandle {
    fun dispose()
}
