package com.wameed.vision

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.wameed.vision.core.application.VoiceTurnCommand
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.SafetyDecisionState
import com.wameed.vision.presentation.AccessibilityUiState
import com.wameed.vision.presentation.ActiveScreenTab
import kotlinx.coroutines.launch

/**
 * Interactive 3-screen accessible OLED-dark surface for WAMEED Vision (`WP-11`, `Phase 2`, Sec. 12).
 */
class MainActivity : ComponentActivity() {

    private lateinit var appShell: WameedApplication
    private lateinit var statusView: TextView
    private lateinit var badgeView: TextView
    private lateinit var permissionBanner: LinearLayout
    private lateinit var screenLiveVision: View
    private lateinit var screenOledBlack: BlindTouchSurfaceView
    private lateinit var screenSystemConsole: ScrollView
    private lateinit var cameraPreviewView: PreviewView
    private lateinit var boundingBoxOverlay: BoundingBoxOverlayView
    private lateinit var liveDetectionCounter: TextView
    private lateinit var consoleMemoryView: TextView
    private lateinit var consoleModelSafetyView: TextView
    private lateinit var consoleLogView: TextView
    private lateinit var tabLiveBtn: Button
    private lateinit var tabOledBtn: Button
    private lateinit var tabConsoleBtn: Button
    private lateinit var visualModeToggleButton: Button
    private var previewAttached: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val cameraGranted = grants[Manifest.permission.CAMERA] == true || hasPermission(Manifest.permission.CAMERA)
        val audioGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            hasPermission(Manifest.permission.RECORD_AUDIO)
        val allGranted = cameraGranted && audioGranted
        appShell.accessibilityStateHolder.updatePermissionStatus(
            granted = allGranted,
            rationaleMessage = if (allGranted) null else getString(R.string.main_permission_rationale),
        )
        if (cameraGranted) {
            startAwarenessSession()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val titleView = findViewById<TextView>(R.id.placeholderTitle)
        ViewCompat.setAccessibilityHeading(titleView, true)

        statusView = findViewById(R.id.placeholderStatus)
        badgeView = findViewById(R.id.safetySymbolBadge)
        permissionBanner = findViewById(R.id.permissionBanner)
        screenLiveVision = findViewById(R.id.screenLiveVision)
        screenOledBlack = findViewById(R.id.screenOledBlack)
        screenSystemConsole = findViewById(R.id.screenSystemConsole)
        cameraPreviewView = findViewById(R.id.cameraPreviewView)
        boundingBoxOverlay = findViewById(R.id.boundingBoxOverlay)
        liveDetectionCounter = findViewById(R.id.liveDetectionCounter)
        consoleMemoryView = findViewById(R.id.consoleMemoryAndThermalText)
        consoleModelSafetyView = findViewById(R.id.consoleModelAndSafetyText)
        consoleLogView = findViewById(R.id.consoleActivityLogText)
        tabLiveBtn = findViewById(R.id.tabLiveVisionButton)
        tabOledBtn = findViewById(R.id.tabOledBlackButton)
        tabConsoleBtn = findViewById(R.id.tabConsoleButton)
        visualModeToggleButton = findViewById(R.id.visualModeToggleButton)

        val resolvedApp = application as? WameedApplication ?: return
        appShell = resolvedApp
        appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.LIVE_VISION)
        bindControls()
        observeUiState()

