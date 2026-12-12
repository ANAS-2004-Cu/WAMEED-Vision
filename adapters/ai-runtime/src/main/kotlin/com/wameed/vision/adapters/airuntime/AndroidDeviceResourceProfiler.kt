package com.wameed.vision.adapters.airuntime

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.SystemResourceState
import com.wameed.vision.core.contracts.runtime.DeviceCapabilityProfile
import com.wameed.vision.core.contracts.runtime.DeviceResourceProfiler
import com.wameed.vision.core.contracts.runtime.MemorySnapshot
import com.wameed.vision.core.contracts.runtime.ResourceAdaptationRecommendation
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.ThermalSeverity
import com.wameed.vision.core.contracts.runtime.ThreadBudgetPlan
import com.wameed.vision.core.contracts.runtime.WorkloadProfile

/**
 * Coordinates global native thread budgets across concurrent runtimes (`LiteRT`, `ONNX Runtime`,
 * `sherpa-onnx`, `CPU_REFERENCE`) so total active threads stay within `max(1, cpuCoreCount - 1)`.
 */
class NativeThreadBudgetCoordinator {
    fun allocate(
        cpuCoreCount: Int,
        activeEngines: Set<RuntimeEngineType>,
        resourceState: SystemResourceState,
    ): ThreadBudgetPlan {
        val baseMaxThreads = (cpuCoreCount - 1).coerceAtLeast(1)
        val totalBudget = when (resourceState) {
            SystemResourceState.NORMAL -> baseMaxThreads
            SystemResourceState.CONSTRAINED -> (baseMaxThreads / 2).coerceAtLeast(1)
            SystemResourceState.CRITICAL,
            SystemResourceState.RECOVERY, -> 1.coerceAtMost(baseMaxThreads)
        }
        if (activeEngines.isEmpty()) {
            return ThreadBudgetPlan(totalThreadBudget = totalBudget, allocationsByEngine = emptyMap())
        }

        val ordered = activeEngines.sortedBy { it.ordinal }
        val allocations = LinkedHashMap<RuntimeEngineType, Int>()
        var remaining = totalBudget
        for ((index, engine) in ordered.withIndex()) {
            val enginesLeft = ordered.size - index
            val share = when {
                remaining <= 0 -> 0
                enginesLeft == 1 -> remaining
                else -> (remaining / enginesLeft).coerceAtLeast(1)
            }
            allocations[engine] = share
            remaining -= share
        }
        return ThreadBudgetPlan(totalThreadBudget = totalBudget, allocationsByEngine = allocations)
    }
}

internal interface ResourceProbeBackend {
    fun apiLevel(): Int
    fun supportedAbis(): List<String>
    fun cpuCoreCount(): Int
    fun totalAndAvailableRamMb(): Pair<Int, Int>
    fun memoryReadingsMb(): RawMemoryReadings
    fun thermalSeverity(): ThermalSeverity
    fun batteryStatus(): Pair<Int, Boolean>
}

internal data class RawMemoryReadings(
    val pssMb: Int,
    val rssMb: Int,
    val javaHeapUsedMb: Int,
    val nativeHeapAllocatedMb: Int,
    val graphicsBuffersMb: Int,
)

