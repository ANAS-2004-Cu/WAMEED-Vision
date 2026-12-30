package com.wameed.vision

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.wameed.vision.core.application.VoiceTurnCommand
import kotlin.math.abs

/** Listens to one spoken command and carries it out. */
internal class VoiceControls(
    private val activity: Activity,
    private val appShell: WameedApplication,
    private val showStatus: (String) -> Unit,
    private val showHeard: (String) -> Unit = {},
) {
    fun listen() {
        appShell.ttsEngine.stopImmediately("user_is_speaking")
        ThinkingLog.add("المايك بيسمع")
        showStatus(activity.getString(R.string.main_listening))
        appShell.speechListener.listen(
            onText = { text -> activity.runOnUiThread { handleTranscript(text) } },
            onSilence = { activity.runOnUiThread { reportNotHeard() } },
            onUnavailable = { reason -> activity.runOnUiThread { reportUnavailable(reason) } },
        )
    }

    fun perform(intentName: String, transcript: String = "") {
        appShell.liveBridge.performVoiceIntent(
            intentName = intentName,
            transcript = transcript,
            boxes = appShell.accessibilityStateHolder.uiState.value.detectedBoxes,
        ) { summary -> activity.runOnUiThread { showStatus(summary) } }
    }

    /** The reason stays on screen so it can be photographed and reported. */
    private fun reportUnavailable(reason: String) {
        ThinkingLog.add("المايك فشل: $reason")
        appShell.liveBridge.announcer.say("المايك مش شغال", "The microphone is not working")
        showStatus(activity.getString(R.string.main_mic_failed))
        AlertDialog.Builder(activity)
            .setTitle(R.string.main_mic_failed)
            .setMessage(reason)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun reportNotHeard() {
        ThinkingLog.add("مسمعتش كلام")
        appShell.liveBridge.announcer.say("مسمعتش كويس، جرب تاني", "I could not hear you")
        showStatus(activity.getString(R.string.main_not_heard))
    }

    private fun handleTranscript(transcript: String) {
        ThinkingLog.add("سمعت: $transcript")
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
        val intent = understand(transcript, outcome.value?.intentName)
        ThinkingLog.add("هنفذ: ${actionName(intent)}")
        showHeard(activity.getString(R.string.main_fmt_heard, transcript, actionName(intent)))
        if (intent == "STOP_SPEAKING") {
            appShell.ttsEngine.stopImmediately("spoken_stop")
        } else {
            perform(intent, transcript)
        }
    }

    private companion object {
        const val PTT_DURATION_MS = 1_000L
    }
}

/** Turns a whole surface into controls that need no aiming: hold, double tap, swipe up and swipe down. */
@SuppressLint("ClickableViewAccessibility")
internal fun View.onBlindGestures(gestures: BlindGestures) {
    val minSwipe = ViewConfiguration.get(context).scaledTouchSlop * SWIPE_SLOPS
    val detector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onLongPress(e: MotionEvent) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                gestures.onHold()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                gestures.onDoubleTap()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                val dy = if (e1 == null) 0f else e2.y - e1.y
                val vertical = abs(velocityY) > abs(velocityX) && abs(dy) > minSwipe
                if (vertical && dy > 0) gestures.onSwipeDown()
                if (vertical && dy < 0) gestures.onSwipeUp()
                return vertical
            }
        },
    )
    setOnTouchListener { _, event -> detector.onTouchEvent(event) }
}

internal class BlindGestures(
    val onHold: () -> Unit,
    val onDoubleTap: () -> Unit,
    val onSwipeUp: () -> Unit,
    val onSwipeDown: () -> Unit,
)

private const val SWIPE_SLOPS = 6

/** What will be done for a sentence; anything unclear is answered by describing the scene, never by a refusal. */
internal fun understand(transcript: String, parsed: String?): String {
    val known = parsed?.takeIf { it != "UNKNOWN_INTENT" && it != "NO_SPEECH" }
    return known ?: SpokenCommandMatcher.match(transcript) ?: "DESCRIBE_ENVIRONMENT"
}

private fun actionName(intent: String): String = when (intent) {
    "READ_TEXT_OCR" -> "هقرا اللي قدامك"
    "STOP_SPEAKING" -> "هسكت"
    "FIND_PERSONAL_OBJECT" -> "هدور عليها قدامي"
    else -> "هقولك اللي قدامك"
}
