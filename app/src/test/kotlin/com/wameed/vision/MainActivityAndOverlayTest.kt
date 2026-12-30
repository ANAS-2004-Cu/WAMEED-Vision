package com.wameed.vision

import android.Manifest
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.wameed.vision.adapters.airuntime.OfflineFaceObservation
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.BufferId
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.contracts.BufferDescriptor
import com.wameed.vision.core.contracts.BufferPoolKind
import com.wameed.vision.core.contracts.platform.CameraFrameMetadata
import com.wameed.vision.core.contracts.platform.PixelFormatType
import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import com.wameed.vision.presentation.ActiveScreenTab
import com.wameed.vision.presentation.DetectedBoxUiModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = WameedApplication::class)
class MainActivityAndOverlayTest {

    @Test
    fun `main activity switches across all 3 screens shows rationale on denial and renders boxes`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val permissionBanner = activity.findViewById<LinearLayout>(R.id.permissionBanner)
        val liveScreen = activity.findViewById<View>(R.id.screenLiveVision)
        val oledScreen = activity.findViewById<LinearLayout>(R.id.screenOledBlack)
        val consoleScreen = activity.findViewById<ScrollView>(R.id.screenSystemConsole)
        val overlay = activity.findViewById<BoundingBoxOverlayView>(R.id.boundingBoxOverlay)

        assertEquals(View.VISIBLE, permissionBanner.visibility)
        // The black screen is home; camera and log are opened on demand and closed by the same button.
        assertEquals(View.VISIBLE, oledScreen.visibility)
        assertEquals(View.GONE, liveScreen.visibility)
        assertEquals(View.GONE, consoleScreen.visibility)

        activity.findViewById<Button>(R.id.tabConsoleButton).performClick()
        Robolectric.flushForegroundThreadScheduler()
        assertEquals(ActiveScreenTab.SYSTEM_CONSOLE, app.accessibilityStateHolder.uiState.value.activeTab)
        assertEquals(View.VISIBLE, consoleScreen.visibility)
        val memText = activity.findViewById<TextView>(R.id.consoleMemoryAndThermalText).text.toString()
        assertTrue(memText.contains("800 MB"))

        activity.findViewById<Button>(R.id.tabConsoleButton).performClick()
        assertEquals(ActiveScreenTab.OLED_BLACK_SAVER, app.accessibilityStateHolder.uiState.value.activeTab)
        assertTrue(app.accessibilityStateHolder.uiState.value.isPreviewSuppressedForBattery)

        activity.findViewById<Button>(R.id.tabLiveVisionButton).performClick()
        Robolectric.flushForegroundThreadScheduler()
        assertEquals(ActiveScreenTab.LIVE_VISION, app.accessibilityStateHolder.uiState.value.activeTab)
        assertFalse(app.accessibilityStateHolder.uiState.value.isPreviewSuppressedForBattery)
        assertEquals(View.VISIBLE, liveScreen.visibility)

        val sampleBoxes = listOf(
            DetectedBoxUiModel(
                label = "person",
                confidencePercent = CONF_PCT,
                leftNormalized = BOX_MIN,
                topNormalized = BOX_MIN,
                rightNormalized = BOX_MAX,
                bottomNormalized = BOX_MAX,
                directionLabel = "AHEAD",
                proximityLabel = "NEAR",
                isCriticalHazard = true,
            ),
        )
        app.accessibilityStateHolder.updateLiveDetections(sampleBoxes)
        Robolectric.flushForegroundThreadScheduler()
        assertEquals(1, overlay.currentBoxesSnapshot().size)
        assertTrue(overlay.contentDescription.toString().contains("person"))

