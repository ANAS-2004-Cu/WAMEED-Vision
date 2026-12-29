package com.wameed.vision.adapters.android

import android.content.Context
import android.speech.tts.TextToSpeech
import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechPriorityClass
import com.wameed.vision.core.contracts.voice.TtsAvailabilityState
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

internal interface SystemTtsBackend {
    fun initialize(onReady: (TtsAvailabilityState) -> Unit)
    fun setSpeechRate(rate: Float)
    fun speak(text: String, utteranceId: String, flushQueue: Boolean): Boolean
    fun stop()
    fun shutdown()
    fun isSpeaking(): Boolean = false
}

internal class RealAndroidTtsBackend(
    context: Context,
) : SystemTtsBackend {
    private val appContext = context.applicationContext
    @Volatile
    private var engine: TextToSpeech? = null
    @Volatile
    private var ready = false

    override fun initialize(onReady: (TtsAvailabilityState) -> Unit) {
        runCatching {
            engine = TextToSpeech(appContext) { status ->
                if (status != TextToSpeech.SUCCESS) {
                    ready = false
                    onReady(TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE)
                } else {
                    ready = true
                    onReady(probeAvailability())
                }
            }
        }.onFailure {
            ready = false
            onReady(TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE)
        }
    }

    override fun setSpeechRate(rate: Float) {
        runCatching { engine?.setSpeechRate(rate) }
    }

    override fun speak(text: String, utteranceId: String, flushQueue: Boolean): Boolean {
        val tts = engine
        // Each script needs its own voice: an Arabic voice mangles English and the other way round.
        if (!ready || tts == null || !runCatching { selectLanguageFor(tts, text) }.getOrDefault(false)) return false
        var queueMode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return runCatching {
            text.chunked(TextToSpeech.getMaxSpeechInputLength() - 1).all { chunk ->
                val accepted = tts.speak(chunk, queueMode, null, utteranceId) == TextToSpeech.SUCCESS
                queueMode = TextToSpeech.QUEUE_ADD
                accepted
            }
        }.getOrDefault(false)
    }

    override fun isSpeaking(): Boolean = runCatching { engine?.isSpeaking == true }.getOrDefault(false)

    private fun selectLanguageFor(tts: TextToSpeech, text: String): Boolean {
        val arabic = text.any { it in '\u0621'..'\u064A' }
        val language = if (arabic) "ar" else "en"
        if (tts.voice?.locale?.language == language) return true
        val voice = runCatching { tts.voices }.getOrNull().orEmpty()
            .firstOrNull { !it.isNetworkConnectionRequired && it.locale.language == language }
        return if (voice != null) {
            tts.setVoice(voice) == TextToSpeech.SUCCESS
        } else {
            tts.setLanguage(Locale(language)) >= TextToSpeech.LANG_AVAILABLE
        }
    }

    override fun stop() {
        runCatching { engine?.stop() }
    }

    override fun shutdown() {
        runCatching { engine?.shutdown() }
        engine = null
        ready = false
    }

    private fun probeAvailability(): TtsAvailabilityState {
        val tts = engine ?: return TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE
        val voices = runCatching { tts.voices }.getOrNull().orEmpty()
        val offlineArabicVoice = voices.firstOrNull { voice ->
            !voice.isNetworkConnectionRequired && voice.locale.language == "ar"
        }
        val offlineFallbackVoice = voices.firstOrNull { voice -> !voice.isNetworkConnectionRequired }
        val arEgAvailable = runCatching { tts.isLanguageAvailable(Locale("ar", "EG")) }
            .getOrDefault(TextToSpeech.LANG_MISSING_DATA) >= TextToSpeech.LANG_AVAILABLE

        return when {
            offlineArabicVoice != null -> {
                tts.voice = offlineArabicVoice
                TtsAvailabilityState.READY_VERIFIED_OFFLINE
            }
            arEgAvailable -> {
                tts.language = Locale("ar", "EG")
                TtsAvailabilityState.READY_VERIFIED_OFFLINE
            }
            offlineFallbackVoice != null -> {
                tts.voice = offlineFallbackVoice
                TtsAvailabilityState.DEGRADED_FALLBACK_VOICE
            }
            else -> TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE
        }
    }
}

/**
 * Android system [TtsEnginePort] adapter (`ADR-005`, `P2-INT-011`, `P3-OD-05`).
 *
 * Uses `android.speech.tts.TextToSpeech` with offline voice probing, priority `QUEUE_FLUSH`
 * preemption for critical safety alerts, and honest reporting of
 * [TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE] whenever no offline Egyptian/Arabic
 * voice is present so safety decisions never depend on audio playback availability.
 */
class AndroidSystemTtsAdapter internal constructor(
    private val clock: Clock,
    private val backend: SystemTtsBackend,
) : TtsEnginePort {

    constructor(
        context: Context,
        clock: Clock,
    ) : this(
        clock = clock,
        backend = RealAndroidTtsBackend(context),
    )

    private val _availabilityState = MutableStateFlow(TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE)
    override val availabilityState: StateFlow<TtsAvailabilityState> = _availabilityState.asStateFlow()

    @Volatile
    var lastStoppedReason: String? = null
        private set

    init {
        backend.initialize { probed ->
            _availabilityState.value = probed
        }
    }

    fun setSpeechRate(multiplier: Float) {
        backend.setSpeechRate(multiplier.coerceIn(MIN_RATE, MAX_RATE))
    }

    fun shutdown() {
        backend.shutdown()
    }

    val isSpeaking: Boolean get() = backend.isSpeaking()

    override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> {
        val currentAvailability = _availabilityState.value
        val nowMs = clock.monotonicMillis()
        if (currentAvailability == TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE ||
            currentAvailability == TtsAvailabilityState.UNAVAILABLE
        ) {
            return AppResult.Failure(ttsUnavailableError(directive, nowMs))
        }
        val flush = directive.priorityClass == SpeechPriorityClass.CRITICAL_SAFETY_ALERT ||
            directive.priorityClass == SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE
        val spoken = backend.speak(directive.textPayload, directive.messageId.value, flush)
        return if (spoken) {
            AppResult.Success(
                TtsPlaybackOutcome(
                    messageId = directive.messageId,
                    availabilityState = currentAvailability,
                    spoken = true,
                    interrupted = false,
                ),
            )
        } else {
            AppResult.Failure(ttsUnavailableError(directive, nowMs))
        }
    }

    override fun stopImmediately(reason: String) {
        lastStoppedReason = reason
        backend.stop()
    }

    private fun ttsUnavailableError(directive: SpeechDirective, nowMs: Long): DomainError = DomainError(
        errorCode = "TTS_EGYPTIAN_OFFLINE_VOICE_UNAVAILABLE",
        category = ErrorCategory.RESOURCE_ERROR,
        recoverable = true,
        retryable = false,
        recommendedRecovery = RecoveryMechanism.DEGRADE,
        operationId = directive.messageId,
        source = "AndroidSystemTtsAdapter",
        occurredAtMonotonicMs = nowMs,
        diagnosticMessage = "No verified offline Egyptian Arabic TTS voice active (P3-OD-05)",
    )

    companion object {
        private const val MIN_RATE = 0.5f
        private const val MAX_RATE = 2.0f
    }
}
