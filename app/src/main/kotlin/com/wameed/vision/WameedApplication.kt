package com.wameed.vision

import android.app.Application
import com.wameed.vision.adapters.airuntime.AndroidDeviceResourceProfiler
import com.wameed.vision.adapters.airuntime.CpuReferenceRuntimeAdapter
import com.wameed.vision.adapters.airuntime.DefaultModelResidencyManager
import com.wameed.vision.adapters.airuntime.ResilientServiceRuntimeOrchestrator
import com.wameed.vision.adapters.airuntime.Sha256ModelIntegrityVerifier
import com.wameed.vision.adapters.android.AndroidAudioCaptureAdapter
import com.wameed.vision.adapters.android.AndroidClock
import com.wameed.vision.adapters.android.AndroidSensorGateway
import com.wameed.vision.adapters.android.AndroidSessionEpochGuard
import com.wameed.vision.adapters.android.CameraXSessionAdapter
import com.wameed.vision.adapters.persistence.AndroidKeystoreEnvelopeCipher
import com.wameed.vision.adapters.persistence.AtomicEncryptedFileVault
import com.wameed.vision.adapters.persistence.BoundedLocalVectorIndexAdapter
import com.wameed.vision.adapters.persistence.EncryptedConsentRegistry
import com.wameed.vision.adapters.persistence.PersistenceAdapterCollaborators
import com.wameed.vision.adapters.persistence.TransactionalLocalPersistenceAdapter
import com.wameed.vision.core.application.AgentCoordinator
import com.wameed.vision.core.application.AgentQueryCommand
import com.wameed.vision.core.application.AgentQuerySummary
import com.wameed.vision.core.application.AwarenessFrameCommand
import com.wameed.vision.core.application.LiveAwarenessVerticalSliceCoordinator
import com.wameed.vision.core.application.MemoryOrchestrator
import com.wameed.vision.core.application.MemoryQueryDomain
import com.wameed.vision.core.application.MemorySearchCommand
import com.wameed.vision.core.application.MemorySearchSummary
import com.wameed.vision.core.application.NavigationGuidanceCommand
import com.wameed.vision.core.application.NavigationGuidanceSummary
import com.wameed.vision.core.application.NavigationOrchestrator
import com.wameed.vision.core.application.VoiceInteractionOrchestrator
import com.wameed.vision.core.application.VoiceTurnCommand
import com.wameed.vision.core.application.VoiceTurnOutcomeSummary
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.OperationOutcome
import com.wameed.vision.core.contracts.BufferLeaseManager
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.agent.AgentExecutionRequest
import com.wameed.vision.core.contracts.agent.AgentOrchestrationPort
import com.wameed.vision.core.contracts.agent.ToolInputTrustSource
import com.wameed.vision.core.contracts.memory.ObjectMemoryPort
import com.wameed.vision.core.contracts.memory.ObjectSearchQuery
import com.wameed.vision.core.contracts.memory.PeopleMemoryPort
import com.wameed.vision.core.contracts.memory.PlaceMemoryPort
import com.wameed.vision.core.contracts.memory.PlaceRecognitionQuery
import com.wameed.vision.core.contracts.navigation.CoordinateTransformApproval
import com.wameed.vision.core.contracts.navigation.IndoorNavigationPort
import com.wameed.vision.core.contracts.navigation.NavigationGuidanceRequest
import com.wameed.vision.core.contracts.persistence.ConsentRegistryPort
import com.wameed.vision.core.contracts.persistence.CoordinatedDeletionPort
import com.wameed.vision.core.contracts.persistence.EncryptionKeyProviderPort
import com.wameed.vision.core.contracts.persistence.LocalMemoryPersistencePort
import com.wameed.vision.core.contracts.persistence.LocalVectorIndexPort
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.platform.AudioCaptureGateway
import com.wameed.vision.core.contracts.platform.CameraFrameMetadata
import com.wameed.vision.core.contracts.platform.CameraSessionGateway
import com.wameed.vision.core.contracts.platform.PixelFormatType
import com.wameed.vision.core.contracts.platform.SensorGateway
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.DeviceResourceProfiler
import com.wameed.vision.core.contracts.runtime.ModelResidencyManager
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.voice.ActivationMode
import com.wameed.vision.core.contracts.voice.AudioChunkInput
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.VoiceTurnRequest
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultEventRouter
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import com.wameed.vision.core.coordination.EventRouter
import com.wameed.vision.core.coordination.InMemoryIdempotencyStore
import com.wameed.vision.core.coordination.PrioritySpeechPolicyDispatcher
import com.wameed.vision.core.coordination.ResourceScheduler
import com.wameed.vision.core.coordination.TaskCoordinator
import com.wameed.vision.features.agent.AgentCollaborators
import com.wameed.vision.features.agent.AgentContextBuilder
import com.wameed.vision.features.agent.AgentRecoveryManager
import com.wameed.vision.features.agent.BoundedAgentToolExecutor
import com.wameed.vision.features.agent.DefaultAgentIntentResolver
import com.wameed.vision.features.agent.DeterministicAgentPlanner
import com.wameed.vision.features.agent.HybridAgentOrchestrator
import com.wameed.vision.features.agent.LeastPrivilegePermissionGate
import com.wameed.vision.features.memory.ConsentGatedPeopleMemoryService
import com.wameed.vision.features.memory.DefaultObjectMemoryService
import com.wameed.vision.features.memory.DefaultPlaceMemoryService
import com.wameed.vision.features.memory.ObjectMemoryCollaborators
import com.wameed.vision.features.memory.PeopleMemoryCollaborators
import com.wameed.vision.features.memory.PlaceMemoryCollaborators
import com.wameed.vision.features.navigation.IndoorLocalizationEstimator
import com.wameed.vision.features.navigation.KnownPlaceGraphRouter
import com.wameed.vision.features.navigation.NavigationServiceCollaborators
import com.wameed.vision.features.navigation.SafetyGatedNavigationService
import com.wameed.vision.features.perception.DefaultObjectDetectionService
import com.wameed.vision.features.perception.LivePerceptionPipeline
import com.wameed.vision.features.perception.PerceptionStageServices
import com.wameed.vision.features.perception.TemporalObjectTracker
import com.wameed.vision.features.spatialsafety.DefaultSafetySupervisor
import com.wameed.vision.features.spatialsafety.DefaultSpatialReasoningService
import com.wameed.vision.features.voice.MultiTurnDialogueStateMachine
import com.wameed.vision.features.voice.RuleBasedMultilingualIntentParser
import com.wameed.vision.features.voice.VoiceInteractionPipeline
import com.wameed.vision.features.voice.VoicePipelineCollaborators
import com.wameed.vision.features.voice.VoicePipelineEngines
import com.wameed.vision.presentation.ExecutionSystemActivityConsole
import com.wameed.vision.presentation.WameedAccessibilityStateHolder
import java.util.UUID

