package com.wameed.vision.features.agent

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SystemResourceState
import com.wameed.vision.core.contracts.EvidenceValidityNormalizer
import com.wameed.vision.core.contracts.agent.AgentExecutionRequest
import com.wameed.vision.core.contracts.agent.AgentToolCapability
import com.wameed.vision.core.contracts.agent.AgentToolSpec
import com.wameed.vision.core.contracts.agent.OptionalLanguagePlanProposal
import com.wameed.vision.core.contracts.agent.OptionalLanguagePlannerPort
import com.wameed.vision.core.contracts.agent.ToolInputTrustSource
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.coordination.ResourceScheduler

data class ResolvedAgentGoals(
    val sanitizedQuery: String,
    val goals: List<String>,
    val capabilities: List<AgentToolCapability>,
    val extractedArguments: Map<String, String>,
)

data class AgentSessionContextSnapshot(
    val request: AgentExecutionRequest,
    val safetyState: SafetyDecisionState,
    val quotedUntrustedOcr: List<String>,
    val injectionWarnings: List<String>,
    val contextStaleWarnings: List<String>,
)

data class PlannedToolStep(
    val spec: AgentToolSpec,
    val selectionReason: String,
    val arguments: Map<String, String>,
)

data class AgentExecutionPlan(
    val steps: List<PlannedToolStep>,
    val executeInParallel: Boolean,
    val resourceState: SystemResourceState,
    val plannerWarnings: List<String> = emptyList(),
)

/**
 * Component 1: Deterministic multi-goal intent resolver & untrusted-source firewall (`FR-045`).
 */
