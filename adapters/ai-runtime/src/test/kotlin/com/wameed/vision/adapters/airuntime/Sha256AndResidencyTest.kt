package com.wameed.vision.adapters.airuntime

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.LeaseId
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.NativeWorkToken
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.CandidateTrackRole
import com.wameed.vision.core.contracts.runtime.MemorySnapshot
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelPromotionStatus
import com.wameed.vision.core.contracts.runtime.ModelSessionHandle
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.ServiceCapabilityType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class Sha256AndResidencyTest {

    private fun manifestFor(
        modelId: String,
        service: ServiceCapabilityType,
        bytes: ByteArray,
        ramMb: Int,
        verifier: Sha256ModelIntegrityVerifier,
    ): ModelManifest = ModelManifest(
        modelId = modelId,
        version = "1.0.0",
        serviceType = service,
        sha256Checksum = verifier.computeSha256Hex(bytes),
        format = "tflite",
        sourceProvenance = "local-pinned-bundle",
        licenseId = "Apache-2.0",
        commercialCleared = true,
        contractSchemaVersion = "1.0.0",
        inputWidth = 320,
        inputHeight = 320,
        colorOrder = "RGB",
        normalizationSpec = "0..1",
        coordinateFrame = CoordinateFrame.IMAGE_FRAME,
        preferredEngine = RuntimeEngineType.CPU_REFERENCE,
        supportedAccelerators = listOf(AcceleratorType.CPU),
        supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
        estimatedPeakRamMb = ramMb,
        promotionStatus = ModelPromotionStatus.BENCHMARKED,
        candidateRole = CandidateTrackRole.PRIMARY,
    )

    private fun loadResident(
        residency: DefaultModelResidencyManager,
        ids: DeterministicIdGenerator,
        manifest: ModelManifest,
        priority: PriorityClass,
        memory: MemorySnapshot,
    ): AppResult<ModelSessionHandle> = residency.acquireOrLoad(manifest, priority, memory) {
        AppResult.Success(
            ModelSessionHandle(
                sessionToken = ids.nextOperationId(),
                modelId = manifest.modelId,
                engineType = RuntimeEngineType.CPU_REFERENCE,
                accelerator = AcceleratorType.CPU,
                priorityClass = priority,
                estimatedRamMb = manifest.estimatedPeakRamMb,
            ),
        )
    }

    @Test
    fun `P2-INT-013 offline SHA-256 verification succeeds locally and tampered artifact rolls back`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val verifier = Sha256ModelIntegrityVerifier(clock)

        val lkgBytes = "pinned-lkg-detector-v1".toByteArray()
        val lkgManifest = manifestFor("detector-lkg", ServiceCapabilityType.OBJECT_DETECTION, lkgBytes, 120, verifier)

        val primaryBytes = "primary-detector-v2".toByteArray()
        val primaryManifest = manifestFor(
            "detector-v2",
            ServiceCapabilityType.OBJECT_DETECTION,
            primaryBytes,
            140,
            verifier,
        )

        val validStream = verifier.verifyStream(
            manifest = primaryManifest,
            streamProvider = { ByteArrayInputStream(primaryBytes) },
            supportedAbis = listOf("arm64-v8a"),
            expectedContractSchemaVersion = "1.0.0",
        )
        assertTrue(validStream is AppResult.Success)

        val tamperedBytes = "corrupted-detector-v2".toByteArray()
        val failedVerify = verifier.verifyBytes(
            manifest = primaryManifest,
            artifactBytes = tamperedBytes,
            supportedAbis = listOf("arm64-v8a"),
            expectedContractSchemaVersion = "1.0.0",
        )
        assertTrue(failedVerify is AppResult.Failure)
        assertEquals("SHA256_CHECKSUM_MISMATCH", (failedVerify as AppResult.Failure).error.errorCode)

        val rollback = verifier.verifyWithRollback(
            primary = CandidateArtifactBundle(primaryManifest, tamperedBytes),
            lastKnownGood = CandidateArtifactBundle(lkgManifest, lkgBytes),
            supportedAbis = listOf("arm64-v8a"),
            expectedContractSchemaVersion = "1.0.0",
        )
        assertTrue(rollback is AppResult.Success)
        val selection = (rollback as AppResult.Success).value
        assertEquals("detector-lkg", selection.verifiedArtifact.manifest.modelId)
        assertEquals("detector-v2", selection.rolledBackFromModelId)
        assertEquals("SHA256_CHECKSUM_MISMATCH", selection.rollbackReasonCode)
    }

    @Test
    fun `P2-INT-008 residency loads lazily and evicts non-safety models under pressure while protecting safety`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("res")
        val verifier = Sha256ModelIntegrityVerifier(clock)
        val evictedIds = mutableListOf<String>()
        val residency = DefaultModelResidencyManager(clock) { evicted -> evictedIds.add(evicted.modelId) }

        assertTrue(residency.residentSessions().isEmpty())
        assertEquals(0, residency.residentEstimatedRamMb())

        val bytes = "model-weights".toByteArray()
        val safetyManifest = manifestFor("safety-det", ServiceCapabilityType.OBJECT_DETECTION, bytes, 200, verifier)
        val ocrManifest = manifestFor("ocr-reader", ServiceCapabilityType.OCR, bytes, 150, verifier)
        val embedManifest = manifestFor("img-embed", ServiceCapabilityType.IMAGE_EMBEDDING, bytes, 160, verifier)

        val baselineMemory = MemorySnapshot(clock.monotonicMillis(), 500, 620, 80, 320, 40, false)
        loadResident(residency, ids, safetyManifest, PriorityClass.SAFETY_CRITICAL, baselineMemory)
        clock.advanceBy(10L)
        loadResident(residency, ids, ocrManifest, PriorityClass.OPTIONAL_ENHANCEMENT, baselineMemory)
        clock.advanceBy(10L)
        val embedHandle = (
            loadResident(residency, ids, embedManifest, PriorityClass.BACKGROUND_USEFUL, baselineMemory)
                as AppResult.Success
            ).value

        val pinWork = NativeWorkToken(OperationId("wk-1"), TaskId("t-1"), BufferId("b-1"), LeaseId("l-1"), 1_020L)
        assertTrue(residency.pinForNativeWork(embedHandle.sessionToken, pinWork) is AppResult.Success)
        assertTrue(residency.unload(embedHandle.sessionToken) is AppResult.Failure)

        val pressureMemory = MemorySnapshot(clock.monotonicMillis(), 880, 1100, 120, 620, 80, true)
        val depthManifest = manifestFor("depth-est", ServiceCapabilityType.DEPTH_ESTIMATION, bytes, 200, verifier)
        val depthLoad = loadResident(residency, ids, depthManifest, PriorityClass.SAFETY_CRITICAL, pressureMemory)
        assertTrue(depthLoad is AppResult.Success)
        assertEquals(listOf("ocr-reader"), evictedIds)
        assertTrue(residency.residentSessions().any { it.modelId == "safety-det" })

        residency.releaseNativeWorkPin(embedHandle.sessionToken, pinWork.workId)
        val extremeMemory = MemorySnapshot(clock.monotonicMillis(), 990, 1300, 150, 750, 90, true)
        val heavyOcr = manifestFor("heavy-ocr", ServiceCapabilityType.OCR, bytes, 250, verifier)
        val blocked = loadResident(residency, ids, heavyOcr, PriorityClass.OPTIONAL_ENHANCEMENT, extremeMemory)
        assertTrue(blocked is AppResult.Failure)
        assertEquals(ErrorCategory.RESOURCE_ERROR, (blocked as AppResult.Failure).error.category)
        assertTrue(residency.residentSessions().any { it.modelId == "safety-det" })
    }

    @Test
    fun `ADR-012 memory snapshot evaluates PSS without double counting overlapping RSS or JavaHeap`() {
        val snapshot = MemorySnapshot(
            capturedAtMonotonicMs = 2_000L,
            processPssMb = 790,
            processRssMb = 1_200,
            javaHeapUsedMb = 250,
            nativeHeapAllocatedMb = 410,
            graphicsBuffersMb = 110,
            isPeakSample = false,
        )
        assertTrue(snapshot.isWithinSteadyStateTarget())
        assertTrue(snapshot.isWithinSafetyMarginCeiling())
        assertTrue(snapshot.isWithinHardCeiling())
        assertTrue(snapshot.canFitProjectedAllocation(200, useHardCeiling = false))
        assertFalse(snapshot.canFitProjectedAllocation(220, useHardCeiling = false))
        assertTrue(snapshot.canFitProjectedAllocation(220, useHardCeiling = true))
    }
}