internal class SystemResourceProbeBackend(
    context: Context,
) : ResourceProbeBackend {
    private val appContext = context.applicationContext

    override fun apiLevel(): Int = Build.VERSION.SDK_INT

    override fun supportedAbis(): List<String> = Build.SUPPORTED_ABIS.toList().ifEmpty { listOf("arm64-v8a") }

    override fun cpuCoreCount(): Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    override fun totalAndAvailableRamMb(): Pair<Int, Int> {
        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return 0 to 0
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)
        return (info.totalMem / BYTES_PER_MB).toInt() to (info.availMem / BYTES_PER_MB).toInt()
    }

    override fun memoryReadingsMb(): RawMemoryReadings {
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        val pssMb = (memInfo.totalPss / KB_PER_MB).coerceAtLeast(0)
        val javaHeapMb = ((Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / BYTES_PER_MB)
            .toInt()
            .coerceAtLeast(0)
        val nativeHeapMb = try {
            (Debug.getNativeHeapAllocatedSize() / BYTES_PER_MB).toInt().coerceAtLeast(0)
        } catch (_: NoSuchMethodError) {
            0
        }
        val graphicsKb = try {
            memInfo.getMemoryStat("summary.graphics")?.toIntOrNull() ?: 0
        } catch (_: NoSuchMethodError) {
            0
        }
        val graphicsMb = (graphicsKb / KB_PER_MB).coerceAtLeast(0)
        val rssMb = (pssMb + graphicsMb).coerceAtLeast(pssMb)
        return RawMemoryReadings(
            pssMb = pssMb,
            rssMb = rssMb,
            javaHeapUsedMb = javaHeapMb,
            nativeHeapAllocatedMb = nativeHeapMb,
            graphicsBuffersMb = graphicsMb,
        )
    }

    override fun thermalSeverity(): ThermalSeverity {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return when {
            powerManager == null -> ThermalSeverity.NOMINAL
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ->
                if (powerManager.isPowerSaveMode) ThermalSeverity.MODERATE else ThermalSeverity.NOMINAL
            else -> when (powerManager.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> ThermalSeverity.NOMINAL
                PowerManager.THERMAL_STATUS_LIGHT -> ThermalSeverity.LIGHT
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalSeverity.MODERATE
                PowerManager.THERMAL_STATUS_SEVERE -> ThermalSeverity.SEVERE
                PowerManager.THERMAL_STATUS_CRITICAL -> ThermalSeverity.CRITICAL
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN, -> ThermalSeverity.EMERGENCY
                else -> ThermalSeverity.NOMINAL
            }
        }
    }

    override fun batteryStatus(): Pair<Int, Boolean> {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isPowerSave = powerManager?.isPowerSaveMode == true
        val batteryIntent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, FULL_BATTERY) ?: FULL_BATTERY
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, FULL_BATTERY) ?: FULL_BATTERY
        val percent = if (scale > 0) ((level * FULL_BATTERY) / scale).coerceIn(0, FULL_BATTERY) else FULL_BATTERY
        return percent to isPowerSave
    }

    companion object {
        private const val KB_PER_MB = 1024
        private const val BYTES_PER_MB = 1024L * 1024L
        private const val FULL_BATTERY = 100
    }
}

/**
 * Android [DeviceResourceProfiler] enforcing `ADR-012` separate PSS/RSS/Java/Native/Graphics
 * memory reporting, CPU-first capability probing (`npuDelegateVerified = false` by default),
 * thermal-to-[SystemResourceState] mapping, and adaptive thread budgeting (`FR-064`).
 */
