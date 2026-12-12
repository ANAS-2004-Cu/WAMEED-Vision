package com.wameed.vision.features.agent

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.EvidenceValidityNormalizer
import com.wameed.vision.core.contracts.IdempotencyStore
import com.wameed.vision.core.contracts.agent.AgentToolCapability
import com.wameed.vision.core.contracts.agent.AgentToolHandler
import com.wameed.vision.core.contracts.agent.AgentToolSpec
import com.wameed.vision.core.contracts.agent.ToolExecutionAudit
import com.wameed.vision.core.contracts.agent.ToolInputTrustSource
import com.wameed.vision.core.contracts.agent.ToolInvocationOutput
import com.wameed.vision.core.contracts.agent.ToolInvocationRequest
import com.wameed.vision.core.contracts.persistence.ConsentRegistryPort
import com.wameed.vision.core.coordination.AdmissionDecision
import com.wameed.vision.core.coordination.CoordinatedTaskDescriptor
import com.wameed.vision.core.coordination.ResourceScheduler
import com.wameed.vision.core.coordination.SystemResourceState
import com.wameed.vision.core.coordination.TaskCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Component 4: Allowlisted least-privilege ToolRegistry (`ADR-013`).
 */
class InMemoryAgentToolRegistry {
    private val handlersById = ConcurrentHashMap<String, AgentToolHandler>()
    private val handlersByCapability = ConcurrentHashMap<AgentToolCapability, AgentToolHandler>()

    fun register(handler: AgentToolHandler) {
        handlersById[handler.spec.toolId] = handler
        handlersByCapability[handler.spec.capability] = handler
    }

    fun findById(toolId: String): AgentToolSpec? = handlersById[toolId]?.spec

    fun findByCapability(capability: AgentToolCapability): AgentToolSpec? =
        handlersByCapability[capability]?.spec

    fun handlerFor(toolId: String): AgentToolHandler? = handlersById[toolId]

    fun allowlistedIds(): Set<String> = handlersById.values
        .filter { it.spec.allowlistedForAutonomousPlan }
        .mapTo(HashSet()) { it.spec.toolId }
}

/**
 * Component 5: Least-privilege PermissionGate enforcing trust source, consent, idempotency,
 * and resource scheduling pressure (`ADR-013`, `FR-050`, `FR-051`).
 */