/**
 * Composition root shell for WAMEED-Vision.
 *
 * Advances the durable process epoch in [onCreate] (`P2-INT-016`) and wires platform,
 * runtime/resource, perception, spatial-safety, and speech policy components without
 * auto-starting camera/mic hardware or loading ML models at startup.
 */
class WameedApplication : Application() {

    lateinit var clock: Clock
        private set
    lateinit var idGenerator: IdGenerator
        private set
    lateinit var sessionEpochGuard: SessionEpochGuard
        private set
    lateinit var bufferLeaseManager: BufferLeaseManager
        private set
    lateinit var contextStore: ContextStore
        private set
    lateinit var eventRouter: EventRouter
        private set
    lateinit var resourceScheduler: ResourceScheduler
        private set
    lateinit var taskCoordinator: TaskCoordinator
        private set
    lateinit var speechPolicy: SpeechPolicyPort
        private set
    lateinit var cameraSessionGateway: CameraSessionGateway
        private set
    lateinit var audioCaptureGateway: AudioCaptureGateway
        private set
    lateinit var sensorGateway: SensorGateway
        private set
    lateinit var modelIntegrityVerifier: Sha256ModelIntegrityVerifier
        private set
    lateinit var modelResidencyManager: ModelResidencyManager
        private set
    lateinit var deviceResourceProfiler: DeviceResourceProfiler
        private set
    lateinit var serviceRuntimeOrchestrator: ResilientServiceRuntimeOrchestrator
        private set
    lateinit var liveAwarenessCoordinator: LiveAwarenessVerticalSliceCoordinator
        private set
    lateinit var ttsEngine: TtsEnginePort
        private set
    lateinit var voiceInteractionOrchestrator: VoiceInteractionOrchestrator
        private set
    lateinit var encryptionKeyProvider: EncryptionKeyProviderPort
        private set
    lateinit var consentRegistry: ConsentRegistryPort
        private set
    lateinit var localVectorIndex: LocalVectorIndexPort
        private set
    lateinit var localMemoryPersistence: LocalMemoryPersistencePort
        private set
    lateinit var coordinatedDeletion: CoordinatedDeletionPort
        private set
    lateinit var objectMemoryService: ObjectMemoryPort
        private set
    lateinit var peopleMemoryService: PeopleMemoryPort
        private set
    lateinit var placeMemoryService: PlaceMemoryPort
        private set
    lateinit var memoryOrchestrator: MemoryOrchestrator
        private set
    lateinit var indoorNavigationService: IndoorNavigationPort
        private set
    lateinit var navigationOrchestrator: NavigationOrchestrator
        private set
    lateinit var agentOrchestratorPort: AgentOrchestrationPort
        private set
    lateinit var agentCoordinator: AgentCoordinator
        private set
    lateinit var executionConsole: ExecutionSystemActivityConsole
        private set
    lateinit var accessibilityStateHolder: WameedAccessibilityStateHolder
        private set