class AndroidDeviceResourceProfiler internal constructor(
    private val clock: Clock,
    private val probeBackend: ResourceProbeBackend,
    private val threadCoordinator: NativeThreadBudgetCoordinator = NativeThreadBudgetCoordinator(),
    private val verifiedEngines: Set<RuntimeEngineType> = setOf(RuntimeEngineType.CPU_REFERENCE),
) : DeviceResourceProfiler {

    constructor(context: Context, clock: Clock) : this(
        clock = clock,
        probeBackend = SystemResourceProbeBackend(context),
    )

    override fun probeDeviceCapabilities(): AppResult<DeviceCapabilityProfile> {
        val (totalRamMb, availRamMb) = probeBackend.totalAndAvailableRamMb()
        val (batteryPercent, isPowerSave) = probeBackend.batteryStatus()
        return AppResult.Success(
            DeviceCapabilityProfile(
                apiLevel = probeBackend.apiLevel(),
                supportedAbis = probeBackend.supportedAbis(),
                totalRamMb = totalRamMb,
                availableRamMb = availRamMb,
                cpuCoreCount = probeBackend.cpuCoreCount(),
                verifiedEngines = verifiedEngines,
                gpuDelegateVerified = false,
                npuDelegateVerified = false,
                thermalSeverity = probeBackend.thermalSeverity(),
                batteryPercent = batteryPercent,
                isPowerSaveMode = isPowerSave,
            ),
        )
    }

    override fun captureMemorySnapshot(isPeakSample: Boolean): AppResult<MemorySnapshot> {
        val readings = probeBackend.memoryReadingsMb()
        return AppResult.Success(
            MemorySnapshot(
                capturedAtMonotonicMs = clock.monotonicMillis(),
                processPssMb = readings.pssMb,
                processRssMb = readings.rssMb,
                javaHeapUsedMb = readings.javaHeapUsedMb,
                nativeHeapAllocatedMb = readings.nativeHeapAllocatedMb,
                graphicsBuffersMb = readings.graphicsBuffersMb,
                isPeakSample = isPeakSample,
            ),
        )
    }

    override fun mapThermalToResourceState(thermalSeverity: ThermalSeverity): SystemResourceState =
        when (thermalSeverity) {
            ThermalSeverity.NOMINAL, ThermalSeverity.LIGHT -> SystemResourceState.NORMAL
            ThermalSeverity.MODERATE -> SystemResourceState.CONSTRAINED
            ThermalSeverity.SEVERE, ThermalSeverity.CRITICAL -> SystemResourceState.CRITICAL
            ThermalSeverity.EMERGENCY -> SystemResourceState.RECOVERY
        }

    override fun evaluateResourceAdaptation(
        profile: DeviceCapabilityProfile,
        memory: MemorySnapshot,
    ): ResourceAdaptationRecommendation {
        val thermalState = mapThermalToResourceState(profile.thermalSeverity)
        val memoryState = evaluateMemoryState(memory)
        val powerState = if (profile.isPowerSaveMode || profile.batteryPercent <= LOW_BATTERY_PERCENT) {
            SystemResourceState.CONSTRAINED
        } else {
            SystemResourceState.NORMAL
        }
        val combinedState = listOf(thermalState, memoryState, powerState).maxBy { it.ordinal }
        val (workload, cadence) = selectWorkloadAndCadence(combinedState, profile.totalRamMb)
        val threadBudget = allocateThreadBudget(profile.cpuCoreCount, profile.verifiedEngines, combinedState)
        return ResourceAdaptationRecommendation(
            systemResourceState = combinedState,
            workloadProfile = workload,
            cadenceMultiplier = cadence,
            threadBudget = threadBudget,
        )
    }

    private fun evaluateMemoryState(memory: MemorySnapshot): SystemResourceState = when {
        !memory.isWithinHardCeiling() -> SystemResourceState.RECOVERY
        !memory.isWithinSafetyMarginCeiling() -> SystemResourceState.CRITICAL
        !memory.isWithinSteadyStateTarget() -> SystemResourceState.CONSTRAINED
        else -> SystemResourceState.NORMAL
    }

    private fun selectWorkloadAndCadence(
        state: SystemResourceState,
        totalRamMb: Int,
    ): Pair<WorkloadProfile, Double> = when (state) {
        SystemResourceState.NORMAL ->
            (if (totalRamMb >= ENHANCED_RAM_FLOOR_MB) WorkloadProfile.ENHANCED else WorkloadProfile.BALANCED) to
                CADENCE_NORMAL
        SystemResourceState.CONSTRAINED -> WorkloadProfile.BALANCED to CADENCE_CONSTRAINED
        SystemResourceState.CRITICAL -> WorkloadProfile.ESSENTIAL to CADENCE_CRITICAL
        SystemResourceState.RECOVERY -> WorkloadProfile.ESSENTIAL to CADENCE_RECOVERY
    }

    override fun allocateThreadBudget(
        cpuCoreCount: Int,
        activeEngines: Set<RuntimeEngineType>,
        resourceState: SystemResourceState,
    ): ThreadBudgetPlan = threadCoordinator.allocate(cpuCoreCount, activeEngines, resourceState)

    companion object {
        private const val LOW_BATTERY_PERCENT = 15
        private const val ENHANCED_RAM_FLOOR_MB = 4096
        private const val CADENCE_NORMAL = 1.0
        private const val CADENCE_CONSTRAINED = 0.6
        private const val CADENCE_CRITICAL = 0.35
        private const val CADENCE_RECOVERY = 0.25
    }
}
