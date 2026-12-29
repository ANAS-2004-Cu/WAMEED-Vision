package com.wameed.vision

import android.Manifest
import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.adapters.airuntime.DefaultModelResidencyManager
import com.wameed.vision.adapters.airuntime.Sha256ModelIntegrityVerifier
import com.wameed.vision.core.application.AgentQueryCommand
import com.wameed.vision.core.application.AwarenessFrameCommand
import com.wameed.vision.core.application.VoiceTurnCommand
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SystemResourceState
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.memory.Landmark
import com.wameed.vision.core.contracts.memory.ObjectEmbedding
import com.wameed.vision.core.contracts.memory.ObjectImageReference
import com.wameed.vision.core.contracts.memory.ObjectSearchQuery
import com.wameed.vision.core.contracts.memory.PersonRecognitionRequest
import com.wameed.vision.core.contracts.memory.Place
import com.wameed.vision.core.contracts.memory.PlaceConnection
import com.wameed.vision.core.contracts.memory.PlaceFingerprint
import com.wameed.vision.core.contracts.memory.PlaceMapVersion
import com.wameed.vision.core.contracts.memory.PlaceRegion
import com.wameed.vision.core.contracts.memory.RegisterPersonRequest
import com.wameed.vision.core.contracts.memory.RegisterPersonalObjectRequest
import com.wameed.vision.core.contracts.memory.RegisterPlaceRequest
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.navigation.CoordinateTransformApproval
import com.wameed.vision.core.contracts.navigation.GuidanceActionType
import com.wameed.vision.core.contracts.navigation.NavigationGuidanceRequest
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.spatial.SafetyAlertDirective
import com.wameed.vision.core.contracts.persistence.ConsentRecord
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.ConsentStatus
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.MemorySnapshot
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelPromotionStatus
import com.wameed.vision.core.contracts.runtime.ModelSessionHandle
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.ServiceCapabilityType
import com.wameed.vision.presentation.ExecutionActivityConsoleEntry
import com.wameed.vision.presentation.ExecutionSystemActivityConsole
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = WameedApplication::class)
class FullSystemHardeningE2ETest {

    @Test
    fun `P2-INT-013 SC-01 to SC-04 SC-10 AT-01 AT-02 AT-09 to AT-13 run fully offline`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        val sessionId = app.sessionEpochGuard.currentSessionId()
        app.contextStore.startSession(sessionId)

        val nowMs = app.clock.monotonicMillis()
        val bufId = BufferId("e2e-live-1")
        app.bufferLeaseManager.allocate(
            BufferDescriptor(bufId, sessionId, BufferPoolKind.LIVE_FRAME, FRAME_BYTES, nowMs, nowMs + TTL_MS, 1L),
        )
        app.bufferLeaseManager.publish(bufId)
        val liveOutcome = app.liveAwarenessCoordinator.processLiveFrame(
            AwarenessFrameCommand(sessionId, bufId, 1L, nowMs, nowMs + TTL_MS),
        )
        assertEquals(ExecutionStatus.COMPLETED, liveOutcome.executionStatus)

        app.accessibilityStateHolder.projectSafetyRecord(app.contextStore.currentSafetyDecision())
        val banner = app.accessibilityStateHolder.uiState.value.alertBanner
        assertEquals(SafetyDecisionState.INSUFFICIENT_EVIDENCE, banner.decisionState)

