package com.wameed.vision.presentation

import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.EventId
import com.wameed.vision.core.common.EvidenceCompleteness
import com.wameed.vision.core.common.EvidenceReference
import com.wameed.vision.core.common.EvidenceValidity
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.FakeClock
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.HazardSeverity
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.domain.SafetyDecisionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PresentationAccessibilityTest {

    @Test
    fun `state holder switches interaction modes RTL LTR locales and clamps speech rate`() {
        val clock = FakeClock(initialMonotonicMs = T_START)
        val holder = WameedAccessibilityStateHolder(clock)

        assertEquals(InteractionSurfaceMode.AUDIO_FIRST, holder.uiState.value.mode)
        assertTrue(holder.uiState.value.isRtlLayout)

        holder.setInteractionMode(InteractionSurfaceMode.DEMO_DIAGNOSTIC)
        holder.setArabicRtlLocale(false)
        holder.setSpeechRate(OVER_MAX_RATE)

        assertEquals(InteractionSurfaceMode.DEMO_DIAGNOSTIC, holder.uiState.value.mode)
        assertFalse(holder.uiState.value.isRtlLayout)
        assertEquals(EXPECTED_MAX_RATE, holder.uiState.value.speechRateMultiplier, RATE_DELTA)

        holder.startActiveAwareness()
        assertTrue(holder.uiState.value.activeAwarenessRunning)
        holder.stopActiveAwareness()
        assertFalse(holder.uiState.value.activeAwarenessRunning)
    }

    @Test
    fun `alert banner projects safety state with symbol tag and console redacts CoT and PII`() {
        val clock = FakeClock(initialMonotonicMs = T_START)
        val console = ExecutionSystemActivityConsole()
        val holder = WameedAccessibilityStateHolder(clock, console)

        val record = SafetyDecisionRecord(
            decisionState = SafetyDecisionState.HAZARD_DETECTED,
            severity = HazardSeverity.CRITICAL,
            evidenceRefs = listOf(EvidenceReference(EventId("ev-1"), "safety", T_START)),
            reasonCodes = listOf("STAIRS_DOWN"),
            validity = EvidenceValidity(Freshness.FRESH, EvidenceCompleteness.COMPLETE, T_START, T_END),
            validUntilMonotonicMs = T_END,
        )
        holder.projectSafetyRecord(record)

        val banner = holder.uiState.value.alertBanner
        assertTrue(banner.requiresAttention)
        assertEquals("ALERT_HAZARD_CRITICAL", banner.symbolTag)
        assertTrue("STAIRS_DOWN" in banner.uncertaintyCaveats)

        console.record(
            ExecutionActivityConsoleEntry(
                correlationId = CorrelationId("corr-diag-1"),
                taskLabel = "CoT: secret internal chain_of_thought reasoning",
                toolId = "agent.safety_read",
                dataSource = "raw_camera_frame bytes",
                status = ExecutionStatus.COMPLETED,
                uncertaintyWarnings = listOf("face_embedding_raw leaked"),
                occurredAtMonotonicMs = T_START,
            ),
        )
        val logged = console.snapshot().single()
        assertEquals(ExecutionSystemActivityConsole.REDACTED_MARKER, logged.taskLabel)
        assertEquals(ExecutionSystemActivityConsole.REDACTED_MARKER, logged.dataSource)
        assertEquals(ExecutionSystemActivityConsole.REDACTED_MARKER, logged.uncertaintyWarnings.single())
    }

    @Test
    fun `three screen tabs voice switching permissions and console telemetry work deterministically`() {
        val clock = FakeClock(initialMonotonicMs = T_START)
        val holder = WameedAccessibilityStateHolder(clock)

        assertEquals(ActiveScreenTab.LIVE_VISION, holder.uiState.value.activeTab)
        assertFalse(holder.uiState.value.isPreviewSuppressedForBattery)

        val matchedOled = holder.handleVoiceScreenSwitchCommand("ممكن وضع توفير البطارية شاشة سوداء")
        assertEquals(ActiveScreenTab.OLED_BLACK_SAVER, matchedOled)
        assertTrue(holder.uiState.value.isPreviewSuppressedForBattery)
        assertEquals(InteractionSurfaceMode.AUDIO_FIRST, holder.uiState.value.mode)

        val matchedConsole = holder.handleVoiceScreenSwitchCommand("وحدة التحكم")
        assertEquals(ActiveScreenTab.SYSTEM_CONSOLE, matchedConsole)
        assertFalse(holder.uiState.value.isPreviewSuppressedForBattery)

        val matchedCam = holder.handleVoiceScreenSwitchCommand("إظهار الكاميرا")
        assertEquals(ActiveScreenTab.LIVE_VISION, matchedCam)

        holder.updatePermissionStatus(granted = true)
        assertTrue(holder.uiState.value.permissionsGranted)

        holder.updateLiveDetections(
            listOf(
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
            ),
        )
        assertEquals(1, holder.uiState.value.detectedBoxes.size)
        assertTrue(holder.uiState.value.consoleTelemetry.latestDetectionsSummary.contains("person"))
    }

    companion object {
        private const val T_START = 1_000L
        private const val T_END = 4_000L
        private const val OVER_MAX_RATE = 4.5f
        private const val EXPECTED_MAX_RATE = 2.0f
        private const val RATE_DELTA = 0.001f
        private const val CONF_PCT = 88
        private const val BOX_MIN = 0.2f
        private const val BOX_MAX = 0.7f
    }
}
