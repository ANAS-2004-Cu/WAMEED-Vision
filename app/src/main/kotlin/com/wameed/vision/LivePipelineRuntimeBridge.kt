package com.wameed.vision

import com.wameed.vision.adapters.airuntime.CocoLabelsCatalog
import com.wameed.vision.adapters.airuntime.LiteRtObjectDetectorAdapter
import com.wameed.vision.adapters.airuntime.MlKitOfflineOcrAdapter
import com.wameed.vision.adapters.airuntime.YuvFrameGeometry
import com.wameed.vision.adapters.airuntime.YuvFramePixels
import com.wameed.vision.adapters.airuntime.roundConfidencePercent
import com.wameed.vision.adapters.android.ExtractedYuvPlaneData
import com.wameed.vision.core.application.AwarenessFrameCommand
import com.wameed.vision.core.application.LiveAwarenessVerticalSliceCoordinator
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.perception.DetectedObjectObservation
import com.wameed.vision.core.contracts.perception.DetectionFrameRequest
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.perception.NormalizedBoundingBox
import com.wameed.vision.core.contracts.perception.OcrReadRequest
import com.wameed.vision.core.contracts.perception.PerceptionBatchResult
import com.wameed.vision.core.contracts.platform.CameraFrameMetadata
import com.wameed.vision.core.contracts.platform.PixelFormatType
import com.wameed.vision.core.contracts.platform.SensorGateway
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.DeviceResourceProfiler
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelPromotionStatus
import com.wameed.vision.core.contracts.runtime.ModelSessionHandle
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceInput
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.contracts.runtime.ServiceCapabilityType
import com.wameed.vision.core.contracts.runtime.ServiceRuntimeAdapter
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.domain.SafetyDecisionRecord
import com.wameed.vision.features.perception.DefaultObjectDetectionService
import com.wameed.vision.features.perception.DetectionOutputDecoder
import com.wameed.vision.features.perception.LivePerceptionPipeline
import com.wameed.vision.features.perception.PerceptionStageServices
import com.wameed.vision.features.perception.TemporalObjectTracker
import com.wameed.vision.features.spatialsafety.DefaultSafetySupervisor
import com.wameed.vision.features.spatialsafety.DefaultSpatialReasoningService
import com.wameed.vision.presentation.DetectedBoxUiModel
import com.wameed.vision.presentation.ExecutionActivityConsoleEntry
import com.wameed.vision.presentation.ExecutionSystemActivityConsole
import com.wameed.vision.presentation.SystemConsoleTelemetry
import com.wameed.vision.presentation.WameedAccessibilityStateHolder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Decodes `det_<i>_coco_id` scores emitted by [LiteRtObjectDetectorAdapter] into human-readable
 * COCO labels while preserving backward-compatible fallback for synthetic reference scores.
 */
class CocoAwareDetectionOutputDecoder : DetectionOutputDecoder {
    override fun decode(
        request: DetectionFrameRequest,
        output: RuntimeInferenceOutput,
    ): List<DetectedObjectObservation> {
        val count = (output.scores["detection_count"] ?: 0.0).toInt().coerceAtLeast(0)
        if (count == 0) return emptyList()
        return (0 until count).map { idx ->
            val categoryOrdinal = (output.scores["det_${idx}_category"] ?: 0.0).toInt()
                .coerceIn(0, HazardCategoryHint.entries.lastIndex)
            val category = HazardCategoryHint.entries[categoryOrdinal]
            val cocoId = output.scores["det_${idx}_coco_id"]?.toInt()
            val label = if (cocoId != null) {
                CocoLabelsCatalog.resolveLabel(cocoId)
            } else {
                category.name.lowercase()
            }
            val confidence = (output.scores["det_${idx}_confidence"] ?: DEFAULT_CONFIDENCE).coerceIn(0.0, 1.0)
            val left = (output.scores["det_${idx}_left"] ?: DEFAULT_LEFT).toFloat().coerceIn(0f, 1f)
            val top = (output.scores["det_${idx}_top"] ?: DEFAULT_TOP).toFloat().coerceIn(0f, 1f)
            val right = (output.scores["det_${idx}_right"] ?: DEFAULT_RIGHT).toFloat().coerceIn(left, 1f)
            val bottom = (output.scores["det_${idx}_bottom"] ?: DEFAULT_BOTTOM).toFloat().coerceIn(top, 1f)
            DetectedObjectObservation(
                observationId = "obs-${request.sourceSequence}-$idx",
                label = label,
                categoryHint = category,
                confidence = DomainConfidence(
                    evidenceType = ConfidenceEvidenceType.OBJECT_DETECTION,
                    score = confidence,
                    calibrated = !output.isDegradedFallback,
                    basisNote = output.executedEngine.name,
                ),
                boundingBox = NormalizedBoundingBox(left, top, right, bottom, CoordinateFrame.IMAGE_FRAME),
                captureTimeMonotonicMs = request.captureTimeMonotonicMs,
                sourceSequence = request.sourceSequence,
            )
        }
    }

