package com.wameed.vision.adapters.airuntime

import android.content.Context
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelSessionHandle
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceInput
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.contracts.runtime.ServiceCapabilityType
import com.wameed.vision.core.contracts.runtime.ServiceRuntimeAdapter
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Configuration parameters for [LiteRtObjectDetectorAdapter].
 */
data class LiteRtDetectorConfig(
    val assetPath: String = DEFAULT_ASSET_PATH,
    val inputSize: Int = DEFAULT_INPUT_SIZE,
    val maxDetections: Int = DEFAULT_MAX_DETECTIONS,
    val scoreThreshold: Float = DEFAULT_SCORE_THRESHOLD,
    val supportedAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a"),
) {
    companion object {
        const val DEFAULT_ASSET_PATH = "models/efficientdet_lite0.tflite"
        const val DEFAULT_INPUT_SIZE = 320
        const val DEFAULT_MAX_DETECTIONS = 25
        const val DEFAULT_SCORE_THRESHOLD = 0.42f
    }
}

internal fun interface LiteRtAssetLoader {
    fun loadBytes(): AppResult<ByteArray>
}

internal fun interface LiteRtInterpreterFactory {
    fun create(modelBuffer: ByteBuffer, threads: Int): AppResult<LiteRtInterpreterHandle>
}

internal interface LiteRtInterpreterHandle {
    fun outputTensorCount(): Int
    fun outputTensorShape(index: Int): IntArray
    fun outputTensorName(index: Int): String
    fun runInference(input: ByteBuffer, outputs: MutableMap<Int, Any>)
    fun close()
}

internal class RealLiteRtInterpreterHandle(
    private val interpreter: Interpreter,
) : LiteRtInterpreterHandle {
    override fun outputTensorCount(): Int = interpreter.outputTensorCount
    override fun outputTensorShape(index: Int): IntArray = interpreter.getOutputTensor(index).shape()
    override fun outputTensorName(index: Int): String = interpreter.getOutputTensor(index).name()
    override fun runInference(input: ByteBuffer, outputs: MutableMap<Int, Any>) {
        interpreter.runForMultipleInputsOutputs(arrayOf(input), outputs)
    }

    override fun close() {
        interpreter.close()
    }
}

/**
 * On-device LiteRT CPU (`XNNPACK`) object detection adapter (`ADR-005`, `ADR-006`).
 *
 * Isolates all native LiteRT `Interpreter` handles internally, enforces SHA-256 checksum
 * verification before allocation (`P3-OD-13`), and projects real bounding-box detections into
 * engine-agnostic [RuntimeInferenceOutput] scores.
 */