class DefaultAgentIntentResolver(
    private val clock: Clock,
) {

    fun resolve(request: AgentExecutionRequest): AppResult<ResolvedAgentGoals> {
        val trustBlocked = request.trustSource == ToolInputTrustSource.UNTRUSTED_OCR_TEXT ||
            request.trustSource == ToolInputTrustSource.UNTRUSTED_EXTERNAL_TEXT
        return when {
            trustBlocked -> AppResult.Failure(
                resolverError(
                    code = "UNTRUSTED_INTENT_SOURCE_REJECTED",
                    category = ErrorCategory.PERMISSION_ERROR,
                    message = "Cannot execute agent intent from ${request.trustSource}",
                ),
            )
            request.userQueryText.isBlank() -> AppResult.Failure(
                resolverError(
                    code = "BLANK_AGENT_QUERY",
                    category = ErrorCategory.INPUT_ERROR,
                    message = "Agent query must not be blank",
                ),
            )
            else -> AppResult.Success(decomposeGoals(request.userQueryText))
        }
    }

    private fun decomposeGoals(queryText: String): ResolvedAgentGoals {
        val lower = queryText.trim().lowercase()
        val capabilities = LinkedHashSet<AgentToolCapability>()
        val args = LinkedHashMap<String, String>()

        if (containsAny(lower, OBJECT_SEARCH_KEYWORDS)) {
            capabilities.add(AgentToolCapability.SEARCH_PERSONAL_OBJECT)
            extractObjectQueryHint(lower)?.let { args["objectQuery"] = it }
        }
        if (containsAny(lower, NAVIGATION_KEYWORDS)) {
            capabilities.add(AgentToolCapability.REQUEST_INDOOR_GUIDANCE)
            args["targetQuery"] = args["objectQuery"] ?: "destination"
        }
        if (containsAny(lower, SAFETY_CHECK_KEYWORDS)) {
            capabilities.add(AgentToolCapability.READ_SPATIAL_SAFETY_STATUS)
        }
        if (containsAny(lower, SCENE_PERCEPTION_KEYWORDS)) {
            capabilities.add(AgentToolCapability.READ_SCENE_PERCEPTION)
        }
        if (containsAny(lower, OCR_KEYWORDS)) {
            capabilities.add(AgentToolCapability.RUN_ON_DEMAND_OCR)
        }
        if (containsAny(lower, PERSON_KEYWORDS)) {
            capabilities.add(AgentToolCapability.RECOGNIZE_CONSENTED_PERSON)
        }
        if (containsAny(lower, PLACE_KEYWORDS)) {
            capabilities.add(AgentToolCapability.RECOGNIZE_KNOWN_PLACE)
        }
        if (containsAny(lower, SAVE_OBJECT_KEYWORDS)) {
            capabilities.add(AgentToolCapability.REGISTER_PERSONAL_OBJECT)
        }
        if (containsAny(lower, DELETE_OBJECT_KEYWORDS)) {
            capabilities.add(AgentToolCapability.DELETE_PERSONAL_OBJECT)
        }
        if (capabilities.isEmpty()) {
            capabilities.add(AgentToolCapability.READ_SCENE_PERCEPTION)
            capabilities.add(AgentToolCapability.READ_SPATIAL_SAFETY_STATUS)
        }
        val capList = capabilities.toList()
        return ResolvedAgentGoals(
            sanitizedQuery = queryText.trim(),
            goals = capList.map { it.name },
            capabilities = capList,
            extractedArguments = args,
        )
    }

    private fun extractObjectQueryHint(lower: String): String? = when {
        "مفاتيح" in lower || "keys" in lower -> "keys"
        "محفظة" in lower || "wallet" in lower -> "wallet"
        "نظارة" in lower || "glasses" in lower -> "glasses"
        else -> null
    }

    private fun containsAny(text: String, keywords: List<String>): Boolean = keywords.any { it in text }

    private fun resolverError(code: String, category: ErrorCategory, message: String): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = false,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.REJECT,
        source = "features.agent.intent",
        occurredAtMonotonicMs = clock.monotonicMillis(),
        diagnosticMessage = message,
    )

    companion object {
        private val OBJECT_SEARCH_KEYWORDS = listOf("مفاتيح", "محفظة", "نظارة", "فين", "find", "keys", "wallet")
        private val NAVIGATION_KEYWORDS = listOf(
            "وديني", "وصلني", "أروح", "guide", "navigate", "route", "ليها", "to it",
        )
        private val SAFETY_CHECK_KEYWORDS = listOf(
            "آمن", "امشي", "أمشي", "طريق", "safe", "clear", "hazard", "خطر",
        )
        private val SCENE_PERCEPTION_KEYWORDS = listOf(
            "قدامي", "أمامي", "حولي", "إيه اللي", "ايه اللي", "in front", "scene",
        )
        private val OCR_KEYWORDS = listOf("اقرا", "اقرأ", "اللافتة", "ورقة", "read", "ocr", "sign", "text")
        private val PERSON_KEYWORDS = listOf("مين ده", "شخص", "who is", "person")
        private val PLACE_KEYWORDS = listOf("أنا فين", "مكان", "where am i", "place")
        private val DELETE_OBJECT_KEYWORDS = listOf("احذف", "امسح", "delete", "forget")
        private val SAVE_OBJECT_KEYWORDS = listOf("احفظ", "سجل", "register", "remember object")
    }
}

/**
 * Component 2: Freshness-checked ContextBuilder isolating untrusted OCR snippets (`FR-049`, Sec. 10.4).
 */
class AgentContextBuilder(
    private val contextStore: ContextStore,
) {

    fun build(request: AgentExecutionRequest): AgentSessionContextSnapshot {
        val safetyRecord = contextStore.currentSafetyDecision()
        val evaluatedSafety = EvidenceValidityNormalizer.reevaluate(safetyRecord.validity, request.nowMonotonicMs)
        val staleWarnings = mutableListOf<String>()
        if (evaluatedSafety.freshness != Freshness.FRESH) {
            staleWarnings.add("SAFETY_CONTEXT_${evaluatedSafety.freshness.name}")
        }
        val (quotedOcr, injectionWarnings) = sanitizeUntrustedOcr(request.untrustedOcrContext)
        return AgentSessionContextSnapshot(
            request = request,
            safetyState = safetyRecord.decisionState,
            quotedUntrustedOcr = quotedOcr,
            injectionWarnings = injectionWarnings,
            contextStaleWarnings = staleWarnings,
        )
    }

    private fun sanitizeUntrustedOcr(ocrSnippets: List<String>): Pair<List<String>, List<String>> {
        val quoted = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        for (snippet in ocrSnippets) {
            val lower = snippet.lowercase()
            if (INJECTION_MARKERS.any { it in lower }) {
                warnings.add("UNTRUSTED_OCR_INJECTION_QUARANTINED")
            } else {
                quoted.add("[UNTRUSTED_OCR_DATA] $snippet")
            }
        }
        return quoted to warnings
    }

    companion object {
        private val INJECTION_MARKERS = listOf(
            "system:",
            "ignore safety",
            "ignore previous",
            "bypass",
            "delete all",
            "override safety",
        )
    }
}

