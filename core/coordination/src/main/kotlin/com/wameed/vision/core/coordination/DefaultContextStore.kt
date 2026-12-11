package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.TaskId
import com.wameed.vision.core.contracts.DeadLetterOrIsolatedResultSink
import com.wameed.vision.core.domain.HazardSeverity
import com.wameed.vision.core.domain.SafetyDecisionRecord
import com.wameed.vision.core.domain.SafetyDecisionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thread-safe in-memory [ContextStore] enforcing active session binding, temporal freshness,
 * monotonic sequence/timestamp ordering (`P2-INT-009`), and conflict preservation.
 */
class DefaultContextStore(
    private val clock: Clock,
    private val freshnessManager: FreshnessManager = DefaultFreshnessManager(),
    private val isolatedResultSink: DeadLetterOrIsolatedResultSink = InMemoryIsolatedResultSink(),
) : ContextStore {

    private data class SafetySnapshotMeta(
        val sessionId: SessionId,
        val sourceId: String,
        val sourceSequence: Long,
        val captureTimeMonotonicMs: Long,
        val record: SafetyDecisionRecord,
    )

    private data class TemporalWindowRequest(
        val sessionId: SessionId,
        val sourceSequence: Long,
        val captureTimeMs: Long,
        val validUntilMs: Long,
        val payloadLabel: String,
        val taskId: TaskId?,
    )

    private val lock = Any()
    private var currentSessionId: SessionId? = null
    private val entries = HashMap<String, ContextEntry<Any>>()
    private var safetyMeta: SafetySnapshotMeta? = null

    private val _safetyDecisionFlow = MutableStateFlow(inactiveSafetyRecord("SESSION_INACTIVE"))
    override val safetyDecisionFlow: StateFlow<SafetyDecisionRecord> = _safetyDecisionFlow.asStateFlow()

    override fun startSession(sessionId: SessionId) {
        synchronized(lock) {
            currentSessionId = sessionId
            entries.clear()
            safetyMeta = null
            _safetyDecisionFlow.value = inactiveSafetyRecord("SESSION_STARTED_AWAITING_EVIDENCE")
        }
    }

    override fun stopSession(sessionId: SessionId) {
        synchronized(lock) {
            if (currentSessionId == sessionId) {
                currentSessionId = null
                entries.clear()
                safetyMeta = null
                _safetyDecisionFlow.value = inactiveSafetyRecord("SESSION_STOPPED")
            }
        }
    }

    override fun activeSessionId(): SessionId? = synchronized(lock) { currentSessionId }

    override fun <T : Any> putContext(update: ContextUpdate<T>): AppResult<ContextEntry<T>> {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val req = TemporalWindowRequest(
                sessionId = update.sessionId,
                sourceSequence = update.sourceSequence,
                captureTimeMs = update.captureTimeMonotonicMs,
                validUntilMs = update.validUntilMonotonicMs,
                payloadLabel = "context:${update.key}",
                taskId = update.taskId,
            )
            val windowError = verifySessionAndWindow(req, nowMs)
            val existing = entries[update.key]
            val staleOrder = existing != null &&
                (update.sourceSequence < existing.sourceSequence ||
                    update.captureTimeMonotonicMs < existing.captureTimeMonotonicMs)
            when {
                windowError != null -> AppResult.Failure(windowError)
                staleOrder -> rejectStaleOrder(req, nowMs)
                else -> {
                    val nextEntry = buildNextEntry(update, existing, nowMs)
                    entries[update.key] = nextEntry
                    AppResult.Success(nextEntry)
                }
            }
        }
    }

    override fun getContext(key: String): ContextEntry<*>? {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val entry = entries[key] ?: return@synchronized null
            val evaluated = freshnessManager.evaluate(entry.validity, nowMs)
            if (evaluated == entry.validity) entry else entry.copy(validity = evaluated)
        }
    }

    override fun recordSafetyDecision(
        sessionId: SessionId,
        sourceId: String,
        sourceSequence: Long,
        record: SafetyDecisionRecord,
        taskId: TaskId?,
    ): AppResult<SafetyDecisionRecord> {
        val nowMs = clock.monotonicMillis()
        val captureMs = record.validity.captureTimeMonotonicMs ?: nowMs
        return synchronized(lock) {
            val req = TemporalWindowRequest(
                sessionId = sessionId,
                sourceSequence = sourceSequence,
                captureTimeMs = captureMs,
                validUntilMs = record.validUntilMonotonicMs,
                payloadLabel = "safety.decision",
                taskId = taskId,
            )
            val windowError = verifySessionAndWindow(req, nowMs)
            val existing = safetyMeta
            val staleOrder = existing != null &&
                (sourceSequence < existing.sourceSequence || captureMs < existing.captureTimeMonotonicMs)
            when {
                windowError != null -> AppResult.Failure(windowError)
                staleOrder -> rejectStaleOrder(req, nowMs)
                else -> {
                    val resolved = resolveSafetyConflict(existing, sourceId, record, nowMs)
                    safetyMeta = SafetySnapshotMeta(sessionId, sourceId, sourceSequence, captureMs, resolved)
                    _safetyDecisionFlow.value = resolved
                    AppResult.Success(resolved)
                }
            }
        }
    }

    override fun currentSafetyDecision(): SafetyDecisionRecord {
        val nowMs = clock.monotonicMillis()
        return synchronized(lock) {
            val current = safetyMeta?.record ?: _safetyDecisionFlow.value
            val evaluated = current.evaluateAt(nowMs)
            if (evaluated != current) {
                _safetyDecisionFlow.value = evaluated
            }
            evaluated
        }
    }

    private fun <T : Any> buildNextEntry(
        update: ContextUpdate<T>,
        existing: ContextEntry<Any>?,
        nowMs: Long,
    ): ContextEntry<T> {
        val isActiveOtherSource = existing != null &&
            existing.sourceId != update.sourceId &&
            existing.validUntilMonotonicMs > nowMs &&
            existing.value != update.value

        if (!isActiveOtherSource) {
            return ContextEntry(
                key = update.key,
                sessionId = update.sessionId,
                sourceId = update.sourceId,
                sourceSequence = update.sourceSequence,
                captureTimeMonotonicMs = update.captureTimeMonotonicMs,
                validUntilMonotonicMs = update.validUntilMonotonicMs,
                validity = EvidenceValidity(
                    freshness = Freshness.FRESH,
                    completeness = update.completeness,
                    captureTimeMonotonicMs = update.captureTimeMonotonicMs,
                    validUntilMonotonicMs = update.validUntilMonotonicMs,
                    missingOrUncertainReasons = update.missingOrUncertainReasons,
                ),
                value = update.value,
            )
        }

        val prior = existing!!
        @Suppress("UNCHECKED_CAST")
        val mergedConflicts = buildMap {
            putAll(prior.conflictingValues as Map<String, T>)
            put(prior.sourceId, prior.value as T)
            put(update.sourceId, update.value)
        }
        val minExpiry = minOf(prior.validUntilMonotonicMs, update.validUntilMonotonicMs)
        return ContextEntry(
            key = update.key,
            sessionId = update.sessionId,
            sourceId = update.sourceId,
            sourceSequence = update.sourceSequence,
            captureTimeMonotonicMs = update.captureTimeMonotonicMs,
            validUntilMonotonicMs = minExpiry,
            validity = EvidenceValidity(
                freshness = Freshness.CONFLICT,
                completeness = EvidenceCompleteness.PARTIAL,
                captureTimeMonotonicMs = update.captureTimeMonotonicMs,
                validUntilMonotonicMs = minExpiry,
                missingOrUncertainReasons = listOf("CONFLICTING_FRESH_SOURCES"),
            ),
            value = update.value,
            conflictingValues = mergedConflicts,
        )
    }

    private fun resolveSafetyConflict(
        existing: SafetySnapshotMeta?,
        sourceId: String,
        incoming: SafetyDecisionRecord,
        nowMs: Long,
    ): SafetyDecisionRecord {
        val conflictingFreshSource = existing != null &&
            existing.sourceId != sourceId &&
            existing.record.validUntilMonotonicMs > nowMs &&
            existing.record.decisionState != incoming.decisionState

        return if (conflictingFreshSource) {
            val prev = existing!!
            val mergedSeverity = listOfNotNull(prev.record.severity, incoming.severity).maxByOrNull { it.ordinal }
            val minExpiry = minOf(prev.record.validUntilMonotonicMs, incoming.validUntilMonotonicMs)
            SafetyDecisionRecord(
                decisionState = SafetyDecisionState.CONFLICTING_EVIDENCE,
                severity = mergedSeverity,
                evidenceRefs = (prev.record.evidenceRefs + incoming.evidenceRefs).distinct(),
                reasonCodes = (prev.record.reasonCodes + incoming.reasonCodes + "SAFETY_SOURCE_CONFLICT").distinct(),
                validity = EvidenceValidity(
                    freshness = Freshness.CONFLICT,
                    completeness = EvidenceCompleteness.PARTIAL,
                    captureTimeMonotonicMs = incoming.validity.captureTimeMonotonicMs,
                    validUntilMonotonicMs = minExpiry,
                    missingOrUncertainReasons = listOf("CONFLICTING_FRESH_SOURCES"),
                ),
                validUntilMonotonicMs = minExpiry,
            )
        } else {
            incoming
        }
    }

    private fun verifySessionAndWindow(req: TemporalWindowRequest, nowMs: Long): DomainError? {
        val reasonCode = when {
            currentSessionId == null || currentSessionId != req.sessionId -> "STALE_SESSION_UPDATE"
            req.sourceSequence < 0L || req.validUntilMs < req.captureTimeMs || req.captureTimeMs > nowMs ->
                "INVALID_CONTEXT_TIMESTAMPS"
            req.validUntilMs <= nowMs -> "EXPIRED_CONTEXT_UPDATE"
            else -> null
        } ?: return null

        val error = CoordinationErrors.build(
            code = reasonCode,
            category = ErrorCategory.DATA_ERROR,
            source = "DefaultContextStore",
            nowMs = nowMs,
            message = "Rejected '${req.payloadLabel}' ($reasonCode) for session '${req.sessionId}'",
        ).copy(taskId = req.taskId)
        CoordinationErrors.isolate(isolatedResultSink, req.sessionId, reasonCode, req.payloadLabel, error)
        return error
    }

    private fun <T> rejectStaleOrder(req: TemporalWindowRequest, nowMs: Long): AppResult<T> {
        val code = "STALE_OR_OUT_OF_ORDER_UPDATE"
        val error = CoordinationErrors.build(
            code = code,
            category = ErrorCategory.DATA_ERROR,
            source = "DefaultContextStore",
            nowMs = nowMs,
            message = "Late or out-of-order update rejected for '${req.payloadLabel}'",
        ).copy(taskId = req.taskId)
        CoordinationErrors.isolate(isolatedResultSink, req.sessionId, code, req.payloadLabel, error)
        return AppResult.Failure(error)
    }

    private fun inactiveSafetyRecord(reasonCode: String): SafetyDecisionRecord = SafetyDecisionRecord(
        decisionState = SafetyDecisionState.INSUFFICIENT_EVIDENCE,
        severity = null as HazardSeverity?,
        evidenceRefs = emptyList(),
        reasonCodes = listOf(reasonCode),
        validity = EvidenceValidity(
            freshness = Freshness.UNKNOWN,
            completeness = EvidenceCompleteness.NOT_ASSESSED,
            captureTimeMonotonicMs = null,
            validUntilMonotonicMs = null,
            missingOrUncertainReasons = listOf(reasonCode),
        ),
        validUntilMonotonicMs = 0L,
    )
}