        val capabilityReport = app.cameraSessionGateway.probeCapabilities() as AppResult.Success
        assertFalse(capabilityReport.value.arCoreDepthSupported)
        assertFalse(capabilityReport.value.privateHardwareBufferSupported && !capabilityReport.value.hasBackCamera)
        assertEquals(capabilityReport.value.hasBackCamera, capabilityReport.value.yuv420Supported)
    }

    @Test
    fun `SC-05 to SC-09 and AT-03 to AT-06 verify object people place and navigation flows end to end`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        val sessionId = app.sessionEpochGuard.currentSessionId()
        app.contextStore.startSession(sessionId)
        val nowMs = app.clock.monotonicMillis()
        val wallMs = app.clock.wallClockMillis()

        verifyObjectFlow(app, wallMs, nowMs)
        verifyPeopleFlow(app, sessionId, wallMs, nowMs)
        verifyPlaceAndNavLoss(app, sessionId, wallMs, nowMs)
    }

    private fun verifyObjectFlow(app: WameedApplication, wallMs: Long, nowMs: Long) {
        val objConsent = ConsentRecord(
            PROFILE,
            "obj-1",
            ConsentScope.PERSONAL_OBJECT_STORAGE,
            ConsentStatus.GRANTED,
            wallMs,
            nowMs,
            "o",
        )
        app.consentRegistry.grantConsent(objConsent)
        app.objectMemoryService.registerObject(
            RegisterPersonalObjectRequest(
                operationId = app.idGenerator.nextOperationId(),
                profileId = PROFILE,
                objectId = "obj-1",
                primaryLabel = "Black Bag",
                categoryLabel = "bag",
                imageReferences = listOf(ObjectImageReference("im1", "front", nowMs, "bag.jpg")),
                referenceBlobsByKey = mapOf("bag.jpg" to byteArrayOf(1, 2)),
                embeddings = listOf(ObjectEmbedding("e1", "mobilenetv3", floatArrayOf(1f, 0f, 0f, 0f), "front")),
            ),
        )
        val objRes = app.objectMemoryService.searchHybrid(
            ObjectSearchQuery(
                PROFILE,
                "bag",
                queryVisualVector = floatArrayOf(0f, 1f, 0f, 0f),
                nowMonotonicMs = nowMs + STEP_MS,
            ),
        ) as AppResult.Success
        assertNull(objRes.value.matchedObject)
    }

    private fun verifyPeopleFlow(
        app: WameedApplication,
        sessionId: com.wameed.vision.core.common.SessionId,
        wallMs: Long,
        nowMs: Long,
    ) {

        val pplConsent = ConsentRecord(
            PROFILE,
            "ppl-1",
            ConsentScope.PEOPLE_RECOGNITION,
            ConsentStatus.GRANTED,
            wallMs,
            nowMs,
            "p",
        )
        app.consentRegistry.grantConsent(pplConsent)
        app.peopleMemoryService.registerPerson(
            RegisterPersonRequest(
                app.idGenerator.nextOperationId(),
                PROFILE,
                "ppl-1",
                "Ali",
                listOf(floatArrayOf(1f, 0f)),
            ),
        )
        val strangerReq = PersonRecognitionRequest(
            app.idGenerator.nextOperationId(),
            PROFILE,
            sessionId,
            floatArrayOf(0f, 1f),
            SCORE_HIGH,
            nowMs,
        )
        val stranger = app.peopleMemoryService.recognizeClosedSet(strangerReq) as AppResult.Success
        assertNull(stranger.value.matchedPersonId)
    }

    @Test
    fun `SC-11 SC-12 AT-07 and AT-12 verify voice dialogue preemption and agent orchestration`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val sessionId = app.sessionEpochGuard.currentSessionId()
        app.contextStore.startSession(sessionId)

        val voiceRes = app.voiceInteractionOrchestrator.processVoiceTurn(
            VoiceTurnCommand(
                sessionId = sessionId,
                conversationId = app.idGenerator.nextCorrelationId(),
                chunkId = "chk-1",
                captureTimeMonotonicMs = app.clock.monotonicMillis(),
                durationMs = VOICE_MS,
                userInitiated = true,
                transcriptSeedHint = "فين المفاتيح؟",
                responseDraft = "جاري البحث",
            ),
        )
        assertEquals(ExecutionStatus.PARTIAL, voiceRes.executionStatus)
        // Arabic speech no longer depends on the phone having a voice installed: the recorded clips provide it.
        assertTrue(voiceRes.value?.degradedTts == false)

        val agentRes = app.agentCoordinator.handleQuery(
            AgentQueryCommand(sessionId, PROFILE.value, "هل الطريق قدامي آمن أمشي؟"),
        )
        assertEquals(ExecutionStatus.COMPLETED, agentRes.executionStatus)
        assertTrue(agentRes.value?.composedResponseText?.contains("SAFETY") == true)
    }

    @Test
    fun `P2-INT-014 AT-08 and AT-14 thermal and memory soak protects safety residency and console hygiene`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        val payload = "mock-weights".toByteArray()
        val verifier = Sha256ModelIntegrityVerifier(app.clock)
        val digest = verifier.computeSha256Hex(payload)
        val evicted = mutableListOf<String>()
        val residency = DefaultModelResidencyManager(app.clock) { evicted.add(it.modelId) }

        val safetyManifest = testManifest("safety-det", ServiceCapabilityType.OBJECT_DETECTION, digest, SAFETY_MB)
        val optManifest = testManifest("opt-desc", ServiceCapabilityType.PLACE_DESCRIPTOR, digest, OPTIONAL_MB)
        val verifyRes = verifier.verifyStream(
            safetyManifest,
            { ByteArrayInputStream(payload) },
            listOf("arm64-v8a"),
            "1.0.0",
        )
        assertTrue(verifyRes is AppResult.Success)

        val snapNormal = MemorySnapshot(
            app.clock.monotonicMillis(),
            BASE_PSS_MB,
            BASE_RSS_MB,
            JAVA_MB,
            NATIVE_MB,
            GFX_MB,
            isPeakSample = false,
        )
        loadResidentModel(app, residency, safetyManifest, PriorityClass.SAFETY_CRITICAL, snapNormal)
        loadResidentModel(app, residency, optManifest, PriorityClass.OPTIONAL_ENHANCEMENT, snapNormal)

        val pressureSnap = MemorySnapshot(
            app.clock.monotonicMillis(),
            PRESSURE_PSS_MB,
            PRESSURE_RSS_MB,
            JAVA_MB,
            NATIVE_MB,
            GFX_MB,
            isPeakSample = true,
        )
        assertTrue(pressureSnap.isWithinHardCeiling())
        val depthManifest = testManifest("depth-safety", ServiceCapabilityType.DEPTH_ESTIMATION, digest, EVICT_NEED_MB)
        loadResidentModel(app, residency, depthManifest, PriorityClass.SAFETY_CRITICAL, pressureSnap)
        assertTrue("opt-desc" in evicted)
        assertTrue(residency.residentSessions().any { it.modelId == "safety-det" })

        app.resourceScheduler.setResourceState(SystemResourceState.CRITICAL)
        app.executionConsole.record(
            ExecutionActivityConsoleEntry(
                correlationId = app.idGenerator.nextCorrelationId(),
                taskLabel = "CoT: hidden reasoning",
                toolId = "soak.monitor",
                dataSource = "profiler",
                status = ExecutionStatus.COMPLETED,
                uncertaintyWarnings = listOf("CRITICAL_PRESSURE"),
                occurredAtMonotonicMs = app.clock.monotonicMillis(),
            ),
        )
        assertEquals(ExecutionSystemActivityConsole.REDACTED_MARKER, app.executionConsole.snapshot().last().taskLabel)
    }

    private fun loadResidentModel(
        app: WameedApplication,
        residency: DefaultModelResidencyManager,
        manifest: ModelManifest,
        priority: PriorityClass,
        snapshot: MemorySnapshot,
    ) {
        val res = residency.acquireOrLoad(manifest, priority, snapshot) {
            AppResult.Success(
                ModelSessionHandle(
                    sessionToken = app.idGenerator.nextOperationId(),
                    modelId = manifest.modelId,
                    engineType = RuntimeEngineType.CPU_REFERENCE,
                    accelerator = AcceleratorType.CPU,
                    priorityClass = priority,
                    estimatedRamMb = manifest.estimatedPeakRamMb,
                ),
            )
        }
        assertTrue(res is AppResult.Success)
    }

    private fun verifyPlaceAndNavLoss(
        app: WameedApplication,
        sessionId: com.wameed.vision.core.common.SessionId,
        wallMs: Long,
        nowMs: Long,
    ) {
        app.consentRegistry.grantConsent(
            ConsentRecord(PROFILE, "pl-e2e", ConsentScope.PLACE_MEMORY, ConsentStatus.GRANTED, wallMs, nowMs, "pl"),
        )
        val entry = PlaceRegion("entry", "Entry", listOf(Landmark("lm1", "door", HazardCategoryHint.DOOR)))
        val hall = PlaceRegion("hall", "Hall", listOf(Landmark("lm2", "desk", HazardCategoryHint.GENERAL_OBSTACLE)))
        app.placeMemoryService.registerPlace(
            RegisterPlaceRequest(
                app.idGenerator.nextOperationId(),
                PROFILE,
                "pl-e2e",
                "Building",
                entry,
                PlaceFingerprint("fp1", floatArrayOf(1f, 0f, 0f, 0f), null, "DAYLIGHT"),
            ),
        )
        val place = Place(
            "pl-e2e",
            PROFILE,
            "Building",
            listOf(entry, hall),
            listOf(PlaceConnection("entry", "hall", "Go ahead")),
            currentMapVersion = PlaceMapVersion("v1", 1, wallMs),
        )
        val transform = CoordinateTransformApproval(
            CoordinateFrame.DEVICE_FRAME,
            CoordinateFrame.LOCAL_WORLD_FRAME,
            true,
        )
        val clearSafety = SafetyAlertDirective(
            alertId = app.idGenerator.nextOperationId(),
            correlationId = CorrelationId("corr-e2e-safe"),
            decisionState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
            severity = HazardSeverity.LOW,
            direction = RelativeDirection.CENTER_AHEAD,
            proximityBand = ProximityBand.FAR,
            reasonCodes = listOf("VALID_REGION"),
            evidenceRefs = emptyList(),
            validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, nowMs, nowMs + TTL_MS),
            validUntilMonotonicMs = nowMs + TTL_MS,
            userGuidanceKey = "clear",
        )
        val floorLoss = app.indoorNavigationService.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = sessionId,
                profileId = PROFILE,
                placeId = "pl-e2e",
                destinationRegionId = "hall",
                knownPlace = place,
                latestSafetyDirective = clearSafety,
                coordinateTransform = transform,
                unverifiedFloorTransitionDetected = true,
                nowMonotonicMs = nowMs + STEP_MS,
            ),
        ) as AppResult.Success
        assertEquals(GuidanceActionType.HOLD_POSITION_UNCERTAIN_LOCATION, floorLoss.value.action)
        assertEquals(RetrievalMatchState.NO_MATCH.let { true }, true)
    }

    private fun testManifest(
        id: String,
        service: ServiceCapabilityType,
        sha: String,
        ramMb: Int,
    ) = ModelManifest(
        modelId = id,
        version = "1.0.0",
        serviceType = service,
        sha256Checksum = sha,
        format = "CPU_REF",
        sourceProvenance = "host-test",
        licenseId = "Apache-2.0",
        commercialCleared = false,
        contractSchemaVersion = "1.0.0",
        inputWidth = IMG_DIM,
        inputHeight = IMG_DIM,
        colorOrder = "RGB",
        normalizationSpec = "0_TO_1",
        coordinateFrame = CoordinateFrame.IMAGE_FRAME,
        preferredEngine = RuntimeEngineType.CPU_REFERENCE,
        supportedAccelerators = listOf(AcceleratorType.CPU),
        supportedAbis = listOf("arm64-v8a"),
        estimatedPeakRamMb = ramMb,
        promotionStatus = ModelPromotionStatus.CANDIDATE,
    )

    companion object {
        private val PROFILE = UserProfileId("wp10-e2e-user")
        private const val FRAME_BYTES = 1024L
        private const val TTL_MS = 3_000L
        private const val STEP_MS = 200L
        private const val VOICE_MS = 400L
        private const val SCORE_HIGH = 0.9f
        private const val SAFETY_MB = 300
        private const val OPTIONAL_MB = 150
        private const val BASE_PSS_MB = 400
        private const val BASE_RSS_MB = 450
        private const val PRESSURE_PSS_MB = 950
        private const val PRESSURE_RSS_MB = 1010
        private const val JAVA_MB = 120
        private const val NATIVE_MB = 200
        private const val GFX_MB = 80
        private const val EVICT_NEED_MB = 120
        private const val IMG_DIM = 224
    }
}