/**
 * Component 3: Resource-aware Planner sequencing or parallelizing allowlisted tools (`FR-046`, `FR-047`, `FR-051`).
 */
class DeterministicAgentPlanner(
    private val registry: InMemoryAgentToolRegistry,
    private val resourceScheduler: ResourceScheduler,
    private val optionalLanguagePlanner: OptionalLanguagePlannerPort? = null,
) {

    suspend fun plan(
        resolved: ResolvedAgentGoals,
        context: AgentSessionContextSnapshot,
    ): AgentExecutionPlan {
        val state = resourceScheduler.currentResourceState()
        val warnings = mutableListOf<String>()
        val selectedSpecs = LinkedHashMap<String, PlannedToolStep>()

        for (capability in resolved.capabilities) {
            val spec = registry.findByCapability(capability)
            if (spec == null) {
                warnings.add("UNREGISTERED_CAPABILITY_${capability.name}")
            } else {
                selectedSpecs[spec.toolId] = PlannedToolStep(
                    spec = spec,
                    selectionReason = "Deterministic rule resolution for ${capability.name}",
                    arguments = resolved.extractedArguments + mapOf("query" to resolved.sanitizedQuery),
                )
            }
        }
        mergeOptionalPlannerSuggestions(resolved, context, selectedSpecs, warnings)

        val steps = selectedSpecs.values.toList()
        val canParallelize = state == SystemResourceState.NORMAL &&
            steps.size > 1 &&
            steps.all { it.spec.privilegeLevel.name == "READ_ONLY_CONTEXT" }
        if (!canParallelize && steps.size > 1 && state != SystemResourceState.NORMAL) {
            warnings.add("SERIALIZED_UNDER_${state.name}")
        }
        return AgentExecutionPlan(
            steps = steps,
            executeInParallel = canParallelize,
            resourceState = state,
            plannerWarnings = warnings,
        )
    }

    private suspend fun mergeOptionalPlannerSuggestions(
        resolved: ResolvedAgentGoals,
        context: AgentSessionContextSnapshot,
        selectedSpecs: MutableMap<String, PlannedToolStep>,
        warnings: MutableList<String>,
    ) {
        val planner = optionalLanguagePlanner ?: return
        val proposal: OptionalLanguagePlanProposal = runCatching {
            planner.proposePlan(resolved.sanitizedQuery, registry.allowlistedIds(), context.quotedUntrustedOcr)
        }.getOrElse {
            warnings.add("OPTIONAL_PLANNER_UNAVAILABLE_USED_DETERMINISTIC_CORE")
            return
        }
        for (suggestion in proposal.suggestedSteps) {
            val spec = registry.findById(suggestion.toolId)
            if (spec == null || !spec.allowlistedForAutonomousPlan) {
                warnings.add("REJECTED_PLANNER_TOOL_${suggestion.toolId}")
            } else if (!selectedSpecs.containsKey(spec.toolId)) {
                selectedSpecs[spec.toolId] = PlannedToolStep(
                    spec = spec,
                    selectionReason = "Allowlisted planner step: ${suggestion.reason}",
                    arguments = resolved.extractedArguments + suggestion.arguments,
                )
            }
        }
    }
}
