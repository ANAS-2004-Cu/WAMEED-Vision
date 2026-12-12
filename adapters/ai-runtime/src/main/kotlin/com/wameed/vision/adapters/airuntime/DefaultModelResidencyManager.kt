package com.wameed.vision.adapters.airuntime

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.NativeWorkToken
import com.wameed.vision.core.contracts.runtime.MemorySnapshot
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelResidencyManager
import com.wameed.vision.core.contracts.runtime.ModelSessionHandle
import java.util.LinkedHashMap

/**
 * Thread-safe priority-aware [ModelResidencyManager] enforcing lazy loading (zero models at startup),
 * `ADR-012` memory ceilings (`800 MB + 200 MB` safety margin / `1024 MB` hard stop),
 * `NativeWorkToken` pins (`ADR-011`), and strict protection of active `SAFETY_CRITICAL` models (`P2-INT-008`).
 */
class DefaultModelResidencyManager(
    private val clock: Clock,
    private val onSessionEvicted: (ModelSessionHandle) -> Unit = {},
) : ModelResidencyManager {

    private class ResidentEntry(
        var handle: ModelSessionHandle,
        var lastUsedAtMonotonicMs: Long,
    ) {
        val activePins: MutableSet<OperationId> = LinkedHashSet()
    }

    private val lock = Any()
    private val resident = LinkedHashMap<OperationId, ResidentEntry>()

    override fun residentSessions(): List<ModelSessionHandle> = synchronized(lock) {
        resident.values.map { it.handle }.filter { !it.isClosed }
    }

    override fun residentEstimatedRamMb(): Int = synchronized(lock) {
        resident.values.filter { !it.handle.isClosed }.sumOf { it.handle.estimatedRamMb }
    }

    override fun acquireOrLoad(
        manifest: ModelManifest,
        priorityClass: PriorityClass,
        currentMemory: MemorySnapshot,
        loader: () -> AppResult<ModelSessionHandle>,
    ): AppResult<ModelSessionHandle> {
        val nowMs = clock.monotonicMillis()
        synchronized(lock) {
            val existing = resident.values.firstOrNull {
                !it.handle.isClosed && it.handle.modelId == manifest.modelId
            }
            if (existing != null) {
                existing.lastUsedAtMonotonicMs = nowMs
                return AppResult.Success(existing.handle)
            }

            val useHardCeiling = priorityClass == PriorityClass.SAFETY_CRITICAL
            val ceilingMb = if (useHardCeiling) {
                MemorySnapshot.HARD_RAM_CEILING_MB
            } else {
                MemorySnapshot.OPERATIONAL_MARGIN_CEILING_MB
            }
            val projectedPss = currentMemory.processPssMb + manifest.estimatedPeakRamMb
            var freedMb = 0
            if (projectedPss > ceilingMb) {
                val evicted = evictNonSafetyInternal(projectedPss - ceilingMb)
                freedMb = evicted.sumOf { it.estimatedRamMb }
            }

            val effectiveProjected = (currentMemory.processPssMb - freedMb).coerceAtLeast(0) +
                manifest.estimatedPeakRamMb
            return when {
                effectiveProjected > ceilingMb -> AppResult.Failure(
                    residencyError(
                        code = "RAM_CEILING_EXCEEDED",
                        message = "Projected PSS ${effectiveProjected}MB exceeds ${ceilingMb}MB ceiling " +
                            "for '${manifest.modelId}' ($priorityClass)",
                        nowMs = nowMs,
                    ),
                )
                else -> loadAndTrack(loader, nowMs)
            }
        }
    }

    override fun pinForNativeWork(sessionToken: OperationId, workToken: NativeWorkToken): AppResult<Unit> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val entry = resident[sessionToken]
            when {
                entry == null || entry.handle.isClosed -> AppResult.Failure(
                    residencyError("MODEL_SESSION_NOT_RESIDENT", "Session '$sessionToken' is not active", nowMs),
                )
                else -> {
                    entry.activePins.add(workToken.workId)
                    entry.lastUsedAtMonotonicMs = nowMs
                    AppResult.Success(Unit)
                }
            }
        }
    }

    override fun releaseNativeWorkPin(sessionToken: OperationId, workId: OperationId): AppResult<Unit> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val entry = resident[sessionToken]
            if (entry == null) {
                AppResult.Failure(
                    residencyError("MODEL_SESSION_NOT_RESIDENT", "Session '$sessionToken' unknown", nowMs),
                )
            } else {
                entry.activePins.remove(workId)
                AppResult.Success(Unit)
            }
        }
    }

    override fun evictNonSafetyToFree(requiredFreeMb: Int): List<ModelSessionHandle> =
        synchronized(lock) { evictNonSafetyInternal(requiredFreeMb) }

    override fun unload(sessionToken: OperationId): AppResult<Unit> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val entry = resident[sessionToken]
            when {
                entry == null -> AppResult.Failure(
                    residencyError("MODEL_SESSION_NOT_FOUND", "Session '$sessionToken' not found", nowMs),
                )
                entry.activePins.isNotEmpty() -> AppResult.Failure(
                    residencyError(
                        "MODEL_SESSION_PINNED_BY_NATIVE_WORK",
                        "Cannot unload '${entry.handle.modelId}' while ${entry.activePins.size} native pins active",
                        nowMs,
                    ),
                )
                else -> {
                    resident.remove(sessionToken)
                    val closed = entry.handle.copy(isClosed = true)
                    onSessionEvicted(closed)
                    AppResult.Success(Unit)
                }
            }
        }
    }

    private fun loadAndTrack(
        loader: () -> AppResult<ModelSessionHandle>,
        nowMs: Long,
    ): AppResult<ModelSessionHandle> = when (val loaded = loader()) {
        is AppResult.Success -> {
            resident[loaded.value.sessionToken] = ResidentEntry(loaded.value, nowMs)
            loaded
        }
        is AppResult.Failure -> loaded
    }

    private fun evictNonSafetyInternal(requiredFreeMb: Int): List<ModelSessionHandle> {
        if (requiredFreeMb <= 0) return emptyList()
        val candidates = resident.values
            .filter {
                !it.handle.isClosed &&
                    it.handle.priorityClass != PriorityClass.SAFETY_CRITICAL &&
                    it.activePins.isEmpty()
            }
            .sortedWith(
                compareByDescending<ResidentEntry> { it.handle.priorityClass.ordinal }
                    .thenBy { it.lastUsedAtMonotonicMs },
            )

        val evicted = mutableListOf<ModelSessionHandle>()
        var freed = 0
        for (entry in candidates) {
            if (freed >= requiredFreeMb) break
            resident.remove(entry.handle.sessionToken)
            val closed = entry.handle.copy(isClosed = true)
            onSessionEvicted(closed)
            evicted.add(closed)
            freed += closed.estimatedRamMb
        }
        return evicted
    }

    private fun residencyError(code: String, message: String, nowMs: Long): DomainError = DomainError(
        errorCode = code,
        category = ErrorCategory.RESOURCE_ERROR,
        recoverable = true,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.DEGRADE,
        source = "DefaultModelResidencyManager",
        occurredAtMonotonicMs = nowMs,
        diagnosticMessage = message,
    )
}
