package com.wameed.vision.features.voice

import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.contracts.EvidenceValidityNormalizer
import com.wameed.vision.core.contracts.voice.DialogueIntentType
import com.wameed.vision.core.contracts.voice.DialogueTurnState
import com.wameed.vision.core.contracts.voice.ParsedVoiceIntent

/**
 * Output of advancing [MultiTurnDialogueStateMachine] for a single voice turn.
 */
data class DialogueResolutionResult(
    val turnState: DialogueTurnState,
    val resolvedTopic: DialogueIntentType,
    val resolvedTarget: String?,
    val requiresClarification: Boolean,
    val clarificationPromptKey: String?,
    val contextWasExpired: Boolean,
    val responseText: String,
)

/**
 * Bounded multi-turn dialogue manager enforcing strict monotonic context TTL (`FR-041`, `SC-11`, `AT-07`).
 *
 * Supports follow-up pronoun resolution (`هو فين` / `where is it`), user corrections/negations
 * (`لا قصدي المحفظة`), clean topic switches, and explicit expiration without surfacing stale
 * context as current.
 */
class MultiTurnDialogueStateMachine(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val contextTtlMs: Long = DEFAULT_CONTEXT_TTL_MS,
) {

    private val lock = Any()
    private val activeTurns = object : LinkedHashMap<CorrelationId, DialogueTurnState>(
        MAX_CONVERSATIONS,
        LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CorrelationId, DialogueTurnState>?): Boolean =
            size > MAX_CONVERSATIONS
    }

    fun currentState(conversationId: CorrelationId): DialogueTurnState? {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val state = activeTurns[conversationId] ?: return null
            val reevaluated = EvidenceValidityNormalizer.reevaluate(state.turnValidity, nowMs)
            state.copy(turnValidity = reevaluated)
        }
    }

    fun clearConversation(conversationId: CorrelationId) {
        synchronized(lock) {
            activeTurns.remove(conversationId)
        }
    }

    private data class TurnContext(
        val conversationId: CorrelationId,
        val validPrior: DialogueTurnState?,
        val priorExpired: Boolean,
        val customResponseDraft: String?,
        val nowMs: Long,
    )

    private data class TurnStateSpec(
        val conversationId: CorrelationId,
        val topic: DialogueIntentType?,
        val target: String?,
        val lastSummary: String?,
        val freshness: Freshness,
        val completeness: EvidenceCompleteness,
        val turnCount: Int,
        val nowMs: Long,
    )

    fun resolveTurn(
        conversationId: CorrelationId,
        parsedIntent: ParsedVoiceIntent,
        customResponseDraft: String? = null,
    ): DialogueResolutionResult {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val prior = activeTurns[conversationId]
            val priorValidity = prior?.turnValidity?.let { EvidenceValidityNormalizer.reevaluate(it, nowMs) }
            val priorExpired = priorValidity != null && priorValidity.freshness != Freshness.FRESH
            val validPrior = if (prior != null && !priorExpired) prior else null

            val resolution = evaluateIntentTransition(
                TurnContext(
                    conversationId = conversationId,
                    validPrior = validPrior,
                    priorExpired = priorExpired,
                    customResponseDraft = customResponseDraft,
                    nowMs = nowMs,
                ),
                parsedIntent = parsedIntent,
            )
            activeTurns[conversationId] = resolution.turnState
            resolution
        }
    }

    private fun evaluateIntentTransition(
        ctx: TurnContext,
        parsedIntent: ParsedVoiceIntent,
    ): DialogueResolutionResult = when (parsedIntent.intentType) {
        DialogueIntentType.FOLLOW_UP_PRONOUN_QUERY ->
            resolveFollowUpPronoun(
                ctx.conversationId,
                ctx.validPrior,
                ctx.priorExpired,
                ctx.customResponseDraft,
                ctx.nowMs,
            )
        DialogueIntentType.CORRECTION_OR_NEGATION ->
            resolveCorrection(ctx.conversationId, parsedIntent, ctx.validPrior, ctx.priorExpired, ctx.nowMs)
        DialogueIntentType.REPEAT_LAST ->
            resolveRepeatLast(ctx.conversationId, ctx.validPrior, ctx.priorExpired, ctx.nowMs)
        DialogueIntentType.STOP_SPEAKING ->
            buildTerminalTurn(
                conversationId = ctx.conversationId,
                topic = DialogueIntentType.STOP_SPEAKING,
                prior = ctx.validPrior,
                nowMs = ctx.nowMs,
                responseText = "Speech stopped.",
            )
        DialogueIntentType.UNKNOWN_INTENT,
        DialogueIntentType.CLARIFICATION_NEEDED,
        -> resolveUnresolvedTurn(ctx.conversationId, parsedIntent, ctx.validPrior, ctx.priorExpired, ctx.nowMs)
        else ->
            resolveFreshTopicTurn(
                ctx.conversationId,
                parsedIntent,
                ctx.validPrior,
                ctx.customResponseDraft,
                ctx.nowMs,
            )
    }

    private fun resolveFollowUpPronoun(
        conversationId: CorrelationId,
        validPrior: DialogueTurnState?,
        priorExpired: Boolean,
        customResponseDraft: String?,
        nowMs: Long,
    ): DialogueResolutionResult {
        val target = validPrior?.referencedTargetLabel
        if (validPrior == null || target == null) {
            val promptKey = if (priorExpired) "CONTEXT_EXPIRED_REPEAT_REQUEST" else "CLARIFY_MISSING_TARGET"
            val msg = if (priorExpired) {
                "Previous conversation context expired. Please name the item or request again."
            } else {
                "Please clarify which item or topic you are referring to."
            }
            val state = buildTurnState(
                TurnStateSpec(
                    conversationId = conversationId,
                    topic = null,
                    target = null,
                    lastSummary = msg,
                    freshness = if (priorExpired) Freshness.STALE else Freshness.UNKNOWN,
                    completeness = EvidenceCompleteness.PARTIAL,
                    turnCount = (validPrior?.turnCount ?: 0) + 1,
                    nowMs = nowMs,
                ),
            )
            return DialogueResolutionResult(
                turnState = state,
                resolvedTopic = DialogueIntentType.CLARIFICATION_NEEDED,
                resolvedTarget = null,
                requiresClarification = true,
                clarificationPromptKey = promptKey,
                contextWasExpired = priorExpired,
                responseText = msg,
            )
        }

        val topic = validPrior.activeTopic ?: DialogueIntentType.FIND_PERSONAL_OBJECT
        val msg = customResponseDraft ?: "Checking latest status for $target."
        val state = buildTurnState(
            TurnStateSpec(
                conversationId = conversationId,
                topic = topic,
                target = target,
                lastSummary = msg,
                freshness = Freshness.FRESH,
                completeness = EvidenceCompleteness.COMPLETE,
                turnCount = validPrior.turnCount + 1,
                nowMs = nowMs,
            ),
        )
        return DialogueResolutionResult(
            turnState = state,
            resolvedTopic = topic,
            resolvedTarget = target,
            requiresClarification = false,
            clarificationPromptKey = null,
            contextWasExpired = false,
            responseText = msg,
        )
    }

    private fun resolveCorrection(
        conversationId: CorrelationId,
        parsedIntent: ParsedVoiceIntent,
        validPrior: DialogueTurnState?,
        priorExpired: Boolean,
        nowMs: Long,
    ): DialogueResolutionResult {
        val correctedTarget = parsedIntent.slots[RuleBasedMultilingualIntentParser.SLOT_CORRECTED_TARGET]
            ?: parsedIntent.slots[RuleBasedMultilingualIntentParser.SLOT_TARGET]
        if (correctedTarget == null) {
            val msg = "Understood you want to correct that. What should I check instead?"
            val state = buildTurnState(
                TurnStateSpec(
                    conversationId = conversationId,
                    topic = validPrior?.activeTopic,
                    target = null,
                    lastSummary = msg,
                    freshness = if (priorExpired) Freshness.STALE else Freshness.FRESH,
                    completeness = EvidenceCompleteness.PARTIAL,
                    turnCount = (validPrior?.turnCount ?: 0) + 1,
                    nowMs = nowMs,
                ),
            )
            return DialogueResolutionResult(
                turnState = state,
                resolvedTopic = DialogueIntentType.CLARIFICATION_NEEDED,
                resolvedTarget = null,
                requiresClarification = true,
                clarificationPromptKey = "CLARIFY_CORRECTION_TARGET",
                contextWasExpired = priorExpired,
                responseText = msg,
            )
        }
        val topic = validPrior?.activeTopic ?: DialogueIntentType.FIND_PERSONAL_OBJECT
        val msg = "Updated target to $correctedTarget."
        val state = buildTurnState(
            TurnStateSpec(
                conversationId = conversationId,
                topic = topic,
                target = correctedTarget,
                lastSummary = msg,
                freshness = Freshness.FRESH,
                completeness = EvidenceCompleteness.COMPLETE,
                turnCount = (validPrior?.turnCount ?: 0) + 1,
                nowMs = nowMs,
            ),
        )
        return DialogueResolutionResult(
            turnState = state,
            resolvedTopic = topic,
            resolvedTarget = correctedTarget,
            requiresClarification = false,
            clarificationPromptKey = null,
            contextWasExpired = false,
            responseText = msg,
        )
    }

    private fun resolveRepeatLast(
        conversationId: CorrelationId,
        validPrior: DialogueTurnState?,
        priorExpired: Boolean,
        nowMs: Long,
    ): DialogueResolutionResult {
        val summary = validPrior?.lastSpokenSummary
        if (summary == null) {
            val msg = if (priorExpired) {
                "Previous reply has expired. Please repeat your request."
            } else {
                "Nothing recent to repeat yet."
            }
            val state = buildTurnState(
                TurnStateSpec(
                    conversationId = conversationId,
                    topic = null,
                    target = null,
                    lastSummary = msg,
                    freshness = if (priorExpired) Freshness.STALE else Freshness.UNKNOWN,
                    completeness = EvidenceCompleteness.PARTIAL,
                    turnCount = 1,
                    nowMs = nowMs,
                ),
            )
            return DialogueResolutionResult(
                turnState = state,
                resolvedTopic = DialogueIntentType.CLARIFICATION_NEEDED,
                resolvedTarget = null,
                requiresClarification = true,
                clarificationPromptKey = if (priorExpired) "CONTEXT_EXPIRED_REPEAT_REQUEST" else "NO_PRIOR_REPLY",
                contextWasExpired = priorExpired,
                responseText = msg,
            )
        }
        val state = validPrior.copy(
            turnId = idGenerator.nextOperationId(),
            turnValidity = freshValidity(nowMs),
            turnCount = validPrior.turnCount + 1,
        )
        return DialogueResolutionResult(
            turnState = state,
            resolvedTopic = validPrior.activeTopic ?: DialogueIntentType.REPEAT_LAST,
            resolvedTarget = validPrior.referencedTargetLabel,
            requiresClarification = false,
            clarificationPromptKey = null,
            contextWasExpired = false,
            responseText = summary,
        )
    }

    private fun resolveUnresolvedTurn(
        conversationId: CorrelationId,
        parsedIntent: ParsedVoiceIntent,
        validPrior: DialogueTurnState?,
        priorExpired: Boolean,
        nowMs: Long,
    ): DialogueResolutionResult {
        val isClarification = parsedIntent.intentType == DialogueIntentType.CLARIFICATION_NEEDED
        val msg = if (isClarification) "Please clarify your request." else ""
        val state = buildTurnState(
            TurnStateSpec(
                conversationId = conversationId,
                topic = validPrior?.activeTopic,
                target = validPrior?.referencedTargetLabel,
                lastSummary = validPrior?.lastSpokenSummary,
                freshness = if (priorExpired) Freshness.STALE else Freshness.UNKNOWN,
                completeness = EvidenceCompleteness.NOT_ASSESSED,
                turnCount = (validPrior?.turnCount ?: 0) + 1,
                nowMs = nowMs,
            ),
        )
        return DialogueResolutionResult(
            turnState = state,
            resolvedTopic = parsedIntent.intentType,
            resolvedTarget = null,
            requiresClarification = isClarification,
            clarificationPromptKey = parsedIntent.clarificationPromptKey,
            contextWasExpired = priorExpired,
            responseText = msg,
        )
    }

    private fun resolveFreshTopicTurn(
        conversationId: CorrelationId,
        parsedIntent: ParsedVoiceIntent,
        validPrior: DialogueTurnState?,
        customResponseDraft: String?,
        nowMs: Long,
    ): DialogueResolutionResult {
        val target = parsedIntent.slots[RuleBasedMultilingualIntentParser.SLOT_TARGET]
        val responseText = customResponseDraft ?: defaultResponseFor(parsedIntent.intentType, target)
        val state = buildTurnState(
            TurnStateSpec(
                conversationId = conversationId,
                topic = parsedIntent.intentType,
                target = target,
                lastSummary = responseText,
                freshness = Freshness.FRESH,
                completeness = EvidenceCompleteness.COMPLETE,
                turnCount = (validPrior?.turnCount ?: 0) + 1,
                nowMs = nowMs,
            ),
        )
        return DialogueResolutionResult(
            turnState = state,
            resolvedTopic = parsedIntent.intentType,
            resolvedTarget = target,
            requiresClarification = false,
            clarificationPromptKey = null,
            contextWasExpired = false,
            responseText = responseText,
        )
    }

    private fun buildTerminalTurn(
        conversationId: CorrelationId,
        topic: DialogueIntentType,
        prior: DialogueTurnState?,
        nowMs: Long,
        responseText: String,
    ): DialogueResolutionResult {
        val state = buildTurnState(
            TurnStateSpec(
                conversationId = conversationId,
                topic = topic,
                target = prior?.referencedTargetLabel,
                lastSummary = responseText,
                freshness = Freshness.FRESH,
                completeness = EvidenceCompleteness.COMPLETE,
                turnCount = (prior?.turnCount ?: 0) + 1,
                nowMs = nowMs,
            ),
        )
        return DialogueResolutionResult(
            turnState = state,
            resolvedTopic = topic,
            resolvedTarget = prior?.referencedTargetLabel,
            requiresClarification = false,
            clarificationPromptKey = null,
            contextWasExpired = false,
            responseText = responseText,
        )
    }

    private fun buildTurnState(spec: TurnStateSpec): DialogueTurnState {
        val validity = if (spec.freshness == Freshness.FRESH) {
            freshValidity(spec.nowMs)
        } else {
            EvidenceValidity(
                freshness = spec.freshness,
                completeness = spec.completeness,
                captureTimeMonotonicMs = spec.nowMs,
                validUntilMonotonicMs = spec.nowMs,
                missingOrUncertainReasons = listOf("DIALOGUE_${spec.freshness.name}"),
            )
        }
        return DialogueTurnState(
            turnId = idGenerator.nextOperationId(),
            conversationId = spec.conversationId,
            activeTopic = spec.topic,
            referencedTargetLabel = spec.target,
            lastSpokenSummary = spec.lastSummary,
            turnValidity = validity,
            turnCount = spec.turnCount,
        )
    }

    private fun freshValidity(nowMs: Long): EvidenceValidity = EvidenceValidity(
        freshness = Freshness.FRESH,
        completeness = EvidenceCompleteness.COMPLETE,
        captureTimeMonotonicMs = nowMs,
        validUntilMonotonicMs = nowMs + contextTtlMs,
    )

    private fun defaultResponseFor(intent: DialogueIntentType, target: String?): String = when (intent) {
        DialogueIntentType.FIND_PERSONAL_OBJECT ->
            if (target != null) "Searching stored observations for $target." else "Which item should I search for?"
        DialogueIntentType.DESCRIBE_ENVIRONMENT -> "Describing the observed scene ahead."
        DialogueIntentType.CHECK_OBSTACLES_AHEAD -> "Checking current safety and obstacle context ahead."
        DialogueIntentType.READ_TEXT_OCR -> "Capturing a snapshot to read visible text."
        DialogueIntentType.RECOGNIZE_PERSON -> "Checking consented people profiles."
        DialogueIntentType.WHERE_AM_I_PLACE -> "Checking known place memory cues."
        else -> "Command acknowledged."
    }

    companion object {
        const val DEFAULT_CONTEXT_TTL_MS = 30_000L
        private const val MAX_CONVERSATIONS = 24
        private const val LOAD_FACTOR = 0.75f
    }
}
