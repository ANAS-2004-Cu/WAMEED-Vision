package com.wameed.vision

import android.Manifest
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.view.WindowManager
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
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.presentation.AccessibilityUiState
import com.wameed.vision.presentation.ActiveScreenTab
import kotlinx.coroutines.delay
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
    private lateinit var screenOledBlack: LinearLayout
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
    private var previewAttached: Boolean = false
    private var lastHeadline: String? = null
    private var reportedHealth: AwarenessHealth = AwarenessHealth.STARTING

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

        val resolvedApp = application as? WameedApplication ?: return
        appShell = resolvedApp
        appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.LIVE_VISION)
        bindControls()
        observeUiState()
        monitorAwarenessHealth()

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
        val registerButton = findViewById<Button>(R.id.registerPersonButton)
        registerButton.setOnClickListener { handleRegisterPerson() }
        registerButton.visibility =
            if (appShell.liveBridge.faceHelper.identificationEnabled) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.readTextOcrButton).setOnClickListener {
            appShell.liveBridge.triggerOnDemandOcr { summary ->
                runOnUiThread { statusView.text = summary }
            }
        }
        findViewById<Button>(R.id.restoreCameraFromOledButton).setOnClickListener {
            appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.LIVE_VISION)
        }
        screenOledBlack.setOnClickListener {
            appShell.accessibilityStateHolder.selectScreenTab(ActiveScreenTab.LIVE_VISION)
        }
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
        appShell.liveBridge.health.reset()
        reportedHealth = AwarenessHealth.STARTING
        val res = appShell.cameraSessionGateway.startSession(userInitiated = true)
        if (res is AppResult.Success) {
            appShell.accessibilityStateHolder.startActiveAwareness()
            // A locked screen silently stops CameraX, so keep the screen on while guiding.
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        appShell.liveBridge.refreshConsoleSnapshot()
    }

    private fun stopAwarenessSession() {
        appShell.accessibilityStateHolder.stopActiveAwareness()
        appShell.cameraSessionGateway.stopSession("user_stop_button")
        appShell.sensorGateway.stopMonitoring()
        appShell.ttsEngine.stopImmediately("user_stop_button")
        previewAttached = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        appShell.liveBridge.announcer.say("المساعد وقف", "Assistant stopped")
        statusView.text = appShell.accessibilityStateHolder.uiState.value.latestTalkBackAnnouncement
    }

    override fun onStop() {
        super.onStop()
        val running = ::appShell.isInitialized && appShell.accessibilityStateHolder.uiState.value.activeAwarenessRunning
        if (running && !isChangingConfigurations) {
            reportedHealth = AwarenessHealth.NO_FRAMES
            appShell.liveBridge.announcer.say(
                "المساعدة وقفت لأن التطبيق مش على الشاشة",
                "Guidance paused because the app is not on screen",
            )
        }
    }

    /** Speaks every change in the assistant's own health while it is on screen. */
    private fun monitorAwarenessHealth() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(HEALTH_POLL_MS)
                    val status = appShell.liveBridge.health.status()
                    val running = appShell.accessibilityStateHolder.uiState.value.activeAwarenessRunning
                    val changed = running && status != AwarenessHealth.STARTING && status != reportedHealth
                    if (changed && appShell.liveBridge.announcer.say(
                            status.arabic,
                            status.english,
                            SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE,
                        )
                    ) {
                        reportedHealth = status
                        statusView.text = status.arabic
                    }
                }
            }
        }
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
                    val outcome = appShell.voiceInteractionOrchestrator.processVoiceTurn(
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
                    appShell.liveBridge.performVoiceIntent(
                        intentName = outcome.value?.intentName ?: "UNKNOWN_INTENT",
                        boxes = appShell.accessibilityStateHolder.uiState.value.detectedBoxes,
                    ) { summary -> runOnUiThread { statusView.text = summary } }
                }
            },
            onError = { err ->
                runOnUiThread {
                    appShell.liveBridge.announcer.say("مسمعتش كويس، جرب تاني", "I could not hear you")
                    statusView.text = getString(R.string.main_fmt_voice_standby, err.errorCode)
                }
            },
        )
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
        if (banner.headline != lastHeadline) {
            lastHeadline = banner.headline
            statusView.text = banner.headline
        }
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
        if (!appShell.liveBridge.faceHelper.hasCandidateFace()) {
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
                val name = nameInput.text.toString()
                when (val res = appShell.liveBridge.faceHelper.registerLatestFaceWithConsent(name)) {
                    is AppResult.Success -> statusView.text = getString(R.string.main_fmt_person_registered, res.value)
                    is AppResult.Failure ->
                        statusView.text = getString(R.string.main_fmt_person_register_failed, res.error.errorCode)
                }
            }
            .setNegativeButton(R.string.main_consent_cancel_button, null)
            .show()
    }

    companion object {
        private const val PTT_DURATION_MS = 1_000L
        private const val HEALTH_POLL_MS = 1_000L
        private const val MIN_TOUCH_HEIGHT_PX = 96
    }
}
