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
    val isRtlLayout: Boolean = true,
    val speechRateMultiplier: Float = 1.0f,
    val activeAwarenessRunning: Boolean = false,
    val alertBanner: AccessibleAlertBannerState = AccessibleAlertBannerState(
        decisionState = SafetyDecisionState.INSUFFICIENT_EVIDENCE,
        severity = null,
        headline = "Awareness standby; environment unassessed.",
        symbolTag = "STANDBY_UNCERTAIN",
    ),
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
        _uiState.value = _uiState.value.copy(
            mode = mode,
            latestTalkBackAnnouncement = "Interaction mode set to ${mode.name}",
        )
    }

    fun setArabicRtlLocale(isArabicRtl: Boolean) {
        _uiState.value = _uiState.value.copy(
            isRtlLayout = isArabicRtl,
            latestTalkBackAnnouncement = if (isArabicRtl) "Arabic RTL active" else "English LTR active",
        )
    }

    fun setSpeechRate(multiplier: Float) {
        val bounded = multiplier.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE)
        _uiState.value = _uiState.value.copy(speechRateMultiplier = bounded)
    }

    fun startActiveAwareness() {
        _uiState.value = _uiState.value.copy(
            activeAwarenessRunning = true,
            latestTalkBackAnnouncement = "Active Awareness started",
        )
    }

    fun stopActiveAwareness() {
        _uiState.value = _uiState.value.copy(
            activeAwarenessRunning = false,
            latestTalkBackAnnouncement = "Active Awareness stopped",
        )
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
            SafetyDecisionState.HAZARD_DETECTED -> "Hazard detected: proceed with caution"
            SafetyDecisionState.POTENTIAL_HAZARD -> "Potential hazard ahead"
            SafetyDecisionState.CONFLICTING_EVIDENCE -> "Conflicting environment cues"
            SafetyDecisionState.INSUFFICIENT_EVIDENCE -> "Insufficient evidence to confirm path"
            SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION -> "No hazard observed in valid region"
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
        _uiState.value = _uiState.value.copy(
            alertBanner = banner,
            latestTalkBackAnnouncement = headline,
        )
    }

    companion object {
        private const val MIN_SPEECH_RATE = 0.5f
        private const val MAX_SPEECH_RATE = 2.0f
    }
}