    override fun onCreate() {
        super.onCreate()
        val androidClock = AndroidClock()
        val uuidGenerator = IdGenerator { UUID.randomUUID().toString() }
        val epochGuard = AndroidSessionEpochGuard(this, uuidGenerator).also {
            it.advanceEpochOnProcessStart()
        }
        val leaseManager = DefaultBufferLeaseManager(DEFAULT_LIVE_BUFFER_POOL_CAPACITY, androidClock, uuidGenerator)
        val store = DefaultContextStore(androidClock)
        val router = DefaultEventRouter(
            clock = androidClock,
            validator = EventValidator(EventSchemaRegistry.withDefaultSchemas(), androidClock),
        )
        val scheduler = DefaultResourceScheduler(androidClock)
        val coordinator = DefaultTaskCoordinator(androidClock, scheduler, store, leaseManager)
        val speech = PrioritySpeechPolicyDispatcher(androidClock)

        clock = androidClock
        idGenerator = uuidGenerator
        sessionEpochGuard = epochGuard
        bufferLeaseManager = leaseManager
        contextStore = store
        eventRouter = router
        resourceScheduler = scheduler
        taskCoordinator = coordinator
        speechPolicy = speech
        wirePlatformGateways(epochGuard)
        wirePersistenceFoundation()
        wireMemoryFeatures()
        wireNavigationFeature()
        wireAgentFeature()
        wireRuntimeAndSafetyPipeline()
        val console = ExecutionSystemActivityConsole()
        executionConsole = console
        accessibilityStateHolder = WameedAccessibilityStateHolder(clock, console).apply {
            projectSafetyRecord(contextStore.currentSafetyDecision())
        }
    }

