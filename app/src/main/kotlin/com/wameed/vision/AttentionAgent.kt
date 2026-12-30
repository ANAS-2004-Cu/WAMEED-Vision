package com.wameed.vision

import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection

/** One thing the camera sees in the current frame. */
internal data class Sighting(val label: String, val direction: RelativeDirection, val band: ProximityBand)

/** What deserves to be said now. Only [interrupts] may cut a sentence that is already playing. */
internal data class Decision(val index: Int, val interrupts: Boolean)

/**
 * Decides whether anything in view is worth the user's attention, and which single thing:
 * - vehicles matter on any side, things that can be walked into only when close and ahead;
 * - screens, cups, phones and other things nobody trips over are never volunteered;
 * - something must be seen twice before it is mentioned, so detector flicker stays silent;
 * - once said, it is not repeated until it gets much closer, leaves and returns, or a long time passes.
 *
 * The user can still ask what is in front of them and hear about everything.
 */
internal class AttentionAgent(private val explain: (String) -> Unit = {}) {
    private data class Memory(
        var seenAtMs: Long,
        var sightings: Int = 0,
        var saidBand: ProximityBand? = null,
        var saidAtMs: Long = 0L,
    )

    private val memory = HashMap<String, Memory>()
    private var lastSaidAtMs: Long? = null
    private val lastReason = HashMap<String, Verdict>()

    @Synchronized
    fun decide(view: List<Sighting>, nowMs: Long): Decision? {
        memory.values.removeAll { nowMs - it.seenAtMs > FORGET_AFTER_MS }
        view.map(::key).distinct().forEach { key ->
            val entry = memory.getOrPut(key) { Memory(nowMs) }
            entry.seenAtMs = nowMs
            entry.sightings++
        }
        val verdicts = view.map { judge(it, nowMs) }
        view.forEachIndexed { index, sighting -> report(sighting, verdicts[index]) }
        val best = view.indices
            .filter { verdicts[it] == Verdict.DUE }
            .maxByOrNull { urgency(view[it]) }
        return best?.let { Decision(it, interrupts = isAboutToHit(view[it])) }
    }

    /** Call only when the sentence really started; a dropped one stays due. */
    @Synchronized
    fun said(sighting: Sighting, nowMs: Long) {
        memory[key(sighting)]?.let {
            it.saidBand = sighting.band
            it.saidAtMs = nowMs
        }
        lastSaidAtMs = nowMs
    }

    @Synchronized
    fun clear() {
        memory.clear()
        lastReason.clear()
        lastSaidAtMs = null
    }

    /** Every change of mind is written down once, so the log shows why something was or was not said. */
    private fun report(sighting: Sighting, verdict: Verdict) {
        if (lastReason.put(key(sighting), verdict) == verdict) return
        val name = LiveDistanceAndSpeechFormatter.arabicObjectLabel(sighting.label)
        explain("$name (${sighting.label}): ${verdict.reason}")
    }

    private fun judge(sighting: Sighting, nowMs: Long): Verdict {
        val label = sighting.label.lowercase()
        val vehicle = label in VEHICLES
        val close = sighting.band == ProximityBand.IMMEDIATE_CONTACT_RISK || sighting.band == ProximityBand.NEAR
        val ahead = sighting.direction != RelativeDirection.LEFT && sighting.direction != RelativeDirection.RIGHT
        // Something unnamed is only worth a word when it fills the way right in front.
        val unnamed = !vehicle && label !in WALK_INTO && sighting.band != ProximityBand.IMMEDIATE_CONTACT_RISK
        return when {
            label in HARMLESS -> Verdict.HARMLESS
            !close && !(vehicle && sighting.band == ProximityBand.MID_RANGE) -> Verdict.FAR
            !vehicle && !ahead -> Verdict.ASIDE
            unnamed -> Verdict.UNNAMED_NOT_TOUCHING
            else -> timing(sighting, nowMs)
        }
    }

    private fun timing(sighting: Sighting, nowMs: Long): Verdict {
        val entry = memory.getValue(key(sighting))
        val urgent = isAboutToHit(sighting)
        val said = entry.saidBand
        val newsworthy = said == null ||
            (sighting.band == ProximityBand.IMMEDIATE_CONTACT_RISK && said != ProximityBand.IMMEDIATE_CONTACT_RISK) ||
            nowMs - entry.saidAtMs >= REMIND_AFTER_MS
        val sinceLast = lastSaidAtMs?.let { nowMs - it } ?: Long.MAX_VALUE
        val seenEnough = urgent || entry.sightings >= SIGHTINGS_NEEDED
        val quiet = sinceLast >= if (urgent) URGENT_GAP_MS else QUIET_GAP_MS
        return when {
            !newsworthy -> Verdict.ALREADY_SAID
            !seenEnough -> Verdict.NEEDS_SECOND_LOOK
            !quiet -> Verdict.WAITING
            else -> Verdict.DUE
        }
    }

    private fun isAboutToHit(sighting: Sighting): Boolean =
        sighting.label.lowercase() in VEHICLES && sighting.band == ProximityBand.IMMEDIATE_CONTACT_RISK

    private fun urgency(sighting: Sighting): Int {
        val kind = if (sighting.label.lowercase() in VEHICLES) VEHICLE_WEIGHT else 0
        val distance = when (sighting.band) {
            ProximityBand.IMMEDIATE_CONTACT_RISK -> IMMEDIATE_WEIGHT
            ProximityBand.NEAR -> NEAR_WEIGHT
            else -> 0
        }
        val centred = if (sighting.direction == RelativeDirection.CENTER_AHEAD) 1 else 0
        return kind + distance + centred
    }

    private fun key(sighting: Sighting): String {
        val label = sighting.label.lowercase()
        // A car on the other side is another car; a chair that shifts in the picture is the same chair.
        return if (label in VEHICLES) "$label|${sighting.direction}" else label
    }

    private enum class Verdict(val reason: String) {
        HARMLESS("مش خطر، ساكت"),
        FAR("بعيد، ساكت"),
        ASIDE("على الجنب مش في الطريق، ساكت"),
        UNNAMED_NOT_TOUCHING("مش معروف ولسه مش لازق، ساكت"),
        ALREADY_SAID("قلته قبل كده"),
        NEEDS_SECOND_LOOK("بتأكد إني شايفه"),
        WAITING("مهم بس مستني الدور"),
        DUE("مهم، مرشّح يتقال"),
    }

    private companion object {
        val VEHICLES = setOf("car", "bus", "truck", "motorcycle", "bicycle", "train")
        val WALK_INTO = setOf(
            "person", "chair", "couch", "bed", "dining table", "bench", "potted plant", "suitcase",
            "backpack", "refrigerator", "toilet", "dog", "fire hydrant", "stop sign", "parking meter",
        )
        val HARMLESS = setOf(
            "tv", "laptop", "mouse", "remote", "keyboard", "cell phone", "book", "clock", "cup", "bottle",
            "wine glass", "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
            "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "toothbrush", "scissors", "tie",
            "handbag", "teddy bear", "hair drier", "vase", "kite", "frisbee", "sports ball", "bird", "cat",
            "airplane", "traffic light", "sink",
        )
        const val SIGHTINGS_NEEDED = 2
        const val QUIET_GAP_MS = 6_000L
        const val URGENT_GAP_MS = 2_000L
        const val FORGET_AFTER_MS = 8_000L
        const val REMIND_AFTER_MS = 30_000L
        const val VEHICLE_WEIGHT = 100
        const val IMMEDIATE_WEIGHT = 20
        const val NEAR_WEIGHT = 10
    }
}