        val hasCam = hasPermission(Manifest.permission.CAMERA)
        val hasMic = hasPermission(Manifest.permission.RECORD_AUDIO)
        appShell.accessibilityStateHolder.updatePermissionStatus(
            granted = hasCam && hasMic,
            rationaleMessage = if (hasCam && hasMic) null else getString(R.string.main_permission_rationale),
        )
        if (hasCam) {
            startAwarenessSession()
        } else {
            requestRequiredPermissions()
        }
    }

    private fun bindControls() {
        findViewById<Button>(R.id.grantPermissionsButton).setOnClickListener { requestRequiredPermissions() }
        findViewById<Button>(R.id.startAwarenessButton).setOnClickListener { startAwarenessSession() }
        findViewById<Button>(R.id.stopAwarenessButton).setOnClickListener { stopAwarenessSession() }
        findViewById<Button>(R.id.pushToTalkButton).setOnClickListener { handlePushToTalk() }
        findViewById<Button>(R.id.registerPersonButton).setOnClickListener { handleRegisterPerson() }
        findViewById<Button>(R.id.readTextOcrButton).setOnClickListener {
            appShell.liveBridge.triggerOnDemandOcr { summary ->
                runOnUiThread { statusView.text = summary }
            }
        }
        findViewById<Button>(R.id.restoreCameraFromOledButton).setOnClickListener {
            appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.LIVE_VISION)
        }
        visualModeToggleButton.setOnClickListener {
            val target = if (appShell.accessibilityStateHolder.uiState.value.activeTab == ActiveScreenTab.LIVE_VISION) {
                ActiveScreenTab.OLED_BLACK_SAVER
            } else {
                ActiveScreenTab.LIVE_VISION
            }
            appShell.accessibilityStateHolder.selectScreenTab(target)
            runCatching {
                visualModeToggleButton.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            }
        }
        val blindGestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
                return screenOledBlack.performClick()
            }

            override fun onDoubleTap(event: MotionEvent): Boolean {
                requestOnDemandOcr()
                return true
            }

            override fun onLongPress(event: MotionEvent) {
                appShell.speechPlaybackCoordinator.interruptByUser("blind_surface_long_press")
                handlePushToTalk()
            }

            override fun onFling(
                start: MotionEvent?,
                end: MotionEvent,
                velocityX: Float,
                velocityY: Float,
            ): Boolean {
                if (start != null && end.y - start.y > 80f) {
                    appShell.speechPlaybackCoordinator.interruptByUser("blind_surface_swipe_down")
                    return true
                }
                return false
            }
        })
        screenOledBlack.gestureDetector = blindGestures
        screenOledBlack.setOnClickListener {
            appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.LIVE_VISION)
        }
        screenOledBlack.isClickable = true
        screenOledBlack.isLongClickable = true
        tabLiveBtn.setOnClickListener {
            appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.LIVE_VISION)
        }
        tabOledBtn.setOnClickListener {
            appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.OLED_BLACK_SAVER)
        }
        tabConsoleBtn.setOnClickListener {
            appShell.liveBridge.refreshConsoleSnapshot()
            appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.SYSTEM_CONSOLE)
        }
    }

    private fun requestRequiredPermissions() {
        permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun startAwarenessSession() {
        if (!hasPermission(Manifest.permission.CAMERA)) {
            requestRequiredPermissions()
            return
        }
        val sessionId = appShell.sessionEpochGuard.currentSessionId()
        appShell.contextStore.startSession(sessionId)
        appShell.sensorGateway.startMonitoring(sessionId)
        if (!appShell.accessibilityStateHolder.uiState.value.isPreviewSuppressedForBattery) {
            appShell.cameraXAdapter.attachPreview(this, cameraPreviewView)
            previewAttached = true
        }
        val res = appShell.cameraSessionGateway.startSession(userInitiated = true)
        if (res is AppResult.Success) {
            appShell.accessibilityStateHolder.startActiveAwareness()
        }
        appShell.liveBridge.refreshConsoleSnapshot()
    }

    private fun stopAwarenessSession() {
        appShell.accessibilityStateHolder.stopActiveAwareness()
        appShell.cameraSessionGateway.stopSession("user_stop_button")
        appShell.sensorGateway.stopMonitoring()
        appShell.speechPlaybackCoordinator.interruptByUser("user_stop_button")
        previewAttached = false
        statusView.text = appShell.accessibilityStateHolder.uiState.value.latestTalkBackAnnouncement
    }

    private fun handlePushToTalk() {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            requestRequiredPermissions()
            return
        }
        appShell.offlineAsrAdapter.startPushToTalkRecognition(
            onRecognized = { transcript ->
                val switchedTab = appShell.accessibilityStateHolder.handleVoiceScreenSwitchCommand(transcript)
                if (switchedTab == null) {
                    val sessionId = appShell.sessionEpochGuard.currentSessionId()
                    appShell.voiceInteractionOrchestrator.processVoiceTurn(
                        VoiceTurnCommand(
                            sessionId = sessionId,
                            conversationId = appShell.idGenerator.nextCorrelationId(),
                            chunkId = "ptt-${appShell.clock.monotonicMillis()}",
                            captureTimeMonotonicMs = appShell.clock.monotonicMillis(),
                            durationMs = PTT_DURATION_MS,
                            userInitiated = true,
                            transcriptSeedHint = transcript,
                        ),
                    )
                }
            },
            onError = { err ->
                runOnUiThread {
                    statusView.text = getString(R.string.main_fmt_voice_standby, err.errorCode)
                }
            },
        )
    }

    private fun requestOnDemandOcr() {
        appShell.liveBridge.triggerOnDemandOcr { summary -> runOnUiThread { statusView.text = summary } }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                appShell.accessibilityStateHolder.uiState.collect { state ->
                    renderUiState(state)
                }
            }
        }
    }

    private fun renderUiState(state: AccessibilityUiState) {
        val banner = state.alertBanner
        val symbolPrefix = when (banner.decisionState) {
            SafetyDecisionState.HAZARD_DETECTED -> "[!]"
            SafetyDecisionState.POTENTIAL_HAZARD -> "[~]"
            SafetyDecisionState.CONFLICTING_EVIDENCE,
            SafetyDecisionState.INSUFFICIENT_EVIDENCE -> "[?]"
            SafetyDecisionState.NO_HAZARD_OBSERVED_IN_VALID_REGION -> "[OK]"
        }
        badgeView.text = getString(R.string.main_fmt_safety_badge, symbolPrefix, banner.symbolTag)
        statusView.text = banner.headline
        permissionBanner.visibility = if (state.permissionsGranted) View.GONE else View.VISIBLE

        boundingBoxOverlay.setDetectedBoxes(state.detectedBoxes)
        liveDetectionCounter.text = getString(
            R.string.main_fmt_detection_counter,
            state.detectedBoxes.size,
            state.consoleTelemetry.activeModelEngine,
        )

        renderActiveTabSurface(state)
        renderSystemConsole(state)
    }

    private fun renderActiveTabSurface(state: AccessibilityUiState) {
        visualModeToggleButton.text = getString(
            if (state.activeTab == ActiveScreenTab.LIVE_VISION) R.string.main_toggle_blind_mode
            else R.string.main_toggle_visual_mode,
        )
        screenLiveVision.visibility =
            if (state.activeTab == ActiveScreenTab.LIVE_VISION) View.VISIBLE else View.GONE
        screenOledBlack.visibility =
            if (state.activeTab == ActiveScreenTab.OLED_BLACK_SAVER) View.VISIBLE else View.GONE
        screenSystemConsole.visibility =
            if (state.activeTab == ActiveScreenTab.SYSTEM_CONSOLE) View.VISIBLE else View.GONE

        val showLivePreview = !state.isPreviewSuppressedForBattery &&
            state.activeTab == ActiveScreenTab.LIVE_VISION
        if (state.isPreviewSuppressedForBattery && previewAttached) {
            appShell.cameraXAdapter.detachPreview()
            previewAttached = false
        } else if (showLivePreview && state.activeAwarenessRunning && !previewAttached) {
            appShell.cameraXAdapter.attachPreview(this, cameraPreviewView)
            previewAttached = true
        }
    }

    private fun renderSystemConsole(state: AccessibilityUiState) {
        val tel = state.consoleTelemetry
        consoleMemoryView.text = buildString {
            appendLine("Memory PSS: ${tel.processPssMb} MB / ${tel.memoryTargetMb} MB target")
            appendLine("Hard Ceiling: ${tel.memoryCeilingMb} MB (ADR-012)")
            append("Thermal State: ${tel.thermalStateName}")
        }
        consoleModelSafetyView.text = buildString {
            appendLine("Model: ${tel.activeModelId}")
            appendLine("Engine: ${tel.activeModelEngine}")
            appendLine("SHA256 Verified: ${tel.modelChecksumVerified} (${tel.modelSha256Short})")
            appendLine("Tensor Diag: ${tel.detectorDiagnosticNote}")
            appendLine("Safety: ${state.alertBanner.decisionState.name} ${tel.latestSafetyReasonCodes}")
            appendLine("Detections: ${tel.latestDetectionsSummary}")
            append("TTS State: ${tel.ttsAvailabilityName}")
        }
        val entriesText = if (state.recentConsoleEntries.isEmpty()) {
            "No recent operational entries yet."
        } else {
            state.recentConsoleEntries.joinToString("\n") { entry ->
                "[${entry.status.name}] ${entry.toolId} -> ${entry.taskLabel}"
            }
        }
        consoleLogView.text = getString(R.string.main_fmt_console_log, entriesText)
    }

    private fun handleRegisterPerson() {
        if (!appShell.liveBridge.hasCandidateFace()) {
            statusView.text = getString(R.string.main_no_face_in_frame)
            return
        }
        val nameInput = EditText(this).apply {
            hint = getString(R.string.main_consent_name_hint)
            minHeight = MIN_TOUCH_HEIGHT_PX
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.main_consent_dialog_title)
            .setMessage(R.string.main_consent_dialog_message)
            .setView(nameInput)
            .setPositiveButton(R.string.main_consent_confirm_button) { _, _ ->
                when (val res = appShell.liveBridge.registerLatestDetectedFace(nameInput.text.toString())) {
                    is AppResult.Success -> statusView.text = getString(R.string.main_fmt_person_registered, res.value)
                    is AppResult.Failure ->
                        statusView.text = getString(R.string.main_fmt_person_register_failed, res.error.errorCode)
                }
            }
            .setNegativeButton(R.string.main_consent_cancel_button, null)
            .show()
    }

    override fun onDestroy() {
        if (::appShell.isInitialized) {
            appShell.offlineAsrAdapter.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val PTT_DURATION_MS = 1_000L
        private const val MIN_TOUCH_HEIGHT_PX = 96
    }
}
