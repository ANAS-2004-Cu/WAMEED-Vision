package com.wameed.vision.features.voice

import com.wameed.vision.core.contracts.ConfidenceEvidenceType
import com.wameed.vision.core.contracts.DomainConfidence
import com.wameed.vision.core.contracts.voice.AsrTranscriptionResult
import com.wameed.vision.core.contracts.voice.DialogueIntentType
import com.wameed.vision.core.contracts.voice.ParsedVoiceIntent
import com.wameed.vision.core.contracts.voice.SpeechLanguageTag

/**
 * Contract decoupling raw ASR text from structured multilingual intent & slot resolution.
 */
interface MultilingualIntentParser {
    fun parse(asrResult: AsrTranscriptionResult): ParsedVoiceIntent
}

/**
 * Rule-based offline intent parser supporting Egyptian Arabic, Modern Standard Arabic,
 * English, and Arabic-English code-switching (`FR-039`, `Phase 2`, Sec. 10.1, `AT-07`).
 *
 * Explicitly separates [ConfidenceEvidenceType.ASR_TRANSCRIPT] from
 * [ConfidenceEvidenceType.INTENT_CLASSIFICATION] and rejects noise/homophones without
 * triggering false actions.
 */
class RuleBasedMultilingualIntentParser(
    private val minAsrConfidence: Double = DEFAULT_MIN_ASR_CONFIDENCE,
) : MultilingualIntentParser {

    override fun parse(asrResult: AsrTranscriptionResult): ParsedVoiceIntent {
        val normalized = normalizeUtterance(asrResult.rawTranscript)
        val language = resolveLanguageTag(asrResult.detectedLanguage, normalized)

        if (asrResult.confidence.score < minAsrConfidence || normalized.isBlank() || isNoiseOnly(normalized)) {
            return ParsedVoiceIntent(
                intentType = DialogueIntentType.UNKNOWN_INTENT,
                language = language,
                slots = emptyMap(),
                intentConfidence = intentConfidence(LOW_INTENT_SCORE, "NOISE_OR_LOW_ASR_CONFIDENCE"),
                requiresClarification = false,
            )
        }

        val tokens = normalized.split(' ').filter { it.isNotBlank() }
        return classifyNormalizedUtterance(normalized, tokens, language, asrResult.confidence.score)
    }

    private fun classifyNormalizedUtterance(
        normalized: String,
        tokens: List<String>,
        language: SpeechLanguageTag,
        asrScore: Double,
    ): ParsedVoiceIntent {
        val ruleHit = findMatchingRule(normalized, tokens)
        return if (ruleHit != null) {
            buildMatchedIntent(ruleHit.intent, ruleHit.slots, language, minOf(asrScore, ruleHit.baseScore))
        } else if (AMBIGUOUS_TRIGGERS.any { normalized.contains(it) }) {
            ParsedVoiceIntent(
                intentType = DialogueIntentType.CLARIFICATION_NEEDED,
                language = language,
                slots = mapOf("raw_normalized" to normalized),
                intentConfidence = intentConfidence(AMBIGUOUS_INTENT_SCORE, "AMBIGUOUS_TRIGGER_CUE"),
                requiresClarification = true,
                clarificationPromptKey = "CLARIFY_AMBIGUOUS_REQUEST",
            )
        } else {
            ParsedVoiceIntent(
                intentType = DialogueIntentType.UNKNOWN_INTENT,
                language = language,
                slots = emptyMap(),
                intentConfidence = intentConfidence(UNKNOWN_INTENT_SCORE, "NO_MATCHING_COMMAND_RULE"),
                requiresClarification = false,
            )
        }
    }

    private fun buildMatchedIntent(
        intent: DialogueIntentType,
        slots: Map<String, String>,
        language: SpeechLanguageTag,
        score: Double,
    ): ParsedVoiceIntent {
        val needsClarification = intent == DialogueIntentType.CORRECTION_OR_NEGATION &&
            !slots.containsKey(SLOT_TARGET)
        return ParsedVoiceIntent(
            intentType = intent,
            language = language,
            slots = slots,
            intentConfidence = intentConfidence(score.coerceIn(0.0, 1.0), "MULTILINGUAL_RULE_MATCH"),
            requiresClarification = needsClarification,
            clarificationPromptKey = if (needsClarification) "CLARIFY_CORRECTION_TARGET" else null,
        )
    }

    private fun findMatchingRule(normalized: String, tokens: List<String>): RuleMatch? {
        return when {
            matchesAnyPhrase(normalized, STOP_PHRASES) ->
                RuleMatch(DialogueIntentType.STOP_SPEAKING, emptyMap(), HIGH_INTENT_SCORE)
            matchesAnyPhrase(normalized, CORRECTION_PHRASES) ->
                RuleMatch(
                    DialogueIntentType.CORRECTION_OR_NEGATION,
                    extractCorrectionSlots(normalized),
                    HIGH_INTENT_SCORE,
                )
            matchesAnyPhrase(normalized, FOLLOW_UP_PRONOUN_PHRASES) ->
                RuleMatch(DialogueIntentType.FOLLOW_UP_PRONOUN_QUERY, emptyMap(), MEDIUM_HIGH_SCORE)
            matchesAnyPhrase(normalized, REPEAT_PHRASES) ->
                RuleMatch(DialogueIntentType.REPEAT_LAST, emptyMap(), HIGH_INTENT_SCORE)
            matchesAnyPhrase(normalized, OBSTACLE_PHRASES) ->
                RuleMatch(DialogueIntentType.CHECK_OBSTACLES_AHEAD, emptyMap(), HIGH_INTENT_SCORE)
            matchesAnyPhrase(normalized, DESCRIBE_PHRASES) ->
                RuleMatch(DialogueIntentType.DESCRIBE_ENVIRONMENT, emptyMap(), HIGH_INTENT_SCORE)
            matchesAnyPhrase(normalized, OCR_PHRASES) ->
                RuleMatch(DialogueIntentType.READ_TEXT_OCR, emptyMap(), HIGH_INTENT_SCORE)
            matchesAnyPhrase(normalized, PERSON_PHRASES) ->
                RuleMatch(DialogueIntentType.RECOGNIZE_PERSON, emptyMap(), MEDIUM_HIGH_SCORE)
            matchesAnyPhrase(normalized, PLACE_PHRASES) ->
                RuleMatch(DialogueIntentType.WHERE_AM_I_PLACE, emptyMap(), MEDIUM_HIGH_SCORE)
            matchesAnyPhrase(normalized, FIND_OBJECT_PHRASES) ->
                RuleMatch(DialogueIntentType.FIND_PERSONAL_OBJECT, extractTargetSlots(tokens), HIGH_INTENT_SCORE)
            else -> findNearMiss(tokens)
        }
    }

    /**
     * Speech recognisers often get one letter of a short command wrong. Only commands that merely read
     * something out are matched this loosely.
     */
    private fun findNearMiss(tokens: List<String>): RuleMatch? = NEAR_MISS_WORDS.entries
        .firstOrNull { (word, _) -> tokens.any { isOneEditApart(it, word) } }
        ?.let { RuleMatch(it.value, emptyMap(), MEDIUM_HIGH_SCORE) }

    private fun isOneEditApart(heard: String, word: String): Boolean {
        val gap = heard.length - word.length
        if (gap < -1 || gap > 1) return false
        var same = 0
        while (same < minOf(heard.length, word.length) && heard[same] == word[same]) same++
        val heardRest = heard.drop(same + if (gap >= 0) 1 else 0)
        val wordRest = word.drop(same + if (gap <= 0) 1 else 0)
        return heardRest == wordRest
    }

    private fun extractCorrectionSlots(normalized: String): Map<String, String> {
        val afterCue = CORRECTION_PHRASES
            .sortedByDescending { it.length }
            .firstOrNull { normalized.contains(it) }
            ?.let { normalized.substringAfter(it).trim() }
            .orEmpty()
        val rawTokens = afterCue.split(' ').filter { it.isNotBlank() && it !in FILLER_WORDS }
        val resolvedTarget = canonicalizeObjectToken(rawTokens)
        return if (resolvedTarget != null) {
            mapOf(SLOT_CORRECTED_TARGET to resolvedTarget, SLOT_TARGET to resolvedTarget)
        } else {
            emptyMap()
        }
    }

    private fun extractTargetSlots(tokens: List<String>): Map<String, String> {
        val contentTokens = tokens.filter { it !in FIND_TRIGGER_WORDS && it !in FILLER_WORDS }
        val target = canonicalizeObjectToken(contentTokens)
        return if (target != null) mapOf(SLOT_TARGET to target) else emptyMap()
    }

    private fun canonicalizeObjectToken(tokens: List<String>): String? {
        val canonicalMatch = tokens.firstNotNullOfOrNull { OBJECT_SYNONYMS[it] }
        return canonicalMatch ?: tokens.firstOrNull()
    }

    private fun matchesAnyPhrase(normalized: String, phrases: List<String>): Boolean =
        phrases.any { phrase ->
            val paddedText = " $normalized "
            paddedText.contains(" $phrase ") || normalized == phrase
        }

    private fun normalizeUtterance(raw: String): String {
        val stripped = raw
            .replace(DIACRITICS_REGEX, "")
            .replace('\u0640'.toString(), "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .lowercase()
            .replace(PUNCTUATION_REGEX, " ")
            .replace(ARABIC_PREFIX_AL_REGEX, " ")
        return stripped.trim().replace(MULTI_SPACE_REGEX, " ")
    }

    private fun resolveLanguageTag(hint: SpeechLanguageTag, normalized: String): SpeechLanguageTag {
        val hasArabic = normalized.any { ch -> ch in '\u0600'..'\u06FF' }
        val hasLatin = normalized.any { ch -> ch in 'a'..'z' }
        return when {
            hasArabic && hasLatin -> SpeechLanguageTag.CODE_SWITCH_AR_EN
            hint != SpeechLanguageTag.UNKNOWN_LANGUAGE -> hint
            hasArabic -> SpeechLanguageTag.EGYPTIAN_ARABIC
            hasLatin -> SpeechLanguageTag.ENGLISH
            else -> SpeechLanguageTag.UNKNOWN_LANGUAGE
        }
    }

    private fun isNoiseOnly(normalized: String): Boolean {
        val tokens = normalized.split(' ').filter { it.isNotBlank() }
        return tokens.isEmpty() || tokens.all { it in NOISE_TOKENS || it.length == 1 && !it[0].isLetter() }
    }

    private fun intentConfidence(score: Double, note: String): DomainConfidence = DomainConfidence(
        evidenceType = ConfidenceEvidenceType.INTENT_CLASSIFICATION,
        score = score,
        calibrated = false,
        basisNote = note,
    )

    private data class RuleMatch(
        val intent: DialogueIntentType,
        val slots: Map<String, String>,
        val baseScore: Double,
    )

    companion object {
        const val SLOT_TARGET = "target"
        const val SLOT_CORRECTED_TARGET = "corrected_target"

        private const val DEFAULT_MIN_ASR_CONFIDENCE = 0.35
        private const val HIGH_INTENT_SCORE = 0.90
        private const val MEDIUM_HIGH_SCORE = 0.85
        private const val AMBIGUOUS_INTENT_SCORE = 0.45
        private const val LOW_INTENT_SCORE = 0.15
        private const val UNKNOWN_INTENT_SCORE = 0.20

        private val DIACRITICS_REGEX = Regex("""[\u064B-\u065F\u0670]""")
        private val PUNCTUATION_REGEX = Regex("""[؟?!.,;:"'()\[\]{}\-_/\\]""")
        private val ARABIC_PREFIX_AL_REGEX = Regex("""\bال\s+(?=[a-z])""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")

        private val NOISE_TOKENS = setOf("hmm", "uh", "um", "noise", "static", "hum", "background", "اه", "ام", "هم")

        private val STOP_PHRASES = listOf(
            "اسكت", "كفايه", "خلاص", "توقف", "بس كده",
            "stop", "stop speaking", "cancel", "quiet", "silence",
        )
        private val CORRECTION_PHRASES = listOf(
            "لا قصدي", "لا اقصد", "مش ده", "مش دي", "قصدي",
            "no i mean", "i meant", "not that", "actually",
        )
        private val FOLLOW_UP_PRONOUN_PHRASES = listOf(
            "هو فين", "هي فين", "فينها", "فينه", "كانت فين", "كان فين",
            "طب هي", "طب هو", "فينو", "where is it", "where was it", "find it",
        )
        private val REPEAT_PHRASES = listOf("عيد", "قول تاني", "مسمعتش", "كرر", "repeat", "say again", "pardon")
        private val OBSTACLE_PHRASES = listOf(
            "خطر", "سلم", "عقبه", "عائق", "في حاجه قدامي", "قدامي حاجه",
            "obstacle", "obstacles", "hazard", "hazards", "stairs", "anything ahead",
        )
        private val DESCRIBE_PHRASES = listOf(
            "ايه اللي قدامي", "ايه قدامي", "قدامي ايه", "شايف ايه", "اوصف", "صف لي", "ماذا امامي",
            "what is in front", "whats in front", "describe", "what do you see",
        )
        private val OCR_PHRASES = listOf(
            "اقرا", "اقري", "اقراء", "مكتوب ايه", "الورقه دي", "اقرا النص",
            "read this", "read text", "what does it say", "ocr",
        )
        private val NEAR_MISS_WORDS = mapOf(
            "قدامي" to DialogueIntentType.DESCRIBE_ENVIRONMENT,
            "المكتوب" to DialogueIntentType.READ_TEXT_OCR,
        )
        private val PERSON_PHRASES = listOf(
            "مين ده", "مين دي", "مين قدامي", "من هذا",
            "who is this", "who is that", "who is in front",
        )
        private val PLACE_PHRASES = listOf(
            "انا فين", "ده مكان ايه", "فين انا", "اين انا",
            "where am i", "what room", "what place",
        )
        private val FIND_OBJECT_PHRASES = listOf(
            "فين", "دور علي", "اين",
            "where is my", "where are my", "find my", "find", "locate",
        )
        private val AMBIGUOUS_TRIGGERS = listOf("حاجة", "حاجه", "شيء", "something", "that thing")

        private val FIND_TRIGGER_WORDS = setOf("فين", "دور", "علي", "اين", "where", "is", "are", "my", "find", "locate")
        private val FILLER_WORDS = setOf(
            "ال", "بتاعي", "بتاعتي", "دي", "ده", "لو", "سمحت", "من", "فضلك", "دلوقتي", "please", "the", "my",
        )

        private val OBJECT_SYNONYMS = mapOf(
            "مفاتيح" to "keys", "المفاتيح" to "keys", "مفتاح" to "keys", "المفتاح" to "keys", "keys" to "keys",
            "محفظه" to "wallet", "المحفظه" to "wallet", "wallet" to "wallet",
            "نظاره" to "glasses", "النظاره" to "glasses", "glasses" to "glasses",
            "شنطه" to "bag", "الشنطه" to "bag", "حقيبه" to "bag", "bag" to "bag",
            "موبايل" to "phone", "الموبايل" to "phone", "تليفون" to "phone", "phone" to "phone",
            "لابتوب" to "laptop", "اللابتوب" to "laptop", "laptop" to "laptop",
            "ورقه" to "paper", "الورقه" to "paper", "paper" to "paper",
        )
    }
}
