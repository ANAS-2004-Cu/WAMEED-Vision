package com.wameed.vision

import com.wameed.vision.adapters.persistence.AtomicEncryptedFileVault
import com.wameed.vision.adapters.persistence.BoundedLocalVectorIndexAdapter
import com.wameed.vision.adapters.persistence.EncryptedConsentRegistry
import com.wameed.vision.adapters.persistence.PersistenceAdapterCollaborators
import com.wameed.vision.adapters.persistence.TransactionalLocalPersistenceAdapter
import com.wameed.vision.core.application.AwarenessFrameCommand
import com.wameed.vision.core.application.LiveAwarenessVerticalSliceCoordinator
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.persistence.AtomicMemoryWriteRequest
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.EncryptionKeyProviderPort
import com.wameed.vision.core.contracts.persistence.KeyLifecycleState
import com.wameed.vision.core.contracts.persistence.MemoryDomainType
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.platform.CameraFrameMetadata
import com.wameed.vision.core.contracts.platform.PixelFormatType
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.coordination.DefaultBufferLeaseManager
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultEventRouter
import com.wameed.vision.core.coordination.DefaultResourceScheduler
import com.wameed.vision.core.coordination.DefaultTaskCoordinator
import com.wameed.vision.core.coordination.PrioritySpeechPolicyDispatcher
import com.wameed.vision.features.perception.DefaultObjectDetectionService
import com.wameed.vision.features.perception.LivePerceptionPipeline
import com.wameed.vision.features.perception.PerceptionStageServices
import com.wameed.vision.features.perception.TemporalObjectTracker
import com.wameed.vision.features.spatialsafety.DefaultSafetySupervisor
import com.wameed.vision.features.spatialsafety.DefaultSpatialReasoningService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class PersistenceAndPerceptionFaultIsolationTest {

    @Test
    fun `P2-INT-012 memory backend failure returns typed error while safety slice continues`() {
        val dir = Files.createTempDirectory("fault_iso").toFile().apply { deleteOnExit() }
        val clock = FakeClock(initialMonotonicMs = 1_050L)
        val ids = DeterministicIdGenerator("iso")
        val sessionId = ids.nextSessionId()

        val faultCipher = FaultToggleCipher(clock)
        val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
        val consent = EncryptedConsentRegistry(dir.absolutePath, faultCipher, clock, ids, router)
        val vault = AtomicEncryptedFileVault(dir.absolutePath, faultCipher, clock)
        val persistence = TransactionalLocalPersistenceAdapter(
            PersistenceAdapterCollaborators(
                clock = clock,
                idGenerator = ids,
                cipher = faultCipher,
                consentRegistry = consent,
                vault = vault,
                vectorIndex = BoundedLocalVectorIndexAdapter(dir.absolutePath, faultCipher, clock, vault),
                eventRouter = router,
            ),
        )
        consent.grantConsent(
            ConsentRecord(
                UserProfileId("user-1"),
                "item-x",
                ConsentScope.PERSONAL_OBJECT_STORAGE,
                ConsentStatus.GRANTED,
                clock.wallClockMillis(),
                clock.monotonicMillis(),
                "TEST_CONSENT",
            ),
        )

        // Simulate persistence/encryption backend fault on save
        faultCipher.failWrites = true
        val saveOutcome = persistence.saveAtomic(
            AtomicMemoryWriteRequest(
                operationId = OperationId("op-fail"),
                profileId = UserProfileId("user-1"),
                targetId = "item-x",
                domainType = MemoryDomainType.OBJECT_MEMORY,
                structuredPayloadJson = """{"label":"bag"}""",
            ),
        )
        assertEquals(ExecutionStatus.FAILED, saveOutcome.executionStatus)
        assertEquals(ErrorCategory.DATA_ERROR, saveOutcome.error?.category)

        // Live perception + spatial safety continues uninterrupted
        val vertical = createSafetySlice(clock, ids, sessionId, router)
        val outcome = vertical.coordinator.processLiveFrame(
            AwarenessFrameCommand(sessionId, vertical.bufferId, 1L, 1_050L, 1_550L),
        )
        assertEquals(ExecutionStatus.COMPLETED, outcome.executionStatus)
        assertEquals(SafetyDecisionState.HAZARD_DETECTED, outcome.value?.decisionState)
    }

    private fun createSafetySlice(
        clock: FakeClock,
        ids: DeterministicIdGenerator,
        activeSessionId: com.wameed.vision.core.common.SessionId,
        router: DefaultEventRouter,
    ): SafetyHarness {
        val epochGuard = object : SessionEpochGuard {
            override fun currentEpoch() = 1L
            override fun currentSessionId() = activeSessionId
            override fun advanceEpochOnProcessStart() = activeSessionId
            override fun isSessionValid(sessionId: com.wameed.vision.core.common.SessionId) =
                sessionId == activeSessionId
            override fun isHandleValid(
                sessionId: com.wameed.vision.core.common.SessionId,
                bufferId: com.wameed.vision.core.common.BufferId,
            ) = sessionId == activeSessionId
        }
        val leaseManager = DefaultBufferLeaseManager(4, clock, ids)
        val contextStore = DefaultContextStore(clock).also { it.startSession(activeSessionId) }
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val taskCoordinator = DefaultTaskCoordinator(clock, DefaultResourceScheduler(clock), contextStore, leaseManager)
        val features = mapOf(
            "detection_count" to 1.0,
            "det_0_category" to HazardCategoryHint.STAIRS_DOWN.ordinal.toDouble(),
            "det_0_confidence" to 0.91,
            "det_0_left" to 0.3,
            "det_0_top" to 0.5,
            "det_0_right" to 0.7,
            "det_0_bottom" to 0.92,
        )
        val detector = DefaultObjectDetectionService(clock, ids, epochGuard, { input ->
            AppResult.Success(
                RuntimeInferenceOutput(
                    operationId = input.operationId,
                    modelId = "cpu",
                    executedEngine = RuntimeEngineType.CPU_REFERENCE,
                    executedAccelerator = AcceleratorType.CPU,
                    isDegradedFallback = false,
                    scores = features,
                ),
            )
        })
        val perception = LivePerceptionPipeline(
            clock = clock,
            idGenerator = ids,
            bufferLeaseManager = leaseManager,
            services = PerceptionStageServices(detector, TemporalObjectTracker()),
            contextStore = contextStore,
            eventRouter = router,
        )
        val spatial = DefaultSpatialReasoningService(clock, ids, router)
        val supervisor = DefaultSafetySupervisor(clock, ids, contextStore, speechPolicy, router)
        val bufferId = ids.nextBufferId()
        leaseManager.allocate(
            BufferDescriptor(bufferId, activeSessionId, BufferPoolKind.LIVE_FRAME, 1024L, 1_050L, 1_650L, 1L),
        )
        leaseManager.publish(bufferId)
        val stages = SafetySliceStages(perception, spatial, supervisor, contextStore, features)
        val coordinator = LiveAwarenessVerticalSliceCoordinator(
            clock = clock,
            idGenerator = ids,
            taskCoordinator = taskCoordinator,
            contextStore = contextStore,
        ) { cmd, corr ->
            runSafetyStage(cmd, corr, stages)
        }
        return SafetyHarness(coordinator, bufferId)
    }

    private fun runSafetyStage(
        cmd: AwarenessFrameCommand,
        corr: CorrelationId,
        stages: SafetySliceStages,
    ): AppResult<com.wameed.vision.core.domain.SafetyDecisionRecord> {
        val meta = CameraFrameMetadata(
            cmd.bufferId, cmd.sessionId, cmd.sourceSequence, cmd.captureTimeMonotonicMs,
            0, 640, 480, PixelFormatType.YUV_420_888,
        )
        return when (val p = stages.perception.processFrame(meta, corr, stages.features)) {
            is AppResult.Failure -> p
            is AppResult.Success -> when (val s = stages.spatial.assess(p.value)) {
                is AppResult.Failure -> s
                is AppResult.Success -> when (val g = stages.supervisor.evaluate(s.value, corr)) {
                    is AppResult.Failure -> g
                    is AppResult.Success -> AppResult.Success(stages.store.currentSafetyDecision())
                }
            }
        }
    }

    private class FaultToggleCipher(private val clock: FakeClock) : EncryptionKeyProviderPort {
        var failWrites = false
        private val state = MutableStateFlow(KeyLifecycleState.READY)
        override val keyLifecycleState: StateFlow<KeyLifecycleState> = state.asStateFlow()
        override fun ensureReady(): AppResult<KeyLifecycleState> = AppResult.Success(state.value)
        override fun encryptEnvelope(associatedData: String, plaintext: ByteArray): AppResult<ByteArray> =
            if (failWrites) {
                AppResult.Failure(
                    DomainError(
                        "BACKEND_STORAGE_IO_FAILURE",
                        ErrorCategory.RESOURCE_ERROR,
                        true,
                        false,
                        RecoveryMechanism.DEGRADE,
                        source = "FaultToggleCipher",
                        occurredAtMonotonicMs = clock.monotonicMillis(),
                        diagnosticMessage = "Injected storage backend failure",
                    ),
                )
            } else {
                AppResult.Success(plaintext.copyOf())
            }

        override fun decryptEnvelope(associatedData: String, ciphertext: ByteArray): AppResult<ByteArray> =
            AppResult.Success(ciphertext.copyOf())

        override fun markKeyInvalidated(reason: String) {
            state.value = KeyLifecycleState.KEY_INVALIDATED_FAIL_CLOSED
        }
    }

    private data class SafetySliceStages(
        val perception: LivePerceptionPipeline,
        val spatial: DefaultSpatialReasoningService,
        val supervisor: DefaultSafetySupervisor,
        val store: DefaultContextStore,
        val features: Map<String, Double>,
    )

    private data class SafetyHarness(
        val coordinator: LiveAwarenessVerticalSliceCoordinator,
        val bufferId: com.wameed.vision.core.common.BufferId,
    )
}