    private fun wirePersistenceFoundation() {
        val rootPath = filesDir.absolutePath
        val cipher = AndroidKeystoreEnvelopeCipher(this, clock)
        val vault = AtomicEncryptedFileVault(rootPath, cipher, clock)
        val consent = EncryptedConsentRegistry(rootPath, cipher, clock, idGenerator, eventRouter)
        val vector = BoundedLocalVectorIndexAdapter(rootPath, cipher, clock, vault)
        val persistence = TransactionalLocalPersistenceAdapter(
            PersistenceAdapterCollaborators(
                clock = clock,
                idGenerator = idGenerator,
                cipher = cipher,
                consentRegistry = consent,
                vault = vault,
                vectorIndex = vector,
                eventRouter = eventRouter,
            ),
        )
        persistence.recoverOnStartup()
        encryptionKeyProvider = cipher
        consentRegistry = consent
        localVectorIndex = vector
        localMemoryPersistence = persistence
        coordinatedDeletion = persistence
    }

    private fun wireMemoryFeatures() {
        objectMemoryService = DefaultObjectMemoryService(
            ObjectMemoryCollaborators(
                clock = clock,
                idGenerator = idGenerator,
                persistence = localMemoryPersistence,
                deletionPort = coordinatedDeletion,
                vectorIndex = localVectorIndex,
                eventRouter = eventRouter,
            ),
        )
        peopleMemoryService = ConsentGatedPeopleMemoryService(
            PeopleMemoryCollaborators(
                clock = clock,
                idGenerator = idGenerator,
                consentRegistry = consentRegistry,
                persistence = localMemoryPersistence,
                deletionPort = coordinatedDeletion,
                vectorIndex = localVectorIndex,
                eventRouter = eventRouter,
            ),
        )
        placeMemoryService = DefaultPlaceMemoryService(
            PlaceMemoryCollaborators(
                clock = clock,
                idGenerator = idGenerator,
                persistence = localMemoryPersistence,
                vectorIndex = localVectorIndex,
                eventRouter = eventRouter,
            ),
        )
        memoryOrchestrator = MemoryOrchestrator(clock, idGenerator, taskCoordinator, ::mapMemoryQuery)
    }

    private fun wireNavigationFeature() {
        indoorNavigationService = SafetyGatedNavigationService(
            NavigationServiceCollaborators(
                clock = clock,
                idGenerator = idGenerator,
                estimator = IndoorLocalizationEstimator(),
                router = KnownPlaceGraphRouter(),
                contextStore = contextStore,
                eventRouter = eventRouter,
                speechPolicy = speechPolicy,
            ),
        )
        navigationOrchestrator = NavigationOrchestrator(clock, idGenerator, taskCoordinator, ::mapNavigationCommand)
    }

    private fun wireAgentFeature() {
        val registry = AgentToolBindings.createRegistry(
            AppToolBindingDeps(
                clock = clock,
                contextStore = contextStore,
                objectMemory = objectMemoryService,
                peopleMemory = peopleMemoryService,
                placeMemory = placeMemoryService,
                navigation = indoorNavigationService,
            ),
        )
        val executor = BoundedAgentToolExecutor(
            clock = clock,
            idGenerator = idGenerator,
            registry = registry,
            taskCoordinator = taskCoordinator,
            idempotencyStore = InMemoryIdempotencyStore(),
        )
        val orchestrator = HybridAgentOrchestrator(
            AgentCollaborators(
                clock = clock,
                idGenerator = idGenerator,
                intentResolver = DefaultAgentIntentResolver(clock),
                contextBuilder = AgentContextBuilder(contextStore),
                planner = DeterministicAgentPlanner(registry, resourceScheduler),
                permissionGate = LeastPrivilegePermissionGate(clock, consentRegistry, resourceScheduler),
                recoveryManager = AgentRecoveryManager(executor),
                contextStore = contextStore,
                eventRouter = eventRouter,
            ),
        )
        agentOrchestratorPort = orchestrator
        agentCoordinator = AgentCoordinator(clock, idGenerator, taskCoordinator, ::mapAgentCommand)
    }