class LeastPrivilegePermissionGate(
    private val clock: Clock,
    private val consentRegistry: ConsentRegistryPort,
    private val resourceScheduler: ResourceScheduler,
) {

    fun authorize(
        spec: AgentToolSpec,
        request: ToolInvocationRequest,
    ): AppResult<Unit> {
        val rejection = checkTrustAndAllowlist(spec, request)
            ?: checkConsentAndIdempotency(spec, request)
            ?: checkSchedulerAdmission(spec, request)
        return if (rejection != null) AppResult.Failure(rejection) else AppResult.Success(Unit)
    }

    private fun checkTrustAndAllowlist(
        spec: AgentToolSpec,
        request: ToolInvocationRequest,
    ): DomainError? = when {
        request.trustSource == ToolInputTrustSource.UNTRUSTED_OCR_TEXT ||
            request.trustSource == ToolInputTrustSource.UNTRUSTED_EXTERNAL_TEXT -> permissionError(
            "UNTRUSTED_TOOL_INVOCATION_BLOCKED",
            "Blocked invocation of '${spec.toolId}' from ${request.trustSource}",
            ErrorCategory.PERMISSION_ERROR,
        )
        !spec.allowlistedForAutonomousPlan -> permissionError(
            "TOOL_NOT_ALLOWLISTED",
            "Tool '${spec.toolId}' is not allowlisted",
            ErrorCategory.PERMISSION_ERROR,
        )
        else -> null
    }

    private fun checkConsentAndIdempotency(
        spec: AgentToolSpec,
        request: ToolInvocationRequest,
    ): DomainError? {
        val scope = spec.requiredConsentScope
        if (scope != null) {
            val subjectId = request.arguments["subjectId"]
                ?: request.arguments["personId"]
                ?: request.arguments["objectId"]
                ?: GLOBAL_CONSENT_SUBJECT
            val granted = consentRegistry.isConsentActive(request.profileId, subjectId, scope) ||
                consentRegistry.isConsentActive(request.profileId, GLOBAL_CONSENT_SUBJECT, scope)
            if (!granted) {
                return permissionError(
                    "CONSENT_REQUIRED_${scope.name}",
                    "Active consent '${scope.name}' required for tool '${spec.toolId}'",
                    ErrorCategory.PERMISSION_ERROR,
                )
            }
        }
        return if (spec.requiresIdempotencyKey && request.idempotencyKey == null) {
            permissionError(
                "IDEMPOTENCY_KEY_REQUIRED",
                "Mutating tool '${spec.toolId}' requires an IdempotencyKey",
                ErrorCategory.INPUT_ERROR,
            )
        } else {
            null
        }
    }

    private fun checkSchedulerAdmission(
        spec: AgentToolSpec,
        request: ToolInvocationRequest,
    ): DomainError? {
        val resourceState = resourceScheduler.currentResourceState()
        if (resourceState == SystemResourceState.CRITICAL &&
            spec.capability != AgentToolCapability.READ_SPATIAL_SAFETY_STATUS &&
            spec.priorityClass != PriorityClass.SAFETY_CRITICAL
        ) {
            return permissionError(
                "SHED_UNDER_CRITICAL_PRESSURE",
                "Throttled tool '${spec.toolId}' under CRITICAL resource pressure",
                ErrorCategory.RESOURCE_ERROR,
            )
        }
        val admission = resourceScheduler.evaluateAdmission(
            CoordinatedTaskDescriptor(
                taskId = request.taskId,
                sessionId = request.sessionId,
                priority = spec.priorityClass,
                createdAtMonotonicMs = request.requestedAtMonotonicMs,
            ),
            clock.monotonicMillis(),
        )
        return (admission as? AdmissionDecision.Reject)?.error
    }

    private fun permissionError(code: String, message: String, category: ErrorCategory): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = false,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.REJECT,
        source = "features.agent.permission_gate",
        occurredAtMonotonicMs = clock.monotonicMillis(),
        diagnosticMessage = message,
    )

    companion object {
        const val GLOBAL_CONSENT_SUBJECT = "*"
    }
}

/**
 * Component 6: Bounded coroutine ToolExecutor enforcing timeouts, per-tool concurrency,
 * TaskCoordinator submission, and idempotent side effects (`ADR-013`, `FR-047`).
 */
