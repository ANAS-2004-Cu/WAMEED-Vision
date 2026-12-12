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
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale

private const val DEFAULT_TTS_MAX_INPUT_LENGTH = 4_000

internal interface SystemTtsBackend {
    fun initialize(onReady: (TtsAvailabilityState) -> Unit)
    fun setSpeechRate(rate: Float)
    fun speak(text: String, utteranceId: String, flushQueue: Boolean): Boolean
    fun stop()
    fun shutdown()
    fun setPlaybackCompletionListener(listener: (String, Boolean, Boolean) -> Unit) = Unit
    fun maxInputLength(): Int = DEFAULT_TTS_MAX_INPUT_LENGTH
}

internal class RealAndroidTtsBackend(
    context: Context,
) : SystemTtsBackend {
    private val appContext = context.applicationContext
    @Volatile
    private var engine: TextToSpeech? = null
    @Volatile
    private var ready = false
    @Volatile
    private var playbackCompletionListener: (String, Boolean, Boolean) -> Unit = { _, _, _ -> }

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
            engine?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    utteranceId?.let { playbackCompletionListener(it, true, false) }
                }

                override fun onError(utteranceId: String?) {
                    utteranceId?.let { playbackCompletionListener(it, false, false) }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    utteranceId?.let { playbackCompletionListener(it, false, interrupted) }
                }
            })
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
        if (!ready || tts == null) return false
        val queueMode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return runCatching {
            tts.speak(text, queueMode, null, utteranceId) == TextToSpeech.SUCCESS
        }.getOrDefault(false)
    }

    override fun maxInputLength(): Int = TextToSpeech.getMaxSpeechInputLength()

    override fun stop() {
        runCatching { engine?.stop() }
    }

    override fun shutdown() {
        runCatching { engine?.shutdown() }
        engine = null
        ready = false
    }

    override fun setPlaybackCompletionListener(listener: (String, Boolean, Boolean) -> Unit) {
        playbackCompletionListener = listener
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

    private data class PendingPlayback(
        val directive: SpeechDirective,
        val callback: (TtsPlaybackOutcome) -> Unit,
        val chunkIds: List<String>,
    )

    constructor(
        context: Context,
        clock: Clock,
    ) : this(
        clock = clock,
        backend = RealAndroidTtsBackend(context),
    )

    private val _availabilityState = MutableStateFlow(TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE)
    override val availabilityState: StateFlow<TtsAvailabilityState> = _availabilityState.asStateFlow()
    private val pendingPlaybacks = ConcurrentHashMap<String, PendingPlayback>()

    @Volatile
    var lastStoppedReason: String? = null
        private set

    init {
        backend.setPlaybackCompletionListener(::onPlaybackFinished)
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

    override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> {
        val currentAvailability = _availabilityState.value
        if (currentAvailability == TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE ||
            currentAvailability == TtsAvailabilityState.UNAVAILABLE
        ) {
            return AppResult.Failure(ttsUnavailableError(directive, clock.monotonicMillis()))
        }
        return startPlayback(directive, currentAvailability) { }
    }

    override fun speak(
        directive: SpeechDirective,
        onPlaybackFinished: (TtsPlaybackOutcome) -> Unit,
    ): AppResult<TtsPlaybackOutcome> {
        val currentAvailability = _availabilityState.value
        val nowMs = clock.monotonicMillis()
        return if (currentAvailability == TtsAvailabilityState.DEGRADED_NO_EGYPTIAN_OFFLINE_VOICE ||
            currentAvailability == TtsAvailabilityState.UNAVAILABLE
        ) {
            AppResult.Failure(ttsUnavailableError(directive, nowMs))
        } else {
            startPlayback(directive, currentAvailability, onPlaybackFinished)
        }
    }

    private fun startPlayback(
        directive: SpeechDirective,
        currentAvailability: TtsAvailabilityState,
        onPlaybackFinished: (TtsPlaybackOutcome) -> Unit,
    ): AppResult<TtsPlaybackOutcome> {
        val utteranceId = directive.messageId.value
        val chunks = splitForTts(directive.textPayload, backend.maxInputLength())
        val chunkIds = chunks.indices.map { index ->
            if (chunks.size == 1) utteranceId else "$utteranceId:$index"
        }
        val pending = PendingPlayback(directive, onPlaybackFinished, chunkIds)
        chunkIds.forEach { pendingPlaybacks[it] = pending }
        val flush = directive.priorityClass == SpeechPriorityClass.CRITICAL_SAFETY_ALERT ||
            directive.priorityClass == SpeechPriorityClass.HIGH_PRIORITY_SAFETY_UPDATE
        val accepted = chunks.indices.all { index ->
            backend.speak(chunks[index], chunkIds[index], flushQueue = flush && index == 0)
        }
        if (!accepted) {
            chunkIds.forEach { pendingPlaybacks.remove(it, pending) }
            return AppResult.Failure(ttsUnavailableError(directive, clock.monotonicMillis()))
        }
        return AppResult.Success(
            TtsPlaybackOutcome(
                messageId = directive.messageId,
                availabilityState = currentAvailability,
                spoken = true,
                interrupted = false,
            ),
        )
    }

    override fun stopImmediately(reason: String) {
        lastStoppedReason = reason
        backend.stop()
        pendingPlaybacks.values.toSet().forEach { pending ->
            pending.chunkIds.forEach { pendingPlaybacks.remove(it, pending) }
            runCatching {
                pending.callback(
                    TtsPlaybackOutcome(
                        messageId = pending.directive.messageId,
                        availabilityState = _availabilityState.value,
                        spoken = false,
                        interrupted = true,
                    ),
                )
            }
        }
    }

    private fun onPlaybackFinished(utteranceId: String, succeeded: Boolean, interrupted: Boolean) {
        val pending = pendingPlaybacks[utteranceId] ?: return
        if (succeeded && !interrupted && utteranceId != pending.chunkIds.last()) {
            pendingPlaybacks.remove(utteranceId, pending)
            return
        }
        pending.chunkIds.forEach { pendingPlaybacks.remove(it, pending) }
        val error = if (!succeeded && !interrupted) {
            ttsUnavailableError(pending.directive, clock.monotonicMillis())
        } else {
            null
        }
        pending.callback(
            TtsPlaybackOutcome(
                messageId = pending.directive.messageId,
                availabilityState = _availabilityState.value,
                spoken = succeeded,
                interrupted = interrupted,
                failureError = error,
            ),
        )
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

        internal fun splitForTts(text: String, maxLength: Int): List<String> {
            require(maxLength > 0)
            if (text.length <= maxLength) return listOf(text)
            val result = ArrayList<String>()
            var start = 0
            while (start < text.length) {
                var end = minOf(start + maxLength, text.length)
                if (end < text.length) {
                    val boundary = text.lastIndexOf(' ', end - 1).takeIf { it >= start }
                    if (boundary != null) end = boundary + 1
                }
                if (end == start) end = minOf(start + maxLength, text.length)
                result += text.substring(start, end)
                start = end
            }
            return result
        }
    }
}
