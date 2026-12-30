package com.wameed.vision

import com.wameed.vision.core.contracts.spatial.ProximityBand
import com.wameed.vision.core.contracts.spatial.RelativeDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VoiceExperienceTest {
    private val ahead = RelativeDirection.CENTER_AHEAD

    private fun AlertMemory.say(band: ProximityBand, nowMs: Long, label: String = "chair"): Boolean {
        observe(label, ahead, nowMs)
        val speak = shouldSpeak(label, ahead, band, nowMs)
        if (speak) markSpoken(label, ahead, band, nowMs)
        return speak
    }

    @Test
    fun `a standing obstacle is announced once, then again only when closer or much later`() {
        val memory = AlertMemory()
        val spokenAt = (0L..19_000L step 500L).filter { memory.say(ProximityBand.NEAR, it) }
        assertEquals(listOf(0L), spokenAt)
        assertTrue(memory.say(ProximityBand.IMMEDIATE_CONTACT_RISK, 19_500L))
        assertFalse(memory.say(ProximityBand.IMMEDIATE_CONTACT_RISK, 22_000L))
    }

    @Test
    fun `an object that left and came back is new again`() {
        val memory = AlertMemory()
        assertTrue(memory.say(ProximityBand.NEAR, 0L))
        assertTrue(memory.say(ProximityBand.NEAR, 9_000L))
    }

    @Test
    fun `different objects are spaced apart`() {
        val memory = AlertMemory()
        assertTrue(memory.say(ProximityBand.NEAR, 0L))
        assertFalse(memory.say(ProximityBand.NEAR, 500L, "person"))
        assertTrue(memory.say(ProximityBand.NEAR, 5_500L, "person"))
    }

    @Test
    fun `recording stops after speech followed by silence, or when nobody speaks`() {
        fun chunk(level: Int) = ShortArray(1_600) { level.toShort() }
        val spoken = SpeechEndpointer()
        repeat(3) { assertFalse(spoken.accept(chunk(50), 1_600)) }
        repeat(5) { assertFalse(spoken.accept(chunk(4_000), 1_600)) }
        repeat(8) { assertFalse(spoken.accept(chunk(50), 1_600)) }
        assertTrue(spoken.accept(chunk(50), 1_600))
        assertTrue(spoken.heardSpeech)

        val silent = SpeechEndpointer()
        assertEquals(35, (1..60).first { silent.accept(chunk(50), 1_600) })
        assertFalse(silent.heardSpeech)
    }

    @Test
    fun `every walking alert and health message has a recorded voice clip`() {
        val directory = File("src/main/assets/voice")
        val catalog = VoiceClipCatalog(File(directory, "index.tsv").readText())
        val labels = listOf("person", "chair", "car", "door", "dining table", "object", "bicycle")
        val directions = RelativeDirection.entries - RelativeDirection.UNKNOWN_DIRECTION
        val phrases = labels.flatMap { label ->
            directions.flatMap { direction ->
                listOf("", " قريب", " قريب جداً").map { near ->
                    LiveDistanceAndSpeechFormatter.arabicObjectLabel(label) + " " +
                        LiveDistanceAndSpeechFormatter.arabicDirection(direction) + near
                }
            }
        }
        val heights = listOf(0.6f to 0.9f, 0.1f to 0.4f).map { (top, bottom) ->
            "كرسي قدامك، " + LiveDistanceAndSpeechFormatter.arabicHeight(top, bottom)
        }
        (phrases + heights).forEach { sentence ->
            val clips = catalog.clipsFor(sentence)
            assertNotNull(sentence, clips)
            assertTrue(sentence, clips!!.all { File(directory, it).length() > 0 })
        }
        val messages = AwarenessHealth.entries - AwarenessHealth.STARTING
        messages.forEach { assertNotNull(it.arabic, catalog.clipsFor(it.arabic)) }
        assertNotNull(catalog.clipsFor("شخص قدامك، كرسي على اليمين"))
        assertNull(catalog.clipsFor("شخص قدامك، كلام مش مسجل"))
    }

    @Test
    fun `a second ordinary object waits, something about to be touched does not`() {
        val memory = AlertMemory()
        memory.markSpoken("chair", RelativeDirection.CENTER_AHEAD, ProximityBand.NEAR, 0L)
        assertFalse(memory.shouldSpeak("person", RelativeDirection.LEFT, ProximityBand.NEAR, 3_000L))
        assertTrue(memory.shouldSpeak("person", RelativeDirection.LEFT, ProximityBand.NEAR, 5_000L))
        val immediate = ProximityBand.IMMEDIATE_CONTACT_RISK
        assertTrue(memory.shouldSpeak("car", RelativeDirection.CENTER_AHEAD, immediate, 2_000L))
    }

    @Test
    fun `height is only said when the object is clearly low or high`() {
        assertEquals("", LiveDistanceAndSpeechFormatter.arabicHeight(0.2f, 0.9f))
        assertTrue(LiveDistanceAndSpeechFormatter.arabicHeight(0.6f, 0.9f).startsWith("تحت"))
        assertTrue(LiveDistanceAndSpeechFormatter.arabicHeight(0.1f, 0.4f).startsWith("فوق"))
    }
}