class BoundedAgentToolExecutor(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val registry: InMemoryAgentToolRegistry,
    private val taskCoordinator: TaskCoordinator,
    private val idempotencyStore: IdempotencyStore,
) {
    private val semaphores = ConcurrentHashMap<String, Semaphore>()

    suspend fun execute(step: PlannedToolStep, request: ToolInvocationRequest): ToolInvocationOutput {
        val startMs = clock.monotonicMillis()
        val handler = registry.handlerFor(step.spec.toolId)
        return if (handler == null) {
            errorOutput(step, request, ExecutionStatus.FAILED, startMs, unregisteredError(step.spec.toolId))
        } else {
            executeRegistered(handler, step, request, startMs)
        }
    }

    private suspend fun executeRegistered(
        handler: AgentToolHandler,
        step: PlannedToolStep,
        request: ToolInvocationRequest,
        startMs: Long,
    ): ToolInvocationOutput {
        val submitRes = taskCoordinator.submit(
            CoordinatedTaskDescriptor(
                taskId = request.taskId,
                sessionId = request.sessionId,
                priority = step.spec.priorityClass,
                createdAtMonotonicMs = startMs,
                deadlineMonotonicMs = startMs + step.spec.timeoutMs,
                idempotencyKey = request.idempotencyKey,
            ),
        )
        if (submitRes is AppResult.Failure) {
            return errorOutput(step, request, ExecutionStatus.REJECTED, startMs, submitRes.error)
        }
        taskCoordinator.startTask(request.taskId)

        val idemKey = if (step.spec.requiresIdempotencyKey) request.idempotencyKey else null
        return if (isDuplicateIdempotent(idemKey, request.taskId, startMs)) {
            duplicateIdempotentOutput(step, request, startMs)
        } else {
            val sem = semaphores.computeIfAbsent(step.spec.toolId) { Semaphore(step.spec.maxConcurrency) }
            sem.withPermit { invokeBounded(step, request, handler, idemKey, startMs) }
        }
    }

    private fun isDuplicateIdempotent(
        idemKey: com.wameed.vision.core.common.IdempotencyKey?,
        taskId: com.wameed.vision.core.common.TaskId,
        startMs: Long,
    ): Boolean = idemKey != null &&
        (idempotencyStore.hasExecuted(idemKey) || !idempotencyStore.tryAcquire(idemKey, taskId, startMs))

    private suspend fun invokeBounded(
        step: PlannedToolStep,
        request: ToolInvocationRequest,
        handler: AgentToolHandler,
        idemKey: com.wameed.vision.core.common.IdempotencyKey?,
        startMs: Long,
    ): ToolInvocationOutput {
        val result = runCatching { withTimeoutOrNull(step.spec.timeoutMs) { handler.invoke(request) } }
        val err = result.exceptionOrNull()
        return when {
            err is CancellationException -> {
                idemKey?.let { idempotencyStore.release(it) }
                throw err
            }
            err != null -> {
                idemKey?.let { idempotencyStore.release(it) }
                errorOutput(step, request, ExecutionStatus.FAILED, startMs, runtimeError(step.spec.toolId, err.message))
            }
            result.getOrNull() == null -> {
                idemKey?.let { idempotencyStore.release(it) }
                taskCoordinator.timeoutTask(request.taskId)
                errorOutput(step, request, ExecutionStatus.TIMED_OUT, startMs, timeoutError(step.spec))
            }
            else -> {
                val output = result.getOrNull()!!
                idemKey?.let { idempotencyStore.markCompleted(it, clock.monotonicMillis()) }
                output.copy(
                    audit = output.audit.copy(
                        selectionReason = step.selectionReason,
                        priorityClass = step.spec.priorityClass,
                    ),
                )
            }
        }
    }

    private fun duplicateIdempotentOutput(
        step: PlannedToolStep,
        request: ToolInvocationRequest,
        startMs: Long,
    ): ToolInvocationOutput {
        val nowMs = clock.monotonicMillis()
        return ToolInvocationOutput(
            invocationId = request.invocationId,
            correlationId = request.correlationId,
            toolId = step.spec.toolId,
            executionStatus = ExecutionStatus.COMPLETED,
            data = mapOf("idempotentReplay" to "true"),
            validity = EvidenceValidity(
                Freshness.FRESH,
                EvidenceCompleteness.COMPLETE,
                startMs,
                nowMs + DEFAULT_TTL_MS,
            ),
            warnings = listOf("IDEMPOTENT_DUPLICATE_SKIPPED"),
            audit = ToolExecutionAudit(
                step.spec.toolId, step.spec.version, step.selectionReason, startMs, nowMs, step.spec.priorityClass,
            ),
        )
    }

    private fun errorOutput(
        step: PlannedToolStep,
        request: ToolInvocationRequest,
        status: ExecutionStatus,
        startMs: Long,
        error: DomainError,
    ): ToolInvocationOutput {
        val endMs = clock.monotonicMillis()
        return ToolInvocationOutput(
            invocationId = request.invocationId,
            correlationId = request.correlationId,
            toolId = step.spec.toolId,
            executionStatus = status,
            validity = EvidenceValidity(
                if (status == ExecutionStatus.TIMED_OUT) Freshness.STALE else Freshness.INVALID,
                EvidenceCompleteness.PARTIAL,
                startMs,
                endMs,
                listOf(error.errorCode),
            ),
            warnings = listOf(error.errorCode),
            error = error,
            audit = ToolExecutionAudit(
                step.spec.toolId, step.spec.version, step.selectionReason, startMs, endMs, step.spec.priorityClass,
            ),
        )
    }

    private fun unregisteredError(toolId: String) = DomainError(
        errorCode = "UNREGISTERED_TOOL",
        category = ErrorCategory.DATA_ERROR,
        recoverable = false,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.REJECT,
        source = "features.agent.executor",
        occurredAtMonotonicMs = clock.monotonicMillis(),
        diagnosticMessage = "Missing handler '$toolId'",
    )

    private fun timeoutError(spec: AgentToolSpec) = DomainError(
        errorCode = "TOOL_TIMEOUT",
        category = ErrorCategory.TIMEOUT,
        recoverable = true,
        retryable = true,
        recommendedRecovery = RecoveryMechanism.RETRY,
        source = "features.agent.executor",
        occurredAtMonotonicMs = clock.monotonicMillis(),
        diagnosticMessage = "Tool '${spec.toolId}' timed out after ${spec.timeoutMs} ms",
    )

    private fun runtimeError(toolId: String, msg: String?) = DomainError(
        errorCode = "TOOL_RUNTIME_FAILURE",
        category = ErrorCategory.RUNTIME_ERROR,
        recoverable = true,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.ISOLATE,
        source = "features.agent.executor",
        occurredAtMonotonicMs = clock.monotonicMillis(),
        diagnosticMessage = "Tool '$toolId' failed: ${msg ?: idGenerator.nextOperationId().value}",
    )

    companion object {
        private const val DEFAULT_TTL_MS = 3_000L
    }
}

