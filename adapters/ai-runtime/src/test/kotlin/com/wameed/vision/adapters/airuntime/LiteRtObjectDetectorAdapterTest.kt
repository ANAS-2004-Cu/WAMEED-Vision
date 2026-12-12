package com.wameed.vision.adapters.airuntime

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.perception.OcrReadRequest
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelPromotionStatus
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceInput
import com.wameed.vision.core.contracts.runtime.ServiceCapabilityType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
class LiteRtObjectDetectorAdapterTest {

    @Test
    fun `load rejects mismatched sha256 checksum before constructing interpreter`() {
        val clock = FakeClock(initialMonotonicMs = T_START)
        val ids = DeterministicIdGenerator("lrt-fail")
        val verifier = Sha256ModelIntegrityVerifier(clock)
        var factoryCalled = false

        val adapter = LiteRtObjectDetectorAdapter(
            clock = clock,
            idGenerator = ids,
            integrityVerifier = verifier,
            config = LiteRtDetectorConfig(),
            assetLoader = { AppResult.Success("tampered-bytes".toByteArray()) },
            interpreterFactory = { _, _ ->
                factoryCalled = true
                error("Factory must not execute on hash mismatch")
            },
        )

        val manifest = testManifest("deadbeef".repeat(EIGHT))
        val res = adapter.load(manifest, PriorityClass.SAFETY_CRITICAL, AcceleratorType.CPU, 2)

        assertTrue(res is AppResult.Failure)
        assertTrue(!factoryCalled)
    }

    @Test
    fun `load fails closed and closes interpreter when tensor allocation fails`() {
        val clock = FakeClock(initialMonotonicMs = T_START)
        val ids = DeterministicIdGenerator("lrt-allocate-fail")
        val verifier = Sha256ModelIntegrityVerifier(clock)
        val modelBytes = "verified-model-payload".toByteArray()
        var closed = false
        val interpreter = object : LiteRtInterpreterHandle {
            override fun allocateTensors() {
                error("invalid tensor metadata")
            }

            override fun outputTensorCount(): Int = FOUR
            override fun outputTensorShape(index: Int): IntArray = intArrayOf(1, MAX_SLOTS)
            override fun outputTensorName(index: Int): String = "tensor_$index"
            override fun runInference(input: ByteBuffer, outputs: MutableMap<Int, Any>) = Unit
            override fun close() {
                closed = true
            }
        }
        val adapter = LiteRtObjectDetectorAdapter(
            clock = clock,
            idGenerator = ids,
            integrityVerifier = verifier,
            config = LiteRtDetectorConfig(),
            assetLoader = { AppResult.Success(modelBytes) },
            interpreterFactory = { _, _ -> AppResult.Success(interpreter) },
        )

        val result = adapter.load(
            testManifest(verifier.computeSha256Hex(modelBytes)),
            PriorityClass.SAFETY_CRITICAL,
            AcceleratorType.CPU,
            2,
        )

        assertTrue(result is AppResult.Failure)
        assertTrue(closed)
    }

    @Test
    fun `execute marks missing staged image as degraded instead of valid empty detections`() {
        val clock = FakeClock(initialMonotonicMs = T_START)
        val ids = DeterministicIdGenerator("lrt-no-frame")
        val verifier = Sha256ModelIntegrityVerifier(clock)
        val modelBytes = "verified-model-payload".toByteArray()
        val interpreter = object : LiteRtInterpreterHandle {
            override fun outputTensorCount(): Int = FOUR
            override fun outputTensorShape(index: Int): IntArray = when (index) {
                0 -> intArrayOf(1, MAX_SLOTS, FOUR)
                1, 2 -> intArrayOf(1, MAX_SLOTS)
                else -> intArrayOf(1)
            }

            override fun outputTensorName(index: Int): String = "tensor_$index"
            override fun runInference(input: ByteBuffer, outputs: MutableMap<Int, Any>) = Unit
            override fun close() = Unit
        }
        val adapter = LiteRtObjectDetectorAdapter(
            clock = clock,
            idGenerator = ids,
            integrityVerifier = verifier,
            config = LiteRtDetectorConfig(),
            assetLoader = { AppResult.Success(modelBytes) },
            interpreterFactory = { _, _ -> AppResult.Success(interpreter) },
        )
        val loaded = adapter.load(
            testManifest(verifier.computeSha256Hex(modelBytes)),
            PriorityClass.SAFETY_CRITICAL,
            AcceleratorType.CPU,
            2,
        ) as AppResult.Success

        val result = adapter.execute(
            loaded.value,
            RuntimeInferenceInput(operationId = ids.nextOperationId(), bufferId = BufferId("never-staged")),
        ) as AppResult.Success

        assertTrue(result.value.isDegradedFallback)
        assertEquals("DETECTOR_FRAME_UNAVAILABLE", result.value.fallbackReasonCode)
        assertTrue(result.value.scores.isEmpty())
    }

