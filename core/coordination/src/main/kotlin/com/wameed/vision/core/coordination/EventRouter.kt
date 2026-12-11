package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.EventEnvelope

/**
 * Routes typed [EventEnvelope] instances across decoupled core boundaries without runtime coupling.
 */
interface EventRouter {
    fun <T : ContractPayload> publish(envelope: EventEnvelope<T>): AppResult<Unit>

    fun <T : ContractPayload> subscribe(
        payloadType: Class<T>,
        consumerId: String,
        handler: (EventEnvelope<T>) -> Unit,
    ): AppResult<SubscriptionHandle>
}

/**
 * Disposable registration handle returned by [EventRouter.subscribe].
 */
fun interface SubscriptionHandle {
    fun dispose()
}
