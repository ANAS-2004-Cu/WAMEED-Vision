package com.wameed.vision.features.navigation

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.IdGenerator
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.common.WalkableAreaState
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.EventEnvelope
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.navigation.GuidanceActionType
import com.wameed.vision.core.contracts.navigation.IndoorNavigationPort
import com.wameed.vision.core.contracts.navigation.LocalizationEstimationRequest
import com.wameed.vision.core.contracts.navigation.LocalizationStatus
import com.wameed.vision.core.contracts.navigation.NavigationGuidanceDecision
import com.wameed.vision.core.contracts.navigation.NavigationGuidanceRequest
import com.wameed.vision.core.contracts.navigation.NavigationStep
import com.wameed.vision.core.contracts.navigation.UserLocalizationEstimate
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.coordination.ContextStore
import com.wameed.vision.core.coordination.ContextUpdate
import com.wameed.vision.core.coordination.EventRouter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class NavigationServiceCollaborators(
    val clock: Clock,
    val idGenerator: IdGenerator,
    val estimator: IndoorLocalizationEstimator,
    val router: KnownPlaceGraphRouter = KnownPlaceGraphRouter(),
    val contextStore: ContextStore,
    val eventRouter: EventRouter? = null,
    val speechPolicy: SpeechPolicyPort? = null,
)

/**
 * Safety-gated known-environment indoor navigation coordinator (`ADR-004`, `FR-012..018`, `AT-06`).
 *
 * Separates route proposal from safety authority: `SafetySupervisor` hazard or uncertainty states
 * always override movement guidance via [GuidanceActionType.HOLD_POSITION_SAFETY_OVERRIDE].
 */
