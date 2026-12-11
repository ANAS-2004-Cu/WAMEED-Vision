package com.wameed.vision

import android.os.Bundle
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat

/**
 * Minimal TalkBack-accessible placeholder shell activity with zero business logic.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val titleView = findViewById<TextView>(R.id.placeholderTitle)
        ViewCompat.setAccessibilityHeading(titleView, true)
    }
}
