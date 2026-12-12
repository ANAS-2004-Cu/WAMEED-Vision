package com.wameed.vision.features.spatialsafety

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceReference
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.WalkableAreaState
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EvidenceValidityNormalizer
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.spatial.SafetyAlertDirective
import com.wameed.vision.core.contracts.spatial.SafetySupervisorService
import com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment
import com.wameed.vision.core.contracts.spatial.SpatialHazardCandidate
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.coordination.EventRouter
import com.wameed.vision.core.domain.SafetyDecisionRecord

/**
 * Sole preventive Safety Supervisor authority (`ADR-004`, `FR-056..058`, `SC-02`, `SC-03`).
 *
 * Strictly independent of Agent/LLM reasoning:
 * - Rejects stale, unknown, conflicting, or partial evidence from confirming clear regions (`FR-056`, `FR-057`).
 * - Prioritizes critical hazards (stairs/drop-offs/glass/overhead/approaching movers) and interrupts
 *   normal speech via [SpeechPolicyPort] (`P2-INT-003`).
 * - Never collapses safety truth into an `isSafe: Boolean`.
 */
private data class AnnouncedHazard(
    val candidateId: String,
    val category: HazardCategoryHint,
    val direction: RelativeDirection,
    val proximity: ProximityBand,
    val severity: HazardSeverity,
)

private class HazardAnnouncementTracker {
    private var previous: AnnouncedHazard? = null
    private var occurrence = 0L

    fun observe(current: AnnouncedHazard?, absenceConfirmed: Boolean): Long? {
        if (current == null) {
            if (absenceConfirmed) previous = null
            return null
        }
        val prior = previous
        if (prior == null) occurrence++
        previous = current
        return if (prior == null || isMeaningfulChange(prior, current)) occurrence else null
    }

    private fun isMeaningfulChange(prior: AnnouncedHazard, current: AnnouncedHazard): Boolean =
        prior.candidateId != current.candidateId ||
            prior.category != current.category ||
            current.severity.ordinal > prior.severity.ordinal ||
            proximityUrgency(current.proximity) > proximityUrgency(prior.proximity) ||
            current.direction != prior.direction

    private fun proximityUrgency(proximity: ProximityBand): Int = when (proximity) {
        ProximityBand.IMMEDIATE_CONTACT_RISK -> IMMEDIATE_PROXIMITY_URGENCY
        ProximityBand.NEAR -> NEAR_PROXIMITY_URGENCY
        ProximityBand.MID_RANGE -> MID_PROXIMITY_URGENCY
        ProximityBand.FAR -> FAR_PROXIMITY_URGENCY
        ProximityBand.UNKNOWN_PROXIMITY -> UNKNOWN_PROXIMITY_URGENCY
    }

    companion object {
        private const val IMMEDIATE_PROXIMITY_URGENCY = 4
        private const val NEAR_PROXIMITY_URGENCY = 3
        private const val MID_PROXIMITY_URGENCY = 2
        private const val FAR_PROXIMITY_URGENCY = 1
        private const val UNKNOWN_PROXIMITY_URGENCY = 0
    }
}

