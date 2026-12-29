package com.wameed.vision.presentation

import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.ExecutionStatus
import com.wameed.vision.core.common.Freshness
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.core.domain.HazardSeverity
import com.wameed.vision.core.domain.SafetyDecisionRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Supported accessible interaction surfaces (`Phase 2`, Sec. 12).
 */
enum class InteractionSurfaceMode {
    AUDIO_FIRST,
    VISUAL_AUDIO,
    TOUCH_ASSISTED,
    DEMO_DIAGNOSTIC,
}

/**
 * Interactive 3-screen OLED-dark surface tabs (`WP-11`).
 */
enum class ActiveScreenTab {
    LIVE_VISION,
    OLED_BLACK_SAVER,
    SYSTEM_CONSOLE,
}

/**
 * Render-ready bounding box projection for Screen 1 live camera overlay.
 */
data class DetectedBoxUiModel(
    val label: String,
    val confidencePercent: Int,
    val leftNormalized: Float,
    val topNormalized: Float,
    val rightNormalized: Float,
    val bottomNormalized: Float,
    val directionLabel: String,
    val proximityLabel: String,
    val isCriticalHazard: Boolean,
    val approximateDistanceLabel: String = "",
    val isFaceBox: Boolean = false,
    val isRegisteredFace: Boolean = false,
)

/**
 * Operational telemetry rendered on Screen 3 (`Execution & System Activity Console`),
 * strictly excluding hidden Chain-of-Thought and raw PII (`Phase 2`, Sec. 12).
 */
data class SystemConsoleTelemetry(
    val processPssMb: Int = 0,
    val memoryTargetMb: Int = 800,
    val memoryCeilingMb: Int = 1024,
    val thermalStateName: String = "NOMINAL",
    val activeModelId: String = "perception.detector.efficientdet_lite0",
    val activeModelEngine: String = "CPU_REFERENCE",
    val modelChecksumVerified: Boolean = false,
    val modelSha256Short: String = "UNVERIFIED",
    val latestSafetyReasonCodes: List<String> = emptyList(),
    val latestDetectionsSummary: String = "Awaiting frames",
    val ttsAvailabilityName: String = "DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE",
    val lastAgentActionSummary: String = "Idle",
    val detectorDiagnosticNote: String = "Standby",
)

/**
 * Accessibility-ready safety/uncertainty banner projection using symbol tags, text, and posture
 * rather than color alone, strictly never containing an `isSafe` boolean (`Phase 2`, Sec. 12).
 */
data class AccessibleAlertBannerState(
    val decisionState: SafetyDecisionState,
    val severity: HazardSeverity?,
    val headline: String,
    val symbolTag: String,
    val uncertaintyCaveats: List<String> = emptyList(),
    val lastSeenFreshnessNote: String? = null,
) {
    val requiresAttention: Boolean
        get() = decisionState != SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION
}

/**
 * Single sanitized operational entry in [ExecutionSystemActivityConsole].
 *
 * Strictly forbids hidden Chain-of-Thought or raw biometric/camera/audio payloads.
 */
data class ExecutionActivityConsoleEntry(
    val correlationId: CorrelationId,
    val taskLabel: String,
    val toolId: String,
    val dataSource: String,
    val status: ExecutionStatus,
    val uncertaintyWarnings: List<String>,
    val occurredAtMonotonicMs: Long,
)

/**
 * Bounded operational diagnostics console (`Phase 2`, Sec. 12 & `ADR-013`).
 */
class ExecutionSystemActivityConsole(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val lock = Any()
    private val entries = ArrayDeque<ExecutionActivityConsoleEntry>()
    private val _entriesFlow = MutableStateFlow<List<ExecutionActivityConsoleEntry>>(emptyList())
    val entriesFlow: StateFlow<List<ExecutionActivityConsoleEntry>> = _entriesFlow.asStateFlow()

    fun record(entry: ExecutionActivityConsoleEntry) {
        val sanitized = entry.copy(
            taskLabel = sanitizeOperationalField(entry.taskLabel),
            dataSource = sanitizeOperationalField(entry.dataSource),
            uncertaintyWarnings = entry.uncertaintyWarnings.map(::sanitizeOperationalField),
        )
        synchronized(lock) {
            if (entries.size >= maxEntries) {
                entries.removeFirst()
            }
            entries.addLast(sanitized)
            _entriesFlow.value = entries.toList()
        }
    }

    fun snapshot(): List<ExecutionActivityConsoleEntry> = synchronized(lock) { entries.toList() }

    private fun sanitizeOperationalField(raw: String): String {
        val lower = raw.lowercase()
        val hasSensitiveToken = FORBIDDEN_DIAGNOSTIC_TOKENS.any { it in lower }
        return if (hasSensitiveToken) {
            REDACTED_MARKER
        } else {
            raw.take(MAX_FIELD_LENGTH)
        }
    }

    companion object {
        private const val DEFAULT_MAX_ENTRIES = 64
        private const val MAX_FIELD_LENGTH = 160
        const val REDACTED_MARKER = "[REDACTED_NON_OPERATIONAL_DATA]"
        private val FORBIDDEN_DIAGNOSTIC_TOKENS = listOf(
            "chain_of_thought",
            "cot:",
            "<thought>",
            "raw_camera_frame",
            "raw_audio_pcm",
            "face_embedding_raw",
        )
    }
}

