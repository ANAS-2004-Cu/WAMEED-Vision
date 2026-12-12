package com.wameed.vision.features.navigation

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.DeterministicIdGenerator
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.EventSchemaRegistry
import com.wameed.vision.core.contracts.EventValidator
import com.wameed.vision.core.contracts.memory.Landmark
import com.wameed.vision.core.contracts.memory.NavigationAnchor
import com.wameed.vision.core.contracts.memory.Place
import com.wameed.vision.core.contracts.memory.PlaceConnection
import com.wameed.vision.core.contracts.memory.PlaceFingerprint
import com.wameed.vision.core.contracts.memory.PlaceMapVersion
import com.wameed.vision.core.contracts.memory.PlaceMatchOutcome
import com.wameed.vision.core.contracts.memory.PlaceRegion
import com.wameed.vision.core.contracts.memory.RetrievalMatchState
import com.wameed.vision.core.contracts.navigation.CoordinateTransformApproval
import com.wameed.vision.core.contracts.navigation.GuidanceActionType
import com.wameed.vision.core.contracts.navigation.LocalizationEstimationRequest
import com.wameed.vision.core.contracts.navigation.LocalizationStatus
import com.wameed.vision.core.contracts.navigation.NavigationGuidanceRequest
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.contracts.platform.MotionSample
import com.wameed.vision.core.contracts.platform.Quaternion
import com.wameed.vision.core.contracts.platform.SensorSampleReliability
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.core.contracts.spatial.SafetyAlertDirective
import com.wameed.vision.core.coordination.DefaultContextStore
import com.wameed.vision.core.coordination.DefaultEventRouter
import com.wameed.vision.core.coordination.PrioritySpeechPolicyDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NavigationFeaturesTest {

    @Test
    fun `FR-012 to FR-017 localize on known place guide by landmark and reroute when corridor blocked`() {
        val h = NavigationHarness()
        val place = buildKnownHomePlace()
        val primary = h.service.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = h.sessionId,
                profileId = PROFILE,
                placeId = place.placeId,
                destinationRegionId = "kitchen",
                knownPlace = place,
                observedLandmarks = listOf("coat_rack"),
                motionSample = h.calibratedMotion(),
                latestSafetyDirective = h.safetyDirective(SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION),
                coordinateTransform = CALIBRATED_TRANSFORM,
                nowMonotonicMs = T_NOW,
            ),
        ) as AppResult.Success

        assertTrue(primary.value.safetyApproved)
        assertEquals(LocalizationStatus.LOCALIZED_CONFIRMED, primary.value.localization.status)
        assertEquals(CoordinateFrame.LOCAL_WORLD_FRAME, primary.value.localization.coordinateFrame)
        assertTrue(primary.value.localization.headingIsDeviceOnlyNotWalkingDirection)
        assertEquals(GuidanceActionType.TURN_LEFT_AT_LANDMARK, primary.value.action)
        assertEquals("hall_left", primary.value.remainingSteps.first().toRegionId)

        val rerouted = h.service.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = h.sessionId,
                profileId = PROFILE,
                placeId = place.placeId,
                destinationRegionId = "kitchen",
                knownPlace = place,
                observedLandmarks = listOf("coat_rack"),
                motionSample = h.calibratedMotion(),
                latestSafetyDirective = h.safetyDirective(SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION),
                coordinateTransform = CALIBRATED_TRANSFORM,
                blockedRegionIds = setOf("hall_left"),
                nowMonotonicMs = T_NOW + STEP_MS,
            ),
        ) as AppResult.Success

        assertTrue(rerouted.value.safetyApproved)
        assertEquals(GuidanceActionType.TURN_RIGHT_AT_LANDMARK, rerouted.value.action)
        assertEquals("hall_right", rerouted.value.remainingSteps.first().toRegionId)
        assertEquals("kitchen", rerouted.value.remainingSteps.last().toRegionId)
    }

    @Test
    fun `AT-06 and FR-018 detect similar corridor ambiguity and suppress confident turn commands`() {
        val h = NavigationHarness()
        val place = buildKnownHomePlace()
        val ambiguousPlaceMatch = PlaceMatchOutcome(
            matchedPlace = null,
            matchState = RetrievalMatchState.MULTIPLE_MATCHES,
            confidence = DomainConfidence(ConfidenceEvidenceType.PLACE_RECOGNITION, AMBIG_SCORE, false),
            validity = h.freshValidity(T_NOW),
            ambiguityNote = "AMBIGUOUS_CORRIDOR_OR_LIGHTING",
        )

        val res = h.service.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = h.sessionId,
                profileId = PROFILE,
                placeId = place.placeId,
                destinationRegionId = "kitchen",
                placeMatchOutcome = ambiguousPlaceMatch,
                knownPlace = place,
                latestSafetyDirective = h.safetyDirective(SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION),
                coordinateTransform = CALIBRATED_TRANSFORM,
                nowMonotonicMs = T_NOW,
            ),
        ) as AppResult.Success

        assertEquals(LocalizationStatus.AMBIGUOUS_CORRIDOR, res.value.localization.status)
        assertEquals(GuidanceActionType.RELOCALIZATION_REQUIRED, res.value.action)
        assertTrue(res.value.remainingSteps.isEmpty())
    }

    @Test
    fun `AT-06 and FR-057 detect unverified floor transition and invalidate stale localization`() {
        val h = NavigationHarness()
        val place = buildKnownHomePlace()
        val floorChangeRes = h.service.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = h.sessionId,
                profileId = PROFILE,
                placeId = place.placeId,
                destinationRegionId = "kitchen",
                knownPlace = place,
                latestSafetyDirective = h.safetyDirective(SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION),
                coordinateTransform = CALIBRATED_TRANSFORM,
                unverifiedFloorTransitionDetected = true,
                nowMonotonicMs = T_NOW,
            ),
        ) as AppResult.Success

        assertEquals(LocalizationStatus.FLOOR_TRANSITION_UNCERTAIN, floorChangeRes.value.localization.status)
        assertEquals(GuidanceActionType.HOLD_POSITION_UNCERTAIN_LOCATION, floorChangeRes.value.action)
        assertTrue(floorChangeRes.value.remainingSteps.isEmpty())

        h.service.invalidateStaleLocalization(h.sessionId, "LANDMARKS_EXPIRED")
        val afterInvalidate = h.service.estimateLocalization(
            LocalizationEstimationRequest(
                sessionId = h.sessionId,
                placeId = place.placeId,
                knownPlace = place,
                observedLandmarks = listOf("coat_rack"),
                coordinateTransform = CALIBRATED_TRANSFORM,
                nowMonotonicMs = T_NOW + STEP_MS,
            ),
        ) as AppResult.Success
        assertEquals(LocalizationStatus.LOCALIZATION_LOST, afterInvalidate.value.status)
        assertEquals(Freshness.STALE, afterInvalidate.value.validity.freshness)
        assertTrue("LANDMARKS_EXPIRED" in afterInvalidate.value.uncertaintyReasons)
    }

    @Test
    fun `safety supervisor hazard and insufficient evidence override high-confidence navigation guidance`() {
        val h = NavigationHarness()
        val place = buildKnownHomePlace()

        val hazardRes = h.service.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = h.sessionId,
                profileId = PROFILE,
                placeId = place.placeId,
                destinationRegionId = "kitchen",
                knownPlace = place,
                observedLandmarks = listOf("coat_rack"),
                latestSafetyDirective = h.safetyDirective(SafetyDecisionState.HAZARD_DETECTED),
                coordinateTransform = CALIBRATED_TRANSFORM,
                nowMonotonicMs = T_NOW,
            ),
        ) as AppResult.Success

        assertFalse(hazardRes.value.safetyApproved)
        assertEquals(LocalizationStatus.LOCALIZED_CONFIRMED, hazardRes.value.localization.status)
        assertEquals(GuidanceActionType.HOLD_POSITION_SAFETY_OVERRIDE, hazardRes.value.action)
        assertTrue(hazardRes.value.remainingSteps.isEmpty())
        assertNull(hazardRes.value.spokenGuidanceDirective)

        val unknownRes = h.service.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = h.sessionId,
                profileId = PROFILE,
                placeId = place.placeId,
                destinationRegionId = "kitchen",
                knownPlace = place,
                observedLandmarks = listOf("coat_rack"),
                latestSafetyDirective = h.safetyDirective(SafetyDecisionState.INSUFFICIENT_EVIDENCE),
                coordinateTransform = CALIBRATED_TRANSFORM,
                nowMonotonicMs = T_NOW + STEP_MS,
            ),
        ) as AppResult.Success

        assertFalse(unknownRes.value.safetyApproved)
        assertEquals(GuidanceActionType.HOLD_POSITION_SAFETY_OVERRIDE, unknownRes.value.action)
    }

    @Test
    fun `uncalibrated coordinate transform downgrades frame to UNKNOWN and retains device-heading caveats`() {
        val h = NavigationHarness()
        val place = buildKnownHomePlace()
        val uncalibrated = CoordinateTransformApproval(
            sourceFrame = CoordinateFrame.CAMERA_OPTICAL_FRAME,
            targetFrame = CoordinateFrame.LOCAL_WORLD_FRAME,
            isCalibrated = false,
            calibrationCaveat = "TILT_UNCALIBRATED",
        )
        val disturbedMotion = MotionSample(
            sessionId = h.sessionId,
            sampleSequence = 2L,
            captureTimeMonotonicMs = T_NOW,
            rotationVector = Quaternion(0f, 0f, 0f, 1f),
            reliability = SensorSampleReliability.MAGNETIC_DISTURBANCE_SUSPECTED,
            authoritativeHeadingClaimed = false,
        )

        val res = h.service.evaluateGuidance(
            NavigationGuidanceRequest(
                sessionId = h.sessionId,
                profileId = PROFILE,
                placeId = place.placeId,
                destinationRegionId = "kitchen",
                knownPlace = place,
                observedLandmarks = listOf("coat_rack"),
                motionSample = disturbedMotion,
                latestSafetyDirective = h.safetyDirective(SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION),
                coordinateTransform = uncalibrated,
                nowMonotonicMs = T_NOW,
            ),
        ) as AppResult.Success

        assertEquals(LocalizationStatus.LOCALIZED_DEGRADED, res.value.localization.status)
        assertEquals(CoordinateFrame.UNKNOWN, res.value.localization.coordinateFrame)
        assertTrue(res.value.localization.headingIsDeviceOnlyNotWalkingDirection)
        assertTrue("INDOOR_MAGNETIC_DISTURBANCE_SUSPECTED" in res.value.localization.uncertaintyReasons)
        assertEquals(GuidanceActionType.HOLD_POSITION_UNCERTAIN_LOCATION, res.value.action)
        assertTrue(res.value.remainingSteps.isEmpty())
    }

    private fun buildKnownHomePlace(): Place {
        val foyer = PlaceRegion(
            "entry",
            "Foyer",
            listOf(Landmark("lm-1", "coat_rack", HazardCategoryHint.GENERAL_OBSTACLE)),
        )
        val hallLeft = PlaceRegion(
            "hall_left",
            "West Corridor",
            listOf(Landmark("lm-2", "pillar", HazardCategoryHint.GENERAL_OBSTACLE)),
        )
        val hallRight = PlaceRegion(
            "hall_right",
            "East Corridor",
            listOf(Landmark("lm-3", "bookcase", HazardCategoryHint.GENERAL_OBSTACLE)),
        )
        val kitchen = PlaceRegion(
            "kitchen",
            "Kitchen",
            listOf(Landmark("lm-4", "kitchen_door", HazardCategoryHint.DOOR)),
        )
        return Place(
            placeId = "place-home",
            profileId = PROFILE,
            name = "Home Apartment",
            regions = listOf(foyer, hallLeft, hallRight, kitchen),
            connections = listOf(
                PlaceConnection("entry", "hall_left", "TURN_LEFT past coat rack"),
                PlaceConnection("hall_left", "kitchen", "Continue straight to kitchen door"),
                PlaceConnection("entry", "hall_right", "TURN_RIGHT past bookcase"),
                PlaceConnection("hall_right", "kitchen", "Continue straight to kitchen"),
            ),
            fingerprints = listOf(PlaceFingerprint("fp-1", floatArrayOf(1f, 0f, 0f, 0f), null, "DAYLIGHT")),
            anchors = listOf(NavigationAnchor("anc-entry", "entry", "facing_north")),
            currentMapVersion = PlaceMapVersion("home-v2", 2, WALL_BASE),
        )
    }

    companion object {
        private val PROFILE = UserProfileId("nav-user")
        private val CALIBRATED_TRANSFORM = CoordinateTransformApproval(
            sourceFrame = CoordinateFrame.DEVICE_FRAME,
            targetFrame = CoordinateFrame.LOCAL_WORLD_FRAME,
            isCalibrated = true,
        )
        private const val T_NOW = 10_000L
        private const val WALL_BASE = 1_700_000_000_000L
        private const val STEP_MS = 500L
        private const val AMBIG_SCORE = 0.55
    }
}

