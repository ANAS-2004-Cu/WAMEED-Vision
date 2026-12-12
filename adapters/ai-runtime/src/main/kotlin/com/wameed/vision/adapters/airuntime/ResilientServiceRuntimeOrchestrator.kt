package com.wameed.vision.adapters.airuntime

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.CandidateTrackRole
import com.wameed.vision.core.contracts.runtime.DeviceResourceProfiler
import com.wameed.vision.core.contracts.runtime.MemorySnapshot
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelResidencyManager
import com.wameed.vision.core.contracts.runtime.ModelSessionHandle
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceInput
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.contracts.runtime.ServiceCapabilityType
import com.wameed.vision.core.contracts.runtime.ServiceRuntimeAdapter

/**
 * Candidate model & artifact supplier for a service's `Primary -> Fallback 1 -> Fallback 2` chain (`ADR-008`).
 */
data class ServiceCandidateSpec(
    val manifest: ModelManifest,
    val artifactBytesProvider: () -> AppResult<ByteArray>,
    val adapterOverride: ServiceRuntimeAdapter? = null,
)

/**
 * Request dispatched to [ResilientServiceRuntimeOrchestrator.executeWithFallback].
 */
data class ServiceExecutionRequest(
    val serviceType: ServiceCapabilityType,
    val priorityClass: PriorityClass,
    val input: RuntimeInferenceInput,
    val candidates: List<ServiceCandidateSpec>,
    val supportedAbis: List<String>,
    val expectedContractSchemaVersion: String,
    val currentMemory: MemorySnapshot,
)

/**
 * Coordinates CPU-first candidate verification, residency admission, and automatic
 * `Primary -> Fallback 1 -> Fallback 2 -> CPU_REFERENCE` fallback (`ADR-006`, `ADR-008`, `P2-INT-007`).
 *
 * Operates 100% offline using local pinned manifests and artifacts (`FR-060`, `P2-INT-013`).
 */
