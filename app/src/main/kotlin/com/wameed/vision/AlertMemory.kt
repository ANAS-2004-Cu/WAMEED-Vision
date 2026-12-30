package com.wameed.vision

import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection

/**
 * Remembers what was already said so a standing obstacle is not repeated every few seconds. An alert is spoken
 * when the object is new, when it got closer, or after a long reminder interval. Only something about to be
 * touched may cut the quiet time between two alerts; everything else waits its turn.
 */
internal class AlertMemory {
    private data class Entry(val band: ProximityBand, val spokenAtMs: Long, var seenAtMs: Long)

    private val entries = HashMap<String, Entry>()
    private var lastSpokenAtMs: Long? = null

    /** Keeps objects that are still in view from being treated as new ones. */
    @Synchronized
    fun observe(label: String, direction: RelativeDirection, nowMs: Long) {
        entries[key(label, direction)]?.takeIf { nowMs - it.seenAtMs <= FORGET_AFTER_MS }?.seenAtMs = nowMs
    }

    @Synchronized
    fun shouldSpeak(label: String, direction: RelativeDirection, band: ProximityBand, nowMs: Long): Boolean {
        val entry = entries[key(label, direction)]?.takeIf { nowMs - it.seenAtMs <= FORGET_AFTER_MS }
        val closer = entry != null && rank(band) > rank(entry.band)
        val urgent = band == ProximityBand.IMMEDIATE_CONTACT_RISK && (entry == null || closer)
        val sinceLast = lastSpokenAtMs?.let { nowMs - it } ?: Long.MAX_VALUE
        val quiet = sinceLast >= QUIET_GAP_MS
        val due = entry == null || closer || nowMs - entry.spokenAtMs >= reminderAfter(band)
        return due && (quiet || (urgent && sinceLast >= URGENT_GAP_MS))
    }

    @Synchronized
    fun markSpoken(label: String, direction: RelativeDirection, band: ProximityBand, nowMs: Long) {
        entries.values.removeAll { nowMs - it.seenAtMs > FORGET_AFTER_MS }
        entries[key(label, direction)] = Entry(band, nowMs, nowMs)
        lastSpokenAtMs = nowMs
    }

    @Synchronized
    fun clear() {
        entries.clear()
        lastSpokenAtMs = null
    }

    private fun key(label: String, direction: RelativeDirection): String {
        val side = when (direction) {
            RelativeDirection.LEFT -> "left"
            RelativeDirection.RIGHT -> "right"
            else -> "front"
        }
        return "$label|$side"
    }

    private fun rank(band: ProximityBand): Int = when (band) {
        ProximityBand.IMMEDIATE_CONTACT_RISK -> RANK_IMMEDIATE
        ProximityBand.NEAR -> 2
        ProximityBand.MID_RANGE -> 1
        ProximityBand.FAR, ProximityBand.UNKNOWN_PROXIMITY -> 0
    }

    private fun reminderAfter(band: ProximityBand): Long =
        if (band == ProximityBand.IMMEDIATE_CONTACT_RISK) REMIND_IMMEDIATE_MS else REMIND_MS

    private companion object {
        const val RANK_IMMEDIATE = 3
        const val QUIET_GAP_MS = 5_000L
        const val URGENT_GAP_MS = 1_500L
        const val FORGET_AFTER_MS = 5_000L
        const val REMIND_IMMEDIATE_MS = 8_000L
        const val REMIND_MS = 20_000L
    }
}