    private suspend fun mapAgentCommand(command: AgentQueryCommand): OperationOutcome<AgentQuerySummary> {
        val trust = if (command.isUntrustedSource) {
            ToolInputTrustSource.UNTRUSTED_OCR_TEXT
        } else {
            ToolInputTrustSource.DIRECT_USER_VOICE_COMMAND
        }
        val outcome = agentOrchestratorPort.executeRequest(
            AgentExecutionRequest(
                requestId = idGenerator.nextOperationId(),
                correlationId = idGenerator.nextCorrelationId(),
                sessionId = command.sessionId,
                profileId = UserProfileId(command.profileIdValue),
                userQueryText = command.queryText,
                trustSource = trust,
                untrustedOcrContext = command.untrustedOcrSnippets,
                idempotencyKey = command.idempotencyKey,
                nowMonotonicMs = clock.monotonicMillis(),
            ),
        )
        return OperationOutcome(
            executionStatus = outcome.executionStatus,
            value = AgentQuerySummary(
                executionStatus = outcome.executionStatus,
                resolvedGoals = outcome.resolvedGoals,
                safetyState = outcome.safetyStateObserved,
                composedResponseText = outcome.composedResponseText,
                warnings = outcome.warnings,
                executedToolIds = outcome.toolOutputs.map { it.toolId },
            ),
        )
    }

