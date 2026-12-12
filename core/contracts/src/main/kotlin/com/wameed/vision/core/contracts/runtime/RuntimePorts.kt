package com.wameed.vision.core.contracts.runtime

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SystemResourceState
import com.wameed.vision.core.contracts.LeaseToken
import com.wameed.vision.core.contracts.NativeWorkToken
import com.wameed.vision.core.contracts.OutboundPort
import com.wameed.vision.core.contracts.Port
import java.io.InputStream

/**
 * Proof that a local model artifact passed SHA-256, ABI, and contract compatibility checks (`P3-OD-13`).
 */
data class VerifiedModelArtifact(
    val manifest: ModelManifest,
    val computedSha256Hex: String,
    val verifiedSizeBytes: Long,
    val verifiedAtMonotonicMs: Long,
)

/**
 * Verifies model artifact integrity, ABI compatibility, and schema compatibility before loading (`P3-OD-13`).
 */
interface ModelIntegrityVerifier : Port {
    fun computeSha256Hex(bytes: ByteArray): String

    fun verifyBytes(
        manifest: ModelManifest,
        artifactBytes: ByteArray,
        supportedAbis: List<String>,
        expectedContractSchemaVersion: String,
    ): AppResult<VerifiedModelArtifact>

    fun verifyStream(
        manifest: ModelManifest,
        streamProvider: () -> InputStream,
        supportedAbis: List<String>,
        expectedContractSchemaVersion: String,
    ): AppResult<VerifiedModelArtifact>
}

/**
 * Opaque session handle for a loaded model instance; leaks zero native pointers or runtime types.
 */
data class ModelSessionHandle(
    val sessionToken: OperationId,
    val modelId: String,
    val engineType: RuntimeEngineType,
    val accelerator: AcceleratorType,
    val priorityClass: PriorityClass,
    val estimatedRamMb: Int,
    val isClosed: Boolean = false,
)

/**
 * Input descriptor passed to [ServiceRuntimeAdapter.execute].
 */
data class RuntimeInferenceInput(
    val operationId: OperationId,
    val bufferId: BufferId? = null,
    val leaseToken: LeaseToken? = null,
    val nativeWorkToken: NativeWorkToken? = null,
    val features: Map<String, Double> = emptyMap(),
)

/**
 * Output descriptor returned by [ServiceRuntimeAdapter.execute] preserving fallback/degradation provenance.
 */
data class RuntimeInferenceOutput(
    val operationId: OperationId,
    val modelId: String,
    val executedEngine: RuntimeEngineType,
    val executedAccelerator: AcceleratorType,
    val isDegradedFallback: Boolean,
    val fallbackReasonCode: String? = null,
    val scores: Map<String, Double> = emptyMap(),
)

/**
 * Replaceable ML engine execution boundary implemented by `:adapters:ai-runtime` (`ADR-005`).
 */
interface ServiceRuntimeAdapter : OutboundPort {
    val engineType: RuntimeEngineType

    fun load(
        manifest: ModelManifest,
        priorityClass: PriorityClass,
        accelerator: AcceleratorType,
        threadBudget: Int,
    ): AppResult<ModelSessionHandle>

    fun execute(
        session: ModelSessionHandle,
        input: RuntimeInferenceInput,
    ): AppResult<RuntimeInferenceOutput>

    fun unload(session: ModelSessionHandle): AppResult<Unit>
}

/**
 * Manages lazy model loading, `800 MB + 200 MB` / `1024 MB` RAM bounds, and priority-aware eviction
 * that NEVER evicts active `SAFETY_CRITICAL` models (`P2-INT-008`, `AT-08`, `AT-14`).
 */
interface ModelResidencyManager : Port {
    fun residentSessions(): List<ModelSessionHandle>

    fun residentEstimatedRamMb(): Int

    fun acquireOrLoad(
        manifest: ModelManifest,
        priorityClass: PriorityClass,
        currentMemory: MemorySnapshot,
        loader: () -> AppResult<ModelSessionHandle>,
    ): AppResult<ModelSessionHandle>

    fun pinForNativeWork(sessionToken: OperationId, workToken: NativeWorkToken): AppResult<Unit>

    fun releaseNativeWorkPin(sessionToken: OperationId, workId: OperationId): AppResult<Unit>

    fun evictNonSafetyToFree(requiredFreeMb: Int): List<ModelSessionHandle>

    fun unload(sessionToken: OperationId): AppResult<Unit>
}

/**
 * Probes device hardware, memory (`ADR-012`), and thermal status to guide adaptive runtime scheduling.
 */
interface DeviceResourceProfiler : Port {
    fun probeDeviceCapabilities(): AppResult<DeviceCapabilityProfile>

    fun captureMemorySnapshot(isPeakSample: Boolean = false): AppResult<MemorySnapshot>

    fun mapThermalToResourceState(thermalSeverity: ThermalSeverity): SystemResourceState

    fun evaluateResourceAdaptation(
        profile: DeviceCapabilityProfile,
        memory: MemorySnapshot,
    ): ResourceAdaptationRecommendation

    fun allocateThreadBudget(
        cpuCoreCount: Int,
        activeEngines: Set<RuntimeEngineType>,
        resourceState: SystemResourceState,
    ): ThreadBudgetPlan
}
