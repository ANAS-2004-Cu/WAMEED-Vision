package com.wameed.vision.adapters.airuntime

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.runtime.AcceleratorType
import com.wameed.vision.core.contracts.runtime.ModelManifest
import com.wameed.vision.core.contracts.runtime.ModelSessionHandle
import com.wameed.vision.core.contracts.runtime.RuntimeEngineType
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceInput
import com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput
import com.wameed.vision.core.contracts.runtime.ServiceRuntimeAdapter
import java.util.concurrent.ConcurrentHashMap

/**
 * Deterministic pure-Kotlin CPU baseline [ServiceRuntimeAdapter] (`ADR-006`).
 *
 * Isolates runtime invocation behind [ServiceRuntimeAdapter] so `WP-05`/`WP-06` can plug in
 * `LiteRT`, `ONNX Runtime`, and `sherpa-onnx` adapters without changing core contracts.
 */
class CpuReferenceRuntimeAdapter(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    override val engineType: RuntimeEngineType = RuntimeEngineType.CPU_REFERENCE,
    private val loadValidator: (ModelManifest, AcceleratorType) -> DomainError? = { _, _ -> null },
    private val inferenceHandler: (ModelSessionHandle, RuntimeInferenceInput) -> AppResult<Map<String, Double>> =
        { _, input -> AppResult.Success(input.features) },
) : ServiceRuntimeAdapter {

    private val activeSessions = ConcurrentHashMap<String, ModelSessionHandle>()

    override fun load(
        manifest: ModelManifest,
        priorityClass: PriorityClass,
        accelerator: AcceleratorType,
        threadBudget: Int,
    ): AppResult<ModelSessionHandle> {
        val nowMs = clock.monotonicMillis()
        val validationError = loadValidator(manifest, accelerator)
        return when {
            validationError != null -> AppResult.Failure(validationError)
            threadBudget <= 0 -> AppResult.Failure(
                runtimeError("INVALID_THREAD_BUDGET", "threadBudget must be > 0", nowMs),
            )
            else -> {
                val handle = ModelSessionHandle(
                    sessionToken = idGenerator.nextOperationId(),
                    modelId = manifest.modelId,
                    engineType = engineType,
                    accelerator = AcceleratorType.CPU,
                    priorityClass = priorityClass,
                    estimatedRamMb = manifest.estimatedPeakRamMb,
                    isClosed = false,
                )
                activeSessions[handle.sessionToken.value] = handle
                AppResult.Success(handle)
            }
        }
    }

    override fun execute(
        session: ModelSessionHandle,
        input: RuntimeInferenceInput,
    ): AppResult<RuntimeInferenceOutput> {
        val nowMs = clock.monotonicMillis()
        val current = activeSessions[session.sessionToken.value]
        return when {
            current == null || current.isClosed || session.isClosed -> AppResult.Failure(
                runtimeError("SESSION_CLOSED_OR_UNKNOWN", "Session '${session.modelId}' is closed", nowMs),
            )
            else -> when (val result = inferenceHandler(current, input)) {
                is AppResult.Success -> AppResult.Success(
                    RuntimeInferenceOutput(
                        operationId = input.operationId,
                        modelId = current.modelId,
                        executedEngine = engineType,
                        executedAccelerator = current.accelerator,
                        isDegradedFallback = false,
                        scores = result.value,
                    ),
                )
                is AppResult.Failure -> result
            }
        }
    }

    override fun unload(session: ModelSessionHandle): AppResult<Unit> {
        activeSessions.remove(session.sessionToken.value)
        return AppResult.Success(Unit)
    }

    private fun runtimeError(code: String, message: String, nowMs: Long): DomainError = DomainError(
        errorCode = code,
        category = ErrorCategory.RUNTIME_ERROR,
        recoverable = true,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.FALLBACK,
        source = "CpuReferenceRuntimeAdapter",
        occurredAtMonotonicMs = nowMs,
        diagnosticMessage = message,
    )
}