    private fun mapNavigationCommand(command: NavigationGuidanceCommand): OperationOutcome<NavigationGuidanceSummary> {
        val nowMs = clock.monotonicMillis()
        val res = indoorNavigationService.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = command.sessionId,
                profileId = UserProfileId(command.profileIdValue),
                placeId = command.placeId,
                destinationRegionId = command.destinationRegionId,
                observedLandmarks = command.observedLandmarks,
                motionSample = sensorGateway.latestMotionSample.value,
                coordinateTransform = CoordinateTransformApproval(
                    sourceFrame = CoordinateFrame.DEVICE_FRAME,
                    targetFrame = CoordinateFrame.LOCAL_WORLD_FRAME,
                    isCalibrated = true,
                ),
                nowMonotonicMs = nowMs,
            ),
        )
        return when (res) {
            is AppResult.Failure -> OperationOutcome.failed(res.error)
            is AppResult.Success -> OperationOutcome.completed(
                NavigationGuidanceSummary(
                    placeId = res.value.placeId,
                    localizationStatusName = res.value.localization.status.name,
                    actionName = res.value.action.name,
                    safetyApproved = res.value.safetyApproved,
                    remainingStepsCount = res.value.remainingSteps.size,
                    safetyOverrideReason = res.value.safetyOverrideReason,
                    uncertaintyReasons = res.value.localization.uncertaintyReasons,
                ),
            )
        }
    }

    private fun mapMemoryQuery(command: MemorySearchCommand): OperationOutcome<MemorySearchSummary> {
        val profile = UserProfileId(command.profileIdValue)
        val nowMs = clock.monotonicMillis()
        return when (command.domain) {
            MemoryQueryDomain.OBJECT_MEMORY -> when (
                val res = objectMemoryService.searchHybrid(
                    ObjectSearchQuery(profile, command.queryText, nowMonotonicMs = nowMs),
                )
            ) {
                is AppResult.Failure -> OperationOutcome.failed(res.error)
                is AppResult.Success -> OperationOutcome.completed(
                    MemorySearchSummary(
                        domain = command.domain,
                        matchStateName = res.value.matchState.name,
                        matchedId = res.value.matchedObject?.objectId,
                        matchedLabel = res.value.matchedObject?.primaryLabel,
                        confidenceScore = res.value.normalizedScore.toDouble(),
                        fallbackDescription = res.value.fallbackCategoryDescription,
                        lastSeenDescription = res.value.lastSeenObservation?.relativeDirection?.name,
                        abstentionReason = res.value.abstentionReason,
                    ),
                )
            }
            MemoryQueryDomain.PEOPLE_MEMORY -> OperationOutcome.completed(
                MemorySearchSummary(
                    domain = command.domain,
                    matchStateName = "INSUFFICIENT_EVIDENCE",
                    matchedId = null,
                    matchedLabel = null,
                    confidenceScore = 0.0,
                    abstentionReason = "PROBE_EMBEDDING_REQUIRED",
                ),
            )
            MemoryQueryDomain.PLACE_MEMORY -> when (
                val res = placeMemoryService.recognizePlace(
                    PlaceRecognitionQuery(profile, floatArrayOf(), nowMonotonicMs = nowMs),
                )
            ) {
                is AppResult.Failure -> OperationOutcome.failed(res.error)
                is AppResult.Success -> OperationOutcome.completed(
                    MemorySearchSummary(
                        domain = command.domain,
                        matchStateName = res.value.matchState.name,
                        matchedId = res.value.matchedPlace?.placeId,
                        matchedLabel = res.value.matchedPlace?.name,
                        confidenceScore = res.value.confidence.score,
                        abstentionReason = res.value.ambiguityNote,
                    ),
                )
            }
        }
    }

    private fun wirePlatformGateways(epochGuard: AndroidSessionEpochGuard) {
        cameraSessionGateway = CameraXSessionAdapter(
            context = this,
            clock = clock,
            idGenerator = idGenerator,
            bufferLeaseManager = bufferLeaseManager,
            sessionEpochGuard = epochGuard,
        )
        audioCaptureGateway = AndroidAudioCaptureAdapter(this, clock, epochGuard)
        sensorGateway = AndroidSensorGateway(this, clock)
    }

    private fun wireRuntimeAndSafetyPipeline() {
        val verifier = Sha256ModelIntegrityVerifier(clock)
        val residency = DefaultModelResidencyManager(clock)
        val profiler = AndroidDeviceResourceProfiler(this, clock)
        val cpuAdapter = CpuReferenceRuntimeAdapter(clock, idGenerator)

        modelIntegrityVerifier = verifier
        modelResidencyManager = residency
        deviceResourceProfiler = profiler
        serviceRuntimeOrchestrator = ResilientServiceRuntimeOrchestrator(
            clock = clock,
            integrityVerifier = verifier,
            residencyManager = residency,
            resourceProfiler = profiler,
            enginesByType = mapOf(RuntimeEngineType.CPU_REFERENCE to cpuAdapter),
        )
        liveAwarenessCoordinator = buildVerticalCoordinator()
        wireVoicePipeline()
    }

    private fun wireVoicePipeline() {
        val fallbackTts = OfflineTtsFallbackAdapter(clock)
        ttsEngine = fallbackTts
        val voicePipeline = VoiceInteractionPipeline(
            clock = clock,
            idGenerator = idGenerator,
            engines = VoicePipelineEngines(
                audioCaptureGateway = audioCaptureGateway,
                vadEngine = OfflineReferenceVadAdapter(idGenerator),
                asrEngine = OfflineReferenceAsrAdapter(idGenerator),
                ttsEngine = fallbackTts,
            ),
            collaborators = VoicePipelineCollaborators(
                intentParser = RuleBasedMultilingualIntentParser(),
                dialogueStateMachine = MultiTurnDialogueStateMachine(clock, idGenerator),
                speechPolicy = speechPolicy,
                eventRouter = eventRouter,
            ),
        )
        voiceInteractionOrchestrator = VoiceInteractionOrchestrator(
            clock = clock,
            idGenerator = idGenerator,
            taskCoordinator = taskCoordinator,
        ) { command: VoiceTurnCommand ->
            mapVoiceOutcome(voicePipeline, command)
        }
    }

    private fun mapVoiceOutcome(
        voicePipeline: VoiceInteractionPipeline,
        command: VoiceTurnCommand,
    ): OperationOutcome<VoiceTurnOutcomeSummary> {
        val res = voicePipeline.handleVoiceTurn(
            VoiceTurnRequest(
                sessionId = command.sessionId,
                conversationId = command.conversationId,
                activationMode = ActivationMode.PUSH_TO_TALK,
                audioChunk = AudioChunkInput(
                    chunkId = command.chunkId,
                    sessionId = command.sessionId,
                    activationMode = ActivationMode.PUSH_TO_TALK,
                    captureTimeMonotonicMs = command.captureTimeMonotonicMs,
                    durationMs = command.durationMs,
                    transcriptSeedHint = command.transcriptSeedHint,
                ),
                userInitiated = command.userInitiated,
                responseDraft = command.responseDraft,
            ),
        )
        val turnResult = res.value
        val summary = turnResult?.let {
            VoiceTurnOutcomeSummary(
                intentName = it.parsedIntent?.intentType?.name ?: "NO_SPEECH",
                languageName = it.parsedIntent?.language?.name ?: "UNKNOWN_LANGUAGE",
                resolvedTarget = it.turnState.referencedTargetLabel,
                spoken = it.ttsOutcome?.spoken == true,
                degradedTts = it.ttsOutcome?.availabilityState?.name?.startsWith("DEGRADED") == true,
                clarificationRequired = it.parsedIntent?.requiresClarification == true,
                contextWasExpired = it.contextWasExpired,
                responseText = it.turnState.lastSpokenSummary.orEmpty(),
            )
        }
        return OperationOutcome(res.executionStatus, summary, res.error)
    }

    private fun buildVerticalCoordinator(): LiveAwarenessVerticalSliceCoordinator {
        val detector = DefaultObjectDetectionService(
            clock = clock,
            idGenerator = idGenerator,
            sessionEpochGuard = sessionEpochGuard,
            runtimeExecutor = { input ->
                AppResult.Success(
                    RuntimeInferenceOutput(
                        operationId = input.operationId,
                        modelId = "cpu-reference-idle",
                        executedEngine = RuntimeEngineType.CPU_REFERENCE,
                        executedAccelerator = AcceleratorType.CPU,
                        isDegradedFallback = false,
                        scores = input.features,
                    ),
                )
            },
        )
        val stages = VerticalStages(
            perception = LivePerceptionPipeline(
                clock = clock,
                idGenerator = idGenerator,
                bufferLeaseManager = bufferLeaseManager,
                services = PerceptionStageServices(detector, TemporalObjectTracker()),
                contextStore = contextStore,
                eventRouter = eventRouter,
            ),
            spatial = DefaultSpatialReasoningService(clock, idGenerator, eventRouter),
            safety = DefaultSafetySupervisor(clock, idGenerator, contextStore, speechPolicy, eventRouter),
        )
        return LiveAwarenessVerticalSliceCoordinator(
            clock = clock,
            idGenerator = idGenerator,
            taskCoordinator = taskCoordinator,
            contextStore = contextStore,
        ) { cmd: AwarenessFrameCommand, corrId ->
            runVerticalStage(cmd, corrId, stages)
        }
    }

    private fun runVerticalStage(
        cmd: AwarenessFrameCommand,
        corrId: com.wameed.vision.core.common.CorrelationId,
        stages: VerticalStages,
    ): AppResult<com.wameed.vision.core.domain.SafetyDecisionRecord> {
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
            is AppResult.Success -> when (
                val spatialRes = stages.spatial.assess(percRes.value, sensorGateway.latestMotionSample.value)
            ) {
                is AppResult.Failure -> spatialRes
                is AppResult.Success -> when (val safRes = stages.safety.evaluate(spatialRes.value, corrId)) {
                    is AppResult.Failure -> safRes
                    is AppResult.Success -> AppResult.Success(contextStore.currentSafetyDecision())
                }
            }
        }
    }

    private data class VerticalStages(
        val perception: LivePerceptionPipeline,
        val spatial: DefaultSpatialReasoningService,
        val safety: DefaultSafetySupervisor,
    )

    companion object {
        private const val DEFAULT_LIVE_BUFFER_POOL_CAPACITY = 4
        private const val DEFAULT_FRAME_WIDTH = 640
        private const val DEFAULT_FRAME_HEIGHT = 480
    }
}
