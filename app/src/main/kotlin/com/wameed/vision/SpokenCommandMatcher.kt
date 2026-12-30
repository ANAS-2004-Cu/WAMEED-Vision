package com.wameed.vision

/**
 * Finds a command in what the recognizer wrote for Egyptian speech. Egyptians say ق as a glottal stop, and the
 * recognizer often writes أ، ع or nothing there ("أدامي" for "قدامي", "اترا" for "اقرا"), so words are compared
 * by sound and one wrong letter is allowed. Used only when the exact parser found nothing, and only for
 * commands that are harmless to run by mistake.
 */
internal object SpokenCommandMatcher {
    private val COMMANDS = mapOf(
        "READ_TEXT_OCR" to listOf("اقرا", "اقري", "تقرا", "المكتوب", "مكتوب", "الورقه", "اليافطه"),
        "DESCRIBE_ENVIRONMENT" to
            listOf("قدامي", "قدام", "دامي", "اوصف", "وصف", "حواليك", "حواليا", "شايف", "شايفه", "امامي"),
        "STOP_SPEAKING" to listOf("اسكت", "كفايه", "خلاص", "بطل"),
        "FIND_PERSONAL_OBJECT" to listOf("فين", "دور"),
    ).mapValues { (_, words) -> words.map(::soundsLike) }

    private const val GLOTTAL = "قءأإآعؤئ"
    private const val ENOUGH = 0.65

    fun match(transcript: String): String? {
        val heard = transcript.split(' ').map(::soundsLike).filter { it.length > 1 }
        val best = COMMANDS.mapValues { (_, words) ->
            words.maxOf { word -> heard.maxOfOrNull { similarity(it, word) } ?: 0.0 }
        }.maxByOrNull { it.value }
        return best?.takeIf { it.value >= ENOUGH }?.key
    }

    private fun soundsLike(word: String): String {
        val mapped = word.filter { it in '\u0621'..'\u064A' }.map {
            when (it) {
                in GLOTTAL -> 'ا'
                'ى' -> 'ا'
                'ة' -> 'ه'
                else -> it
            }
        }
        return mapped.joinToString("").replace(Regex("ا+"), "ا")
    }

    private fun similarity(a: String, b: String): Double {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                val change = previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(change, previous[j] + 1, current[j - 1] + 1)
            }
            previous = current
        }
        return 1.0 - previous[b.length].toDouble() / maxOf(a.length, b.length, 1)
    }
}
