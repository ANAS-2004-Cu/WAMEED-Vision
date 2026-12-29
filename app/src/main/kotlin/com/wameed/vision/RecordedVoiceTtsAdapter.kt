package com.wameed.vision

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.wameed.vision.core.common.AppResult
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

/** Maps a sentence (or a "، " separated list of sentences) to pre-rendered clips. */
internal class VoiceClipCatalog(index: String) {
    private val clips: Map<String, String> = index.lineSequence()
        .mapNotNull { line -> line.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] } }
        .toMap()

    val isEmpty: Boolean get() = clips.isEmpty()

    /** Null unless every part is recorded: half a sentence is never played. */
    fun clipsFor(text: String): List<String>? {
        clips[text]?.let { return listOf(it) }
        val parts = text.split("، ").map { clips[it] }
        return parts.filterNotNull().takeIf { it.size == parts.size }
    }

    companion object {
        const val DIRECTORY = "voice"

        fun fromAssets(context: Context): VoiceClipCatalog = VoiceClipCatalog(
            runCatching {
                context.assets.open("$DIRECTORY/index.tsv").bufferedReader().use { it.readText() }
            }.getOrDefault(""),
        )
    }
}

/** Plays clips one after another. All calls are made from any thread. */
internal class ClipPlayer(private val context: Context) {
    private var player: MediaPlayer? = null
    private val queue = ArrayDeque<String>()

    val isBusy: Boolean
        @Synchronized get() = player != null

    @Synchronized
    fun play(files: List<String>) {
        queue.addAll(files)
        if (player == null) playNext()
    }

    @Synchronized
    fun stop() {
        queue.clear()
        release()
    }

    @Synchronized
    private fun playNext() {
        release()
        val file = queue.removeFirstOrNull() ?: return
        val next = MediaPlayer()
        runCatching {
            next.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            context.assets.openFd("${VoiceClipCatalog.DIRECTORY}/$file").use {
                next.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            next.setOnCompletionListener { playNext() }
            next.prepare()
            next.start()
            player = next
        }.onFailure { next.release() }
    }

    private fun release() {
        player?.release()
        player = null
    }
}

/**
 * Speaks fixed sentences with a natural pre-recorded Arabic voice (instant, no synthesis on the phone) and
 * leaves anything else, such as text read by OCR, to the system voice.
 */
internal class RecordedVoiceTtsAdapter(
    private val catalog: VoiceClipCatalog,
    private val player: ClipPlayer,
    private val system: TtsEnginePort,
    private val isReading: () -> Boolean = { false },
) : TtsEnginePort {
    override val availabilityState: StateFlow<TtsAvailabilityState> =
        if (catalog.isEmpty) {
            system.availabilityState
        } else {
            MutableStateFlow(TtsAvailabilityState.READY_VERIFIED_OFFLINE)
        }

    override fun speak(directive: SpeechDirective): AppResult<TtsPlaybackOutcome> {
        val critical = directive.priorityClass == SpeechPriorityClass.CRITICAL_SAFETY_ALERT
        val files = catalog.clipsFor(directive.textPayload)
        if (critical) stopImmediately("critical_alert")
        // A routine alert that cannot start now is dropped, not queued: it would be stale when it played.
        val dialogue = directive.priorityClass == SpeechPriorityClass.USER_COMMAND_DIALOGUE
        return when {
            files == null -> system.speak(directive)
            // Routine alerts also wait while a page is being read aloud; critical ones stopped it above.
            !dialogue && (player.isBusy || isReading()) -> AppResult.Failure(busyError(directive))
            else -> {
                player.play(files)
                AppResult.Success(
                    TtsPlaybackOutcome(
                        messageId = directive.messageId,
                        availabilityState = availabilityState.value,
                        spoken = true,
                        interrupted = false,
                    ),
                )
            }
        }
    }

    override fun stopImmediately(reason: String) {
        player.stop()
        system.stopImmediately(reason)
    }

    private fun busyError(directive: SpeechDirective) = DomainError(
        errorCode = "TTS_BUSY",
        category = ErrorCategory.RESOURCE_ERROR,
        recoverable = true,
        retryable = true,
        recommendedRecovery = RecoveryMechanism.RETRY,
        operationId = directive.messageId,
        source = "RecordedVoiceTtsAdapter",
        occurredAtMonotonicMs = directive.createdAtMonotonicMs,
        diagnosticMessage = "A sentence is already playing",
    )
}
