package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.DeadLetterOrIsolatedResultSink
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventValidator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe bounded event router backed by per-channel [Channel] instances,
 * time-windowed `eventId` deduplication, and upfront [EventValidator] enforcement (`P2-INT-019`).
 */
class DefaultEventRouter(
    private val clock: Clock,
    private val validator: EventValidator,
    private val isolatedResultSink: DeadLetterOrIsolatedResultSink = InMemoryIsolatedResultSink(),
    private val deduplicationWindowMs: Long = DEFAULT_DEDUP_WINDOW_MS,
    private val channelPolicies: Map<String, ChannelPolicy> = emptyMap(),
    private val defaultPolicy: ChannelPolicy = ChannelPolicy(DEFAULT_CHANNEL_CAPACITY, BufferOverflow.DROP_OLDEST),
) : EventRouter {

    private data class Subscriber<T : ContractPayload>(
        val consumerId: String,
        val payloadType: Class<T>,
        val handler: (EventEnvelope<T>) -> Unit,
    ) {
        @Suppress("UNCHECKED_CAST")
        fun tryDeliver(envelope: EventEnvelope<*>) {
            val payload = envelope.payload
            if (payload == null || payloadType.isInstance(payload)) {
                handler(envelope as EventEnvelope<T>)
            }
        }
    }

    private val channels = ConcurrentHashMap<String, Channel<EventEnvelope<*>>>()
    private val subscribers = ConcurrentHashMap<String, CopyOnWriteArrayList<Subscriber<*>>>()
    private val seenEvents = LinkedHashMap<EventId, Long>()
    private val dedupLock = Any()

    private val publishedCount = AtomicLong(0L)
    private val duplicateCount = AtomicLong(0L)
    private val rejectedInvalidCount = AtomicLong(0L)
    private val rejectedBackpressureCount = AtomicLong(0L)
    private val dispatchedCount = AtomicLong(0L)

    override fun <T : ContractPayload> publish(envelope: EventEnvelope<T>): AppResult<Unit> {
        val admissionError = validateEnvelope(envelope)
        return when {
            admissionError != null -> AppResult.Failure(admissionError)
            markIfDuplicate(envelope.eventId) -> {
                duplicateCount.incrementAndGet()
                AppResult.Success(Unit)
            }
            else -> enqueueNonBlocking(envelope)
        }
    }

    override suspend fun <T : ContractPayload> publishSuspending(envelope: EventEnvelope<T>): AppResult<Unit> {
        val admissionError = validateEnvelope(envelope)
        return when {
            admissionError != null -> AppResult.Failure(admissionError)
            markIfDuplicate(envelope.eventId) -> {
                duplicateCount.incrementAndGet()
                AppResult.Success(Unit)
            }
            else -> {
                channelFor(envelope.eventType).send(envelope)
                publishedCount.incrementAndGet()
                AppResult.Success(Unit)
            }
        }
    }

    override fun <T : ContractPayload> subscribe(
        eventType: String,
        payloadType: Class<T>,
        consumerId: String,
        handler: (EventEnvelope<T>) -> Unit,
    ): AppResult<SubscriptionHandle> {
        if (eventType.isBlank() || consumerId.isBlank()) {
            return AppResult.Failure(
                CoordinationErrors.build(
                    code = "INVALID_SUBSCRIPTION",
                    category = ErrorCategory.INPUT_ERROR,
                    source = "DefaultEventRouter",
                    nowMs = clock.monotonicMillis(),
                    message = "eventType and consumerId must not be blank",
                ),
            )
        }
        val entry = Subscriber(consumerId, payloadType, handler)
        val list = subscribers.computeIfAbsent(eventType) { CopyOnWriteArrayList() }
        list.add(entry)
        return AppResult.Success(SubscriptionHandle { list.remove(entry) })
    }

    override fun channelFlow(eventType: String): Flow<EventEnvelope<*>> =
        channelFor(eventType).receiveAsFlow()

    override fun dispatchPending(eventType: String): Int {
        val channel = channelFor(eventType)
        val activeSubscribers = subscribers[eventType].orEmpty()
        var count = 0
        while (true) {
            val next = channel.tryReceive().getOrNull() ?: break
            activeSubscribers.forEach { it.tryDeliver(next) }
            dispatchedCount.incrementAndGet()
            count++
        }
        return count
    }

    override fun startDispatchLoop(scope: CoroutineScope, eventType: String): Job {
        val channel = channelFor(eventType)
        return scope.launch {
            for (envelope in channel) {
                subscribers[eventType].orEmpty().forEach { it.tryDeliver(envelope) }
                dispatchedCount.incrementAndGet()
            }
        }
    }

    override fun metrics(): EventRouterMetrics = EventRouterMetrics(
        totalPublished = publishedCount.get(),
        totalDroppedAsDuplicate = duplicateCount.get(),
        totalRejectedInvalid = rejectedInvalidCount.get(),
        totalRejectedBackpressure = rejectedBackpressureCount.get(),
        totalDispatched = dispatchedCount.get(),
    )

    private fun <T : ContractPayload> validateEnvelope(envelope: EventEnvelope<T>): DomainError? {
        val validation = validator.validate(envelope)
        if (validation is AppResult.Failure) {
            rejectedInvalidCount.incrementAndGet()
            CoordinationErrors.isolate(
                sink = isolatedResultSink,
                sessionId = envelope.sessionId,
                reasonCode = "SCHEMA_VALIDATION_FAILED",
                payloadType = envelope.eventType,
                error = validation.error,
            )
            return validation.error
        }
        return null
    }

    private fun enqueueNonBlocking(envelope: EventEnvelope<*>): AppResult<Unit> {
        val result = channelFor(envelope.eventType).trySend(envelope)
        if (result.isSuccess) {
            publishedCount.incrementAndGet()
            return AppResult.Success(Unit)
        }
        rejectedBackpressureCount.incrementAndGet()
        return AppResult.Failure(
            CoordinationErrors.build(
                code = "EVENT_CHANNEL_BACKPRESSURE",
                category = ErrorCategory.RESOURCE_ERROR,
                source = "DefaultEventRouter",
                nowMs = clock.monotonicMillis(),
                message = "Channel '${envelope.eventType}' full under SUSPEND overflow policy",
            ).copy(taskId = envelope.taskId),
        )
    }

    private fun channelFor(eventType: String): Channel<EventEnvelope<*>> =
        channels.computeIfAbsent(eventType) {
            val policy = channelPolicies[eventType] ?: defaultPolicy
            Channel(capacity = policy.capacity, onBufferOverflow = policy.onBufferOverflow)
        }

    private fun markIfDuplicate(eventId: EventId): Boolean {
        val nowMs = clock.monotonicMillis()
        synchronized(dedupLock) {
            val iterator = seenEvents.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (nowMs - entry.value >= deduplicationWindowMs) {
                    iterator.remove()
                } else {
                    break
                }
            }
            if (seenEvents.containsKey(eventId)) {
                return true
            }
            seenEvents[eventId] = nowMs
            return false
        }
    }

    companion object {
        const val DEFAULT_CHANNEL_CAPACITY = 64
        const val DEFAULT_DEDUP_WINDOW_MS = 5_000L
    }
}
