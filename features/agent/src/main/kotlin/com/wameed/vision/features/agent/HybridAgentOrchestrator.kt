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
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.agent.AgentExecutionOutcome
import com.wameed.vision.core.contracts.agent.AgentExecutionRequest
import com.wameed.vision.core.contracts.agent.AgentOrchestrationPort
import com.wameed.vision.core.contracts.agent.ToolExecutionAudit
import com.wameed.vision.core.contracts.agent.ToolInvocationOutput
import com.wameed.vision.core.contracts.agent.ToolInvocationRequest
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.coordination.EventRouter
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicLong

data class AgentCollaborators(
    val clock: Clock,
    val idGenerator: IdGenerator,
    val intentResolver: DefaultAgentIntentResolver,
    val contextBuilder: AgentContextBuilder,
    val planner: DeterministicAgentPlanner,
    val permissionGate: LeastPrivilegePermissionGate,
    val recoveryManager: AgentRecoveryManager,
    val resultValidator: AgentResultValidator = AgentResultValidator(),
    val responseComposer: GroundedResponseComposer = GroundedResponseComposer(),
    val contextStore: ContextStore,
    val eventRouter: EventRouter? = null,
)

/**
 * Component 9: Safety-bounded grounded ResponseComposer (`ADR-004`, `FR-048`, `FR-056`).
 */
class GroundedResponseComposer {

    fun compose(
        request: AgentExecutionRequest,
        goals: List<String>,
        outputs: List<ToolInvocationOutput>,
        safetyState: SafetyDecisionState,
        extraWarnings: List<String>,
    ): AgentExecutionOutcome {
        val status = aggregateStatus(outputs)
        val combinedWarnings = (extraWarnings + outputs.flatMap { it.warnings }).distinct()
        val safetyHeader = safetyPrefixFor(safetyState)
        val bodyParts = outputs.map { out ->
            when (out.executionStatus) {
                ExecutionStatus.COMPLETED, ExecutionStatus.PARTIAL -> {
                    val summary = out.data["summary"] ?: out.data.entries.joinToString(", ") { "${it.key}=${it.value}" }
                    "${out.toolId}: $summary"
                }
                else -> "${out.toolId} unavailable (${out.error?.errorCode ?: out.executionStatus.name})"
            }
        }
        val text = listOfNotNull(safetyHeader, bodyParts.joinToString("; ").ifBlank { null }).joinToString(" ")
        val allFresh = outputs.isNotEmpty() && outputs.all {
            it.executionStatus == ExecutionStatus.COMPLETED && it.validity.freshness == Freshness.FRESH
        }
        val validity = EvidenceValidity(
            freshness = if (allFresh) Freshness.FRESH else Freshness.UNKNOWN,
            completeness = if (status == ExecutionStatus.COMPLETED) {
                EvidenceCompleteness.COMPLETE
            } else {
                EvidenceCompleteness.PARTIAL
            },
            captureTimeMonotonicMs = request.nowMonotonicMs,
            validUntilMonotonicMs = request.nowMonotonicMs + DEFAULT_RESPONSE_TTL_MS,
            missingOrUncertainReasons = combinedWarnings,
        )
        return AgentExecutionOutcome(
            requestId = request.requestId,
            correlationId = request.correlationId,
            executionStatus = status,
            resolvedGoals = goals,
            toolOutputs = outputs,
            safetyStateObserved = safetyState,
            composedResponseText = text,
            warnings = combinedWarnings,
            validity = validity,
        )
    }

    private fun safetyPrefixFor(state: SafetyDecisionState): String? = when (state) {
        SafetyDecisionState.HAZARD_DETECTED ->
            "SAFETY WARNING (HAZARD_DETECTED): Do not assume clear path; follow active safety alert."
        SafetyDecisionState.POTENTIAL_HAZARD ->
            "SAFETY CAUTION (POTENTIAL_HAZARD): Potential hazard detected nearby; proceed carefully."
        SafetyDecisionState.CONFLICTING_EVIDENCE ->
            "SAFETY UNCERTAIN (CONFLICTING_EVIDENCE): Conflicting safety cues; cannot confirm path safety."
        SafetyDecisionState.INSUFFICIENT_EVIDENCE ->
            "SAFETY UNCONFIRMED (INSUFFICIENT_EVIDENCE): Cannot confirm path is clear."
        SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION -> null
    }

