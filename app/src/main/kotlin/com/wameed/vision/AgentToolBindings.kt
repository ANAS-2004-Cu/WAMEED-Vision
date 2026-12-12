package com.wameed.vision

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.PriorityClass
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.agent.AgentToolCapability
import com.wameed.vision.core.contracts.agent.AgentToolHandler
import com.wameed.vision.core.contracts.agent.AgentToolSpec
import com.wameed.vision.core.contracts.agent.ToolExecutionAudit
import com.wameed.vision.core.contracts.agent.ToolInvocationOutput
import com.wameed.vision.core.contracts.agent.ToolInvocationRequest
import com.wameed.vision.core.contracts.agent.ToolPrivilegeLevel
import com.wameed.vision.core.contracts.memory.ObjectMemoryPort
import com.wameed.vision.core.contracts.memory.ObjectSearchQuery
import com.wameed.vision.core.contracts.memory.PersonRecognitionRequest
import com.wameed.vision.core.contracts.memory.PeopleMemoryPort
import com.wameed.vision.core.contracts.memory.PlaceMemoryPort
import com.wameed.vision.core.contracts.memory.PlaceRecognitionQuery
import com.wameed.vision.core.contracts.navigation.CoordinateTransformApproval
import com.wameed.vision.core.contracts.navigation.IndoorNavigationPort
import com.wameed.vision.core.contracts.navigation.NavigationGuidanceRequest
import com.wameed.vision.core.contracts.persistence.ConsentScope
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.features.agent.InMemoryAgentToolRegistry

internal data class AppToolBindingDeps(
    val clock: Clock,
    val contextStore: ContextStore,
    val objectMemory: ObjectMemoryPort,
    val peopleMemory: PeopleMemoryPort,
    val placeMemory: PlaceMemoryPort,
    val navigation: IndoorNavigationPort,
)

/**
 * Registers allowlisted least-privilege [AgentToolHandler] adapters in `:app` (`ADR-013`).
 */
internal object AgentToolBindings {
    fun createRegistry(deps: AppToolBindingDeps): InMemoryAgentToolRegistry =
        InMemoryAgentToolRegistry().apply {
            register(safetyStatusTool(deps))
            register(scenePerceptionTool(deps))
            register(objectSearchTool(deps))
            register(peopleRecognitionTool(deps))
            register(placeRecognitionTool(deps))
            register(indoorNavigationTool(deps))
        }
}

private fun safetyStatusTool(deps: AppToolBindingDeps): AgentToolHandler = object : AgentToolHandler {
    override val spec = AgentToolSpec(
        toolId = "safety.read_status",
        version = "1.0.0",
        capability = AgentToolCapability.READ_SPATIAL_SAFETY_STATUS,
        privilegeLevel = ToolPrivilegeLevel.READ_ONLY_CONTEXT,
        priorityClass = PriorityClass.SAFETY_CRITICAL,
        timeoutMs = READ_TOOL_TIMEOUT_MS,
        maxConcurrency = MAX_READ_CONCURRENCY,
    )

    override suspend fun invoke(request: ToolInvocationRequest): ToolInvocationOutput {
        val nowMs = deps.clock.monotonicMillis()
        val record = deps.contextStore.currentSafetyDecision()
        return completedOutput(
            spec = spec,
            request = request,
            nowMs = nowMs,
            validity = record.validity,
            data = mapOf(
                "safetyState" to record.decisionState.name,
                "summary" to "safety=${record.decisionState.name}",
            ),
        )
    }
}

private fun scenePerceptionTool(deps: AppToolBindingDeps): AgentToolHandler = object : AgentToolHandler {
    override val spec = AgentToolSpec(
        toolId = "perception.read_scene",
        version = "1.0.0",
        capability = AgentToolCapability.READ_SCENE_PERCEPTION,
        privilegeLevel = ToolPrivilegeLevel.READ_ONLY_CONTEXT,
        priorityClass = PriorityClass.INTERACTIVE_FOREGROUND,
        timeoutMs = READ_TOOL_TIMEOUT_MS,
        maxConcurrency = MAX_READ_CONCURRENCY,
    )

    override suspend fun invoke(request: ToolInvocationRequest): ToolInvocationOutput {
        val nowMs = deps.clock.monotonicMillis()
        val entry = deps.contextStore.getContext("perception.latest")
        val validity = entry?.validity ?: EvidenceValidity(
            Freshness.UNKNOWN,
            EvidenceCompleteness.NOT_ASSESSED,
            nowMs,
            nowMs,
            listOf("NO_RECENT_PERCEPTION_FRAME"),
        )
        return completedOutput(
            spec = spec,
            request = request,
            nowMs = nowMs,
            validity = validity,
            data = mapOf("summary" to if (entry != null) "live perception present" else "no live perception frame"),
        )
    }
}