/**
 * Reactive UI state projected for TalkBack / RTL / LTR accessible surfaces.
 */
data class AccessibilityUiState(
    val mode: InteractionSurfaceMode = InteractionSurfaceMode.AUDIO_FIRST,
    val activeTab: ActiveScreenTab = ActiveScreenTab.LIVE_VISION,
    val isPreviewSuppressedForBattery: Boolean = false,
    val permissionsGranted: Boolean = false,
    val permissionRationaleMessage: String? = null,
    val isRtlLayout: Boolean = true,
    val speechRateMultiplier: Float = 1.0f,
    val activeAwarenessRunning: Boolean = false,
    val alertBanner: AccessibleAlertBannerState = AccessibleAlertBannerState(
        decisionState = SafetyDecisionState.INSUFFICIENT_EVIDENCE,
        severity = null,
        headline = "جاهز، لسه مبدأتش أشوف",
        symbolTag = "STANDBY_UNCERTAIN",
    ),
    val detectedBoxes: List<DetectedBoxUiModel> = emptyList(),
    val hasFaceCandidateForRegistration: Boolean = false,
    val consoleTelemetry: SystemConsoleTelemetry = SystemConsoleTelemetry(),
    val recentConsoleEntries: List<ExecutionActivityConsoleEntry> = emptyList(),
    val latestTalkBackAnnouncement: String? = null,
)

/**
 * Accessibility and interaction-mode controller holding UI state for `:app` (`Phase 2`, Sec. 12).
 */