class SafetyGatedNavigationService(
    private val deps: NavigationServiceCollaborators,
) : IndoorNavigationPort {

    private data class SafetyGateStatus(
        val approved: Boolean,
        val overrideReason: String?,
    )

    private val seq = AtomicLong(0L)
    private val invalidatedSessions = ConcurrentHashMap<String, String>()

    override fun estimateLocalization(request: LocalizationEstimationRequest): AppResult<UserLocalizationEstimate> {
        val raw = deps.estimator.estimate(request)
        val invalidatedReason = invalidatedSessions[request.sessionId.value]
        val estimate = if (invalidatedReason != null) {
            raw.copy(
                status = LocalizationStatus.LOCALIZATION_LOST,
                regionId = null,
                nearestAnchorId = null,
                coordinateFrame = CoordinateFrame.UNKNOWN,
                validity = raw.validity.copy(
                    freshness = Freshness.STALE,
                    completeness = EvidenceCompleteness.PARTIAL,
                    missingOrUncertainReasons = (raw.uncertaintyReasons + invalidatedReason).distinct(),
                ),
                uncertaintyReasons = (raw.uncertaintyReasons + invalidatedReason).distinct(),
            )
        } else {
            invalidatedSessions.remove(request.sessionId.value)
            raw
        }

        if (deps.contextStore.activeSessionId() == request.sessionId) {
            deps.contextStore.putContext(
                ContextUpdate(
                    key = CONTEXT_KEY_LOCALIZATION,
                    sourceId = PRODUCER_ID,
                    sessionId = request.sessionId,
                    sourceSequence = seq.incrementAndGet(),
                    captureTimeMonotonicMs = request.nowMonotonicMs,
                    validUntilMonotonicMs = estimate.validity.validUntilMonotonicMs
                        ?: (request.nowMonotonicMs + DEFAULT_VALID_WINDOW_MS),
                    completeness = estimate.validity.completeness,
                    value = estimate,
                    missingOrUncertainReasons = estimate.uncertaintyReasons,
                ),
            )
        }
        publishLocalizationEvents(estimate)
        return AppResult.Success(estimate)
    }

    override fun evaluateGuidance(request: NavigationGuidanceRequest): AppResult<NavigationGuidanceDecision> {
        invalidatedSessions.remove(request.sessionId.value)
        val locRes = estimateLocalization(
            LocalizationEstimationRequest(
                sessionId = request.sessionId,
                placeId = request.placeId,
                knownPlace = request.knownPlace,
                placeMatchOutcome = request.placeMatchOutcome,
                observedLandmarks = request.observedLandmarks,
                motionSample = request.motionSample,
                coordinateTransform = request.coordinateTransform,
                unverifiedFloorTransitionDetected = request.unverifiedFloorTransitionDetected,
                nowMonotonicMs = request.nowMonotonicMs,
            ),
        )
        return when (locRes) {
            is AppResult.Failure -> locRes
            is AppResult.Success -> buildGatedDecision(request, locRes.value)
        }
    }

    override fun invalidateStaleLocalization(sessionId: SessionId, reason: String) {
        val normalizedReason = reason.ifBlank { "STALE_LOCALIZATION_INVALIDATED" }
        invalidatedSessions[sessionId.value] = normalizedReason
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_LOCALIZATION_LOST,
                producer = PRODUCER_ID,
                sessionId = sessionId,
                correlationId = deps.idGenerator.nextCorrelationId(),
                captureTimeMonotonicMs = nowMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = EvidenceValidity(
                    Freshness.STALE,
                    EvidenceCompleteness.PARTIAL,
                    nowMs,
                    nowMs,
                    listOf(normalizedReason),
                ),
                status = "SESSION_INVALIDATED",
                payload = null,
            ),
        )
    }

    private fun buildGatedDecision(
        request: NavigationGuidanceRequest,
        localization: UserLocalizationEstimate,
    ): AppResult<NavigationGuidanceDecision> {
        val safetyGate = evaluateSafetyGate(request)
        val decision = when {
            !safetyGate.approved -> NavigationGuidanceDecision(
                placeId = request.placeId,
                mapVersionId = localization.mapVersionId,
                localization = localization,
                action = GuidanceActionType.HOLD_POSITION_SAFETY_OVERRIDE,
                remainingSteps = emptyList(),
                safetyApproved = false,
                safetyOverrideReason = safetyGate.overrideReason,
                spokenGuidanceDirective = null,
                validity = localization.validity,
            )
            localization.status in LOSS_OR_AMBIGUOUS_STATUSES -> NavigationGuidanceDecision(
                placeId = request.placeId,
                mapVersionId = localization.mapVersionId,
                localization = localization,
                action = if (localization.status == LocalizationStatus.FLOOR_TRANSITION_UNCERTAIN ||
                    localization.status == LocalizationStatus.UNMAPPED_ENVIRONMENT
                ) {
                    GuidanceActionType.HOLD_POSITION_UNCERTAIN_LOCATION
                } else {
                    GuidanceActionType.RELOCALIZATION_REQUIRED
                },
                remainingSteps = emptyList(),
                safetyApproved = true,
                safetyOverrideReason = localization.uncertaintyReasons.firstOrNull(),
                spokenGuidanceDirective = buildSpokenCue(
                    request.nowMonotonicMs,
                    "uncertain-${request.placeId}-${localization.status.name}",
                    "Location uncertain; pause for relocalization.",
                ),
                validity = localization.validity,
            )
            localization.coordinateFrame == CoordinateFrame.UNKNOWN -> NavigationGuidanceDecision(
                placeId = request.placeId,
                mapVersionId = localization.mapVersionId,
                localization = localization,
                action = GuidanceActionType.HOLD_POSITION_UNCERTAIN_LOCATION,
                remainingSteps = emptyList(),
                safetyApproved = true,
                safetyOverrideReason = "UNCALIBRATED_COORDINATE_TRANSFORM",
                spokenGuidanceDirective = buildSpokenCue(
                    request.nowMonotonicMs,
                    "uncalibrated-${request.placeId}",
                    "Orientation not calibrated; hold position.",
                ),
                validity = localization.validity,
            )
            else -> computeApprovedRouteDecision(request, localization)
        }
        decision.spokenGuidanceDirective?.let { deps.speechPolicy?.submit(it) }
        publishGuidanceIssued(request.sessionId, decision)
        return AppResult.Success(decision)
    }

    private fun computeApprovedRouteDecision(
        request: NavigationGuidanceRequest,
        localization: UserLocalizationEstimate,
    ): NavigationGuidanceDecision {
        val place = request.knownPlace
        val regionId = localization.regionId
        if (place == null || regionId == null) {
            return NavigationGuidanceDecision(
                placeId = request.placeId,
                mapVersionId = localization.mapVersionId,
                localization = localization,
                action = GuidanceActionType.RELOCALIZATION_REQUIRED,
                remainingSteps = emptyList(),
                safetyApproved = true,
                safetyOverrideReason = "PLACE_OR_REGION_UNAVAILABLE",
                validity = localization.validity,
            )
        }
        val plan = deps.router.computeRoute(place, regionId, request.destinationRegionId, request.blockedRegionIds)
        val action: GuidanceActionType
        val steps: List<NavigationStep>
        val spokenText: String
        when {
            plan.arrived -> {
                action = GuidanceActionType.ARRIVED_AT_DESTINATION
                steps = emptyList()
                spokenText = "Arrived at ${request.destinationRegionId}."
            }
            !plan.reachable -> {
                action = GuidanceActionType.HOLD_POSITION_UNCERTAIN_LOCATION
                steps = emptyList()
                spokenText = "Route blocked; cannot reach destination safely."
            }
            else -> {
                val first = plan.steps.first()
                action = first.proposedAction
                steps = plan.steps
                spokenText = first.transitionHint
            }
        }
        return NavigationGuidanceDecision(
            placeId = request.placeId,
            mapVersionId = localization.mapVersionId,
            localization = localization,
            action = action,
            remainingSteps = steps,
            safetyApproved = true,
            spokenGuidanceDirective = buildSpokenCue(
                request.nowMonotonicMs,
                "nav-${request.placeId}-${action.name}",
                spokenText,
            ),
            validity = localization.validity,
        )
    }

    private fun evaluateSafetyGate(request: NavigationGuidanceRequest): SafetyGateStatus {
        val directive = request.latestSafetyDirective
        val spatial = request.latestSpatialAssessment
        return when {
            directive != null -> evaluateDirectiveSafety(directive, request.nowMonotonicMs)
            spatial != null -> evaluateSpatialSafety(spatial)
            else -> evaluateStoreSafety(request.nowMonotonicMs)
        }
    }

    private fun evaluateDirectiveSafety(
        directive: com.wameed.vision.core.contracts.spatial.SafetyAlertDirective,
        nowMs: Long,
    ): SafetyGateStatus {
        val validNow = directive.validity.freshness == Freshness.FRESH &&
            directive.validUntilMonotonicMs >= nowMs
        val safetyClear = directive.decisionState == SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION
        return when {
            safetyClear && validNow -> SafetyGateStatus(approved = true, overrideReason = null)
            !validNow -> SafetyGateStatus(approved = false, overrideReason = "SAFETY_DIRECTIVE_STALE")
            else -> SafetyGateStatus(approved = false, overrideReason = "SAFETY_${directive.decisionState.name}")
        }
    }

    private fun evaluateSpatialSafety(
        spatial: com.wameed.vision.core.contracts.spatial.SpatialFrameAssessment,
    ): SafetyGateStatus {
        val spatialClear = spatial.hazardCandidates.isEmpty() &&
            spatial.walkableArea.state !in BLOCKED_WALKABLE_STATES &&
            spatial.validity.freshness == Freshness.FRESH
        return if (spatialClear) {
            SafetyGateStatus(approved = true, overrideReason = null)
        } else {
            SafetyGateStatus(approved = false, overrideReason = "SPATIAL_SAFETY_NOT_CLEAR")
        }
    }

    private fun evaluateStoreSafety(nowMs: Long): SafetyGateStatus {
        val storeRecord = deps.contextStore.currentSafetyDecision()
        val clearState = storeRecord.decisionState == SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION
        val storeClear = clearState &&
            storeRecord.validity.freshness == Freshness.FRESH &&
            storeRecord.validUntilMonotonicMs >= nowMs
        return if (storeClear) {
            SafetyGateStatus(approved = true, overrideReason = null)
        } else {
            SafetyGateStatus(approved = false, overrideReason = "CONTEXT_SAFETY_${storeRecord.decisionState.name}")
        }
    }

    private fun buildSpokenCue(nowMs: Long, key: String, text: String): SpeechDirective = SpeechDirective(
        messageId = deps.idGenerator.nextOperationId(),
        correlationId = deps.idGenerator.nextCorrelationId(),
        priorityClass = SpeechPriorityClass.USER_COMMAND_DIALOGUE,
        interruptible = true,
        deduplicationKey = key,
        textPayload = text,
        createdAtMonotonicMs = nowMs,
        validUntilMonotonicMs = nowMs + DEFAULT_VALID_WINDOW_MS,
    )

    private fun publishLocalizationEvents(estimate: UserLocalizationEstimate) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_LOCALIZATION_UPDATED,
                producer = PRODUCER_ID,
                sessionId = estimate.sessionId,
                correlationId = deps.idGenerator.nextCorrelationId(),
                captureTimeMonotonicMs = estimate.validity.captureTimeMonotonicMs ?: nowMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = estimate.validity,
                status = estimate.status.name,
                payload = estimate,
            ),
        )
        if (estimate.status in LOST_EVENT_STATUSES) {
            router.publish(
                EventEnvelope(
                    eventId = deps.idGenerator.nextEventId(),
                    schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                    eventType = EVENT_LOCALIZATION_LOST,
                    producer = PRODUCER_ID,
                    sessionId = estimate.sessionId,
                    correlationId = deps.idGenerator.nextCorrelationId(),
                    captureTimeMonotonicMs = estimate.validity.captureTimeMonotonicMs ?: nowMs,
                    producedAtMonotonicMs = nowMs,
                    producedAtWallClockMs = deps.clock.wallClockMillis(),
                    sourceSequence = seq.incrementAndGet(),
                    validity = estimate.validity,
                    status = estimate.status.name,
                    payload = estimate,
                ),
            )
        }
    }

    private fun publishGuidanceIssued(sessionId: SessionId, decision: NavigationGuidanceDecision) {
        val router = deps.eventRouter ?: return
        val nowMs = deps.clock.monotonicMillis()
        val statusToken = when {
            !decision.safetyApproved -> "HOLD_SAFETY_OVERRIDE"
            decision.action == GuidanceActionType.HOLD_POSITION_UNCERTAIN_LOCATION -> "HOLD_UNCERTAIN"
            decision.action == GuidanceActionType.RELOCALIZATION_REQUIRED -> "RELOCALIZATION_REQUIRED"
            decision.action == GuidanceActionType.ARRIVED_AT_DESTINATION -> "ARRIVED"
            else -> "GUIDANCE_ISSUED"
        }
        router.publish(
            EventEnvelope(
                eventId = deps.idGenerator.nextEventId(),
                schemaVersion = EventSchemaRegistry.DEFAULT_SCHEMA_VERSION,
                eventType = EVENT_GUIDANCE_ISSUED,
                producer = PRODUCER_ID,
                sessionId = sessionId,
                correlationId = deps.idGenerator.nextCorrelationId(),
                captureTimeMonotonicMs = decision.validity.captureTimeMonotonicMs ?: nowMs,
                producedAtMonotonicMs = nowMs,
                producedAtWallClockMs = deps.clock.wallClockMillis(),
                sourceSequence = seq.incrementAndGet(),
                validity = decision.validity,
                status = statusToken,
                payload = decision,
            ),
        )
    }

    companion object {
        const val PRODUCER_ID = "features.navigation.service"
        const val CONTEXT_KEY_LOCALIZATION = "navigation.localization"
        const val EVENT_LOCALIZATION_UPDATED = "navigation.localization.updated"
        const val EVENT_LOCALIZATION_LOST = "navigation.localization.lost"
        const val EVENT_GUIDANCE_ISSUED = "navigation.guidance.issued"
        private const val DEFAULT_VALID_WINDOW_MS = 3_000L
        private val LOSS_OR_AMBIGUOUS_STATUSES = setOf(
            LocalizationStatus.AMBIGUOUS_CORRIDOR,
            LocalizationStatus.FLOOR_TRANSITION_UNCERTAIN,
            LocalizationStatus.LOCALIZATION_LOST,
            LocalizationStatus.UNMAPPED_ENVIRONMENT,
        )
        private val LOST_EVENT_STATUSES = setOf(
            LocalizationStatus.AMBIGUOUS_CORRIDOR,
            LocalizationStatus.FLOOR_TRANSITION_UNCERTAIN,
            LocalizationStatus.LOCALIZATION_LOST,
        )
        private val BLOCKED_WALKABLE_STATES = setOf(
            WalkableAreaState.OBSERVED_HAZARD,
            WalkableAreaState.OBSERVED_BLOCKED,
            WalkableAreaState.CONFLICTING,
            WalkableAreaState.STALE,
        )
    }
}
