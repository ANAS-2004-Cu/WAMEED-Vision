package com.wameed.vision

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.wameed.vision.core.application.VoiceTurnCommand

/** Listens to one spoken command and carries it out. */
internal class VoiceControls(
    private val activity: Activity,
    private val appShell: WameedApplication,
    private val showStatus: (String) -> Unit,
) {
    fun listen() {
        appShell.ttsEngine.stopImmediately("user_is_speaking")
        showStatus(activity.getString(R.string.main_listening))
        appShell.speechListener.listen(
            onText = { text -> activity.runOnUiThread { handleTranscript(text) } },
            onSilence = { activity.runOnUiThread { reportNotHeard() } },
            onUnavailable = { reason -> activity.runOnUiThread { reportUnavailable(reason) } },
        )
    }

    fun perform(intentName: String) {
        appShell.liveBridge.performVoiceIntent(
            intentName = intentName,
            boxes = appShell.accessibilityStateHolder.uiState.value.detectedBoxes,
        ) { summary -> activity.runOnUiThread { showStatus(summary) } }
    }

    /** The reason stays on screen so it can be photographed and reported. */
    private fun reportUnavailable(reason: String) {
        appShell.liveBridge.announcer.say("المايك مش شغال", "The microphone is not working")
        showStatus(activity.getString(R.string.main_mic_failed))
        AlertDialog.Builder(activity)
            .setTitle(R.string.main_mic_failed)
            .setMessage(reason)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun reportNotHeard() {
        appShell.liveBridge.announcer.say("مسمعتش كويس، جرب تاني", "I could not hear you")
        showStatus(activity.getString(R.string.main_not_heard))
    }

    private fun handleTranscript(transcript: String) {
        showStatus(transcript)
        if (appShell.accessibilityStateHolder.handleVoiceScreenSwitchCommand(transcript) != null) return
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
        perform(outcome.value?.intentName ?: "UNKNOWN_INTENT")
    }

    private companion object {
        const val PTT_DURATION_MS = 1_000L
    }
}

/** Turns a large view into one control that needs no aiming: hold it or double tap it. */
@SuppressLint("ClickableViewAccessibility")
internal fun View.onHoldAndDoubleTap(onHold: () -> Unit, onDoubleTap: () -> Unit) {
    val detector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onLongPress(e: MotionEvent) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onHold()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                onDoubleTap()
                return true
            }
        },
    )
    setOnTouchListener { _, event -> detector.onTouchEvent(event) }
}
