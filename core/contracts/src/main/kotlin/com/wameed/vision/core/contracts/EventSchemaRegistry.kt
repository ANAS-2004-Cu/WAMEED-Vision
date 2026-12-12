package com.wameed.vision.core.contracts

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import java.util.concurrent.ConcurrentHashMap

/**
 * Schema contract for a registered [EventEnvelope.eventType].
 */
data class EventSchemaDefinition(
    val eventType: String,
    val supportedVersions: Set<String>,
    val allowedStatuses: Set<String>,
    val requiresValidity: Boolean = false,
    val requiresPayloadOrRef: Boolean = false,
) {
    init {
        require(eventType.isNotBlank()) { "eventType must not be blank" }
        require(supportedVersions.isNotEmpty()) { "supportedVersions must not be empty" }
        require(allowedStatuses.isNotEmpty()) { "allowedStatuses must not be empty" }
    }
}

/**
 * Registry of supported event schemas, versions, and allowed schema-level `status` tokens.
 */
class EventSchemaRegistry {
    private val definitions = ConcurrentHashMap<String, EventSchemaDefinition>()

    fun register(definition: EventSchemaDefinition) {
        definitions[definition.eventType] = definition
    }

    fun get(eventType: String): EventSchemaDefinition? = definitions[eventType]

    fun isRegistered(eventType: String): Boolean = definitions.containsKey(eventType)

    fun registeredTypes(): Set<String> = definitions.keys.toSet()

    companion object {
        const val DEFAULT_SCHEMA_VERSION = "1.0.0"

        /**
         * Pre-populated registry covering baseline WAMEED-Vision core event types.
         */
        fun withDefaultSchemas(): EventSchemaRegistry = EventSchemaRegistry().apply {
            val observationStatuses = setOf("OBSERVED", "DEGRADED", "NO_SIGNAL", "ERROR")
            baselineCoreSchemas(observationStatuses).forEach(::register)
            wp05FeatureSchemas(observationStatuses).forEach(::register)
            wp06VoiceSchemas().forEach(::register)
            wp07aPersistenceSchemas().forEach(::register)
            wp07bMemorySchemas().forEach(::register)
            wp08NavigationSchemas().forEach(::register)
            wp09AgentSchemas().forEach(::register)
        }

        private fun baselineCoreSchemas(observationStatuses: Set<String>): List<EventSchemaDefinition> = listOf(
            EventSchemaDefinition(
                eventType = "perception.frame.captured",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("CAPTURED", "DROPPED", "ERROR"),
                requiresValidity = true,
                requiresPayloadOrRef = true,
            ),
            EventSchemaDefinition(
                eventType = "perception.detection.result",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = observationStatuses,
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "spatial.safety.decision",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("EVALUATED", "DEGRADED", "INDETERMINATE", "ERROR"),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "coordination.task.lifecycle",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "EMITTED",
                    "ACCEPTED",
                    "CANCEL_REQUESTED",
                    "CANCELLED_CONFIRMED",
                    "COMPLETED",
                    "FAILED",
                ),
                requiresValidity = false,
            ),
            EventSchemaDefinition(
                eventType = "voice.command.transcript",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("TRANSCRIBED", "PARTIAL", "NO_SPEECH", "ERROR"),
                requiresValidity = true,
            ),
        )

