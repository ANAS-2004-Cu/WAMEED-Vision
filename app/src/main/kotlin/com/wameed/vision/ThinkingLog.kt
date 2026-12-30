package com.wameed.vision

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What the assistant saw, decided and said, newest first, for the developer log screen. */
internal object ThinkingLog {
    private const val MAX_LINES = 150
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun add(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        lines.addFirst("$time  $message")
        while (lines.size > MAX_LINES) lines.removeLast()
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")
}