class LiteRtObjectDetectorAdapter internal constructor(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val integrityVerifier: Sha256ModelIntegrityVerifier,
    private val config: LiteRtDetectorConfig,
    private val assetLoader: LiteRtAssetLoader,
    private val interpreterFactory: LiteRtInterpreterFactory,
) : ServiceRuntimeAdapter {

    constructor(
        context: Context,
        clock: Clock,
        idGenerator: IdGenerator,
        integrityVerifier: Sha256ModelIntegrityVerifier = Sha256ModelIntegrityVerifier(clock),
        config: LiteRtDetectorConfig = LiteRtDetectorConfig(),
    ) : this(
        clock = clock,
        idGenerator = idGenerator,
        integrityVerifier = integrityVerifier,
        config = config,
        assetLoader = Companion.defaultAssetLoader(context, config, clock),
        interpreterFactory = Companion.defaultFactory(clock),
    )

    private data class LoadedSession(
        val handle: ModelSessionHandle,
        val interpreter: LiteRtInterpreterHandle,
        val labels: List<String>,
        val inputBuffer: ByteBuffer,
    )

    override val engineType: RuntimeEngineType = RuntimeEngineType.LITERT

    private val sessions = ConcurrentHashMap<String, LoadedSession>()
    private val stagedFrameRef = AtomicReference<YuvFramePixels?>(null)

    fun stageYuvFrame(frame: YuvFramePixels) {
        stagedFrameRef.set(frame)
    }

    fun latestStagedFrame(): YuvFramePixels? = stagedFrameRef.get()

    override fun load(
        manifest: ModelManifest,
        priorityClass: PriorityClass,
        accelerator: AcceleratorType,
        threadBudget: Int,
    ): AppResult<ModelSessionHandle> {
        val nowMs = clock.monotonicMillis()
        return when {
            threadBudget <= 0 -> AppResult.Failure(
                litertError("INVALID_THREAD_BUDGET", "threadBudget must be > 0", nowMs),
            )
            manifest.serviceType != ServiceCapabilityType.OBJECT_DETECTION -> AppResult.Failure(
                litertError(
                    "UNSUPPORTED_SERVICE_TYPE",
                    "Expected OBJECT_DETECTION, got ${manifest.serviceType}",
                    nowMs,
                ),
            )
            else -> loadVerifiedModel(manifest, priorityClass, threadBudget)
        }
    }

    private fun loadVerifiedModel(
        manifest: ModelManifest,
        priorityClass: PriorityClass,
        threadBudget: Int,
    ): AppResult<ModelSessionHandle> = when (val bytesResult = assetLoader.loadBytes()) {
        is AppResult.Failure -> bytesResult
        is AppResult.Success -> {
            val modelBytes = bytesResult.value
            val verifyResult = integrityVerifier.verifyBytes(
                manifest = manifest,
                artifactBytes = modelBytes,
                supportedAbis = config.supportedAbis,
                expectedContractSchemaVersion = manifest.contractSchemaVersion,
            )
            when (verifyResult) {
                is AppResult.Failure -> verifyResult
                is AppResult.Success -> openSession(manifest, modelBytes, priorityClass, threadBudget)
            }
        }
    }

    private fun openSession(
        manifest: ModelManifest,
        modelBytes: ByteArray,
        priorityClass: PriorityClass,
        threadBudget: Int,
    ): AppResult<ModelSessionHandle> {
        val modelBuffer = ByteBuffer.allocateDirect(modelBytes.size).order(ByteOrder.nativeOrder())
        modelBuffer.put(modelBytes)
        modelBuffer.rewind()
        return when (val interpResult = interpreterFactory.create(modelBuffer, threadBudget)) {
            is AppResult.Failure -> interpResult
            is AppResult.Success -> {
                val handle = ModelSessionHandle(
                    sessionToken = idGenerator.nextOperationId(),
                    modelId = manifest.modelId,
                    engineType = RuntimeEngineType.LITERT,
                    accelerator = AcceleratorType.CPU,
                    priorityClass = priorityClass,
                    estimatedRamMb = manifest.estimatedPeakRamMb,
                    isClosed = false,
                )
                val inputSizeBytes = config.inputSize * config.inputSize * RGB_CHANNELS
                sessions[handle.sessionToken.value] = LoadedSession(
                    handle = handle,
                    interpreter = interpResult.value,
                    labels = CocoLabelsCatalog.extractLabelsFromTfliteZip(modelBytes),
                    inputBuffer = ByteBuffer.allocateDirect(inputSizeBytes).order(ByteOrder.nativeOrder()),
                )
                AppResult.Success(handle)
            }
        }
    }

    override fun execute(
        session: ModelSessionHandle,
        input: RuntimeInferenceInput,
    ): AppResult<RuntimeInferenceOutput> {
        val loaded = sessions[session.sessionToken.value]
        val nowMs = clock.monotonicMillis()
        val frame = stagedFrameRef.get()
        return when {
            loaded == null || session.isClosed -> AppResult.Failure(
                litertError("LITERT_SESSION_CLOSED", "Session ${session.modelId} unavailable", nowMs),
            )
            frame == null || (input.bufferId != null && frame.bufferId != input.bufferId) -> AppResult.Success(
                RuntimeInferenceOutput(
                    operationId = input.operationId,
                    modelId = loaded.handle.modelId,
                    executedEngine = RuntimeEngineType.LITERT,
                    executedAccelerator = loaded.handle.accelerator,
                    isDegradedFallback = false,
                    scores = input.features,
                ),
            )
            else -> runCatching {
                runDetectorOnFrame(loaded, frame, input)
            }.fold(
                onSuccess = { AppResult.Success(it) },
                onFailure = { err ->
                    val msg = err.message ?: "Inference failed"
                    AppResult.Failure(litertError("LITERT_EXECUTION_FAILED", msg, clock.monotonicMillis()))
                },
            )
        }
    }

    override fun unload(session: ModelSessionHandle): AppResult<Unit> {
        val removed = sessions.remove(session.sessionToken.value)
        runCatching { removed?.interpreter?.close() }
        return AppResult.Success(Unit)
    }

    private fun runDetectorOnFrame(
        loaded: LoadedSession,
        frame: YuvFramePixels,
        input: RuntimeInferenceInput,
    ): RuntimeInferenceOutput {
        CocoLabelsCatalog.fillUprightRgbUint8Buffer(frame, config.inputSize, loaded.inputBuffer)
        val bindings = allocateOutputBindings(loaded.interpreter)
        loaded.interpreter.runInference(loaded.inputBuffer, bindings.outputMap)
        val rawScores = decodeOutputsToScores(bindings, loaded.labels)
        return RuntimeInferenceOutput(
            operationId = input.operationId,
            modelId = loaded.handle.modelId,
            executedEngine = RuntimeEngineType.LITERT,
            executedAccelerator = loaded.handle.accelerator,
            isDegradedFallback = false,
            scores = rawScores,
        )
    }

    private data class OutputBindings(
        val outputMap: MutableMap<Int, Any>,
        val locations: Array<Array<FloatArray>>,
        val twoDArrays: List<Pair<String, Array<FloatArray>>>,
        val countArray: FloatArray,
    )

    private fun allocateOutputBindings(interpreter: LiteRtInterpreterHandle): OutputBindings {
        val maxDet = config.maxDetections
        var locations = Array(1) { Array(maxDet) { FloatArray(BOX_COORDS) } }
        var countArray = FloatArray(1)
        val twoDs = mutableListOf<Pair<String, Array<FloatArray>>>()
        val outputMap = HashMap<Int, Any>()

        for (i in 0 until interpreter.outputTensorCount()) {
            val shape = interpreter.outputTensorShape(i)
            val name = interpreter.outputTensorName(i).lowercase()
            when {
                shape.size == BOX_TENSOR_RANK && shape.last() == BOX_COORDS -> {
                    val slots = shape[1].coerceAtLeast(1)
                    locations = Array(1) { Array(slots) { FloatArray(BOX_COORDS) } }
                    outputMap[i] = locations
                }
                shape.size == VECTOR_TENSOR_RANK -> {
                    val slots = shape[1].coerceAtLeast(1)
                    val arr = Array(1) { FloatArray(slots) }
                    twoDs.add(name to arr)
                    outputMap[i] = arr
                }
                else -> {
                    countArray = FloatArray(shape.lastOrNull()?.coerceAtLeast(1) ?: 1)
                    outputMap[i] = countArray
                }
            }
        }
        return OutputBindings(outputMap, locations, twoDs, countArray)
    }

    private fun decodeOutputsToScores(
        bindings: OutputBindings,
        labels: List<String>,
    ): Map<String, Double> {
        val (scoresArr, classesArr) = resolveScoresAndClasses(bindings.twoDArrays)
        val reportedCount = bindings.countArray.firstOrNull()?.toInt()?.coerceIn(0, config.maxDetections)
            ?: scoresArr.size
        val limit = minOf(reportedCount, scoresArr.size, bindings.locations[0].size)

        val map = LinkedHashMap<String, Double>()
        var emitted = 0
        for (i in 0 until limit) {
            val score = scoresArr[i]
            if (score < config.scoreThreshold) continue
            val rawBox = bindings.locations[0][i]
            val scale = if (rawBox.maxOrNull()?.let { it > NORMALIZED_COEFF_EPSILON } == true) {
                config.inputSize.toFloat()
            } else {
                1f
            }
            val top = (rawBox[0] / scale).coerceIn(0f, 1f)
            val left = (rawBox[1] / scale).coerceIn(0f, 1f)
            val bottom = (rawBox[2] / scale).coerceIn(top, 1f)
            val right = (rawBox[3] / scale).coerceIn(left, 1f)
            val cocoId = classesArr.getOrNull(i)?.toInt() ?: 0
            val label = CocoLabelsCatalog.resolveLabel(cocoId, labels)
            val category = CocoLabelsCatalog.mapHazardCategory(label)

            map["det_${emitted}_category"] = category.ordinal.toDouble()
            map["det_${emitted}_coco_id"] = cocoId.toDouble()
            map["det_${emitted}_confidence"] = score.toDouble()
            map["det_${emitted}_left"] = left.toDouble()
            map["det_${emitted}_top"] = top.toDouble()
            map["det_${emitted}_right"] = right.toDouble()
            map["det_${emitted}_bottom"] = bottom.toDouble()
            emitted++
        }
        map["detection_count"] = emitted.toDouble()
        return map
    }

    private fun resolveScoresAndClasses(
        twoDs: List<Pair<String, Array<FloatArray>>>,
    ): Pair<FloatArray, FloatArray> {
        if (twoDs.size < 2) {
            val first = twoDs.firstOrNull()?.second?.getOrNull(0) ?: FloatArray(0)
            return first to FloatArray(first.size)
        }
        val first = twoDs[0]
        val second = twoDs[1]
        return when {
            "score" in first.first -> first.second[0] to second.second[0]
            "score" in second.first -> second.second[0] to first.second[0]
            "class" in first.first || "categor" in first.first -> second.second[0] to first.second[0]
            "class" in second.first || "categor" in second.first -> first.second[0] to second.second[0]
            second.second[0].any { it > 1.0f } -> first.second[0] to second.second[0]
            else -> second.second[0] to first.second[0]
        }
    }

    companion object {
        private const val RGB_CHANNELS = 3
        private const val BOX_TENSOR_RANK = 3
        private const val VECTOR_TENSOR_RANK = 2
        private const val BOX_COORDS = 4
        private const val NORMALIZED_COEFF_EPSILON = 1.5f

        private fun defaultAssetLoader(
            context: Context,
            config: LiteRtDetectorConfig,
            clock: Clock,
        ): LiteRtAssetLoader {
            val appCtx = context.applicationContext
            return LiteRtAssetLoader {
                try {
                    appCtx.assets.open(config.assetPath).use { AppResult.Success(it.readBytes()) }
                } catch (err: java.io.IOException) {
                    AppResult.Failure(
                        litertError(
                            code = "MODEL_ASSET_UNAVAILABLE",
                            message = err.message ?: "Missing asset ${config.assetPath}",
                            nowMs = clock.monotonicMillis(),
                        ),
                    )
                }
            }
        }

        private fun defaultFactory(clock: Clock): LiteRtInterpreterFactory =
            LiteRtInterpreterFactory { modelBuffer, threads ->
                runCatching {
                    val options = Interpreter.Options().apply {
                        setNumThreads(threads)
                        setUseXNNPACK(true)
                    }
                    RealLiteRtInterpreterHandle(Interpreter(modelBuffer, options))
                }.fold(
                    onSuccess = { AppResult.Success(it) },
                    onFailure = { err ->
                        AppResult.Failure(
                            litertError(
                                code = "LITERT_INIT_FAILED",
                                message = err.message ?: "LiteRT native init failed",
                                nowMs = clock.monotonicMillis(),
                            ),
                        )
                    },
                )
            }

        private fun litertError(code: String, message: String, nowMs: Long): DomainError = DomainError(
            errorCode = code,
            category = ErrorCategory.RUNTIME_ERROR,
            recoverable = true,
            retryable = false,
            recommendedRecovery = RecoveryMechanism.FALLBACK,
            source = "LiteRtObjectDetectorAdapter",
            occurredAtMonotonicMs = nowMs,
            diagnosticMessage = message,
        )
    }
}