        private fun wp05FeatureSchemas(observationStatuses: Set<String>): List<EventSchemaDefinition> = listOf(
            EventSchemaDefinition(
                eventType = "perception.batch.completed",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = observationStatuses,
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "perception.ocr.completed",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("COMPLETED", "DEGRADED", "NO_TEXT", "ERROR"),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "spatial.assessment.updated",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("ASSESSED", "DEGRADED", "CONFLICT", "INSUFFICIENT_EVIDENCE", "ERROR"),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "safety.decision.issued",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "HAZARD_DETECTED",
                    "POTENTIAL_HAZARD",
                    "INSUFFICIENT_EVIDENCE",
                    "CONFLICTING_EVIDENCE",
                    "NO_HAZARD_OBSERVED_IN_VALID_REGION",
                    "ERROR",
                ),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "speech.directive.dispatched",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("QUEUED", "STARTED", "INTERRUPTED", "COMPLETED", "CANCELLED", "EXPIRED"),
                requiresValidity = false,
            ),
        )

        private fun wp06VoiceSchemas(): List<EventSchemaDefinition> = listOf(
            EventSchemaDefinition(
                eventType = "voice.utterance.recognized",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("RECOGNIZED", "PARTIAL", "NO_SPEECH", "PERMISSION_DENIED", "ERROR"),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "voice.dialogue.turn.completed",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "RESPONDED",
                    "CLARIFICATION_REQUESTED",
                    "INTERRUPTED",
                    "CANCELLED",
                    "EXPIRED_CONTEXT",
                    "UNKNOWN_INTENT",
                    "ERROR",
                ),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "voice.tts.status.changed",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("SPOKEN", "INTERRUPTED", "DEGRADED_FALLBACK", "UNAVAILABLE", "FAILED"),
                requiresValidity = false,
            ),
        )

        private fun wp07aPersistenceSchemas(): List<EventSchemaDefinition> = listOf(
            EventSchemaDefinition(
                eventType = "memory.object.save.completed",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("COMMITTED", "ROLLED_BACK", "FAILED"),
                requiresValidity = false,
            ),
            EventSchemaDefinition(
                eventType = "memory.consent.revoked",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("REVOKED"),
                requiresValidity = false,
            ),
            EventSchemaDefinition(
                eventType = "memory.deletion.completed",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("COMPLETED", "DELETION_INCOMPLETE", "FAILED"),
                requiresValidity = false,
            ),
        )

        private fun wp07bMemorySchemas(): List<EventSchemaDefinition> = listOf(
            EventSchemaDefinition(
                eventType = "memory.object.match.evaluated",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "UNIQUE_MATCH",
                    "MULTIPLE_MATCHES",
                    "NO_MATCH",
                    "INSUFFICIENT_EVIDENCE",
                    "ERROR",
                ),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "memory.person.match.evaluated",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "UNIQUE_MATCH",
                    "NO_MATCH",
                    "INSUFFICIENT_EVIDENCE",
                    "CONSENT_REVOKED",
                    "ERROR",
                ),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "memory.place.match.evaluated",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "UNIQUE_MATCH",
                    "MULTIPLE_MATCHES",
                    "NO_MATCH",
                    "INSUFFICIENT_EVIDENCE",
                    "ERROR",
                ),
                requiresValidity = true,
            ),
        )

        private fun wp08NavigationSchemas(): List<EventSchemaDefinition> = listOf(
            EventSchemaDefinition(
                eventType = "navigation.localization.updated",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "LOCALIZED_CONFIRMED",
                    "LOCALIZED_DEGRADED",
                    "AMBIGUOUS_CORRIDOR",
                    "FLOOR_TRANSITION_UNCERTAIN",
                    "LOCALIZATION_LOST",
                    "UNMAPPED_ENVIRONMENT",
                    "ERROR",
                ),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "navigation.guidance.issued",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "GUIDANCE_ISSUED",
                    "HOLD_SAFETY_OVERRIDE",
                    "HOLD_UNCERTAIN",
                    "RELOCALIZATION_REQUIRED",
                    "ARRIVED",
                    "ERROR",
                ),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "navigation.localization.lost",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf(
                    "AMBIGUOUS_CORRIDOR",
                    "FLOOR_TRANSITION_UNCERTAIN",
                    "LOCALIZATION_LOST",
                    "SESSION_INVALIDATED",
                    "ERROR",
                ),
                requiresValidity = true,
            ),
        )

        private fun wp09AgentSchemas(): List<EventSchemaDefinition> = listOf(
            EventSchemaDefinition(
                eventType = "agent.task.requested",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("REQUESTED", "REJECTED_UNTRUSTED", "ERROR"),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "agent.tool.invoked",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("COMPLETED", "PARTIAL", "FAILED", "REJECTED", "TIMED_OUT", "CANCELLED"),
                requiresValidity = true,
            ),
            EventSchemaDefinition(
                eventType = "agent.response.composed",
                supportedVersions = setOf(DEFAULT_SCHEMA_VERSION),
                allowedStatuses = setOf("COMPLETED", "PARTIAL", "FAILED", "REJECTED", "TIMED_OUT", "CANCELLED"),
                requiresValidity = true,
            ),
        )
    }
}

