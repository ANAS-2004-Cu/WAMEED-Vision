package com.wameed.vision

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
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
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
import com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.coordination.SerializedSpeechPlaybackCoordinator
import com.wameed.vision.core.domain.SafetyDecisionRecord
import com.wameed.vision.features.perception.DefaultObjectDetectionService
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    val faceHelper: LiveConsentedFaceHelper,
    val ttsEngine: TtsEnginePort,
    val executionConsole: ExecutionSystemActivityConsole,
    val accessibilityStateHolder: WameedAccessibilityStateHolder,
    val promotionExecutor: Executor = Executor { it.run() },
    val playbackCoordinator: SerializedSpeechPlaybackCoordinator =
        SerializedSpeechPlaybackCoordinator(clock, speechPolicy, ttsEngine),
)

/**
 * Coordinates lazy LiteRT model admission (`P3-OD-13`), real-time camera frame execution,
 * geometric non-metric depth projection, consented face recognition, and spoken alerts (`WP-12`).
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
    private val detectorDiagNoteRef = AtomicReference("Standby")
    private val processingBusy = AtomicBoolean(false)
    private val lastSafetySpokenMsRef = AtomicLong(0L)
    private val lastSafetyKeyRef = AtomicReference<String?>(null)
    private val lastSafetySubmittedIdRef = AtomicReference<OperationId?>(null)
    private data class PendingBridgeSpeech(
        val faceLabel: String?,
    )

    private val lastFaceSpokenMsRef = AtomicLong(0L)
    private val lastFaceNameRef = AtomicReference<String?>(null)
    private val pendingBridgeDirectives = ConcurrentHashMap<OperationId, PendingBridgeSpeech>()
    internal val visibleRegisteredFaces = ConcurrentHashMap.newKeySet<String>()

    init {
        deps.speechPolicy.registerPromotionListener { promoted ->
            val pending = pendingBridgeDirectives.remove(promoted.messageId) ?: return@registerPromotionListener
            deps.promotionExecutor.execute {
                deliverBridgeDirective(deps, promoted, pending.faceLabel) { spokenAtMs, spokenLabel ->
                    lastFaceSpokenMsRef.set(spokenAtMs)
                    lastFaceNameRef.set(spokenLabel)
                }
            }
        }
        deps.speechPolicy.registerDiscardListener { discarded, _ ->
            pendingBridgeDirectives.remove(discarded.messageId)
        }
    }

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
        val resolved = if (liteResult is AppResult.Success) {
            val s = liteResult.value.scores
            val isUint8 = (s["diag_input_uint8"] ?: 1.0) >= 1.0
            val maxSc = s["diag_max_score"] ?: 0.0
            val detCnt = (s["detection_count"] ?: 0.0).toInt()
            val dtype = if (isUint8) "UINT8" else "FLOAT32"
            detectorDiagNoteRef.set(String.format(Locale.US, "%s | maxScore=%.2f | det=%d", dtype, maxSc, detCnt))
            liteResult
        } else {
            val errCode = (liteResult as? AppResult.Failure)?.error?.errorCode ?: "CPU_FALLBACK"
            detectorDiagNoteRef.set("Fallback: $errCode")
            when (val cpuSession = ensureCpuFallbackSession()) {
                is AppResult.Success -> deps.cpuFallbackAdapter.execute(cpuSession.value, input)
                is AppResult.Failure -> cpuSession
            }
        }
        return resolved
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
            projectLiveStateToUi(metadata.sessionId, metadata.sourceSequence)
            maybeSpeakSafetyDirective()
        } finally {
            processingBusy.set(false)
        }
    }

    fun hasCandidateFace(): Boolean = deps.faceHelper.hasCandidateFace()

    fun registerLatestDetectedFace(displayName: String): AppResult<String> =
        deps.faceHelper.registerLatestFaceWithConsent(displayName)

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
            val directive = SpeechDirective(
                messageId = deps.idGenerator.nextOperationId(),
                correlationId = deps.idGenerator.nextCorrelationId(),
                priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
                interruptible = true,
                deduplicationKey = "ocr-${nowMs / COOLDOWN_BUCKET_MS}",
                textPayload = summary,
                createdAtMonotonicMs = nowMs,
                validUntilMonotonicMs = nowMs + OCR_DIRECTIVE_TTL_MS,
            )
            val states = deps.speechPolicy.messageStates().value
            pendingBridgeDirectives.keys.removeIf { states[it] in TERMINAL_SPEECH_STATES }
            pendingBridgeDirectives[directive.messageId] = PendingBridgeSpeech(faceLabel = null)
            val submitState = (deps.speechPolicy.submit(directive) as? AppResult.Success)?.value
            if (submitState != SpeechMessageState.QUEUED) {
                pendingBridgeDirectives.remove(directive.messageId)
            }
            if (submitState == SpeechMessageState.STARTED) {
                deps.promotionExecutor.execute {
                    deliverBridgeDirective(deps, directive, faceLabel = null) { _, _ -> }
                }
            }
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
                detectorDiagnosticNote = detectorDiagNoteRef.get(),
            ),
        )
    }

    private fun projectLiveStateToUi(
        sessionId: com.wameed.vision.core.common.SessionId,
        sequence: Long,
    ) {
        val batch = deps.contextStore.getContext(LivePerceptionPipeline.CONTEXT_KEY_PERCEPTION_BATCH)
            ?.value as? PerceptionBatchResult
        val spatial = latestSpatialRef.get()
        val safety = deps.contextStore.currentSafetyDecision()

        deps.accessibilityStateHolder.projectSafetyRecord(safety)
        val candidates = spatial?.hazardCandidates.orEmpty()
        val objectBoxes = batch?.detections.orEmpty().mapIndexed { idx, obs ->
            val candidate = candidates.getOrNull(idx)
            val dirEnum = candidate?.direction
                ?: com.wameed.vision.core.contracts.spatial.RelativeDirection.UNKNOWN_DIRECTION
            val proxEnum = candidate?.proximityBand ?: ProximityBand.UNKNOWN_PROXIMITY
            DetectedBoxUiModel(
                label = obs.label,
                confidencePercent = roundConfidencePercent(obs.confidence.score),
                leftNormalized = obs.boundingBox.left,
                topNormalized = obs.boundingBox.top,
                rightNormalized = obs.boundingBox.right,
                bottomNormalized = obs.boundingBox.bottom,
                directionLabel = LiveDistanceAndSpeechFormatter.arabicDirection(dirEnum),
                proximityLabel = proxEnum.name,
                isCriticalHazard = safety.decisionState == SafetyDecisionState.HAZARD_DETECTED &&
                    (proxEnum == ProximityBand.IMMEDIATE_CONTACT_RISK ||
                        obs.categoryHint == HazardCategoryHint.PERSON ||
                        obs.categoryHint == HazardCategoryHint.MOVING_VEHICLE_OR_CART),
                approximateDistanceLabel = LiveDistanceAndSpeechFormatter.estimateRelativeDistanceArabic(
                    proxEnum,
                    obs.boundingBox.height(),
                ),
            )
        }
        val faceBoxes = deps.faceHelper.detectAndMatchFaces(sessionId)
        val registeredFaces = faceBoxes.filter { it.isFaceBox && it.isRegisteredFace }
        visibleRegisteredFaces.retainAll(registeredFaces.mapTo(HashSet()) { it.label })
        registeredFaces.forEach(::announceFaceIfCooldownElapsed)
        deps.accessibilityStateHolder.updateLiveDetections(objectBoxes + faceBoxes)
        if (sequence == 1L || sequence % CONSOLE_SAMPLE_STRIDE == 0L) {
            refreshConsoleSnapshot()
        }
    }

    internal fun announceFaceIfCooldownElapsed(registered: DetectedBoxUiModel) {
        if (!visibleRegisteredFaces.add(registered.label)) return
        val nowMs = deps.clock.monotonicMillis()
        val states = deps.speechPolicy.messageStates().value
        pendingBridgeDirectives.keys.removeIf { states[it] in TERMINAL_SPEECH_STATES }
        val activeFaceLabel = deps.speechPolicy.activeDirective().value?.let { active ->
            if (active.priorityClass == SpeechPriorityClass.AMBIENT_DESCRIPTION &&
                active.deduplicationKey == "face-${registered.label}"
            ) {
                registered.label
            } else {
                null
            }
        }
        val pendingSameLabel = activeFaceLabel != null ||
            pendingBridgeDirectives.values.any { it.faceLabel == registered.label }
        val recentlySpoken = lastFaceNameRef.get() == registered.label &&
            nowMs - lastFaceSpokenMsRef.get() < FACE_SPEECH_COOLDOWN_MS
        if (recentlySpoken || pendingSameLabel) return

        val directive = SpeechDirective(
            messageId = deps.idGenerator.nextOperationId(),
            correlationId = deps.idGenerator.nextCorrelationId(),
            priorityClass = SpeechPriorityClass.AMBIENT_DESCRIPTION,
            interruptible = true,
            deduplicationKey = "face-${registered.label}",
            textPayload = "أمامك ${registered.label} ${registered.approximateDistanceLabel}",
            createdAtMonotonicMs = nowMs,
            validUntilMonotonicMs = nowMs + FACE_DIRECTIVE_TTL_MS,
        )
        pendingBridgeDirectives[directive.messageId] = PendingBridgeSpeech(faceLabel = registered.label)
        val submitRes = deps.speechPolicy.submit(directive)
        val submitState = (submitRes as? AppResult.Success)?.value
        if (submitState != SpeechMessageState.QUEUED) {
            pendingBridgeDirectives.remove(directive.messageId)
        }
        if (submitState == SpeechMessageState.STARTED) {
            deps.promotionExecutor.execute {
                deliverBridgeDirective(deps, directive, registered.label) { spokenAtMs, spokenLabel ->
                    lastFaceSpokenMsRef.set(spokenAtMs)
                    lastFaceNameRef.set(spokenLabel)
                }
            }
        }
    }

    internal fun maybeSpeakSafetyDirective() {
        val directive = deps.speechPolicy.activeDirective().value
        val isSafetyOwnedDirective = directive != null && (
            directive.priorityClass == SpeechPriorityClass.CRITICAL_SAFETY_ALERT ||
                directive.priorityClass == SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE
            )
        if (!isSafetyOwnedDirective) return

        if (lastSafetySubmittedIdRef.getAndSet(directive!!.messageId) == directive.messageId) return

        var delegatedToCoordinator = false
        try {
            val safety = deps.contextStore.currentSafetyDecision()
            val isHazardAlert = safety.decisionState == SafetyDecisionState.HAZARD_DETECTED ||
                safety.decisionState == SafetyDecisionState.POTENTIAL_HAZARD
            val nowMs = deps.clock.monotonicMillis()
            val sameKey = lastSafetyKeyRef.get() == directive.deduplicationKey
            val withinCooldown = sameKey && nowMs - lastSafetySpokenMsRef.get() < SPEECH_COOLDOWN_MS
            if (isHazardAlert && !withinCooldown) {
                val localizedText = resolveLocalizedSafetyText(deps, latestSpatialRef.get(), directive)
                delegatedToCoordinator = true
                val outcome = deps.playbackCoordinator.speakIfEligible(directive.copy(textPayload = localizedText))
                if (outcome.spoken && outcome.failureError == null) {
                    lastSafetySpokenMsRef.set(nowMs)
                    lastSafetyKeyRef.set(directive.deduplicationKey)
                }
            }
        } finally {
            if (!delegatedToCoordinator) {
                deps.speechPolicy.cancelIfActive(directive!!.messageId)
            }
        }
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

    private fun ensureCpuFallbackSession(): AppResult<ModelSessionHandle> =
        cpuSessionRef.get()?.let { AppResult.Success(it) } ?: run {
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
            loaded
        }

    data class LiveVerticalStages(
        val perception: LivePerceptionPipeline,
        val spatial: DefaultSpatialReasoningService,
        val safety: DefaultSafetySupervisor,
    )

    companion object {
        private const val FRAME_DEADLINE_MS = 1_500L
        private const val SPEECH_COOLDOWN_MS = 2_500L
        private const val FACE_SPEECH_COOLDOWN_MS = 5_000L
        private const val FACE_DIRECTIVE_TTL_MS = 4_000L
        private const val OCR_DIRECTIVE_TTL_MS = 10_000L
        private val TERMINAL_SPEECH_STATES = setOf(
            SpeechMessageState.CANCELLED,
            SpeechMessageState.EXPIRED,
            SpeechMessageState.COMPLETED,
            SpeechMessageState.INTERRUPTED,
        )
        private const val COOLDOWN_BUCKET_MS = 1_000L
        private const val CONSOLE_SAMPLE_STRIDE = 3L
        private const val LITERT_THREAD_BUDGET = 2
        private const val SHORT_HASH_LEN = 12
        private const val DEFAULT_FRAME_WIDTH = 640
        private const val DEFAULT_FRAME_HEIGHT = 480
        private const val DEFAULT_EFFICIENTDET_SIZE = 320
        private const val DEFAULT_EFFICIENTDET_RAM_MB = 64

        val EFFICIENTDET_MANIFEST = ModelManifest(
            modelId = "perception.detector.efficientdet_lite0",
            version = "task-metadata-v1",
            serviceType = ServiceCapabilityType.OBJECT_DETECTION,
            sha256Checksum = "2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b",
            format = "TFLITE",
            sourceProvenance = "tensorflow/task_library/efficientdet_lite0/metadata/1",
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