    @Test
    fun `load succeeds with verified sha256 and decodes normalized tensor detections`() {
        val clock = FakeClock(initialMonotonicMs = T_START)
        val ids = DeterministicIdGenerator("lrt-ok")
        val verifier = Sha256ModelIntegrityVerifier(clock)
        val dummyBytes = "verified-tflite-payload".toByteArray()
        val digest = verifier.computeSha256Hex(dummyBytes)

        val fakeInterpreter = object : LiteRtInterpreterHandle {
            override fun outputTensorCount(): Int = FOUR
            override fun outputTensorShape(index: Int): IntArray = when (index) {
                0 -> intArrayOf(1, MAX_SLOTS, FOUR)
                1, 2 -> intArrayOf(1, MAX_SLOTS)
                else -> intArrayOf(1)
            }

            override fun outputTensorName(index: Int): String = when (index) {
                0 -> "StatefulPartitionedCall:3_location"
                1 -> "StatefulPartitionedCall:2_category"
                2 -> "StatefulPartitionedCall:1_score"
                else -> "StatefulPartitionedCall:0_count"
            }

            @Suppress("UNCHECKED_CAST")
            override fun runInference(input: ByteBuffer, outputs: MutableMap<Int, Any>) {
                val locs = outputs[0] as Array<Array<FloatArray>>
                val cats = outputs[1] as Array<FloatArray>
                val scs = outputs[2] as Array<FloatArray>
                val cnt = outputs[3] as FloatArray
                locs[0][0] = floatArrayOf(BOX_TOP, BOX_LEFT, BOX_BOTTOM, BOX_RIGHT)
                cats[0][0] = 0f
                scs[0][0] = DET_SCORE
                cnt[0] = 1f
            }

            override fun close() = Unit
        }

        val adapter = LiteRtObjectDetectorAdapter(
            clock = clock,
            idGenerator = ids,
            integrityVerifier = verifier,
            config = LiteRtDetectorConfig(inputSize = TENSOR_INPUT),
            assetLoader = { AppResult.Success(dummyBytes) },
            interpreterFactory = { _, _ -> AppResult.Success(fakeInterpreter) },
        )

        val sessionRes = adapter.load(testManifest(digest), PriorityClass.SAFETY_CRITICAL, AcceleratorType.CPU, 2)
        assertTrue(sessionRes is AppResult.Success)
        val session = (sessionRes as AppResult.Success).value

        val frame = YuvFramePixels(
            bufferId = BufferId("buf-yuv-1"),
            geometry = YuvFrameGeometry(
                width = IMG_W,
                height = IMG_H,
                rotationDegrees = ROTATION_90,
                yRowStride = IMG_W,
                uvRowStride = IMG_W / 2,
                uvPixelStride = 1,
            ),
            yBytes = ByteArray(IMG_W * IMG_H) { Y_SAMPLE },
            uBytes = ByteArray((IMG_W / 2) * (IMG_H / 2)) { UV_SAMPLE },
            vBytes = ByteArray((IMG_W / 2) * (IMG_H / 2)) { UV_SAMPLE },
        )
        adapter.stageYuvFrame(frame)
        val nv21 = CocoLabelsCatalog.toNv21ByteArray(frame)
        assertEquals((IMG_W * IMG_H * THREE) / 2, nv21.size)

        val execRes = adapter.execute(
            session,
            RuntimeInferenceInput(operationId = ids.nextOperationId(), bufferId = frame.bufferId),
        )
        assertTrue(execRes is AppResult.Success)
        val scores = (execRes as AppResult.Success).value.scores
        assertEquals(1.0, scores["detection_count"])
        assertEquals(0.0, scores["det_0_coco_id"])
        assertEquals(DET_SCORE.toDouble(), scores["det_0_confidence"] ?: 0.0, SCORE_TOL)
        adapter.unload(session)
    }

    @Test
    fun `mlkit offline ocr adapter yields untrusted degraded fallback when no frame staged`() {
        val clock = FakeClock(initialMonotonicMs = T_START)
        val ids = DeterministicIdGenerator("ocr")
        val adapter = MlKitOfflineOcrAdapter(clock = clock, frameProvider = { null })
        val res = adapter.readText(
            OcrReadRequest(ids.nextOperationId(), ids.nextSessionId(), BufferId("b1"), T_START, T_START),
        )
        assertTrue(res is AppResult.Success)
        val ocr = (res as AppResult.Success).value
        assertTrue(ocr.isUntrustedContent)
        assertTrue(ocr.isDegradedFallback)
    }

