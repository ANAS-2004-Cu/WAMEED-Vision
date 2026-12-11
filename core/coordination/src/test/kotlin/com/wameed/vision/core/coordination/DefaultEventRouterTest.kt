package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DefaultEventRouterTest {
    private data class DetectionPayload(val label: String) : ContractPayload

    private val clock = FakeClock(initialMonotonicMs = 1_000L)

    private fun buildEnvelope(
        eventId: EventId,
        sessionId: SessionId,
        sequence: Long,
        label: String = "door",
        status: String = "OBSERVED",
    ): EventEnvelope<DetectionPayload> = EventEnvelope(
        eventId = eventId,
        schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
        eventType = "perception.detection.result",
        producer = "detector-cpu",
        sessionId = sessionId,
        correlationId = CorrelationId("corr-$sequence"),
        captureTimeMonotonicMs = clock.monotonicMillis(),
        producedAtMonotonicMs = clock.monotonicMillis(),
        producedAtWallClockMs = clock.wallClockMillis(),
        sourceSequence = sequence,
        coordinateFrame = CoordinateFrame.CAMERA_OPTICAL_FRAME,
        validity = EvidenceValidity(
            freshness = Freshness.FRESH,
            completeness = EvidenceCompleteness.COMPLETE,
            captureTimeMonotonicMs = clock.monotonicMillis(),
            validUntilMonotonicMs = clock.monotonicMillis() + 500L,
        ),
        status = status,
        payload = DetectionPayload(label),
    )

    @Test
    fun `P2-INT-019 router isolates disallowed status and unsupported schemaVersion without crashing`() {
        val ids = DeterministicIdGenerator("evt")
        val sink = InMemoryIsolatedResultSink()
        val router = DefaultEventRouter(
            clock = clock,
            validator = EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock),
            isolatedResultSink = sink,
        )
        val received = mutableListOf<String>()
        router.subscribe(
            eventType = "perception.detection.result",
            payloadType = DetectionPayload::class.java,
            consumerId = "safety-consumer",
        ) { env -> received.add(env.payload?.label.orEmpty()) }

        val sessionId = ids.nextSessionId()
        val badStatus = router.publish(
            buildEnvelope(ids.nextEventId(), sessionId, 1L, status = "UNREGISTERED_STATUS"),
        )
        assertTrue(badStatus is AppResult.Failure)
        assertEquals(ErrorCategory.DATA_ERROR, (badStatus as AppResult.Failure).error.category)

        val badVersion = router.publish(
            buildEnvelope(ids.nextEventId(), sessionId, 2L).copy(schemaVersion = "2.0.0"),
        )
        assertTrue(badVersion is AppResult.Failure)

        val valid = router.publish(buildEnvelope(ids.nextEventId(), sessionId, 3L, label = "stairs"))
        assertTrue(valid is AppResult.Success)
        assertEquals(1, router.dispatchPending("perception.detection.result"))
        assertEquals(listOf("stairs"), received)
        assertEquals(2, sink.records().size)
        assertEquals(2L, router.metrics().totalRejectedInvalid)
    }

    @Test
    fun `DROP_OLDEST and DROP_LATEST channel overflow policies retain expected events`() {
        val ids = DeterministicIdGenerator("ovr")
        val sessionId = ids.nextSessionId()
        val validator = EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock)
        val topic = "perception.detection.result"

        val dropOldest = DefaultEventRouter(
            clock = clock,
            validator = validator,
            channelPolicies = mapOf(topic to ChannelPolicy(2, BufferOverflow.DROP_OLDEST)),
        )
        val oldestLabels = mutableListOf<String>()
        dropOldest.subscribe(topic, DetectionPayload::class.java, "c1") { oldestLabels.add(it.payload!!.label) }
        listOf("a", "b", "c", "d").forEachIndexed { idx, label ->
            dropOldest.publish(buildEnvelope(ids.nextEventId(), sessionId, idx.toLong(), label = label))
        }
        dropOldest.dispatchPending(topic)
        assertEquals(listOf("c", "d"), oldestLabels)

        val dropLatest = DefaultEventRouter(
            clock = clock,
            validator = validator,
            channelPolicies = mapOf(topic to ChannelPolicy(2, BufferOverflow.DROP_LATEST)),
        )
        val latestLabels = mutableListOf<String>()
        dropLatest.subscribe(topic, DetectionPayload::class.java, "c2") { latestLabels.add(it.payload!!.label) }
        listOf("a", "b", "c", "d").forEachIndexed { idx, label ->
            dropLatest.publish(buildEnvelope(ids.nextEventId(), sessionId, idx.toLong(), label = label))
        }
        dropLatest.dispatchPending(topic)
        assertEquals(listOf("a", "b"), latestLabels)
    }

    @Test
    fun `SUSPEND channel overflow rejects non-blocking when full and suspends until consumed`() = runTest {
        val ids = DeterministicIdGenerator("susp")
        val sessionId = ids.nextSessionId()
        val topic = "perception.detection.result"
        val router = DefaultEventRouter(
            clock = clock,
            validator = EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock),
            channelPolicies = mapOf(topic to ChannelPolicy(1, BufferOverflow.SUSPEND)),
        )

        val firstPub = router.publish(buildEnvelope(ids.nextEventId(), sessionId, 1L, label = "first"))
        assertTrue(firstPub is AppResult.Success)
        val backpressure = router.publish(buildEnvelope(ids.nextEventId(), sessionId, 2L, label = "blocked"))
        assertTrue(backpressure is AppResult.Failure)
        assertEquals(ErrorCategory.RESOURCE_ERROR, (backpressure as AppResult.Failure).error.category)

        val deferredPublish = async {
            router.publishSuspending(buildEnvelope(ids.nextEventId(), sessionId, 3L, label = "awaited"))
        }
        val firstFromFlow = router.channelFlow(topic).first()
        assertEquals("first", (firstFromFlow.payload as DetectionPayload).label)
        assertTrue(deferredPublish.await() is AppResult.Success)
        val secondFromFlow = router.channelFlow(topic).first()
        assertEquals("awaited", (secondFromFlow.payload as DetectionPayload).label)
    }

    @Test
    fun `time windowed deduplication drops duplicate eventId but never drops distinct eventIds`() {
        val ids = DeterministicIdGenerator("dup")
        val sessionId = ids.nextSessionId()
        val router = DefaultEventRouter(
            clock = clock,
            validator = EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock),
            deduplicationWindowMs = 500L,
        )
        val delivered = mutableListOf<EventId>()
        router.subscribe("perception.detection.result", DetectionPayload::class.java, "c") {
            delivered.add(it.eventId)
        }

        val repeatedId = EventId("same-id-1")
        val distinctId = EventId("distinct-id-2")

        router.publish(buildEnvelope(repeatedId, sessionId, 1L, label = "curb"))
        router.publish(buildEnvelope(repeatedId, sessionId, 1L, label = "curb"))
        router.publish(buildEnvelope(distinctId, sessionId, 2L, label = "curb"))

        clock.advanceBy(600L)
        router.publish(buildEnvelope(repeatedId, sessionId, 3L, label = "curb"))

        router.dispatchPending("perception.detection.result")
        assertEquals(listOf(repeatedId, distinctId, repeatedId), delivered)
        assertEquals(1L, router.metrics().totalDroppedAsDuplicate)
    }
}
