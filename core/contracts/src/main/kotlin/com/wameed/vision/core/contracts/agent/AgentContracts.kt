package com.wameed.vision.core.contracts.agent

import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.IdempotencyKey
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.Port
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.contracts.persistence.UserProfileId

/**
 * Discrete capabilities exposed to the Agent solely through least-privilege tools (`ADR-013`).
 */
enum class AgentToolCapability {
    READ_SCENE_PERCEPTION,
    READ_SPATIAL_SAFETY_STATUS,
    RUN_ON_DEMAND_OCR,
    SEARCH_PERSONAL_OBJECT,
    REGISTER_PERSONAL_OBJECT,
    DELETE_PERSONAL_OBJECT,
    RECOGNIZE_CONSENTED_PERSON,
    RECOGNIZE_KNOWN_PLACE,
    REQUEST_INDOOR_GUIDANCE,
}

/**
 * Authority tier attached to each registered tool (`Phase 1`, Sec. 13.1).
 */
enum class ToolPrivilegeLevel {
    READ_ONLY_CONTEXT,
    ACTIVE_SENSOR_CAPTURE,
    MUTATING_LOCAL_MEMORY,
    CONSENT_SENSITIVE_BIOMETRIC,
}

/**
 * Trust classification distinguishing direct user intent from untrusted OCR/external text (`Phase 2`, Sec. 10.4).
 */
enum class ToolInputTrustSource {
    DIRECT_USER_VOICE_COMMAND,
    DIRECT_USER_TOUCH_ACTION,
    UNTRUSTED_OCR_TEXT,
    UNTRUSTED_EXTERNAL_TEXT,
}

/**
 * Declarative schema and resource bounds governing an allowlisted tool (`ADR-013`, `FR-046`).
 */
data class AgentToolSpec(
    val toolId: String,
    val version: String,
    val capability: AgentToolCapability,
    val privilegeLevel: ToolPrivilegeLevel,
    val requiredConsentScope: ConsentScope? = null,
    val priorityClass: PriorityClass = PriorityClass.INTERACTIVE_FOREGROUND,
    val timeoutMs: Long,
    val maxConcurrency: Int = 1,
    val requiresIdempotencyKey: Boolean = false,
    val allowlistedForAutonomousPlan: Boolean = true,
) : ContractPayload {
    init {
        require(toolId.isNotBlank() && version.isNotBlank()) { "toolId and version must not be blank" }
        require(timeoutMs > 0L) { "timeoutMs must be > 0" }
        require(maxConcurrency >= 1) { "maxConcurrency must be >= 1" }
    }
}

/**
 * Typed tool execution request audited through `PermissionGate` and `ToolExecutor`.
 */
data class ToolInvocationRequest(
    val invocationId: OperationId,
    val taskId: TaskId,
    val parentTaskId: TaskId? = null,
    val correlationId: CorrelationId,
    val sessionId: SessionId,
    val profileId: UserProfileId,
    val toolId: String,
    val trustSource: ToolInputTrustSource,
    val idempotencyKey: IdempotencyKey? = null,
    val arguments: Map<String, String> = emptyMap(),
    val requestedAtMonotonicMs: Long,
) : ContractPayload

/**
 * Immutable audit trail emitted for every tool invocation attempt (`ADR-013`).
 */
data class ToolExecutionAudit(
    val toolId: String,
    val toolVersion: String,
    val selectionReason: String,
    val startedAtMonotonicMs: Long,
    val completedAtMonotonicMs: Long,
    val priorityClass: PriorityClass,
) : ContractPayload

/**
 * Structured tool output carrying status, validity, confidence, warnings, and audit metadata (`Phase 2`, Sec. 10.4).
 */
data class ToolInvocationOutput(
    val invocationId: OperationId,
    val correlationId: CorrelationId,
    val toolId: String,
    val executionStatus: ExecutionStatus,
    val data: Map<String, String> = emptyMap(),
    val confidence: DomainConfidence? = null,
    val validity: EvidenceValidity,
    val warnings: List<String> = emptyList(),
    val error: DomainError? = null,
    val audit: ToolExecutionAudit,
) : ContractPayload

/**
 * Least-privilege tool boundary wired at the composition root.
 */
interface AgentToolHandler : Port {
    val spec: AgentToolSpec

    suspend fun invoke(request: ToolInvocationRequest): ToolInvocationOutput
}

/**
 * Candidate step suggested by an optional language planner; must pass [AgentToolRegistry] and `PermissionGate`.
 */
data class LanguagePlanStepSuggestion(
    val toolId: String,
    val reason: String,
    val arguments: Map<String, String> = emptyMap(),
) : ContractPayload

/**
 * Bounded response from an optional [OptionalLanguagePlannerPort].
 *
 * Cannot hold `SafetyDecisionRecord`, metric distance claims, clear-path booleans, or consent approvals.
 */
data class OptionalLanguagePlanProposal(
    val suggestedSteps: List<LanguagePlanStepSuggestion> = emptyList(),
    val draftedNarrative: String? = null,
) : ContractPayload

/**
 * Optional natural-language planner port (`Phase 2`, Sec. 10.4, `ADR-004`).
 *
 * Explicitly barred from deciding safety, distance, clear-path status, or consent.
 */
interface OptionalLanguagePlannerPort : Port {
    suspend fun proposePlan(
        sanitizedUserQuery: String,
        availableToolIds: Set<String>,
        quotedUntrustedOcr: List<String>,
    ): OptionalLanguagePlanProposal
}

/**
 * Top-level inbound user request orchestrated by `:features:agent` (`FR-044..048`).
 */
data class AgentExecutionRequest(
    val requestId: OperationId,
    val correlationId: CorrelationId,
    val sessionId: SessionId,
    val profileId: UserProfileId,
    val userQueryText: String,
    val trustSource: ToolInputTrustSource,
    val untrustedOcrContext: List<String> = emptyList(),
    val idempotencyKey: IdempotencyKey? = null,
    val nowMonotonicMs: Long,
) : ContractPayload

/**
 * Grounded multi-tool outcome preserving upstream `SafetyDecisionState` without fabrication (`FR-048`, `FR-056`).
 */
data class AgentExecutionOutcome(
    val requestId: OperationId,
    val correlationId: CorrelationId,
    val executionStatus: ExecutionStatus,
    val resolvedGoals: List<String>,
    val toolOutputs: List<ToolInvocationOutput>,
    val safetyStateObserved: SafetyDecisionState,
    val composedResponseText: String,
    val warnings: List<String> = emptyList(),
    val validity: EvidenceValidity,
) : ContractPayload

/**
 * Multi-system agent orchestration boundary (`FR-044..052`, `ADR-013`).
 */
interface AgentOrchestrationPort : Port {
    suspend fun executeRequest(request: AgentExecutionRequest): AgentExecutionOutcome
}
