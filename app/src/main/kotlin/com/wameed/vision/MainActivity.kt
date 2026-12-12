package com.wameed.vision

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat

/**
 * Minimal TalkBack-accessible workspace shell activity delegating UI state cleanly to `:presentation`.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val titleView = findViewById<TextView>(R.id.placeholderTitle)
        val statusView = findViewById<TextView>(R.id.placeholderStatus)
        val stopButton = findViewById<Button>(R.id.stopAwarenessButton)
        ViewCompat.setAccessibilityHeading(titleView, true)

        val appShell = application as? WameedApplication ?: return
        val holder = appShell.accessibilityStateHolder
        statusView.text = holder.uiState.value.alertBanner.headline
        stopButton.setOnClickListener {
            holder.stopActiveAwareness()
            appShell.cameraSessionGateway.stopSession("user_stop_button")
            statusView.text = holder.uiState.value.latestTalkBackAnnouncement
        }
    }
}
