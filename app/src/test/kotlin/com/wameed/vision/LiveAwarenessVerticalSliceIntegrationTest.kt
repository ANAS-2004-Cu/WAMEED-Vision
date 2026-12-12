package com.wameed.vision

import com.wameed.vision.core.application.AwarenessFrameCommand
import com.wameed.vision.core.application.LiveAwarenessVerticalSliceCoordinator
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferLeaseState
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.platform.CameraFrameMetadata
import com.wameed.vision.core.contracts.platform.PixelFormatType
import com.wameed.vision.core.contracts.platform.SessionEpochGuard
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAwarenessVerticalSliceIntegrationTest {

    @Test
    fun `P2-INT-001 full vertical slice from leased frame to safety speech delivery and lease release`() {
        val harness = createHarness()
        val dialogue = submitNormalDialogue(harness)

        val bufferId = harness.ids.nextBufferId()
        harness.leaseManager.allocate(
            BufferDescriptor(bufferId, harness.sessionId, BufferPoolKind.LIVE_FRAME, 2048L, 1_050L, 1_650L, 1L),
        )
        harness.leaseManager.publish(bufferId)
        harness.setFeatures(
            mapOf(
                "detection_count" to 1.0,
                "det_0_category" to HazardCategoryHint.DROP_OFF_EDGE.ordinal.toDouble(),
                "det_0_confidence" to 0.92,
                "det_0_left" to 0.3,
                "det_0_top" to 0.5,
                "det_0_right" to 0.7,
                "det_0_bottom" to 0.95,
            ),
        )

        val outcome = harness.vertical.processLiveFrame(
            AwarenessFrameCommand(harness.sessionId, bufferId, 1L, 1_050L, 1_550L),
        )
        assertEquals(ExecutionStatus.COMPLETED, outcome.executionStatus)
        assertEquals(SafetyDecisionState.HAZARD_DETECTED, outcome.value?.decisionState)
        assertEquals(SpeechMessageState.INTERRUPTED, harness.speechPolicy.messageStates().value[dialogue.messageId])
        assertEquals(
            SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
            harness.speechPolicy.activeDirective().value?.priorityClass,
        )
        assertEquals(BufferLeaseState.PUBLISHED, harness.leaseManager.stateOf(bufferId))
        assertEquals(0, harness.leaseManager.metrics().outstandingLeaseCount)
        assertTrue(harness.router.metrics().totalPublished >= 3L)
    }

    private fun submitNormalDialogue(harness: SliceHarness): SpeechDirective {
        val dialogue = SpeechDirective(
            messageId = harness.ids.nextOperationId(),
            correlationId = CorrelationId("dlg"),
            priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
            interruptible = true,
            deduplicationKey = "dlg-normal",
            textPayload = "Describing your room.",
            createdAtMonotonicMs = 1_000L,
            validUntilMonotonicMs = 5_000L,
        )
        harness.speechPolicy.submit(dialogue)
        return dialogue
    }

    private fun createHarness(): SliceHarness {
        val clock = FakeClock(initialMonotonicMs = 1_050L)
        val ids = DeterministicIdGenerator("vs")
        val activeSessionId = ids.nextSessionId()
        val epochGuard = object : SessionEpochGuard {
            override fun currentEpoch() = 1L
            override fun currentSessionId() = activeSessionId
            override fun advanceEpochOnProcessStart() = activeSessionId
            override fun isSessionValid(sessionId: com.wameed.vision.core.common.SessionId) =
                sessionId == activeSessionId
            override fun isHandleValid(
                sessionId: com.wameed.vision.core.common.SessionId,
                bufferId: com.wameed.vision.core.common.BufferId,
            ) = isSessionValid(sessionId)
        }
        val leaseManager = DefaultBufferLeaseManager(4, clock, ids)
        val contextStore = DefaultContextStore(clock).also { it.startSession(activeSessionId) }
        val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
        val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
        val taskCoordinator = DefaultTaskCoordinator(clock, DefaultResourceScheduler(clock), contextStore, leaseManager)
        var frameFeatures: Map<String, Double> = emptyMap()
        val detector = DefaultObjectDetectionService(clock, ids, epochGuard, { input ->
            AppResult.Success(
                RuntimeInferenceOutput(
                    operationId = input.operationId,
                    modelId = "cpu-ref",
                    executedEngine = RuntimeEngineType.CPU_REFERENCE,
                    executedAccelerator = AcceleratorType.CPU,
                    isDegradedFallback = false,
                    scores = frameFeatures,
                ),
            )
        })
        val stages = SliceStages(
            perception = LivePerceptionPipeline(
                clock = clock,
                idGenerator = ids,
                bufferLeaseManager = leaseManager,
                services = PerceptionStageServices(detector, TemporalObjectTracker()),
                contextStore = contextStore,
                eventRouter = router,
            ),
            spatial = DefaultSpatialReasoningService(clock, ids, router),
            supervisor = DefaultSafetySupervisor(clock, ids, contextStore, speechPolicy, router),
            contextStore = contextStore,
        )
        val vertical = LiveAwarenessVerticalSliceCoordinator(clock, ids, taskCoordinator, contextStore) { cmd, corr ->
            runSlice(cmd, corr, frameFeatures, stages)
        }
        return SliceHarness(activeSessionId, ids, leaseManager, router, speechPolicy, vertical) { frameFeatures = it }
    }

    private fun runSlice(
        cmd: AwarenessFrameCommand,
        corr: CorrelationId,
        features: Map<String, Double>,
        stages: SliceStages,
    ): AppResult<com.wameed.vision.core.domain.SafetyDecisionRecord> {
        val meta = CameraFrameMetadata(
            cmd.bufferId, cmd.sessionId, cmd.sourceSequence, cmd.captureTimeMonotonicMs,
            0, 640, 480, PixelFormatType.YUV_420_888,
        )
        return when (val p = stages.perception.processFrame(meta, corr, features)) {
            is AppResult.Failure -> p
            is AppResult.Success -> when (val s = stages.spatial.assess(p.value)) {
                is AppResult.Failure -> s
                is AppResult.Success -> when (val g = stages.supervisor.evaluate(s.value, corr)) {
                    is AppResult.Failure -> g
                    is AppResult.Success -> AppResult.Success(stages.contextStore.currentSafetyDecision())
                }
            }
        }
    }

    private data class SliceStages(
        val perception: LivePerceptionPipeline,
        val spatial: DefaultSpatialReasoningService,
        val supervisor: DefaultSafetySupervisor,
        val contextStore: DefaultContextStore,
    )

    private data class SliceHarness(
        val sessionId: com.wameed.vision.core.common.SessionId,
        val ids: DeterministicIdGenerator,
        val leaseManager: DefaultBufferLeaseManager,
        val router: DefaultEventRouter,
        val speechPolicy: PrioritySpeechPolicyDispatcher,
        val vertical: LiveAwarenessVerticalSliceCoordinator,
        val setFeatures: (Map<String, Double>) -> Unit,
    )
}
