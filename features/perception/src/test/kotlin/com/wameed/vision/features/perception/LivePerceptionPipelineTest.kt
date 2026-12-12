package com.wameed.vision.features.perception

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferLeaseState
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.OcrReadRequest
import com.wameed.vision.core.contracts.platform.CameraFrameMetadata
import com.wameed.vision.core.contracts.platform.PixelFormatType
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultEventRouter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LivePerceptionPipelineTest {

    private class StubEpochGuard(private val sessionId: SessionId) : SessionEpochGuard {
        override fun currentEpoch(): Long = 1L
        override fun currentSessionId(): SessionId = sessionId
        override fun advanceEpochOnProcessStart(): SessionId = sessionId
        override fun isSessionValid(sessionId: SessionId): Boolean = sessionId == this.sessionId
        override fun isHandleValid(sessionId: SessionId, bufferId: BufferId): Boolean = isSessionValid(sessionId)
    }

    private fun allocatePublishedFrame(
        leaseManager: DefaultBufferLeaseManager,
        sessionId: SessionId,
        bufferId: BufferId,
        seq: Long,
        captureMs: Long,
    ): CameraFrameMetadata {
        leaseManager.allocate(
            BufferDescriptor(bufferId, sessionId, BufferPoolKind.LIVE_FRAME, 1024L, captureMs, captureMs + 1000L, seq),
        )
        leaseManager.publish(bufferId)
        return CameraFrameMetadata(
            bufferId = bufferId,
            sessionId = sessionId,
            sourceSequence = seq,
            captureTimeMonotonicMs = captureMs,
            rotationDegrees = 0,
            width = 640,
            height = 480,
            pixelFormat = PixelFormatType.YUV_420_888,
            coordinateFrame = CoordinateFrame.IMAGE_FRAME,
        )
    }

    @Test
    fun `pipeline distinguishes static vs moving tracks releases leases and rejects stale frames`() {
        val harness = createPipelineHarness()

        // Frame 1: stationary obstacle + person
        val buf1 = harness.ids.nextBufferId()
        val f1 = allocatePublishedFrame(harness.leaseManager, harness.sessionId, buf1, 1L, 1_000L)
        val res1 = harness.pipeline.processFrame(
            f1,
            features = mapOf(
                "detection_count" to 2.0,
                "det_0_category" to HazardCategoryHint.GENERAL_OBSTACLE.ordinal.toDouble(),
                "det_0_left" to 0.1, "det_0_top" to 0.4, "det_0_right" to 0.3, "det_0_bottom" to 0.8,
                "det_1_category" to HazardCategoryHint.PERSON.ordinal.toDouble(),
                "det_1_left" to 0.5, "det_1_top" to 0.3, "det_1_right" to 0.7, "det_1_bottom" to 0.7,
            ),
        )
        assertTrue(res1 is AppResult.Success)
        assertEquals(BufferLeaseState.PUBLISHED, harness.leaseManager.stateOf(buf1))
        assertEquals(0, harness.leaseManager.metrics().outstandingLeaseCount)

        // Frame 3 (sequence 3, 200ms later): obstacle stayed fixed, person moved strongly right
        harness.clock.advanceBy(200L)
        val buf3 = harness.ids.nextBufferId()
        val f3 = allocatePublishedFrame(harness.leaseManager, harness.sessionId, buf3, 3L, 1_200L)
        val res3 = (
            harness.pipeline.processFrame(
                f3,
                features = mapOf(
                    "detection_count" to 2.0,
                    "det_0_category" to HazardCategoryHint.GENERAL_OBSTACLE.ordinal.toDouble(),
                    "det_0_left" to 0.1, "det_0_top" to 0.4, "det_0_right" to 0.3, "det_0_bottom" to 0.8,
                    "det_1_category" to HazardCategoryHint.PERSON.ordinal.toDouble(),
                    "det_1_left" to 0.62, "det_1_top" to 0.3, "det_1_right" to 0.82, "det_1_bottom" to 0.7,
                ),
            ) as AppResult.Success
            ).value
        assertFalse(res3.tracks[0].isMoving ?: true)
        assertTrue(res3.tracks[1].isMoving == true)

        // Late Frame 2 (sequence 2 < 3) arrives -> rejected by ContextStore (P2-INT-009) & lease still released
        val buf2 = harness.ids.nextBufferId()
        val f2 = allocatePublishedFrame(harness.leaseManager, harness.sessionId, buf2, 2L, 1_100L)
        val lateRes = harness.pipeline.processFrame(f2, features = mapOf("detection_count" to 0.0))
        assertTrue(lateRes is AppResult.Failure)
        assertEquals(0, harness.leaseManager.metrics().outstandingLeaseCount)
    }

    private fun createPipelineHarness(): PipelineHarness {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("perc")
        val sessionId = ids.nextSessionId()
        val epochGuard = StubEpochGuard(sessionId)
        val leaseManager = DefaultBufferLeaseManager(capacity = 4, clock = clock, idGenerator = ids)
        val contextStore = DefaultContextStore(clock = clock).also { it.startSession(sessionId) }
        val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
        val detector = DefaultObjectDetectionService(
            clock = clock,
            idGenerator = ids,
            sessionEpochGuard = epochGuard,
            runtimeExecutor = { input ->
                AppResult.Success(
                    RuntimeInferenceOutput(
                        operationId = input.operationId,
                        modelId = "det-cpu",
                        executedEngine = RuntimeEngineType.CPU_REFERENCE,
                        executedAccelerator = com.wameed.vision.core.contracts.runtime.AcceleratorType.CPU,
                        isDegradedFallback = false,
                        scores = input.features,
                    ),
                )
            },
        )
        val pipeline = LivePerceptionPipeline(
            clock = clock,
            idGenerator = ids,
            bufferLeaseManager = leaseManager,
            services = PerceptionStageServices(detector, TemporalObjectTracker()),
            contextStore = contextStore,
            eventRouter = router,
        )
        return PipelineHarness(clock, ids, sessionId, leaseManager, pipeline)
    }

    private data class PipelineHarness(
        val clock: FakeClock,
        val ids: DeterministicIdGenerator,
        val sessionId: com.wameed.vision.core.common.SessionId,
        val leaseManager: DefaultBufferLeaseManager,
        val pipeline: LivePerceptionPipeline,
    )

    @Test
    fun `on demand OCR marks recognized text as untrusted content`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("ocr")
        val sessionId = ids.nextSessionId()
        val ocr = DefaultOnDemandOcrService(
            clock = clock,
            sessionEpochGuard = StubEpochGuard(sessionId),
            runtimeExecutor = { input ->
                AppResult.Success(
                    RuntimeInferenceOutput(
                        operationId = input.operationId,
                        modelId = "ocr-cpu",
                        executedEngine = RuntimeEngineType.CPU_REFERENCE,
                        executedAccelerator = com.wameed.vision.core.contracts.runtime.AcceleratorType.CPU,
                        isDegradedFallback = false,
                        scores = mapOf("ocr_char_count" to 12.0, "ocr_confidence" to 0.88),
                    ),
                )
            },
        )
        val result = ocr.readText(
            OcrReadRequest(OperationId("ocr-1"), sessionId, ids.nextBufferId(), 1_000L, 1_000L),
        )
        assertTrue(result is AppResult.Success)
        assertTrue((result as AppResult.Success).value.isUntrustedContent)
    }
}
