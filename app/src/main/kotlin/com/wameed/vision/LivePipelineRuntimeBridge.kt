package com.wameed.vision

import android.graphics.Bitmap
import com.wameed.vision.adapters.airuntime.LiteRtObjectDetectorAdapter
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
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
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
import com.wameed.vision.core.contracts.spatial.SafetyAlertDirective
import com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment
import com.wameed.vision.core.contracts.spatial.SpatialHazardCandidate
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.coordination.ContextStore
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

internal data class RuntimeBridgeDeps(
    val clock: Clock,
    val idGenerator: IdGenerator,
    val contextStore: ContextStore,
    val speechPolicy: SpeechPolicyPort,
    val sensorGateway: SensorGateway,
    val deviceResourceProfiler: DeviceResourceProfiler,
    val liteRtDetector: LiteRtObjectDetectorAdapter,
    val cpuFallbackAdapter: ServiceRuntimeAdapter,
    val takePhoto: ((Bitmap?) -> Unit) -> Unit,
    val documentReader: DocumentReader,
    val faceHelper: LiveConsentedFaceHelper,
    val ttsEngine: TtsEnginePort,
    val executionConsole: ExecutionSystemActivityConsole,
    val accessibilityStateHolder: WameedAccessibilityStateHolder,
)

/**
 * Coordinates lazy LiteRT model admission (`P3-OD-13`), real-time camera frame execution,
 * geometric non-metric depth projection, consented face recognition, and spoken alerts (`WP-12`).
 */