class WameedAccessibilityStateHolder(
    private val clock: Clock,
    private val console: ExecutionSystemActivityConsole = ExecutionSystemActivityConsole(),
) {
    private val _uiState = MutableStateFlow(AccessibilityUiState())
    val uiState: StateFlow<AccessibilityUiState> = _uiState.asStateFlow()

    fun setInteractionMode(mode: InteractionSurfaceMode) {
        _uiState.update { current ->
            current.copy(
                mode = mode,
                latestTalkBackAnnouncement = "Interaction mode set to ${mode.name}",
            )
        }
    }

    fun setArabicRtlLocale(isArabicRtl: Boolean) {
        _uiState.update { current ->
            current.copy(
                isRtlLayout = isArabicRtl,
                latestTalkBackAnnouncement = if (isArabicRtl) "Arabic RTL active" else "English LTR active",
            )
        }
    }

    fun setSpeechRate(multiplier: Float) {
        val bounded = multiplier.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE)
        _uiState.update { current ->
            current.copy(speechRateMultiplier = bounded)
        }
    }

    fun startActiveAwareness() {
        _uiState.update { current ->
            current.copy(
                activeAwarenessRunning = true,
                latestTalkBackAnnouncement = "Active Awareness started",
            )
        }
    }

    fun stopActiveAwareness() {
        _uiState.update { current ->
            current.copy(
                activeAwarenessRunning = false,
                latestTalkBackAnnouncement = "Active Awareness stopped",
            )
        }
        console.record(
            ExecutionActivityConsoleEntry(
                correlationId = CorrelationId("ui-stop-${clock.monotonicMillis()}"),
                taskLabel = "ActiveAwarenessStop",
                toolId = "presentation.stop_control",
                dataSource = "user_touch",
                status = ExecutionStatus.CANCELLED,
                uncertaintyWarnings = emptyList(),
                occurredAtMonotonicMs = clock.monotonicMillis(),
            ),
        )
    }

    fun projectSafetyRecord(record: SafetyDecisionRecord) {
        val symbol = when (record.decisionState) {
            SafetyDecisionState.HAZARD_DETECTED -> "ALERT_HAZARD_CRITICAL"
            SafetyDecisionState.POTENTIAL_HAZARD -> "CAUTION_POTENTIAL_HAZARD"
            SafetyDecisionState.CONFLICTING_EVIDENCE -> "UNCERTAIN_CONFLICT"
            SafetyDecisionState.INSUFFICIENT_EVIDENCE -> "UNCERTAIN_INSUFFICIENT"
            SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION -> "OBSERVED_VALID_REGION"
        }
        val headline = when (record.decisionState) {
            SafetyDecisionState.HAZARD_DETECTED -> "خطر قدامك، خلي بالك"
            SafetyDecisionState.POTENTIAL_HAZARD -> "ممكن يكون فيه عائق"
            SafetyDecisionState.CONFLICTING_EVIDENCE -> "المعلومات متضاربة"
            SafetyDecisionState.INSUFFICIENT_EVIDENCE -> "مش قادر أأكد الطريق"
            SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION -> "مش شايف عوائق أعرفها"
        }
        val freshnessNote = if (record.validity.freshness != Freshness.FRESH) {
            "Validity: ${record.validity.freshness.name}"
        } else {
            null
        }
        val banner = AccessibleAlertBannerState(
            decisionState = record.decisionState,
            severity = record.severity,
            headline = headline,
            symbolTag = symbol,
            uncertaintyCaveats = record.reasonCodes,
            lastSeenFreshnessNote = freshnessNote,
        )
        _uiState.update { current ->
            current.copy(
                alertBanner = banner,
                recentConsoleEntries = console.snapshot().takeLast(MAX_CONSOLE_RENDER_ITEMS),
                latestTalkBackAnnouncement = headline,
            )
        }
    }

    fun selectScreenTab(tab: ActiveScreenTab) {
        val nextMode = when (tab) {
            ActiveScreenTab.LIVE_VISION -> InteractionSurfaceMode.VISUAL_AUDIO
            ActiveScreenTab.OLED_BLACK_SAVER -> InteractionSurfaceMode.AUDIO_FIRST
            ActiveScreenTab.SYSTEM_CONSOLE -> InteractionSurfaceMode.DEMO_DIAGNOSTIC
        }
        val announcement = when (tab) {
            ActiveScreenTab.LIVE_VISION -> "Live Vision preview screen active"
            ActiveScreenTab.OLED_BLACK_SAVER -> "OLED pure-black battery saver active; safety listening continues"
            ActiveScreenTab.SYSTEM_CONSOLE -> "Execution and System Activity Console active"
        }
        _uiState.update { current ->
            current.copy(
                activeTab = tab,
                mode = nextMode,
                isPreviewSuppressedForBattery = tab == ActiveScreenTab.OLED_BLACK_SAVER,
                recentConsoleEntries = console.snapshot().takeLast(MAX_CONSOLE_RENDER_ITEMS),
                latestTalkBackAnnouncement = announcement,
            )
        }
        console.record(
            ExecutionActivityConsoleEntry(
                correlationId = CorrelationId("ui-tab-${clock.monotonicMillis()}"),
                taskLabel = "SwitchTab:${tab.name}",
                toolId = "presentation.tab_switcher",
                dataSource = "ui_surface",
                status = ExecutionStatus.COMPLETED,
                uncertaintyWarnings = emptyList(),
                occurredAtMonotonicMs = clock.monotonicMillis(),
            ),
        )
    }

    fun handleVoiceScreenSwitchCommand(transcript: String): ActiveScreenTab? {
        val normalized = transcript.trim().lowercase()
        val matched = when {
            OLED_SWITCH_PHRASES.any { it in normalized } -> ActiveScreenTab.OLED_BLACK_SAVER
            CAMERA_SWITCH_PHRASES.any { it in normalized } -> ActiveScreenTab.LIVE_VISION
            CONSOLE_SWITCH_PHRASES.any { it in normalized } -> ActiveScreenTab.SYSTEM_CONSOLE
            else -> null
        }
        if (matched != null) {
            selectScreenTab(matched)
        }
        return matched
    }

    fun updateLiveDetections(boxes: List<DetectedBoxUiModel>) {
        val summary = if (boxes.isEmpty()) {
            "No objects detected in current valid region"
        } else {
            boxes.joinToString(", ") { box ->
                val distSuffix = if (box.approximateDistanceLabel.isNotBlank()) {
                    " ${box.approximateDistanceLabel}"
                } else {
                    ""
                }
                "${box.label}(${box.confidencePercent}% ${box.directionLabel}$distSuffix)"
            }
        }
        _uiState.update { current ->
            current.copy(
                detectedBoxes = boxes,
                hasFaceCandidateForRegistration = boxes.any { it.isFaceBox },
                consoleTelemetry = current.consoleTelemetry.copy(latestDetectionsSummary = summary),
            )
        }
    }

    fun updatePermissionStatus(granted: Boolean, rationaleMessage: String? = null) {
        val announcement = if (granted) {
            "Camera and microphone permissions ready"
        } else {
            rationaleMessage ?: "Camera permission needed for Active Awareness"
        }
        _uiState.update { current ->
            current.copy(
                permissionsGranted = granted,
                permissionRationaleMessage = if (granted) null else rationaleMessage,
                latestTalkBackAnnouncement = announcement,
            )
        }
    }

    fun updateConsoleTelemetry(telemetry: SystemConsoleTelemetry) {
        _uiState.update { current ->
            current.copy(
                consoleTelemetry = telemetry,
                recentConsoleEntries = console.snapshot().takeLast(MAX_CONSOLE_RENDER_ITEMS),
            )
        }
    }

    companion object {
        private const val MIN_SPEECH_RATE = 0.5f
        private const val MAX_SPEECH_RATE = 2.0f
        private const val MAX_CONSOLE_RENDER_ITEMS = 12
        private val OLED_SWITCH_PHRASES = listOf(
            "وضع توفير البطارية",
            "شاشة سوداء",
            "توفير البطارية",
            "black mode",
            "oled black",
            "battery saver",
        )
        private val CAMERA_SWITCH_PHRASES = listOf(
            "إظهار الكاميرا",
            "شاشة الكاميرا",
            "show camera",
            "live camera",
        )
        private val CONSOLE_SWITCH_PHRASES = listOf(
            "وحدة التحكم",
            "النظام",
            "system console",
            "diagnostics",
        )
    }
}
