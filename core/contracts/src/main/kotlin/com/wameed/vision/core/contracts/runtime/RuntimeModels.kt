package com.wameed.vision.core.contracts.runtime

import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SystemResourceState
import com.wameed.vision.core.contracts.CoordinateFrame

/**
 * Supported on-device ML runtime engine types (`Phase 3`, Sec. 5).
 */
enum class RuntimeEngineType {
    LITERT,
    ONNX_RUNTIME,
    SHERPA_ONNX,
    CPU_REFERENCE,
}

/**
 * Execution accelerator options; [CPU] is the mandatory baseline (`ADR-006`).
 */
enum class AcceleratorType {
    CPU,
    GPU_DELEGATE,
    NPU_DELEGATE,
}

/**
 * Logical AI capability service identifiers (`Phase 3`, Sec. 5).
 */
enum class ServiceCapabilityType {
    OBJECT_DETECTION,
    INSTANCE_SEGMENTATION,
    SEMANTIC_SEGMENTATION,
    DEPTH_ESTIMATION,
    IMAGE_EMBEDDING,
    OCR,
    ASR,
    VAD,
    TTS,
    FACE_EMBEDDING,
    PLACE_DESCRIPTOR,
}

/**
 * Governance lifecycle promotion stage of a model artifact (`docs/model-registry/README.md`).
 */
enum class ModelPromotionStatus {
    CANDIDATE,
    BENCHMARKED,
    DEVICE_VALIDATED,
    APPROVED_FOR_PRODUCT_USE,
    RELEASE_CLEARED,
}

/**
 * Candidate slot role per service (`ADR-008`: Primary + Fallback 1 + Fallback 2).
 */
enum class CandidateTrackRole {
    PRIMARY,
    FALLBACK_1,
    FALLBACK_2,
}

/**
 * Pinned on-device model manifest (`Architecture v1.2` Sec. 12.3, `Phase 3` Sec. 5).
 */
data class ModelManifest(
    val modelId: String,
    val version: String,
    val serviceType: ServiceCapabilityType,
    val sha256Checksum: String,
    val format: String,
    val sourceProvenance: String,
    val licenseId: String,
    val commercialCleared: Boolean,
    val contractSchemaVersion: String,
    val inputWidth: Int,
    val inputHeight: Int,
    val colorOrder: String,
    val normalizationSpec: String,
    val coordinateFrame: CoordinateFrame,
    val preferredEngine: RuntimeEngineType,
    val supportedAccelerators: List<AcceleratorType>,
    val supportedAbis: List<String>,
    val estimatedPeakRamMb: Int,
    val promotionStatus: ModelPromotionStatus,
    val candidateRole: CandidateTrackRole = CandidateTrackRole.PRIMARY,
) {
    init {
        require(modelId.isNotBlank()) { "modelId must not be blank" }
        require(version.isNotBlank()) { "version must not be blank" }
        require(sha256Checksum.isNotBlank()) { "sha256Checksum must not be blank" }
        require(contractSchemaVersion.isNotBlank()) { "contractSchemaVersion must not be blank" }
        require(inputWidth >= 0 && inputHeight >= 0) { "Model input dimensions must be non-negative" }
        require(estimatedPeakRamMb > 0) { "estimatedPeakRamMb must be > 0" }
        require(supportedAccelerators.isNotEmpty()) { "supportedAccelerators must not be empty" }
        require(supportedAbis.isNotEmpty()) { "supportedAbis must not be empty" }
    }
}

/**
 * Device-adapted workload tier (`Architecture v1.2`, Sec. 15).
 */
enum class WorkloadProfile {
    ESSENTIAL,
    BALANCED,
    ENHANCED,
}

/**
 * Thermal throttling severity mapped onto [SystemResourceState].
 */
enum class ThermalSeverity {
    NOMINAL,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL,
    EMERGENCY,
}

/**
 * Point-in-time memory telemetry enforcing `ADR-012` separate reporting and no-double-counting.
 *
 * [processPssMb] is evaluated independently against the 800 MB steady-state target,
 * 1000 MB (`800 + 200 MB`) operational safety margin ceiling, and 1024 MB (`1 GB`) hard ceiling.
 * Overlapping [processRssMb] and [javaHeapUsedMb] are NEVER summed onto [processPssMb].
 */