class ResilientServiceRuntimeOrchestrator(
    private val clock: Clock,
    private val integrityVerifier: Sha256ModelIntegrityVerifier,
    private val residencyManager: ModelResidencyManager,
    private val resourceProfiler: DeviceResourceProfiler,
    private val enginesByType: Map<RuntimeEngineType, ServiceRuntimeAdapter>,
) {

    fun executeWithFallback(request: ServiceExecutionRequest): AppResult<RuntimeInferenceOutput> {
        val nowMs = clock.monotonicMillis()
        val orderedCandidates = request.candidates
            .filter { it.manifest.serviceType == request.serviceType }
            .sortedBy { it.manifest.candidateRole.ordinal }

        return if (orderedCandidates.isEmpty()) {
            AppResult.Failure(
                orchestratorError("NO_CANDIDATES_FOR_SERVICE", "No candidates for ${request.serviceType}", nowMs),
            )
        } else {
            runCandidateChain(orderedCandidates, request, computeThreadAllocations(request.currentMemory), nowMs)
        }
    }

    private fun runCandidateChain(
        orderedCandidates: List<ServiceCandidateSpec>,
        request: ServiceExecutionRequest,
        threadAllocations: Map<RuntimeEngineType, Int>,
        nowMs: Long,
    ): AppResult<RuntimeInferenceOutput> {
        val failures = mutableListOf<Pair<String, DomainError>>()
        for (candidate in orderedCandidates) {
            val attempt = tryCandidate(candidate, request, threadAllocations)
            if (attempt is AppResult.Success) {
                val primaryFailure = failures.firstOrNull()
                val degraded = candidate.manifest.candidateRole != CandidateTrackRole.PRIMARY || primaryFailure != null
                val reason = primaryFailure?.let { (modelId, err) -> "FALLBACK_FROM_${modelId}_${err.errorCode}" }
                return AppResult.Success(
                    attempt.value.copy(
                        isDegradedFallback = degraded || attempt.value.isDegradedFallback,
                        fallbackReasonCode = reason ?: attempt.value.fallbackReasonCode,
                    ),
                )
            }
            failures.add(candidate.manifest.modelId to (attempt as AppResult.Failure).error)
        }
        val summary = failures.joinToString("; ") { (id, err) -> "$id=${err.errorCode}" }
        return AppResult.Failure(
            orchestratorError("ALL_SERVICE_CANDIDATES_FAILED", "Candidates failed: $summary", nowMs),
        )
    }

    private fun computeThreadAllocations(currentMemory: MemorySnapshot): Map<RuntimeEngineType, Int> {
        val profile = (resourceProfiler.probeDeviceCapabilities() as? AppResult.Success)?.value ?: return emptyMap()
        val state = resourceProfiler.evaluateResourceAdaptation(profile, currentMemory).systemResourceState
        return resourceProfiler.allocateThreadBudget(
            profile.cpuCoreCount,
            enginesByType.keys,
            state,
        ).allocationsByEngine
    }

    private fun tryCandidate(
        candidate: ServiceCandidateSpec,
        request: ServiceExecutionRequest,
        threadAllocations: Map<RuntimeEngineType, Int>,
    ): AppResult<RuntimeInferenceOutput> {
        val bytesResult = candidate.artifactBytesProvider()
        val verifiedResult = if (bytesResult is AppResult.Success) {
            integrityVerifier.verifyBytes(
                manifest = candidate.manifest,
                artifactBytes = bytesResult.value,
                supportedAbis = request.supportedAbis,
                expectedContractSchemaVersion = request.expectedContractSchemaVersion,
            )
        } else {
            null
        }
        val adapter = resolveAdapter(candidate)
        return when {
            bytesResult is AppResult.Failure -> bytesResult
            verifiedResult is AppResult.Failure -> verifiedResult
            adapter == null -> AppResult.Failure(
                orchestratorError(
                    "RUNTIME_ENGINE_UNAVAILABLE",
                    "No adapter for ${candidate.manifest.preferredEngine}",
                    clock.monotonicMillis(),
                ),
            )
            else -> loadAndExecute(
                candidate = candidate,
                adapter = adapter,
                request = request,
                threadBudget = (threadAllocations[adapter.engineType] ?: 1).coerceAtLeast(1),
            )
        }
    }

    private fun loadAndExecute(
        candidate: ServiceCandidateSpec,
        adapter: ServiceRuntimeAdapter,
        request: ServiceExecutionRequest,
        threadBudget: Int,
    ): AppResult<RuntimeInferenceOutput> {
        val sessionResult = residencyManager.acquireOrLoad(
            manifest = candidate.manifest,
            priorityClass = request.priorityClass,
            currentMemory = request.currentMemory,
            loader = { adapter.load(candidate.manifest, request.priorityClass, AcceleratorType.CPU, threadBudget) },
        )
        return when (sessionResult) {
            is AppResult.Failure -> sessionResult
            is AppResult.Success -> executeAndCleanupOnFailure(adapter, sessionResult.value, request.input)
        }
    }

    private fun executeAndCleanupOnFailure(
        adapter: ServiceRuntimeAdapter,
        session: ModelSessionHandle,
        input: RuntimeInferenceInput,
    ): AppResult<RuntimeInferenceOutput> {
        val execResult = adapter.execute(session, input)
        if (execResult is AppResult.Failure) {
            residencyManager.unload(session.sessionToken)
            adapter.unload(session)
        }
        return execResult
    }

    private fun resolveAdapter(candidate: ServiceCandidateSpec): ServiceRuntimeAdapter? =
        candidate.adapterOverride
            ?: enginesByType[candidate.manifest.preferredEngine]
            ?: enginesByType[RuntimeEngineType.CPU_REFERENCE]

    private fun orchestratorError(code: String, message: String, nowMs: Long): DomainError = DomainError(
        errorCode = code,
        category = ErrorCategory.RUNTIME_ERROR,
        recoverable = false,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.DEGRADE,
        source = "ResilientServiceRuntimeOrchestrator",
        occurredAtMonotonicMs = nowMs,
        diagnosticMessage = message,
    )
}