class DefaultSafetySupervisor(
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val contextStore: ContextStore,
    private val speechPolicy: SpeechPolicyPort,
    private val eventRouter: EventRouter? = null,
    private val alertValidityWindowMs: Long = DEFAULT_ALERT_VALIDITY_MS,
) : SafetySupervisorService {

    private val hazardAnnouncementTracker = HazardAnnouncementTracker()

    override fun evaluate(
        assessment: SpatialFrameAssessment,
        correlationId: CorrelationId,
    ): AppResult<SafetyAlertDirective> {
        val nowMs = clock.monotonicMillis()
        val validity = EvidenceValidityNormalizer.reevaluate(assessment.validity, nowMs)
        val validUntilMs = validity.validUntilMonotonicMs ?: (assessment.captureTimeMonotonicMs + alertValidityWindowMs)
        val evidenceRefs = listOf(
            EvidenceReference(
                eventId = EventId("spatial-${assessment.sourceSequence}"),
                source = PRODUCER_ID,
                captureTimeMonotonicMs = assessment.captureTimeMonotonicMs,
            ),
        )

        val directive = resolveDirective(assessment, correlationId, validity, evidenceRefs, validUntilMs)

        val recordValidUntilMs = when (directive.decisionState) {
            SafetyDecisionState.INSUFFICIENT_EVIDENCE,
            SafetyDecisionState.CONFLICTING_EVIDENCE,
            -> maxOf(validUntilMs, nowMs + alertValidityWindowMs)
            else -> validUntilMs
        }

        val recordResult = contextStore.recordSafetyDecision(
            sessionId = assessment.sessionId,
            sourceId = PRODUCER_ID,
            sourceSequence = assessment.sourceSequence,
            record = SafetyDecisionRecord(
                decisionState = directive.decisionState,
                severity = if (directive.decisionState == SafetyDecisionState.HAZARD_DETECTED ||
                    directive.decisionState == SafetyDecisionState.POTENTIAL_HAZARD ||
                    directive.decisionState == SafetyDecisionState.CONFLICTING_EVIDENCE
                ) {
                    directive.severity
                } else {
                    null
                },
                evidenceRefs = directive.evidenceRefs,
                reasonCodes = directive.reasonCodes,
                validity = directive.validity,
                validUntilMonotonicMs = recordValidUntilMs,
            ),
        )
        if (recordResult is AppResult.Failure) {
            return recordResult
        }

        dispatchHazardAnnouncement(assessment, directive, nowMs)
        publishSafetyEvent(assessment, directive, nowMs)
        return AppResult.Success(directive)
    }

    private fun resolveDirective(
        assessment: SpatialFrameAssessment,
        correlationId: CorrelationId,
        validity: EvidenceValidity,
        evidenceRefs: List<EvidenceReference>,
        validUntilMs: Long,
    ): SafetyAlertDirective = when {
        validity.freshness == Freshness.CONFLICT ||
            assessment.walkableArea.state == WalkableAreaState.CONFLICTING -> buildConflictDirective(
            assessment, correlationId, validity, evidenceRefs, validUntilMs,
        )
        validity.freshness != Freshness.FRESH -> buildInsufficientDirective(
            correlationId, validity, evidenceRefs, validUntilMs, "EVIDENCE_${validity.freshness.name}",
        )
        assessment.hazardCandidates.isNotEmpty() -> buildHazardDirective(
            assessment, correlationId, validity, evidenceRefs, validUntilMs,
        )
        validity.completeness == EvidenceCompleteness.COMPLETE -> buildNoHazardObservedDirective(
            correlationId, validity, evidenceRefs, validUntilMs,
        )
        else -> buildInsufficientDirective(
            correlationId, validity, evidenceRefs, validUntilMs, "PARTIAL_EVIDENCE_NO_CONFIRMATION",
        )
    }

    private fun buildHazardDirective(
        assessment: SpatialFrameAssessment,
        correlationId: CorrelationId,
        validity: EvidenceValidity,
        evidenceRefs: List<EvidenceReference>,
        validUntilMs: Long,
    ): SafetyAlertDirective {
        val ranked = assessment.hazardCandidates.maxBy { scoreCandidateUrgency(it) }
        val severity = classifySeverity(ranked)
        val decisionState = if (validity.completeness == EvidenceCompleteness.PARTIAL ||
            ranked.confidence.score < HIGH_CONFIDENCE_THRESHOLD
        ) {
            SafetyDecisionState.POTENTIAL_HAZARD
        } else {
            SafetyDecisionState.HAZARD_DETECTED
        }
        return SafetyAlertDirective(
            alertId = idGenerator.nextOperationId(),
            correlationId = correlationId,
            decisionState = decisionState,
            severity = severity,
            direction = ranked.direction,
            proximityBand = ranked.proximityBand,
            reasonCodes = listOf(ranked.categoryHint.name, ranked.proximityBand.name, ranked.direction.name),
            evidenceRefs = evidenceRefs,
            validity = validity,
            validUntilMonotonicMs = validUntilMs,
            userGuidanceKey = buildHazardSpeechKey(ranked, severity),
        )
    }

    private fun buildConflictDirective(
        assessment: SpatialFrameAssessment,
        correlationId: CorrelationId,
        validity: EvidenceValidity,
        evidenceRefs: List<EvidenceReference>,
        validUntilMs: Long,
    ): SafetyAlertDirective {
        val topCandidate = assessment.hazardCandidates.maxByOrNull { scoreCandidateUrgency(it) }
        return SafetyAlertDirective(
            alertId = idGenerator.nextOperationId(),
            correlationId = correlationId,
            decisionState = SafetyDecisionState.CONFLICTING_EVIDENCE,
            severity = if (topCandidate != null) HazardSeverity.HIGH else HazardSeverity.MEDIUM,
            direction = topCandidate?.direction ?: RelativeDirection.UNKNOWN_DIRECTION,
            proximityBand = topCandidate?.proximityBand ?: ProximityBand.UNKNOWN_PROXIMITY,
            reasonCodes = (validity.missingOrUncertainReasons + "CONFLICTING_SPATIAL_EVIDENCE").distinct(),
            evidenceRefs = evidenceRefs,
            validity = validity,
            validUntilMonotonicMs = validUntilMs,
            userGuidanceKey = "DISCLOSE_CONFLICTING_EVIDENCE",
        )
    }

    private fun buildInsufficientDirective(
        correlationId: CorrelationId,
        validity: EvidenceValidity,
        evidenceRefs: List<EvidenceReference>,
        validUntilMs: Long,
        reason: String,
    ): SafetyAlertDirective = SafetyAlertDirective(
        alertId = idGenerator.nextOperationId(),
        correlationId = correlationId,
        decisionState = SafetyDecisionState.INSUFFICIENT_EVIDENCE,
        severity = HazardSeverity.LOW,
        direction = RelativeDirection.UNKNOWN_DIRECTION,
        proximityBand = ProximityBand.UNKNOWN_PROXIMITY,
        reasonCodes = (validity.missingOrUncertainReasons + reason).distinct(),
        evidenceRefs = evidenceRefs,
        validity = validity,
        validUntilMonotonicMs = validUntilMs,
        userGuidanceKey = "DISCLOSE_INSUFFICIENT_EVIDENCE",
    )

    private fun buildNoHazardObservedDirective(
        correlationId: CorrelationId,
        validity: EvidenceValidity,
        evidenceRefs: List<EvidenceReference>,
        validUntilMs: Long,
    ): SafetyAlertDirective = SafetyAlertDirective(
        alertId = idGenerator.nextOperationId(),
        correlationId = correlationId,
        decisionState = SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION,
        severity = HazardSeverity.LOW,
        direction = RelativeDirection.CENTER_AHEAD,
        proximityBand = ProximityBand.FAR,
        reasonCodes = listOf("NO_HAZARD_OBSERVED_IN_VALID_REGION"),
        evidenceRefs = evidenceRefs,
        validity = validity,
        validUntilMonotonicMs = validUntilMs,
        userGuidanceKey = "NO_HAZARD_OBSERVED_WITH_CAVEAT",
    )

    private fun dispatchSpeechIfNeeded(directive: SafetyAlertDirective, nowMs: Long) {
        when (directive.decisionState) {
            SafetyDecisionState.HAZARD_DETECTED,
            SafetyDecisionState.POTENTIAL_HAZARD,
            SafetyDecisionState.CONFLICTING_EVIDENCE, -> {
                val speechPriority = if (directive.severity == HazardSeverity.CRITICAL ||
                    directive.severity == HazardSeverity.HIGH
                ) {
                    SpeechPriorityClass.CRITICAL_SAFETY_ALERT
                } else {
                    SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE
                }
                val speechDirective = SpeechDirective(
                    messageId = idGenerator.nextOperationId(),
                    correlationId = directive.correlationId,
                    priorityClass = speechPriority,
                    interruptible = speechPriority != SpeechPriorityClass.CRITICAL_SAFETY_ALERT,
                    deduplicationKey = directive.userGuidanceKey,
                    textPayload = "${directive.decisionState.name}: ${directive.reasonCodes.joinToString(" ")}",
                    createdAtMonotonicMs = nowMs,
                    validUntilMonotonicMs = directive.validUntilMonotonicMs,
                    escalationRank = directive.severity.ordinal + 1,
                )
                if (speechPriority == SpeechPriorityClass.CRITICAL_SAFETY_ALERT) {
                    speechPolicy.interruptActiveForCriticalAlert(speechDirective)
                } else {
                    speechPolicy.submit(speechDirective)
                }
            }
            SafetyDecisionState.INSUFFICIENT_EVIDENCE,
            SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION, -> Unit
        }
    }

    private fun dispatchHazardAnnouncement(
        assessment: SpatialFrameAssessment,
        directive: SafetyAlertDirective,
        nowMs: Long,
    ) {
        val hazardToAnnounce = assessment.hazardCandidates.maxByOrNull(::scoreCandidateUrgency)?.toAnnouncedHazard()
        val absenceConfirmed = directive.decisionState == SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION
        val occurrence = hazardAnnouncementTracker.observe(hazardToAnnounce, absenceConfirmed)
        if (occurrence != null) {
            val eventDirective = directive.copy(userGuidanceKey = "${directive.userGuidanceKey}_E$occurrence")
            dispatchSpeechIfNeeded(eventDirective, nowMs)
        }
    }

    private fun SpatialHazardCandidate.toAnnouncedHazard(): AnnouncedHazard = AnnouncedHazard(
        candidateId = candidateId,
        category = categoryHint,
        direction = direction,
        proximity = proximityBand,
        severity = classifySeverity(this),
    )

    private fun buildHazardSpeechKey(candidate: SpatialHazardCandidate, severity: HazardSeverity): String =
        "ALERT_${candidate.candidateId}_${candidate.categoryHint.name}_${candidate.direction.name}_" +
            "${candidate.proximityBand.name}_${severity.name}"

    private fun publishSafetyEvent(
        assessment: SpatialFrameAssessment,
        directive: SafetyAlertDirective,
        nowMs: Long,
    ) {
        eventRouter?.publish(
            EventEnvelope(
                eventId = idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_TYPE_SAFETY_DECISION,
                producer = PRODUCER_ID,
                sessionId = assessment.sessionId,
                correlationId = directive.correlationId,
                captureTimeMonotonicMs = assessment.captureTimeMonotonicMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = clock.wallClockMillis(),
                sourceSequence = assessment.sourceSequence,
                coordinateFrame = CoordinateFrame.IMAGE_FRAME,
                validity = directive.validity,
                status = directive.decisionState.name,
                payload = directive,
            ),
        )
    }

    private fun scoreCandidateUrgency(candidate: SpatialHazardCandidate): Int {
        val categoryWeight = when (candidate.categoryHint) {
            HazardCategoryHint.STAIRS_DOWN, HazardCategoryHint.DROP_OFF_EDGE -> URGENCY_DROP_OFF
            HazardCategoryHint.MOVING_VEHICLE_OR_CART -> URGENCY_VEHICLE
            HazardCategoryHint.GLASS_BARRIER, HazardCategoryHint.OVERHEAD_OBSTACLE -> URGENCY_BARRIER
            HazardCategoryHint.STAIRS_UP -> URGENCY_STAIRS_UP
            else -> URGENCY_GENERAL
        }
        val proximityWeight = when (candidate.proximityBand) {
            ProximityBand.IMMEDIATE_CONTACT_RISK -> URGENCY_PROXIMITY_IMMEDIATE
            ProximityBand.NEAR -> URGENCY_PROXIMITY_NEAR
            ProximityBand.MID_RANGE -> URGENCY_PROXIMITY_MID
            else -> 0
        }
        val dynamicBonus = if (candidate.isDynamicMoving == true) URGENCY_DYNAMIC_BONUS else 0
        return categoryWeight + proximityWeight + dynamicBonus
    }

    private fun classifySeverity(candidate: SpatialHazardCandidate): HazardSeverity = when {
        candidate.categoryHint in CRITICAL_HAZARD_CATEGORIES &&
            candidate.proximityBand in setOf(ProximityBand.IMMEDIATE_CONTACT_RISK, ProximityBand.NEAR) ->
            HazardSeverity.CRITICAL
        candidate.proximityBand == ProximityBand.IMMEDIATE_CONTACT_RISK -> HazardSeverity.CRITICAL
        candidate.categoryHint in HIGH_HAZARD_CATEGORIES &&
            candidate.proximityBand == ProximityBand.NEAR -> HazardSeverity.HIGH
        candidate.isDynamicMoving == true && candidate.proximityBand == ProximityBand.NEAR -> HazardSeverity.HIGH
        candidate.proximityBand == ProximityBand.NEAR -> HazardSeverity.MEDIUM
        else -> HazardSeverity.LOW
    }

    companion object {
        const val PRODUCER_ID = "features.spatialsafety.supervisor"
        const val EVENT_TYPE_SAFETY_DECISION = "safety.decision.issued"
        const val DEFAULT_ALERT_VALIDITY_MS = 500L
        private const val HIGH_CONFIDENCE_THRESHOLD = 0.55
        private const val URGENCY_DROP_OFF = 50
        private const val URGENCY_VEHICLE = 45
        private const val URGENCY_BARRIER = 35
        private const val URGENCY_STAIRS_UP = 30
        private const val URGENCY_GENERAL = 15
        private const val URGENCY_PROXIMITY_IMMEDIATE = 40
        private const val URGENCY_PROXIMITY_NEAR = 25
        private const val URGENCY_PROXIMITY_MID = 10
        private const val URGENCY_DYNAMIC_BONUS = 15
        private val CRITICAL_HAZARD_CATEGORIES = setOf(
            HazardCategoryHint.STAIRS_DOWN,
            HazardCategoryHint.DROP_OFF_EDGE,
            HazardCategoryHint.MOVING_VEHICLE_OR_CART,
        )
        private val HIGH_HAZARD_CATEGORIES = setOf(
            HazardCategoryHint.GLASS_BARRIER,
            HazardCategoryHint.OVERHEAD_OBSTACLE,
            HazardCategoryHint.STAIRS_UP,
        )
    }
}