private fun objectSearchTool(deps: AppToolBindingDeps): AgentToolHandler = object : AgentToolHandler {
    override val spec = AgentToolSpec(
        toolId = "memory.search_object",
        version = "1.0.0",
        capability = AgentToolCapability.SEARCH_PERSONAL_OBJECT,
        privilegeLevel = ToolPrivilegeLevel.READ_ONLY_CONTEXT,
        priorityClass = PriorityClass.INTERACTIVE_FOREGROUND,
        timeoutMs = QUERY_TOOL_TIMEOUT_MS,
        maxConcurrency = 1,
    )

    override suspend fun invoke(request: ToolInvocationRequest): ToolInvocationOutput {
        val nowMs = deps.clock.monotonicMillis()
        val queryLabel = request.arguments["objectQuery"] ?: request.arguments["query"].orEmpty()
        return when (
            val res = deps.objectMemory.searchHybrid(
                ObjectSearchQuery(request.profileId, queryLabel, nowMonotonicMs = nowMs),
            )
        ) {
            is AppResult.Failure -> failedOutput(spec, request, nowMs, res.error)
            is AppResult.Success -> {
                val summaryText = res.value.matchedObject?.primaryLabel
                    ?: res.value.fallbackCategoryDescription
                    ?: "no match"
                completedOutput(
                    spec = spec,
                    request = request,
                    nowMs = nowMs,
                    validity = EvidenceValidity(
                        Freshness.FRESH,
                        EvidenceCompleteness.COMPLETE,
                        nowMs,
                        nowMs + TTL_MS,
                    ),
                    data = mapOf(
                        "matchState" to res.value.matchState.name,
                        "summary" to summaryText,
                    ),
                )
            }
        }
    }
}

private fun peopleRecognitionTool(deps: AppToolBindingDeps): AgentToolHandler = object : AgentToolHandler {
    override val spec = AgentToolSpec(
        toolId = "memory.recognize_person",
        version = "1.0.0",
        capability = AgentToolCapability.RECOGNIZE_CONSENTED_PERSON,
        privilegeLevel = ToolPrivilegeLevel.CONSENT_SENSITIVE_BIOMETRIC,
        requiredConsentScope = ConsentScope.PEOPLE_RECOGNITION,
        priorityClass = PriorityClass.INTERACTIVE_FOREGROUND,
        timeoutMs = QUERY_TOOL_TIMEOUT_MS,
        maxConcurrency = 1,
    )

    override suspend fun invoke(request: ToolInvocationRequest): ToolInvocationOutput {
        val nowMs = deps.clock.monotonicMillis()
        val res = deps.peopleMemory.recognizeClosedSet(
            PersonRecognitionRequest(
                operationId = request.invocationId,
                profileId = request.profileId,
                sessionId = request.sessionId,
                probeFaceEmbedding = floatArrayOf(),
                probeQualityScore = 0f,
                capturedAtMonotonicMs = nowMs,
            ),
        )
        return when (res) {
            is AppResult.Failure -> failedOutput(spec, request, nowMs, res.error)
            is AppResult.Success -> completedOutput(
                spec = spec,
                request = request,
                nowMs = nowMs,
                validity = res.value.validity,
                data = mapOf("matchState" to res.value.matchState.name, "summary" to res.value.matchState.name),
            )
        }
    }
}