    private fun aggregateStatus(outputs: List<ToolInvocationOutput>): ExecutionStatus {
        val succeeded = outputs.count { it.executionStatus == ExecutionStatus.COMPLETED }
        val timedOutOnly = outputs.isNotEmpty() && outputs.all { it.executionStatus == ExecutionStatus.TIMED_OUT }
        val rejectedOnly = outputs.isNotEmpty() && outputs.all { it.executionStatus == ExecutionStatus.REJECTED }
        return when {
            outputs.isEmpty() -> ExecutionStatus.FAILED
            succeeded == outputs.size -> ExecutionStatus.COMPLETED
            succeeded > 0 -> ExecutionStatus.PARTIAL
            timedOutOnly -> ExecutionStatus.TIMED_OUT
            rejectedOnly -> ExecutionStatus.REJECTED
            else -> ExecutionStatus.FAILED
        }
    }

    companion object {
        private const val DEFAULT_RESPONSE_TTL_MS = 3_000L
    }
}

/**
 * End-to-end hybrid Agent orchestrator tying all 9 components together (`FR-044..052`, `ADR-013`).
 */
class HybridAgentOrchestrator(
    private val deps: AgentCollaborators,
) : AgentOrchestrationPort {

    private val seq = AtomicLong(0L)

    override suspend fun executeRequest(request: AgentExecutionRequest): AgentExecutionOutcome {
        val context = deps.contextBuilder.build(request)
        val resolvedRes = deps.intentResolver.resolve(request)
        if (resolvedRes is AppResult.Failure) {
            return rejectedRequestOutcome(request, context, resolvedRes.error)
        }
        val resolved = (resolvedRes as AppResult.Success).value
        publishTaskRequested(request, status = "REQUESTED")

        val plan = deps.planner.plan(resolved, context)
        val rawOutputs = executePlan(request, plan)
        val nowMs = deps.clock.monotonicMillis()
        val validated = rawOutputs.map { deps.resultValidator.validate(it, request.correlationId, nowMs) }
        validated.forEach { publishToolInvoked(request, it) }

        val safetyState = resolveObservedSafetyState(validated)
        val outcome = deps.responseComposer.compose(
            request = request,
            goals = resolved.goals,
            outputs = validated,
            safetyState = safetyState,
            extraWarnings = context.injectionWarnings + context.contextStaleWarnings + plan.plannerWarnings,
        )
        publishResponseComposed(request, outcome)
        return outcome
    }

    private suspend fun executePlan(
        request: AgentExecutionRequest,
        plan: AgentExecutionPlan,
    ): List<ToolInvocationOutput> = if (plan.executeInParallel) {
        coroutineScope {
            plan.steps.map { step -> async { authorizeAndRunStep(request, step) } }.awaitAll()
        }
    } else {
        plan.steps.map { step -> authorizeAndRunStep(request, step) }
    }

    private suspend fun authorizeAndRunStep(
        request: AgentExecutionRequest,
        step: PlannedToolStep,
    ): ToolInvocationOutput {
        val nowMs = deps.clock.monotonicMillis()
        val toolReq = ToolInvocationRequest(
            invocationId = deps.idGenerator.nextOperationId(),
            taskId = deps.idGenerator.nextTaskId(),
            correlationId = request.correlationId,
            sessionId = request.sessionId,
            profileId = request.profileId,
            toolId = step.spec.toolId,
            trustSource = request.trustSource,
            idempotencyKey = request.idempotencyKey,
            arguments = step.arguments,
            requestedAtMonotonicMs = nowMs,
        )
        return when (val auth = deps.permissionGate.authorize(step.spec, toolReq)) {
            is AppResult.Failure -> rejectedToolOutput(step, toolReq, auth.error, nowMs)
            is AppResult.Success -> deps.recoveryManager.executeWithRecovery(step, toolReq)
        }
    }

    private fun resolveObservedSafetyState(outputs: List<ToolInvocationOutput>): SafetyDecisionState {
        val safetyFromTool = outputs.firstNotNullOfOrNull { out ->
            out.data["safetyState"]?.let { token -> runCatching { SafetyDecisionState.valueOf(token) }.getOrNull() }
        }
        return safetyFromTool ?: deps.contextStore.currentSafetyDecision().decisionState
    }

    private fun rejectedRequestOutcome(
        request: AgentExecutionRequest,
        context: AgentSessionContextSnapshot,
        error: DomainError,
    ): AgentExecutionOutcome {
        publishTaskRequested(request, status = "REJECTED_UNTRUSTED")
        val status = if (error.category == ErrorCategory.PERMISSION_ERROR) {
            ExecutionStatus.REJECTED
        } else {
            ExecutionStatus.FAILED
        }
        val outcome = AgentExecutionOutcome(
            requestId = request.requestId,
            correlationId = request.correlationId,
            executionStatus = status,
            resolvedGoals = emptyList(),
            toolOutputs = emptyList(),
            safetyStateObserved = context.safetyState,
            composedResponseText = "Request rejected (${error.errorCode}): ${error.diagnosticMessage}",
            warnings = listOf(error.errorCode) + context.injectionWarnings,
            validity = EvidenceValidity(
                Freshness.INVALID, EvidenceCompleteness.PARTIAL, request.nowMonotonicMs, request.nowMonotonicMs,
            ),
        )
        publishResponseComposed(request, outcome)
        return outcome
    }

    private fun rejectedToolOutput(
        step: PlannedToolStep,
        toolReq: ToolInvocationRequest,
        error: DomainError,
        nowMs: Long,
    ): ToolInvocationOutput = ToolInvocationOutput(
        invocationId = toolReq.invocationId,
        correlationId = toolReq.correlationId,
        toolId = step.spec.toolId,
        executionStatus = ExecutionStatus.REJECTED,
        validity = EvidenceValidity(
            Freshness.INVALID,
            EvidenceCompleteness.PARTIAL,
            nowMs,
            nowMs,
            listOf(error.errorCode),
        ),
        warnings = listOf(error.errorCode),
        error = error,
        audit = ToolExecutionAudit(
            step.spec.toolId, step.spec.version, step.selectionReason, nowMs, nowMs, step.spec.priorityClass,
        ),
    )

    private fun publishTaskRequested(request: AgentExecutionRequest, status: String) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_TASK_REQUESTED,
                producer = PRODUCER_ID,
                sessionId = request.sessionId,
                correlationId = request.correlationId,
                captureTimeMonotonicMs = request.nowMonotonicMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, nowMs, nowMs),
                status = status,
                payload = request,
            ),
        )
    }

    private fun publishToolInvoked(request: AgentExecutionRequest, output: ToolInvocationOutput) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_TOOL_INVOKED,
                producer = PRODUCER_ID,
                sessionId = request.sessionId,
                correlationId = request.correlationId,
                captureTimeMonotonicMs = request.nowMonotonicMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = output.validity,
                status = output.executionStatus.name,
                payload = output,
            ),
        )
    }

    private fun publishResponseComposed(request: AgentExecutionRequest, outcome: AgentExecutionOutcome) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_RESPONSE_COMPOSED,
                producer = PRODUCER_ID,
                sessionId = request.sessionId,
                correlationId = request.correlationId,
                captureTimeMonotonicMs = request.nowMonotonicMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = outcome.validity,
                status = outcome.executionStatus.name,
                payload = outcome,
            ),
        )
    }

    companion object {
        const val PRODUCER_ID = "features.agent.orchestrator"
        const val EVENT_TASK_REQUESTED = "agent.task.requested"
        const val EVENT_TOOL_INVOKED = "agent.tool.invoked"
        const val EVENT_RESPONSE_COMPOSED = "agent.response.composed"
    }
}