internal class LivePipelineRuntimeBridge(
    private val deps: RuntimeBridgeDeps,
) {
    val health = AwarenessHealthMonitor(deps.clock)
    val announcer = SpokenAnnouncer(deps.ttsEngine, deps.clock, deps.idGenerator)
    val faceHelper: LiveConsentedFaceHelper get() = deps.faceHelper
    private val latestAlertRef = AtomicReference<SafetyAlertDirective?>(null)
    private val ocrExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "wameed-ocr").apply { isDaemon = true }
    }
    private val lazySessionLock = Any()
    private val liteRtSessionRef = AtomicReference<ModelSessionHandle?>(null)
    private val cpuSessionRef = AtomicReference<ModelSessionHandle?>(null)
    private val modelChecksumVerified = AtomicBoolean(false)
    private val activeEngineName = AtomicReference(RuntimeEngineType.CPU_REFERENCE.name)
    private val latestSpatialRef = AtomicReference<SpatialFrameAssessment?>(null)
    private val detectorDiagNoteRef = AtomicReference("Standby")
    private val processingBusy = AtomicBoolean(false)
    val attention = AttentionAgent(ThinkingLog::add)
    private val approach = ApproachEstimator()
    private val lastFaceSpokenMsRef = AtomicLong(0L)
    private val lastFaceNameRef = AtomicReference<String?>(null)

    fun onYuvFrameExtracted(planes: ExtractedYuvPlaneData) {
        health.onLumaPlane(planes.yBytes)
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
        health.detectorAvailable = liteResult is AppResult.Success
        val resolved = if (liteResult is AppResult.Success) {
            val s = liteResult.value.scores
            val isUint8 = (s["diag_input_uint8"] ?: 1.0) >= 1.0
            val maxSc = s["diag_max_score"] ?: 0.0
            val detCnt = (s["detection_count"] ?: 0.0).toInt()
            val dtype = if (isUint8) "UINT8" else "FLOAT32"
            detectorDiagNoteRef.set(String.format(Locale.US, "%s | maxScore=%.2f | det=%d", dtype, maxSc, detCnt))
            if (health.lensCovered) liteResult.degraded("LENS_COVERED_OR_TOO_DARK") else liteResult
        } else {
            val errCode = (liteResult as? AppResult.Failure)?.error?.errorCode ?: "CPU_FALLBACK"
            detectorDiagNoteRef.set("Fallback: $errCode")
            when (val cpuSession = ensureCpuFallbackSession()) {
                is AppResult.Success ->
                    deps.cpuFallbackAdapter.execute(cpuSession.value, input).degraded("DETECTOR_UNAVAILABLE")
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
                            is AppResult.Success -> {
                                latestAlertRef.set(safRes.value)
                                AppResult.Success(deps.contextStore.currentSafetyDecision())
                            }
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
        health.onFrame()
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

    /** Photographs what is in front of the camera and reads its Arabic and English text aloud. */
    fun triggerOnDemandOcr(onCompleted: (String) -> Unit) {
        if (deps.contextStore.activeSessionId() == null) {
            announcer.say("ابدأ المساعدة الأول", "Start awareness first")
            return
        }
        announcer.say("ثبت الموبايل قدام الكلام، بقرا", "Hold still, reading")
        deps.takePhoto { photo ->
            ocrExecutor.execute { readPhoto(photo, onCompleted) }
        }
    }

    private fun readPhoto(photo: Bitmap?, onCompleted: (String) -> Unit) {
        val text = photo?.let { runCatching { deps.documentReader.read(it) }.getOrNull() }
        ThinkingLog.add("قراية: ${if (photo == null) "الصورة متاخدتش" else text ?: "محرك القراية فشل"}")
        when {
            text == null -> {
                announcer.say("مقدرتش أقرا، جرب تاني", "I could not read, try again")
                onCompleted("مقدرتش أقرا")
            }
            text.isEmpty() -> {
                announcer.say("مش شايف كلام واضح، قرب الورقة أو زود النور", "No clear text, move closer or add light")
                onCompleted("مش شايف كلام واضح")
            }
            else -> {
                if (!announcer.say(text, text)) {
                    announcer.say("موبايلك مفيهوش صوت للغة دي", "This phone has no voice for that language")
                }
                onCompleted(text)
            }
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
        sessionId: SessionId,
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
        val registered = faceBoxes.firstOrNull { it.isFaceBox && it.isRegisteredFace }
        if (registered != null) {
            announceFaceIfCooldownElapsed(registered)
        }
        deps.accessibilityStateHolder.updateLiveDetections(objectBoxes + faceBoxes)
        if (sequence == 1L || sequence % CONSOLE_SAMPLE_STRIDE == 0L) {
            refreshConsoleSnapshot()
        }
    }

    private fun announceFaceIfCooldownElapsed(registered: DetectedBoxUiModel) {
        val nowMs = deps.clock.monotonicMillis()
        val recentlySpoken = lastFaceNameRef.get() == registered.label &&
            nowMs - lastFaceSpokenMsRef.get() < FACE_SPEECH_COOLDOWN_MS
        if (!recentlySpoken) {
            val spoken = speakViaTts(
                deps = deps,
                directive = SpeechDirective(
                    messageId = deps.idGenerator.nextOperationId(),
                    correlationId = deps.idGenerator.nextCorrelationId(),
                    priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
                    interruptible = true,
                    deduplicationKey = "face-${registered.label}",
                    textPayload = "أمامك ${registered.label} ${registered.approximateDistanceLabel}",
                    createdAtMonotonicMs = nowMs,
                ),
            )
            if (spoken) {
                lastFaceSpokenMsRef.set(nowMs)
                lastFaceNameRef.set(registered.label)
            }
        }
    }

    /** The safety supervisor says whether the evidence is fresh; the attention agent says what to mention. */
    private fun maybeSpeakSafetyDirective() {
        val alert = latestAlertRef.get()?.takeIf {
            it.decisionState == SafetyDecisionState.HAZARD_DETECTED ||
                it.decisionState == SafetyDecisionState.POTENTIAL_HAZARD
        } ?: return
        // A car that is not really there is the most alarming mistake, so vehicles need more certainty.
        val candidates = latestSpatialRef.get()?.hazardCandidates.orEmpty()
            .filter { isBelievable(labelOf(deps, it), it.confidence.score) }
        val nowMs = deps.clock.monotonicMillis()
        val view = sightings(candidates, nowMs)
        val decision = attention.decide(view, nowMs) ?: return
        val spoken = speakViaTts(
            deps,
            SpeechDirective(
                messageId = deps.idGenerator.nextOperationId(),
                correlationId = alert.correlationId,
                priorityClass = if (decision.interrupts) {
                    SpeechPriorityClass.CRITICAL_SAFETY_ALERT
                } else {
                    SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE
                },
                interruptible = !decision.interrupts,
                deduplicationKey = alert.userGuidanceKey,
                textPayload = sentenceFor(deps, candidates[decision.index], view[decision.index]),
                createdAtMonotonicMs = nowMs,
            ),
        )
        if (spoken) {
            attention.said(view[decision.index], nowMs)
            ThinkingLog.add("قلت: ${sentenceFor(deps, candidates[decision.index], view[decision.index])}")
        }
    }

    private fun sightings(candidates: List<SpatialHazardCandidate>, nowMs: Long): List<Sighting> {
        val motion = deps.sensorGateway.latestMotionSample.value
        motion?.accelerationMps2?.let { a ->
            val turn = motion.angularVelocityRadPerSec?.let { length(it.x, it.y, it.z) } ?: 0f
            approach.onMotion(length(a.x, a.y, a.z), turn, nowMs)
        }
        val labels = candidates.map { labelOf(deps, it) }
        val tallest = labels.zip(candidates)
            .groupBy({ it.first }, { it.second.boundingBox?.let { box -> box.bottom - box.top } ?: 0f })
            .mapValues { it.value.max() }
        val closing = approach.closing(tallest, nowMs)
        return candidates.mapIndexed { i, seen ->
            Sighting(labels[i], seen.direction, seen.proximityBand, closing[labels[i]] ?: Closing.NO)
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
        private const val FACE_SPEECH_COOLDOWN_MS = 5_000L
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

private fun AppResult<RuntimeInferenceOutput>.degraded(reason: String): AppResult<RuntimeInferenceOutput> =
    when (this) {
        is AppResult.Success -> AppResult.Success(value.copy(isDegradedFallback = true, fallbackReasonCode = reason))
        is AppResult.Failure -> this
    }

/** Names the object that actually triggered the alert, not merely the first box on screen. */
private fun labelOf(deps: RuntimeBridgeDeps, candidate: SpatialHazardCandidate): String {
    val batch = deps.contextStore.getContext(LivePerceptionPipeline.CONTEXT_KEY_PERCEPTION_BATCH)
        ?.value as? PerceptionBatchResult
    return batch?.detections
        ?.firstOrNull { "cand-${it.observationId}" == candidate.candidateId }?.label.orEmpty()
}

private fun length(x: Float, y: Float, z: Float): Float = sqrt(x * x + y * y + z * z)

private fun sentenceFor(deps: RuntimeBridgeDeps, candidate: SpatialHazardCandidate, sighting: Sighting): String {
    val base = hazardSentence(deps, candidate, sighting.label)
    val closing = LiveDistanceAndSpeechFormatter.arabicClosing(sighting.label, sighting.closing)
    val arabic = base.any { it in '\u0621'..'\u064A' }
    return if (closing.isEmpty() || !arabic) base else "$base، $closing"
}

private fun hazardSentence(deps: RuntimeBridgeDeps, candidate: SpatialHazardCandidate, label: String): String =
    if (deps.ttsEngine.availabilityState.value == TtsAvailabilityState.READY_VERIFIED_OFFLINE) {
        LiveDistanceAndSpeechFormatter.buildArabicSafetyAlert(candidate, label)
    } else {
        LiveDistanceAndSpeechFormatter.buildEnglishSafetyAlert(candidate, label)
    }

private fun speakViaTts(deps: RuntimeBridgeDeps, directive: SpeechDirective): Boolean {
    val availability = deps.ttsEngine.availabilityState.value
    return if (availability == TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE ||
        availability == TtsAvailabilityState.UNAVAILABLE
    ) {
        false
    } else {
        deps.ttsEngine.speak(directive) is AppResult.Success
    }
}