        activity.findViewById<Button>(R.id.stopAwarenessButton).performClick()
        assertFalse(app.accessibilityStateHolder.uiState.value.activeAwarenessRunning)
    }

    @Test
    fun `live coordinator completes continuous frames and formats relative distance`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        val sessionId = app.sessionEpochGuard.currentSessionId()
        app.contextStore.startSession(sessionId)

        for (seq in 1L..CONTINUOUS_FRAME_COUNT) {
            val nowMs = app.clock.monotonicMillis()
            val bufId = BufferId("stream-$seq")
            assertTrue(
                app.bufferLeaseManager.allocate(
                    BufferDescriptor(bufId, sessionId, BufferPoolKind.LIVE_FRAME, FRAME_BYTES, nowMs, nowMs + TTL, seq),
                ) is AppResult.Success,
            )
            assertTrue(app.bufferLeaseManager.publish(bufId) is AppResult.Success)
            app.liveBridge.onCameraFramePublished(
                CameraFrameMetadata(bufId, sessionId, seq, nowMs, 0, FRAME_W, FRAME_H, PixelFormatType.YUV_420_888),
                app.liveAwarenessCoordinator,
            )
            app.bufferLeaseManager.expire(bufId)
        }
        assertEquals(
            SafetyDecisionState.INSUFFICIENT_EVIDENCE,
            app.contextStore.currentSafetyDecision().decisionState,
        )
        assertEquals(0, app.resourceScheduler.activeTaskCount())

        val distLabel = LiveDistanceAndSpeechFormatter.estimateRelativeDistanceArabic(
            ProximityBand.NEAR,
            NEAR_HEIGHT_RATIO,
        )
        assertTrue(distLabel.contains("تقديري"))
        assertEquals("قدامك", LiveDistanceAndSpeechFormatter.arabicDirection(RelativeDirection.CENTER_AHEAD))
    }

    @Test
    fun `coco decoder and consented face helper handle objects unknown faces and registered faces`() {
        val app = ApplicationProvider.getApplicationContext<WameedApplication>()
        val sessionId = app.sessionEpochGuard.currentSessionId()
        app.contextStore.startSession(sessionId)

        val decoder = CocoAwareDetectionOutputDecoder()
        val decoded = decoder.decode(
            com.wameed.vision.core.contracts.perception.DetectionFrameRequest(sessionId, BufferId("d"), 1L, 1_000L),
            com.wameed.vision.core.contracts.runtime.RuntimeInferenceOutput(
                operationId = app.idGenerator.nextOperationId(),
                modelId = "eff",
                executedEngine = com.wameed.vision.core.contracts.runtime.RuntimeEngineType.LITERT,
                executedAccelerator = com.wameed.vision.core.contracts.runtime.AcceleratorType.CPU,
                isDegradedFallback = false,
                scores = mapOf(
                    "detection_count" to 1.0,
                    "det_0_coco_id" to 0.0,
                    "det_0_confidence" to CONF_HIGH,
                    "det_0_left" to BOX_MIN.toDouble(),
                    "det_0_top" to BOX_TOP_PERSON.toDouble(),
                    "det_0_right" to BOX_MAX.toDouble(),
                    "det_0_bottom" to BOX_BOTTOM_PERSON.toDouble(),
                ),
            ),
        )
        assertEquals("person", decoded.single().label)
        assertEquals("شخص", LiveDistanceAndSpeechFormatter.arabicObjectLabel(decoded.single().label))

        val probeVec = FloatArray(FACE_DIM) { if (it == 0) 1f else 0f }
        val mockFaceObs = OfflineFaceObservation(
            BOX_MIN,
            BOX_TOP_PERSON,
            BOX_MAX,
            BOX_BOTTOM_PERSON,
            probeVec,
            CONF_HIGH.toFloat(),
        )
        val helper = LiveConsentedFaceHelper(
            clock = app.clock,
            idGenerator = app.idGenerator,
            faceDetector = { AppResult.Success(listOf(mockFaceObs)) },
            peopleMemory = app.peopleMemoryService,
            consentRegistry = app.consentRegistry,
        )
        val unknownBoxes = helper.detectAndMatchFaces(sessionId)
        assertEquals(LiveConsentedFaceHelper.UNREGISTERED_FACE_LABEL, unknownBoxes.single().label)

        val regRes = helper.registerLatestFaceWithConsent("أنس")
        assertTrue(regRes is AppResult.Success)
        val matchedBoxes = helper.detectAndMatchFaces(sessionId)
        assertTrue(matchedBoxes.single().isRegisteredFace)
        assertTrue(matchedBoxes.single().label.contains("أنس"))
    }

    companion object {
        private const val CONF_PCT = 92
        private const val BOX_MIN = 0.25f
        private const val BOX_MAX = 0.75f
        private const val BOX_TOP_PERSON = 0.20f
        private const val BOX_BOTTOM_PERSON = 0.75f
        private const val NEAR_HEIGHT_RATIO = 0.50f
        private const val CONF_HIGH = 0.88
        private const val CONTINUOUS_FRAME_COUNT = 8L
        private const val FRAME_BYTES = 1024L
        private const val TTL = 1_500L
        private const val FRAME_W = 8
        private const val FRAME_H = 8
        private const val FACE_DIM = 16
    }
}