private fun placeRecognitionTool(deps: AppToolBindingDeps): AgentToolHandler = object : AgentToolHandler {
    override val spec = AgentToolSpec(
        toolId = "memory.recognize_place",
        version = "1.0.0",
        capability = AgentToolCapability.RECOGNIZE_KNOWN_PLACE,
        privilegeLevel = ToolPrivilegeLevel.READ_ONLY_CONTEXT,
        priorityClass = PriorityClass.INTERACTIVE_FOREGROUND,
        timeoutMs = QUERY_TOOL_TIMEOUT_MS,
        maxConcurrency = 1,
    )

    override suspend fun invoke(request: ToolInvocationRequest): ToolInvocationOutput {
        val nowMs = deps.clock.monotonicMillis()
        return when (
            val res = deps.placeMemory.recognizePlace(
                PlaceRecognitionQuery(request.profileId, floatArrayOf(), nowMonotonicMs = nowMs),
            )
        ) {
            is AppResult.Failure -> failedOutput(spec, request, nowMs, res.error)
            is AppResult.Success -> completedOutput(
                spec = spec,
                request = request,
                nowMs = nowMs,
                validity = res.value.validity,
                data = mapOf("summary" to (res.value.matchedPlace?.name ?: res.value.matchState.name)),
            )
        }
    }
}

private fun indoorNavigationTool(deps: AppToolBindingDeps): AgentToolHandler = object : AgentToolHandler {
    override val spec = AgentToolSpec(
        toolId = "navigation.guidance",
        version = "1.0.0",
        capability = AgentToolCapability.REQUEST_INDOOR_GUIDANCE,
        privilegeLevel = ToolPrivilegeLevel.READ_ONLY_CONTEXT,
        priorityClass = PriorityClass.INTERACTIVE_FOREGROUND,
        timeoutMs = QUERY_TOOL_TIMEOUT_MS,
        maxConcurrency = 1,
    )

    override suspend fun invoke(request: ToolInvocationRequest): ToolInvocationOutput {
        val nowMs = deps.clock.monotonicMillis()
        val placeId = request.arguments["placeId"] ?: "unknown-place"
        val dest = request.arguments["destinationRegionId"] ?: "destination"
        val res = deps.navigation.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = request.sessionId,
                profileId = request.profileId,
                placeId = placeId,
                destinationRegionId = dest,
                coordinateTransform = CoordinateTransformApproval(
                    CoordinateFrame.DEVICE_FRAME,
                    CoordinateFrame.LOCAL_WORLD_FRAME,
                    isCalibrated = true,
                ),
                nowMonotonicMs = nowMs,
            ),
        )
        return when (res) {
            is AppResult.Failure -> failedOutput(spec, request, nowMs, res.error)
            is AppResult.Success -> completedOutput(
                spec = spec,
                request = request,
                nowMs = nowMs,
                validity = res.value.validity,
                data = mapOf(
                    "action" to res.value.action.name,
                    "safetyApproved" to res.value.safetyApproved.toString(),
                    "summary" to res.value.action.name,
                ),
            )
        }
    }
}

private fun completedOutput(
    spec: AgentToolSpec,
    request: ToolInvocationRequest,
    nowMs: Long,
    validity: EvidenceValidity,
    data: Map<String, String>,
): ToolInvocationOutput = ToolInvocationOutput(
    invocationId = request.invocationId,
    correlationId = request.correlationId,
    toolId = spec.toolId,
    executionStatus = ExecutionStatus.COMPLETED,
    data = data,
    validity = validity,
    audit = ToolExecutionAudit(
        spec.toolId,
        spec.version,
        "composition-root",
        request.requestedAtMonotonicMs,
        nowMs,
        spec.priorityClass,
    ),
)

private fun failedOutput(
    spec: AgentToolSpec,
    request: ToolInvocationRequest,
    nowMs: Long,
    error: com.wameed.vision.core.common.DomainError,
): ToolInvocationOutput = ToolInvocationOutput(
    invocationId = request.invocationId,
    correlationId = request.correlationId,
    toolId = spec.toolId,
    executionStatus = ExecutionStatus.FAILED,
    validity = EvidenceValidity(Freshness.INVALID, EvidenceCompleteness.PARTIAL, nowMs, nowMs, listOf(error.errorCode)),
    warnings = listOf(error.errorCode),
    error = error,
    audit = ToolExecutionAudit(
        spec.toolId,
        spec.version,
        "composition-root",
        request.requestedAtMonotonicMs,
        nowMs,
        spec.priorityClass,
    ),
)

private const val READ_TOOL_TIMEOUT_MS = 1_500L
private const val QUERY_TOOL_TIMEOUT_MS = 2_500L
private const val MAX_READ_CONCURRENCY = 2
private const val TTL_MS = 3_000L