private class NavigationHarness {
    val clock = FakeClock(initialMonotonicMs = 10_000L, initialWallClockMs = 1_700_000_000_000L)
    val ids = DeterministicIdGenerator("nav")
    val sessionId = SessionId("sess-nav")
    val contextStore = DefaultContextStore(clock).apply { startSession(sessionId) }
    val router = DefaultEventRouter(clock, EventValidator(EventSchemaRegistry.withDefaultSchemas(), clock))
    val speechPolicy = PrioritySpeechPolicyDispatcher(clock)
    val service = SafetyGatedNavigationService(
        NavigationServiceCollaborators(
            clock = clock,
            idGenerator = ids,
            estimator = IndoorLocalizationEstimator(),
            router = KnownPlaceGraphRouter(),
            contextStore = contextStore,
            eventRouter = router,
            speechPolicy = speechPolicy,
        ),
    )

    fun freshValidity(nowMs: Long) = EvidenceValidity(
        Freshness.FRESH,
        EvidenceCompleteness.COMPLETE,
        nowMs,
        nowMs + TTL_MS,
    )

    fun calibratedMotion() = MotionSample(
        sessionId = sessionId,
        sampleSequence = 1L,
        captureTimeMonotonicMs = clock.monotonicMillis(),
        rotationVector = Quaternion(0f, 0f, 0f, 1f),
        reliability = SensorSampleReliability.VALID_CALIBRATED,
        authoritativeHeadingClaimed = false,
    )

    fun safetyDirective(state: SafetyDecisionState): SafetyAlertDirective {
        val nowMs = clock.monotonicMillis()
        val sev = if (state == SafetyDecisionState.HAZARD_DETECTED) HazardSeverity.CRITICAL else HazardSeverity.LOW
        return SafetyAlertDirective(
            alertId = ids.nextOperationId(),
            correlationId = CorrelationId("corr-safe"),
            decisionState = state,
            severity = sev,
            direction = RelativeDirection.CENTER_AHEAD,
            proximityBand = ProximityBand.NEAR,
            reasonCodes = listOf(state.name),
            evidenceRefs = emptyList(),
            validity = freshValidity(nowMs),
            validUntilMonotonicMs = nowMs + TTL_MS,
            userGuidanceKey = "test-safety",
        )
    }

    companion object {
        private const val TTL_MS = 3_000L
    }
}
