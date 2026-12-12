package com.wameed.vision

import android.Manifest
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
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
        assertEquals(View.VISIBLE, liveScreen.visibility)
        assertEquals(View.GONE, oledScreen.visibility)
        assertEquals(View.GONE, consoleScreen.visibility)

        activity.findViewById<Button>(R.id.tabOledBlackButton).performClick()
        assertEquals(ActiveScreenTab.OLED_BLACK_SAVER, app.accessibilityStateHolder.uiState.value.activeTab)
        assertTrue(app.accessibilityStateHolder.uiState.value.isPreviewSuppressedForBattery)
        assertEquals(View.GONE, liveScreen.visibility)
        assertEquals(View.VISIBLE, oledScreen.visibility)

        activity.findViewById<Button>(R.id.tabConsoleButton).performClick()
        assertEquals(ActiveScreenTab.SYSTEM_CONSOLE, app.accessibilityStateHolder.uiState.value.activeTab)
        assertEquals(View.VISIBLE, consoleScreen.visibility)
        val memText = activity.findViewById<TextView>(R.id.consoleMemoryAndThermalText).text.toString()
        assertTrue(memText.contains("800 MB"))

        activity.findViewById<Button>(R.id.tabLiveVisionButton).performClick()
        assertEquals(ActiveScreenTab.LIVE_VISION, app.accessibilityStateHolder.uiState.value.activeTab)
        assertFalse(app.accessibilityStateHolder.uiState.value.isPreviewSuppressedForBattery)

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

    companion object {
        private const val CONF_PCT = 92
        private const val BOX_MIN = 0.25f
        private const val BOX_MAX = 0.75f
    }
}