    companion object {
        private const val DEFAULT_CONFIDENCE = 0.5
        private const val DEFAULT_LEFT = 0.35
        private const val DEFAULT_TOP = 0.35
        private const val DEFAULT_RIGHT = 0.65
        private const val DEFAULT_BOTTOM = 0.75
    }
}

internal data class RuntimeBridgeDeps(
    val clock: Clock,
    val idGenerator: IdGenerator,
    val contextStore: ContextStore,
    val speechPolicy: SpeechPolicyPort,
    val sensorGateway: SensorGateway,
    val deviceResourceProfiler: DeviceResourceProfiler,
    val liteRtDetector: LiteRtObjectDetectorAdapter,
    val cpuFallbackAdapter: ServiceRuntimeAdapter,
    val ocrAdapter: MlKitOfflineOcrAdapter,
    val ttsEngine: TtsEnginePort,
    val executionConsole: ExecutionSystemActivityConsole,
    val accessibilityStateHolder: WameedAccessibilityStateHolder,
)

/**
 * Coordinates lazy LiteRT model admission (`P3-OD-13`), real-time camera frame execution,
 * box/console UI projection, and throttled spoken safety delivery inside `:app`.
 */
internal class LivePipelineRuntimeBridge(
    private val deps: RuntimeBridgeDeps,
) {
    private val lazySessionLock = Any()
    private val liteRtSessionRef = AtomicReference<ModelSessionHandle?>(null)
    private val cpuSessionRef = AtomicReference<ModelSessionHandle?>(null)
    private val modelChecksumVerified = AtomicBoolean(false)
    private val activeEngineName = AtomicReference(RuntimeEngineType.CPU_REFERENCE.name)
    private val latestSpatialRef = AtomicReference<SpatialFrameAssessment?>(null)
    private val processingBusy = AtomicBoolean(false)
    private val lastSafetySpokenMsRef = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastSafetyKeyRef = AtomicReference<String?>(null)

    fun onYuvFrameExtracted(planes: ExtractedYuvPlaneData) {
        deps.liteRtDetector.stageYuvFrame(
            YuvFramePixels(
                bufferId = planes.bufferId,
                geometry = YuvFrameGeometry(
                    width = planes.width,
                    height = planes.height,
                    rotationDegrees = planes.rotationDegrees,
                    yRowStride = planes.yRowStride,
                    uvRowStride = planes.uvRowStride,
                    uvPixelStride = planes.uvPixelStride,
                ),
                yBytes = planes.yBytes,
                uBytes = planes.uBytes,
                vBytes = planes.vBytes,
            ),
        )
    }

    fun executeDetector(input: RuntimeInferenceInput): AppResult<RuntimeInferenceOutput> {
        ensureLazySessionInitialized()
        val liteSession = liteRtSessionRef.get()
        val liteResult = liteSession?.let { deps.liteRtDetector.execute(it, input) }
        return if (liteResult is AppResult.Success) {
            liteResult
        } else {
            when (val cpuSession = ensureCpuFallbackSession()) {
                is AppResult.Success -> deps.cpuFallbackAdapter.execute(cpuSession.value, input)
                is AppResult.Failure -> cpuSession
            }
        }
    }

    fun buildStages(
        detector: DefaultObjectDetectionService,
        perceptionBufferManager: com.wameed.vision.core.contracts.BufferLeaseManager,
        eventRouter: com.wameed.vision.core.coordination.EventRouter,
    ): LiveVerticalStages = LiveVerticalStages(
        perception = LivePerceptionPipeline(
            clock = deps.clock,
            idGenerator = deps.idGenerator,
            bufferLeaseManager = perceptionBufferManager,
            services = PerceptionStageServices(detector, TemporalObjectTracker()),
            contextStore = deps.contextStore,
            eventRouter = eventRouter,
        ),
        spatial = DefaultSpatialReasoningService(deps.clock, deps.idGenerator, eventRouter),
        safety = DefaultSafetySupervisor(
            deps.clock,
            deps.idGenerator,
            deps.contextStore,
            deps.speechPolicy,
            eventRouter,
        ),
    )

    fun runVerticalStage(
        cmd: AwarenessFrameCommand,
        corrId: CorrelationId,
        stages: LiveVerticalStages,
    ): AppResult<SafetyDecisionRecord> {
        val frame = CameraFrameMetadata(
            bufferId = cmd.bufferId,
            sessionId = cmd.sessionId,
            sourceSequence = cmd.sourceSequence,
            captureTimeMonotonicMs = cmd.captureTimeMonotonicMs,
            rotationDegrees = 0,
            width = DEFAULT_FRAME_WIDTH,
            height = DEFAULT_FRAME_HEIGHT,
            pixelFormat = PixelFormatType.YUV_420_888,
        )
        return when (val percRes = stages.perception.processFrame(frame, corrId)) {
            is AppResult.Failure -> percRes
            is AppResult.Success -> {
                val motion = deps.sensorGateway.latestMotionSample.value
                when (val spatialRes = stages.spatial.assess(percRes.value, motion)) {
                    is AppResult.Failure -> spatialRes
                    is AppResult.Success -> {
                        latestSpatialRef.set(spatialRes.value)
                        when (val safRes = stages.safety.evaluate(spatialRes.value, corrId)) {
                            is AppResult.Failure -> safRes
                            is AppResult.Success -> AppResult.Success(deps.contextStore.currentSafetyDecision())
                        }
                    }
                }
            }
        }
    }

    fun onCameraFramePublished(
        metadata: CameraFrameMetadata,
        coordinator: LiveAwarenessVerticalSliceCoordinator,
    ) {
        if (!processingBusy.compareAndSet(false, true)) return
        try {
            val deadlineMs = metadata.captureTimeMonotonicMs + FRAME_DEADLINE_MS
            coordinator.processLiveFrame(
                AwarenessFrameCommand(
                    sessionId = metadata.sessionId,
                    bufferId = metadata.bufferId,
                    sourceSequence = metadata.sourceSequence,
                    captureTimeMonotonicMs = metadata.captureTimeMonotonicMs,
                    deadlineMonotonicMs = deadlineMs,
                ),
            )
            projectLiveStateToUi(metadata.sourceSequence)
            maybeSpeakSafetyDirective()
        } finally {
            processingBusy.set(false)
        }
    }

    fun triggerOnDemandOcr(onCompleted: (String) -> Unit) {
        val sessionId = deps.contextStore.activeSessionId() ?: return
        val nowMs = deps.clock.monotonicMillis()
        val req = OcrReadRequest(
            requestId = deps.idGenerator.nextOperationId(),
            sessionId = sessionId,
            bufferId = deps.idGenerator.nextBufferId(),
            captureTimeMonotonicMs = nowMs,
            requestedAtMonotonicMs = nowMs,
        )
        val result = deps.ocrAdapter.readText(req)
        if (result is AppResult.Success) {
            val text = result.value.textContent
            val summary = if (text.isBlank()) "No legible text observed offline" else "OCR: $text"
            deps.executionConsole.record(
                ExecutionActivityConsoleEntry(
                    correlationId = deps.idGenerator.nextCorrelationId(),
                    taskLabel = "OnDemandOCR(untrusted=${result.value.isUntrustedContent})",
                    toolId = "mlkit.offline_ocr",
                    dataSource = "camera_snapshot",
                    status = com.wameed.vision.core.common.ExecutionStatus.COMPLETED,
                    uncertaintyWarnings = result.value.validity.missingOrUncertainReasons,
                    occurredAtMonotonicMs = nowMs,
                ),
            )
            speakIfAvailable(
                SpeechDirective(
                    messageId = deps.idGenerator.nextOperationId(),
                    correlationId = deps.idGenerator.nextCorrelationId(),
                    priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
                    interruptible = true,
                    deduplicationKey = "ocr-${nowMs / COOLDOWN_BUCKET_MS}",
                    textPayload = summary,
                    createdAtMonotonicMs = nowMs,
                ),
            )
            onCompleted(summary)
        }
    }

    fun refreshConsoleSnapshot() {
        val mem = (deps.deviceResourceProfiler.captureMemorySnapshot() as? AppResult.Success)?.value
        val profile = (deps.deviceResourceProfiler.probeDeviceCapabilities() as? AppResult.Success)?.value
        val safety = deps.contextStore.currentSafetyDecision()
        val currentState = deps.accessibilityStateHolder.uiState.value
        deps.accessibilityStateHolder.updateConsoleTelemetry(
            SystemConsoleTelemetry(
                processPssMb = mem?.processPssMb ?: 0,
                thermalStateName = profile?.thermalSeverity?.name ?: "NOMINAL",
                activeModelId = EFFICIENTDET_MANIFEST.modelId,
                activeModelEngine = activeEngineName.get(),
                modelChecksumVerified = modelChecksumVerified.get(),
                modelSha256Short = if (modelChecksumVerified.get()) {
                    EFFICIENTDET_MANIFEST.sha256Checksum.take(SHORT_HASH_LEN)
                } else {
                    "CPU_FALLBACK"
                },
                latestSafetyReasonCodes = safety.reasonCodes,
                latestDetectionsSummary = currentState.consoleTelemetry.latestDetectionsSummary,
                ttsAvailabilityName = deps.ttsEngine.availabilityState.value.name,
                lastAgentActionSummary = currentState.consoleTelemetry.lastAgentActionSummary,
            ),
        )
    }

    private fun projectLiveStateToUi(sequence: Long) {
        val batch = deps.contextStore.getContext(LivePerceptionPipeline.CONTEXT_KEY_PERCEPTION_BATCH)
            ?.value as? PerceptionBatchResult
        val spatial = latestSpatialRef.get()
        val safety = deps.contextStore.currentSafetyDecision()

        deps.accessibilityStateHolder.projectSafetyRecord(safety)
        val candidates = spatial?.hazardCandidates.orEmpty()
        val uiBoxes = batch?.detections.orEmpty().mapIndexed { idx, obs ->
            val candidate = candidates.getOrNull(idx)
            val dir = shortDirectionLabel(candidate?.direction ?: RelativeDirection.UNKNOWN_DIRECTION)
            val prox = shortProximityLabel(candidate?.proximityBand ?: ProximityBand.UNKNOWN_PROXIMITY)
            DetectedBoxUiModel(
                label = obs.label,
                confidencePercent = roundConfidencePercent(obs.confidence.score),
                leftNormalized = obs.boundingBox.left,
                topNormalized = obs.boundingBox.top,
                rightNormalized = obs.boundingBox.right,
                bottomNormalized = obs.boundingBox.bottom,
                directionLabel = dir,
                proximityLabel = prox,
                isCriticalHazard = safety.decisionState == SafetyDecisionState.HAZARD_DETECTED &&
                    (candidate?.proximityBand == ProximityBand.IMMEDIATE_CONTACT_RISK ||
                        obs.categoryHint == HazardCategoryHint.PERSON ||
                        obs.categoryHint == HazardCategoryHint.MOVING_VEHICLE_OR_CART),
            )
        }
        deps.accessibilityStateHolder.updateLiveDetections(uiBoxes)
        if (sequence == 1L || sequence % CONSOLE_SAMPLE_STRIDE == 0L) {
            refreshConsoleSnapshot()
        }
    }

    private fun maybeSpeakSafetyDirective() {
        val directive = deps.speechPolicy.activeDirective().value ?: return
        val nowMs = deps.clock.monotonicMillis()
        val lastMs = lastSafetySpokenMsRef.get()
        val sameKey = lastSafetyKeyRef.get() == directive.deduplicationKey
        if (sameKey && nowMs - lastMs < SPEECH_COOLDOWN_MS) return

        val safety = deps.contextStore.currentSafetyDecision()
        if (safety.decisionState == SafetyDecisionState.HAZARD_DETECTED ||
            safety.decisionState == SafetyDecisionState.POTENTIAL_HAZARD
        ) {
            if (speakIfAvailable(directive)) {
                lastSafetySpokenMsRef.set(nowMs)
                lastSafetyKeyRef.set(directive.deduplicationKey)
            }
        }
    }

    private fun speakIfAvailable(directive: SpeechDirective): Boolean {
        val availability = deps.ttsEngine.availabilityState.value
        if (availability == TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE ||
            availability == TtsAvailabilityState.UNAVAILABLE
        ) {
            return false
        }
        return deps.ttsEngine.speak(directive) is AppResult.Success
    }

    private fun ensureLazySessionInitialized() {
        if (liteRtSessionRef.get() != null || cpuSessionRef.get() != null) return
        synchronized(lazySessionLock) {
            if (liteRtSessionRef.get() != null || cpuSessionRef.get() != null) return
            when (
                val res = deps.liteRtDetector.load(
                    manifest = EFFICIENTDET_MANIFEST,
                    priorityClass = PriorityClass.SAFETY_CRITICAL,
                    accelerator = AcceleratorType.CPU,
                    threadBudget = LITERT_THREAD_BUDGET,
                )
            ) {
                is AppResult.Success -> {
                    liteRtSessionRef.set(res.value)
                    modelChecksumVerified.set(true)
                    activeEngineName.set(RuntimeEngineType.LITERT.name)
                }
                is AppResult.Failure -> {
                    activeEngineName.set(RuntimeEngineType.CPU_REFERENCE.name)
                    ensureCpuFallbackSession()
                }
            }
        }
    }

    private fun ensureCpuFallbackSession(): AppResult<ModelSessionHandle> {
        cpuSessionRef.get()?.let { return AppResult.Success(it) }
        val loaded = deps.cpuFallbackAdapter.load(
            manifest = EFFICIENTDET_MANIFEST.copy(
                modelId = "cpu-reference-idle",
                preferredEngine = RuntimeEngineType.CPU_REFERENCE,
            ),
            priorityClass = PriorityClass.SAFETY_CRITICAL,
            accelerator = AcceleratorType.CPU,
            threadBudget = 1,
        )
        if (loaded is AppResult.Success) {
            cpuSessionRef.set(loaded.value)
        }
        return loaded
    }

    private fun shortDirectionLabel(dir: RelativeDirection): String = when (dir) {
        RelativeDirection.CENTER_AHEAD -> "AHEAD"
        RelativeDirection.SLIGHT_LEFT -> "SLIGHT_L"
        RelativeDirection.LEFT -> "LEFT"
        RelativeDirection.SLIGHT_RIGHT -> "SLIGHT_R"
        RelativeDirection.RIGHT -> "RIGHT"
        RelativeDirection.OVERHEAD -> "OVERHEAD"
        RelativeDirection.GROUND_LEVEL -> "GROUND"
        RelativeDirection.UNKNOWN_DIRECTION -> "UNKNOWN"
    }

    private fun shortProximityLabel(prox: ProximityBand): String = when (prox) {
        ProximityBand.IMMEDIATE_CONTACT_RISK -> "IMMEDIATE"
        ProximityBand.NEAR -> "NEAR"
        ProximityBand.MID_RANGE -> "MID"
        ProximityBand.FAR -> "FAR"
        ProximityBand.UNKNOWN_PROXIMITY -> "UNK"
    }

    data class LiveVerticalStages(
        val perception: LivePerceptionPipeline,
        val spatial: DefaultSpatialReasoningService,
        val safety: DefaultSafetySupervisor,
    )

    companion object {
        private const val FRAME_DEADLINE_MS = 350L
        private const val SPEECH_COOLDOWN_MS = 2_500L
        private const val COOLDOWN_BUCKET_MS = 1_000L
        private const val CONSOLE_SAMPLE_STRIDE = 5L
        private const val LITERT_THREAD_BUDGET = 2
        private const val SHORT_HASH_LEN = 12
        private const val DEFAULT_FRAME_WIDTH = 640
        private const val DEFAULT_FRAME_HEIGHT = 480
        private const val DEFAULT_EFFICIENTDET_SIZE = 320
        private const val DEFAULT_EFFICIENTDET_RAM_MB = 64

        val EFFICIENTDET_MANIFEST = ModelManifest(
            modelId = "perception.detector.efficientdet_lite0",
            version = "int8-v1",
            serviceType = ServiceCapabilityType.OBJECT_DETECTION,
            sha256Checksum = "0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb",
            format = "TFLITE",
            sourceProvenance = "mediapipe/efficientdet_lite0/int8/1",
            licenseId = "Apache-2.0",
            commercialCleared = true,
            contractSchemaVersion = "1.0.0",
            inputWidth = DEFAULT_EFFICIENTDET_SIZE,
            inputHeight = DEFAULT_EFFICIENTDET_SIZE,
            colorOrder = "RGB",
            normalizationSpec = "uint8_0_255",
            coordinateFrame = CoordinateFrame.IMAGE_FRAME,
            preferredEngine = RuntimeEngineType.LITERT,
            supportedAccelerators = listOf(AcceleratorType.CPU),
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            estimatedPeakRamMb = DEFAULT_EFFICIENTDET_RAM_MB,
            promotionStatus = ModelPromotionStatus.CANDIDATE,
        )
    }
}