/**
 * Component 7: Tool output freshness, correlation & confidence validator (`FR-049`).
 */
class AgentResultValidator {

    fun validate(
        output: ToolInvocationOutput,
        expectedCorrelationId: com.wameed.vision.core.common.CorrelationId,
        nowMs: Long,
    ): ToolInvocationOutput {
        val extraWarnings = mutableListOf<String>()
        if (output.correlationId != expectedCorrelationId) {
            extraWarnings.add("CORRELATION_ID_MISMATCH")
        }
        val normalizedValidity = EvidenceValidityNormalizer.reevaluate(output.validity, nowMs)
        if (normalizedValidity.freshness != Freshness.FRESH &&
            output.executionStatus == ExecutionStatus.COMPLETED
        ) {
            extraWarnings.add("NON_FRESH_TOOL_OUTPUT_${normalizedValidity.freshness.name}")
        }
        val conf = output.confidence
        if (conf != null && !conf.calibrated) {
            extraWarnings.add("UNCALIBRATED_CONFIDENCE_${conf.evidenceType.name}")
        }
        return output.copy(
            validity = normalizedValidity,
            warnings = (output.warnings + extraWarnings).distinct(),
        )
    }
}

/**
 * Component 8: Failure isolation & bounded retry manager (`FR-052`).
 */
class AgentRecoveryManager(
    private val executor: BoundedAgentToolExecutor,
) {

    suspend fun executeWithRecovery(
        step: PlannedToolStep,
        request: ToolInvocationRequest,
    ): ToolInvocationOutput {
        var output = executor.execute(step, request)
        val shouldRetry = output.error?.retryable == true &&
            !step.spec.requiresIdempotencyKey &&
            (output.executionStatus == ExecutionStatus.TIMED_OUT || output.executionStatus == ExecutionStatus.FAILED)
        if (shouldRetry) {
            val retried = executor.execute(step, request)
            output = retried.copy(warnings = (retried.warnings + "RECOVERED_AFTER_RETRY").distinct())
        }
        return output
    }
}