data class MemorySnapshot(
    val capturedAtMonotonicMs: Long,
    val processPssMb: Int,
    val processRssMb: Int,
    val javaHeapUsedMb: Int,
    val nativeHeapAllocatedMb: Int,
    val graphicsBuffersMb: Int,
    val isPeakSample: Boolean,
) {
    init {
        require(processPssMb >= 0) { "processPssMb must be non-negative" }
        require(processRssMb >= 0) { "processRssMb must be non-negative" }
        require(javaHeapUsedMb >= 0) { "javaHeapUsedMb must be non-negative" }
        require(nativeHeapAllocatedMb >= 0) { "nativeHeapAllocatedMb must be non-negative" }
        require(graphicsBuffersMb >= 0) { "graphicsBuffersMb must be non-negative" }
    }

    fun isWithinSteadyStateTarget(): Boolean = processPssMb <= STEADY_STATE_TARGET_MB

    fun isWithinSafetyMarginCeiling(): Boolean = processPssMb <= OPERATIONAL_MARGIN_CEILING_MB

    fun isWithinHardCeiling(): Boolean = processPssMb <= HARD_RAM_CEILING_MB

    fun canFitProjectedAllocation(
        additionalMb: Int,
        useHardCeiling: Boolean = false,
    ): Boolean {
        val ceiling = if (useHardCeiling) HARD_RAM_CEILING_MB else OPERATIONAL_MARGIN_CEILING_MB
        return processPssMb + additionalMb <= ceiling
    }

    companion object {
        const val STEADY_STATE_TARGET_MB = 800
        const val SAFETY_MARGIN_MB = 200
        const val OPERATIONAL_MARGIN_CEILING_MB = STEADY_STATE_TARGET_MB + SAFETY_MARGIN_MB
        const val HARD_RAM_CEILING_MB = 1024
    }
}

/**
 * Hardware, memory, engine, thermal, and battery capability profile (`Architecture v1.2`, Sec. 15).
 *
 * [npuDelegateVerified] defaults to `false` unless empirically verified per model (`ADR-006`, Galaxy A23).
 */
data class DeviceCapabilityProfile(
    val apiLevel: Int,
    val supportedAbis: List<String>,
    val totalRamMb: Int,
    val availableRamMb: Int,
    val cpuCoreCount: Int,
    val verifiedEngines: Set<RuntimeEngineType>,
    val gpuDelegateVerified: Boolean,
    val npuDelegateVerified: Boolean = false,
    val thermalSeverity: ThermalSeverity,
    val batteryPercent: Int,
    val isPowerSaveMode: Boolean,
) {
    init {
        require(cpuCoreCount > 0) { "cpuCoreCount must be positive" }
        require(totalRamMb >= 0 && availableRamMb >= 0) { "RAM metrics must be non-negative" }
    }
}

/**
 * Global native thread allocation plan preventing oversubscription across concurrent runtimes.
 */
data class ThreadBudgetPlan(
    val totalThreadBudget: Int,
    val allocationsByEngine: Map<RuntimeEngineType, Int>,
) {
    init {
        require(totalThreadBudget > 0) { "totalThreadBudget must be > 0" }
        require(allocationsByEngine.values.sum() <= totalThreadBudget) {
            "Engine thread allocations (${allocationsByEngine.values.sum()}) exceed totalBudget ($totalThreadBudget)"
        }
    }
}

/**
 * Resource adaptation directive produced by [DeviceResourceProfiler].
 */
data class ResourceAdaptationRecommendation(
    val systemResourceState: SystemResourceState,
    val workloadProfile: WorkloadProfile,
    val cadenceMultiplier: Double,
    val threadBudget: ThreadBudgetPlan,
)

/** Re-export of [PriorityClass] for callers importing runtime contracts. */
typealias RuntimePriorityClass = PriorityClass
typealias RuntimeResourceState = SystemResourceState
