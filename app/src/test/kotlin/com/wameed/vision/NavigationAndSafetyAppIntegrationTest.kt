package com.wameed.vision

import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.core.application.AwarenessFrameCommand
import com.wameed.vision.core.application.NavigationGuidanceCommand
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceReference
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.contracts.CoordinateFrame
import com.wameed.vision.core.contracts.memory.Landmark
import com.wameed.vision.core.contracts.memory.Place
import com.wameed.vision.core.contracts.memory.PlaceConnection
import com.wameed.vision.core.contracts.memory.PlaceFingerprint
import com.wameed.vision.core.contracts.memory.PlaceMapVersion
import com.wameed.vision.core.contracts.memory.PlaceRegion
import com.wameed.vision.core.contracts.navigation.CoordinateTransformApproval
import com.wameed.vision.core.contracts.navigation.GuidanceActionType
import com.wameed.vision.core.contracts.navigation.LocalizationStatus
import com.wameed.vision.core.contracts.navigation.NavigationGuidanceRequest
import com.wameed.vision.core.contracts.perception.HazardCategoryHint
import com.wameed.vision.core.contracts.persistence.UserProfileId
import com.wameed.vision.core.domain.SafetyDecisionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = WameedApplication::class)
class NavigationAndSafetyAppIntegrationTest {

    @Test
    fun `safety supervisor gate overrides navigation guidance and orchestrator handles queries`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        val sessionId = app.sessionEpochGuard.currentSessionId()
        app.contextStore.startSession(sessionId)
        runClearAwarenessFrame(app, sessionId)

        val place = buildSimplePlace(app.clock.wallClockMillis())
        val clearRes = app.indoorNavigationService.evaluateGuidance(
            buildNavRequest(sessionId, place, app.clock.monotonicMillis()),
        ) as AppResult.Success
        assertTrue(clearRes.value.safetyApproved)
        assertEquals(GuidanceActionType.APPROACHING_DESTINATION, clearRes.value.action)

        val tHazard = app.clock.monotonicMillis()
        app.contextStore.recordSafetyDecision(
            sessionId = sessionId,
            sourceId = "test.safety",
            sourceSequence = HAZARD_SEQ,
            record = SafetyDecisionRecord(
                decisionState = SafetyDecisionState.HAZARD_DETECTED,
                severity = HazardSeverity.CRITICAL,
                evidenceRefs = listOf(EvidenceReference(EventId("ev-stair"), "test.safety", tHazard)),
                reasonCodes = listOf("STAIRS_DOWN"),
                validity = EvidenceValidity(
                    Freshness.FRESH,
                    EvidenceCompleteness.COMPLETE,
                    tHazard,
                    tHazard + FRAME_TTL_MS,
                ),
                validUntilMonotonicMs = tHazard + FRAME_TTL_MS,
            ),
        )

        val gatedRes = app.indoorNavigationService.evaluateGuidance(
            buildNavRequest(sessionId, place, app.clock.monotonicMillis()),
        ) as AppResult.Success
        assertFalse(gatedRes.value.safetyApproved)
        assertEquals(LocalizationStatus.LOCALIZED_CONFIRMED, gatedRes.value.localization.status)
        assertEquals(GuidanceActionType.HOLD_POSITION_SAFETY_OVERRIDE, gatedRes.value.action)
        assertNull(gatedRes.value.spokenGuidanceDirective)

        val orchRes = app.navigationOrchestrator.requestGuidance(
            NavigationGuidanceCommand(
                sessionId = sessionId,
                profileIdValue = PROFILE.value,
                placeId = place.placeId,
                destinationRegionId = "room",
            ),
        )
        assertEquals(ExecutionStatus.COMPLETED, orchRes.executionStatus)
        assertFalse(orchRes.value?.safetyApproved ?: true)
    }

    private fun runClearAwarenessFrame(
        app: WameedApplication,
        sessionId: com.wameed.vision.core.common.SessionId,
    ) {
        val nowMs = app.clock.monotonicMillis()
        val bufId = BufferId("nav-safety-frame-1")
        app.bufferLeaseManager.allocate(
            BufferDescriptor(
                bufferId = bufId,
                sessionId = sessionId,
                poolKind = BufferPoolKind.LIVE_FRAME,
                byteSize = FRAME_BYTES,
                captureTimeMonotonicMs = nowMs,
                validUntilMonotonicMs = nowMs + FRAME_TTL_MS,
                sourceSequence = 1L,
            ),
        )
        app.bufferLeaseManager.publish(bufId)
        app.liveAwarenessCoordinator.processLiveFrame(
            AwarenessFrameCommand(sessionId, bufId, 1L, nowMs, nowMs + FRAME_TTL_MS),
        )
    }

    private fun buildNavRequest(
        sessionId: com.wameed.vision.core.common.SessionId,
        place: Place,
        nowMs: Long,
    ): NavigationGuidanceRequest = NavigationGuidanceRequest(
        sessionId = sessionId,
        profileId = PROFILE,
        placeId = place.placeId,
        destinationRegionId = "room",
        knownPlace = place,
        observedLandmarks = listOf("door_mat"),
        coordinateTransform = CoordinateTransformApproval(
            CoordinateFrame.DEVICE_FRAME,
            CoordinateFrame.LOCAL_WORLD_FRAME,
            isCalibrated = true,
        ),
        nowMonotonicMs = nowMs,
    )

    private fun buildSimplePlace(wallMs: Long): Place = Place(
        placeId = "app-place-1",
        profileId = PROFILE,
        name = "Test Floor",
        regions = listOf(
            PlaceRegion("entry", "Entry", listOf(Landmark("l1", "door_mat", HazardCategoryHint.DOOR))),
            PlaceRegion("room", "Room", listOf(Landmark("l2", "desk", HazardCategoryHint.GENERAL_OBSTACLE))),
        ),
        connections = listOf(PlaceConnection("entry", "room", "Walk straight to room")),
        fingerprints = listOf(PlaceFingerprint("fp1", floatArrayOf(1f, 0f, 0f, 0f), null, "DAYLIGHT")),
        currentMapVersion = PlaceMapVersion("v1", 1, wallMs),
    )

    companion object {
        private val PROFILE = UserProfileId("wp08-app-user")
        private const val FRAME_BYTES = 1024L
        private const val FRAME_TTL_MS = 2_000L
        private const val HAZARD_SEQ = 2L
    }
}