/**
 * Validates incoming [EventEnvelope] instances against [EventSchemaRegistry] (`P2-INT-019`).
 *
 * Unknown event types, unsupported `schemaVersion`s, or unknown/disallowed `event.status`
 * values are rejected cleanly as `AppResult.Failure` with [ErrorCategory.DATA_ERROR] without
 * crashing or treating unknown statuses as success.
 */
class EventValidator(
    private val registry: EventSchemaRegistry,
    private val clock: Clock,
) {
    fun <T : ContractPayload> validate(envelope: EventEnvelope<T>): AppResult<EventEnvelope<T>> {
        val nowMs = clock.monotonicMillis()
        val schema = validateHeaderAndLookup(envelope, nowMs)
            ?: return AppResult.Failure(
                dataError(
                    code = if (envelope.eventType.isBlank()) "BLANK_EVENT_TYPE" else "UNKNOWN_EVENT_TYPE",
                    envelope = envelope,
                    nowMs = nowMs,
                    message = "Unregistered or blank eventType '${envelope.eventType}'",
                ),
            )

        val structuralError = validateAgainstSchema(envelope, schema, nowMs)
        return if (structuralError != null) {
            AppResult.Failure(structuralError)
        } else {
            AppResult.Success(envelope)
        }
    }

    private fun <T : ContractPayload> validateHeaderAndLookup(
        envelope: EventEnvelope<T>,
        nowMs: Long,
    ): EventSchemaDefinition? {
        if (envelope.eventType.isBlank() || nowMs < Long.MIN_VALUE) {
            return null
        }
        return registry.get(envelope.eventType)
    }

    private fun <T : ContractPayload> validateAgainstSchema(
        envelope: EventEnvelope<T>,
        schema: EventSchemaDefinition,
        nowMs: Long,
    ): DomainError? = when {
        envelope.producer.isBlank() -> dataError(
            code = "BLANK_PRODUCER",
            envelope = envelope,
            nowMs = nowMs,
            message = "Event producer must not be blank",
        )
        envelope.sourceSequence < 0L -> dataError(
            code = "INVALID_SOURCE_SEQUENCE",
            envelope = envelope,
            nowMs = nowMs,
            message = "Event sourceSequence must be non-negative, got ${envelope.sourceSequence}",
        )
        envelope.schemaVersion !in schema.supportedVersions -> dataError(
            code = "UNSUPPORTED_SCHEMA_VERSION",
            envelope = envelope,
            nowMs = nowMs,
            message = "Unsupported schemaVersion '${envelope.schemaVersion}' for '${envelope.eventType}'",
        )
        envelope.status.isBlank() || envelope.status !in schema.allowedStatuses -> dataError(
            code = "DISALLOWED_EVENT_STATUS",
            envelope = envelope,
            nowMs = nowMs,
            message = "Disallowed event.status '${envelope.status}' for '${envelope.eventType}'",
        )
        schema.requiresValidity && envelope.validity == null -> dataError(
            code = "MISSING_EVIDENCE_VALIDITY",
            envelope = envelope,
            nowMs = nowMs,
            message = "Schema '${envelope.eventType}' requires non-null EvidenceValidity",
        )
        schema.requiresPayloadOrRef && envelope.payload == null && envelope.payloadRef == null -> dataError(
            code = "MISSING_PAYLOAD_AND_REF",
            envelope = envelope,
            nowMs = nowMs,
            message = "Schema '${envelope.eventType}' requires payload or payloadRef",
        )
        else -> null
    }

    private fun dataError(
        code: String,
        envelope: EventEnvelope<*>,
        nowMs: Long,
        message: String,
    ): DomainError = DomainError(
        errorCode = code,
        category = ErrorCategory.DATA_ERROR,
        recoverable = false,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.ISOLATE,
        taskId = envelope.taskId,
        source = "EventValidator",
        occurredAtMonotonicMs = nowMs,
        diagnosticMessage = message,
    )
}
