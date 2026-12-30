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
    private val near = ProximityBand.NEAR
    private val touching = ProximityBand.IMMEDIATE_CONTACT_RISK

    /** Shows the same view at each time and returns the label spoken there, if any. */
    private fun AttentionAgent.at(nowMs: Long, vararg view: Sighting): String? {
        val decision = decide(view.toList(), nowMs) ?: return null
        said(view[decision.index], nowMs)
        return view[decision.index].label
    }

    @Test
    fun `screens and cups are never volunteered however close`() {
        val agent = AttentionAgent()
        val view = arrayOf(Sighting("tv", ahead, touching), Sighting("cup", ahead, touching))
        assertNull(agent.at(0L, *view))
        assertNull(agent.at(500L, *view))
    }

    @Test
    fun `a chair is mentioned once after it is seen twice, and again only when much closer`() {
        val agent = AttentionAgent()
        val chair = Sighting("chair", ahead, near)
        assertNull(agent.at(0L, chair))
        assertEquals("chair", agent.at(500L, chair))
        (1..12).forEach { assertNull(agent.at(500L + it * 1_000L, chair)) }
        assertEquals("chair", agent.at(13_500L, chair.copy(band = touching)))
        assertNull(agent.at(21_000L, chair.copy(band = touching)))
    }

    @Test
    fun `only the most important thing is spoken and the rest waits`() {
        val agent = AttentionAgent()
        val chair = Sighting("chair", ahead, near)
        val car = Sighting("car", RelativeDirection.LEFT, near)
        agent.at(0L, chair, car)
        assertEquals("car", agent.at(500L, chair, car))
        assertNull(agent.at(3_000L, chair, car))
        assertEquals("chair", agent.at(6_500L, chair, car))
    }

    @Test
    fun `only a vehicle about to hit may cut a sentence`() {
        val agent = AttentionAgent()
        val car = listOf(Sighting("car", ahead, touching))
        assertNull(agent.decide(car, 0L))
        assertTrue(agent.decide(car, 100L)!!.interrupts)
        val person = listOf(Sighting("person", ahead, touching))
        agent.decide(person, 0L)
        assertFalse(agent.decide(person, 500L)!!.interrupts)
    }

    @Test
    fun `a chair off to the side is left alone`() {
        val agent = AttentionAgent()
        val side = Sighting("chair", RelativeDirection.RIGHT, near)
        assertNull(agent.at(0L, side))
        assertNull(agent.at(500L, side))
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
    fun `height is only said when the object is clearly low or high`() {
        assertEquals("", LiveDistanceAndSpeechFormatter.arabicHeight(0.2f, 0.9f))
        assertTrue(LiveDistanceAndSpeechFormatter.arabicHeight(0.6f, 0.9f).startsWith("تحت"))
        assertTrue(LiveDistanceAndSpeechFormatter.arabicHeight(0.1f, 0.4f).startsWith("فوق"))
    }

    @Test
    fun `looking away and back does not repeat what was already said`() {
        val agent = AttentionAgent()
        val chair = Sighting("chair", ahead, near)
        agent.at(0L, chair)
        assertEquals("chair", agent.at(500L, chair))
        assertNull(agent.at(20_000L, chair))
        assertNull(agent.at(21_000L, chair))
        // Gone for longer than it is remembered: worth saying again.
        assertNull(agent.at(200_000L, chair))
        assertEquals("chair", agent.at(200_500L, chair))
    }

    @Test
    fun `someone starting to come closer is news even if already mentioned`() {
        val agent = AttentionAgent()
        val person = Sighting("person", ahead, near)
        agent.at(0L, person)
        agent.at(500L, person)
        agent.at(8_000L, person)
        assertEquals("person", agent.at(10_000L, person.copy(closing = Closing.IT_COMES)))
        assertNull(agent.at(20_000L, person.copy(closing = Closing.IT_COMES)))
    }

    @Test
    fun `a growing person is coming when the user stands and approached when the user walks`() {
        fun run(walking: Boolean, turnRate: Float = 0f): Closing {
            val estimator = ApproachEstimator()
            return (0..8).map { step ->
                val time = step * 250L
                val shake = if (walking && step % 2 == 0) 3f else 0f
                estimator.onMotion(9.8f + shake, turnRate, time)
                estimator.closing(mapOf("person" to 0.3f + step * 0.04f), time).getValue("person")
            }.last()
        }
        assertEquals(Closing.IT_COMES, run(walking = false))
        assertEquals(Closing.YOU_GO, run(walking = true))
        assertEquals(Closing.NO, run(walking = false, turnRate = 3f))
    }

    @Test
    fun `commands are recognised from what the recognizer really wrote for Egyptian speech`() {
        val read = listOf("اترى", "اعرو", "أعر المكتو", "أعر المكتوب", "إقرأ", "اعر الورأدي")
        val describe = listOf("ايه العدام", "أدام إي", "ودامي", "في حاجة الدام", "أوصف الحوالي", "أوسف الحواليك")
        read.forEach { assertEquals(it, "READ_TEXT_OCR", SpokenCommandMatcher.match(it)) }
        describe.forEach { assertEquals(it, "DESCRIBE_ENVIRONMENT", SpokenCommandMatcher.match(it)) }
        assertEquals("STOP_SPEAKING", SpokenCommandMatcher.match("أسكو"))
        assertNull(SpokenCommandMatcher.match("صباح الخير"))
        // Nothing is a dead end: what is not understood is answered by describing the scene.
        assertEquals("DESCRIBE_ENVIRONMENT", understand("صباح الخير", "UNKNOWN_INTENT"))
        assertEquals("chair", LiveDistanceAndSpeechFormatter.mentionedLabel("فين الكرسي"))
        assertFalse(isBelievable("car", 0.55))
        assertTrue(isBelievable("chair", 0.55))
    }

    @Test
    fun `the closing words have recorded clips`() {
        val catalog = VoiceClipCatalog(File("src/main/assets/voice/index.tsv").readText())
        listOf("person" to Closing.IT_COMES, "car" to Closing.IT_COMES, "chair" to Closing.YOU_GO).forEach {
            val words = LiveDistanceAndSpeechFormatter.arabicClosing(it.first, it.second)
            assertNotNull(words, catalog.clipsFor("شخص قدامك، $words"))
        }
    }
}
