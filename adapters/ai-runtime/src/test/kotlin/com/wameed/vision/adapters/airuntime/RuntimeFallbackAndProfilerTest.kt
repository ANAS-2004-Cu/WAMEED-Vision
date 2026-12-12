package com.wameed.vision.adapters.airuntime

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SystemResourceState
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.CandidateTrackRole
import com.wameed.vision.core.contracts.runtime.MemorySnapshot
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelPromotionStatus
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceInput
import com.wameed.vision.core.contracts.runtime.ServiceCapabilityType
import com.wameed.vision.core.contracts.runtime.ThermalSeverity
import com.wameed.vision.core.contracts.runtime.WorkloadProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class RuntimeFallbackAndProfilerTest {

    private fun buildDetectionManifest(
        modelId: String,
        engine: RuntimeEngineType,
        role: CandidateTrackRole,
        checksum: String,
    ): ModelManifest = ModelManifest(
        modelId = modelId,
        version = "1.0.0",
        serviceType = ServiceCapabilityType.OBJECT_DETECTION,
        sha256Checksum = checksum,
        format = "tflite",
        sourceProvenance = "local",
        licenseId = "Apache-2.0",
        commercialCleared = true,
        contractSchemaVersion = "1.0.0",
        inputWidth = 320,
        inputHeight = 320,
        colorOrder = "RGB",
        normalizationSpec = "0..1",
        coordinateFrame = CoordinateFrame.IMAGE_FRAME,
        preferredEngine = engine,
        supportedAccelerators = listOf(AcceleratorType.CPU),
        supportedAbis = listOf("arm64-v8a", "x86_64"),
        estimatedPeakRamMb = 100,
        promotionStatus = ModelPromotionStatus.BENCHMARKED,
        candidateRole = role,
    )

    private fun failingAdapter(clock: FakeClock, ids: DeterministicIdGenerator) =
        CpuReferenceRuntimeAdapter(clock, ids, RuntimeEngineType.LITERT) { _, _ ->
            AppResult.Failure(
                DomainError(
                    errorCode = "PRIMARY_OP_UNSUPPORTED",
                    category = ErrorCategory.RUNTIME_ERROR,
                    recoverable = true,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.FALLBACK,
                    source = "FakeLiteRt",
                    occurredAtMonotonicMs = clock.monotonicMillis(),
                    diagnosticMessage = "Unsupported op on primary",
                ),
            )
        }

    @Test
    fun `P2-INT-007 primary runtime failure falls back automatically to Fallback 1 CPU baseline`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val ids = DeterministicIdGenerator("fb")
        val verifier = Sha256ModelIntegrityVerifier(clock)
        val context = ApplicationProvider.getApplicationContext<Context>()

        val primaryBytes = "primary-litert-model".toByteArray()
        val fallbackBytes = "fallback-cpu-model".toByteArray()
        val primaryManifest = buildDetectionManifest(
            "det-primary", RuntimeEngineType.LITERT, CandidateTrackRole.PRIMARY,
            verifier.computeSha256Hex(primaryBytes),
        )
        val fallbackManifest = buildDetectionManifest(
            "det-fallback-cpu", RuntimeEngineType.CPU_REFERENCE, CandidateTrackRole.FALLBACK_1,
            verifier.computeSha256Hex(fallbackBytes),
        )

        val cpuFallback = CpuReferenceRuntimeAdapter(clock, ids, RuntimeEngineType.CPU_REFERENCE) { _, input ->
            AppResult.Success(input.features + ("fallback_score" to 0.91))
        }

        val orchestrator = ResilientServiceRuntimeOrchestrator(
            clock = clock,
            integrityVerifier = verifier,
            residencyManager = DefaultModelResidencyManager(clock),
            resourceProfiler = AndroidDeviceResourceProfiler(context, clock),
            enginesByType = mapOf(
                RuntimeEngineType.LITERT to failingAdapter(clock, ids),
                RuntimeEngineType.CPU_REFERENCE to cpuFallback,
            ),
        )

        val outcome = orchestrator.executeWithFallback(
            ServiceExecutionRequest(
                serviceType = ServiceCapabilityType.OBJECT_DETECTION,
                priorityClass = PriorityClass.SAFETY_CRITICAL,
                input = RuntimeInferenceInput(ids.nextOperationId(), features = mapOf("confidence" to 0.85)),
                candidates = listOf(
                    ServiceCandidateSpec(primaryManifest, { AppResult.Success(primaryBytes) }),
                    ServiceCandidateSpec(fallbackManifest, { AppResult.Success(fallbackBytes) }),
                ),
                supportedAbis = listOf("arm64-v8a", "x86_64"),
                expectedContractSchemaVersion = "1.0.0",
                currentMemory = MemorySnapshot(clock.monotonicMillis(), 420, 500, 60, 280, 30, false),
            ),
        )

        assertTrue(outcome is AppResult.Success)
        val result = (outcome as AppResult.Success).value
        assertEquals("det-fallback-cpu", result.modelId)
        assertEquals(RuntimeEngineType.CPU_REFERENCE, result.executedEngine)
        assertTrue(result.isDegradedFallback)
        assertEquals("FALLBACK_FROM_det-primary_PRIMARY_OP_UNSUPPORTED", result.fallbackReasonCode)
        assertEquals(0.91, result.scores["fallback_score"] ?: 0.0, 0.001)
    }

    @Test
    fun `P2-INT-014 thermal escalation throttles state downgrades profile and prevents thread oversubscription`() {
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        var simulatedThermal = ThermalSeverity.NOMINAL
        val backend = object : ResourceProbeBackend {
            override fun apiLevel(): Int = 33
            override fun supportedAbis(): List<String> = listOf("arm64-v8a")
            override fun cpuCoreCount(): Int = 8
            override fun totalAndAvailableRamMb(): Pair<Int, Int> = 4096 to 2200
            override fun memoryReadingsMb() = RawMemoryReadings(450, 560, 70, 310, 40)
            override fun thermalSeverity(): ThermalSeverity = simulatedThermal
            override fun batteryStatus(): Pair<Int, Boolean> = 80 to false
        }
        val activeEngines = setOf(
            RuntimeEngineType.LITERT,
            RuntimeEngineType.ONNX_RUNTIME,
            RuntimeEngineType.SHERPA_ONNX,
        )
        val profiler = AndroidDeviceResourceProfiler(
            clock = clock,
            probeBackend = backend,
            verifiedEngines = activeEngines,
        )

        val baseProfile = (profiler.probeDeviceCapabilities() as AppResult.Success).value
        assertFalse(baseProfile.npuDelegateVerified)
        val healthyMem = (profiler.captureMemorySnapshot() as AppResult.Success).value

        val nominalPlan = profiler.evaluateResourceAdaptation(baseProfile, healthyMem)
        assertEquals(SystemResourceState.NORMAL, nominalPlan.systemResourceState)
        assertEquals(WorkloadProfile.ENHANCED, nominalPlan.workloadProfile)
        assertTrue(nominalPlan.threadBudget.allocationsByEngine.values.sum() <= 7)

        simulatedThermal = ThermalSeverity.MODERATE
        val moderatePlan = profiler.evaluateResourceAdaptation(
            (profiler.probeDeviceCapabilities() as AppResult.Success).value,
            healthyMem,
        )
        assertEquals(SystemResourceState.CONSTRAINED, moderatePlan.systemResourceState)
        assertEquals(WorkloadProfile.BALANCED, moderatePlan.workloadProfile)
        assertTrue(moderatePlan.cadenceMultiplier < nominalPlan.cadenceMultiplier)

        simulatedThermal = ThermalSeverity.SEVERE
        val severePlan = profiler.evaluateResourceAdaptation(
            (profiler.probeDeviceCapabilities() as AppResult.Success).value,
            healthyMem,
        )
        assertEquals(SystemResourceState.CRITICAL, severePlan.systemResourceState)
        assertEquals(WorkloadProfile.ESSENTIAL, severePlan.workloadProfile)
        assertEquals(1, severePlan.threadBudget.totalThreadBudget)
        assertTrue(severePlan.threadBudget.allocationsByEngine.values.sum() <= 1)

        simulatedThermal = ThermalSeverity.EMERGENCY
        val emergencyPlan = profiler.evaluateResourceAdaptation(
            (profiler.probeDeviceCapabilities() as AppResult.Success).value,
            healthyMem,
        )
        assertEquals(SystemResourceState.RECOVERY, emergencyPlan.systemResourceState)
        assertEquals(WorkloadProfile.ESSENTIAL, emergencyPlan.workloadProfile)
        assertTrue(emergencyPlan.cadenceMultiplier < severePlan.cadenceMultiplier)
    }

    @Test
    fun `device profiler probes Android context safely on Robolectric without NPU assumption`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = FakeClock(initialMonotonicMs = 1_000L)
        val profiler = AndroidDeviceResourceProfiler(context, clock)

        val capResult = profiler.probeDeviceCapabilities()
        assertTrue(capResult is AppResult.Success)
        val profile = (capResult as AppResult.Success).value
        assertFalse(profile.npuDelegateVerified)
        assertTrue(profile.cpuCoreCount >= 1)

        val memResult = profiler.captureMemorySnapshot(isPeakSample = true)
        assertTrue(memResult is AppResult.Success)
        assertTrue((memResult as AppResult.Success).value.isPeakSample)
    }
}