    @Test
    fun `uint8 yuv conversion preserves non-zero pixel bytes with uvPixelStride 2 and extracts bundled labels`() {
        val frame = YuvFramePixels(
            bufferId = BufferId("buf-stride2"),
            geometry = YuvFrameGeometry(
                width = IMG_W,
                height = IMG_H,
                rotationDegrees = ROTATION_90,
                yRowStride = IMG_W,
                uvRowStride = IMG_W,
                uvPixelStride = 2,
            ),
            yBytes = ByteArray(IMG_W * IMG_H) { Y_BRIGHT },
            uBytes = ByteArray(IMG_W * (IMG_H / 2)) { UV_SAMPLE },
            vBytes = ByteArray(IMG_W * (IMG_H / 2)) { UV_SAMPLE },
        )
        val outBuf = ByteBuffer.allocateDirect(TENSOR_INPUT * TENSOR_INPUT * THREE)
        CocoLabelsCatalog.fillUprightRgbBuffer(frame, TENSOR_INPUT, outBuf, writeAsFloat32 = false)
        var nonZero = 0
        while (outBuf.hasRemaining()) {
            if ((outBuf.get().toInt() and BYTE_MASK) > 0) nonZero++
        }
        assertEquals(TENSOR_INPUT * TENSOR_INPUT * THREE, nonZero)

        val cachedModel = File(".gradle/wameed-models/efficientdet_lite0.tflite").takeIf { it.exists() }
            ?: File("../../.gradle/wameed-models/efficientdet_lite0.tflite").takeIf { it.exists() }
        if (cachedModel != null) {
            val bytes = cachedModel.readBytes()
            val labels = CocoLabelsCatalog.extractLabelsFromTfliteZip(bytes)
            assertEquals("person", labels.first())
            assertTrue(labels.size >= COCO_MIN_CLASSES)
        }

        val clock = FakeClock(initialMonotonicMs = T_START)
        val faceAdapter = MlKitOfflineFaceDetectorAdapter(clock, { frame }) { f ->
            listOf(
                OfflineFaceObservation(
                    leftNormalized = BOX_LEFT,
                    topNormalized = BOX_TOP,
                    rightNormalized = BOX_RIGHT,
                    bottomNormalized = BOX_BOTTOM,
                    descriptor = FloatArray(FACE_DIM) { if (it == 0) 1f else 0f },
                    qualityScore = DET_SCORE,
                ),
            )
        }
        val faces = faceAdapter.detectFaces()
        assertTrue(faces is AppResult.Success)
        assertEquals(1, (faces as AppResult.Success).value.size)
    }

    private fun testManifest(shaHex: String): ModelManifest = ModelManifest(
        modelId = "perception.detector.efficientdet_lite0",
        version = "int8-v1",
        serviceType = ServiceCapabilityType.OBJECT_DETECTION,
        sha256Checksum = shaHex,
        format = "TFLITE",
        sourceProvenance = "mediapipe",
        licenseId = "Apache-2.0",
        commercialCleared = true,
        contractSchemaVersion = "1.0.0",
        inputWidth = TENSOR_INPUT,
        inputHeight = TENSOR_INPUT,
        colorOrder = "RGB",
        normalizationSpec = "uint8",
        coordinateFrame = CoordinateFrame.IMAGE_FRAME,
        preferredEngine = RuntimeEngineType.LITERT,
        supportedAccelerators = listOf(AcceleratorType.CPU),
        supportedAbis = listOf("arm64-v8a"),
        estimatedPeakRamMb = EST_RAM_MB,
        promotionStatus = ModelPromotionStatus.CANDIDATE,
    )

    companion object {
        private const val T_START = 1_000L
        private const val EIGHT = 8
        private const val FOUR = 4
        private const val THREE = 3
        private const val MAX_SLOTS = 25
        private const val TENSOR_INPUT = 32
        private const val IMG_W = 8
        private const val IMG_H = 8
        private const val ROTATION_90 = 90
        private const val Y_SAMPLE: Byte = 64
        private const val UV_SAMPLE: Byte = 127
        private const val BOX_TOP = 0.2f
        private const val BOX_LEFT = 0.3f
        private const val BOX_BOTTOM = 0.8f
        private const val BOX_RIGHT = 0.7f
        private const val DET_SCORE = 0.91f
        private const val SCORE_TOL = 0.001
        private const val EST_RAM_MB = 64
        private const val Y_BRIGHT: Byte = -46
        private const val BYTE_MASK = 0xFF
        private const val COCO_MIN_CLASSES = 80
        private const val FACE_DIM = 16
    }
}
