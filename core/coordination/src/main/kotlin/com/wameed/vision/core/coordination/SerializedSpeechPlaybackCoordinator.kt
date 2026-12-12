package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.Clock
import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.contracts.speech.SpeechDirective
import com.wameed.vision.core.contracts.speech.SpeechMessageState
import com.wameed.vision.core.contracts.speech.SpeechPolicyPort
import com.wameed.vision.core.contracts.voice.TtsEnginePort
import com.wameed.vision.core.contracts.voice.TtsPlaybackOutcome
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serializes active-directive eligibility verification together with [TtsEnginePort.speak] and
 * [TtsEnginePort.stopImmediately] under an isolated [playbackLock], without holding dispatcher
 * locks across TTS IPC or listener callbacks.
 *
 * Eliminates the TOCTOU window where an interrupted, cancelled, or expired lower-priority directive
 * could still invoke `speak()` (`QUEUE_ADD`) after a `CRITICAL_SAFETY_ALERT` (`QUEUE_FLUSH`) or
 * user barge-in stop.
 */
class SerializedSpeechPlaybackCoordinator(
    private val clock: Clock,
    private val speechPolicy: SpeechPolicyPort,
    private val ttsEngine: TtsEnginePort,
    private val beforeAcquireLockHook: (SpeechDirective) -> Unit = {},
) {
    private val playbackLock = Any()

    fun speakIfEligible(directive: SpeechDirective): TtsPlaybackOutcome {
        beforeAcquireLockHook(directive)
        var shouldCancel = false
        val outcome = synchronized(playbackLock) {
            val active = speechPolicy.activeDirective().value
            val nowMs = clock.monotonicMillis()
            val expired = SpeechPolicyHelpers.isDirectiveExpired(directive, nowMs)
            when {
                active?.messageId != directive.messageId -> {
                    val state = speechPolicy.messageStates().value[directive.messageId]
                    TtsPlaybackOutcome(
                        messageId = directive.messageId,
                        availabilityState = ttsEngine.availabilityState.value,
                        spoken = false,
                        interrupted = state == SpeechMessageState.INTERRUPTED,
                        failureError = null,
                    )
                }
                expired -> {
                    shouldCancel = true
                    TtsPlaybackOutcome(
                        messageId = directive.messageId,
                        availabilityState = ttsEngine.availabilityState.value,
                        spoken = false,
                        interrupted = false,
                        failureError = null,
                    )
                }
                else -> {
                    invokeEngineSafely(directive) { playback -> finishPlayback(directive, playback) }.also { playback ->
                        if (!playback.spoken && !playback.interrupted) shouldCancel = true
                    }
                }
            }
        }
        if (shouldCancel) {
            speechPolicy.cancelIfActive(directive.messageId)
        }
        return outcome
    }

    fun interruptByUser(reason: String) {
        synchronized(playbackLock) {
            ttsEngine.stopImmediately(reason)
            speechPolicy.cancelNormalSpeechByUser()
        }
    }

    private fun finishPlayback(directive: SpeechDirective, playback: TtsPlaybackOutcome) {
        if (playback.spoken && playback.failureError == null && !playback.interrupted) {
            speechPolicy.completeIfActive(directive.messageId)
        } else {
            speechPolicy.cancelIfActive(directive.messageId)
        }
    }

    private fun invokeEngineSafely(
        directive: SpeechDirective,
        onPlaybackFinished: (TtsPlaybackOutcome) -> Unit,
    ): TtsPlaybackOutcome =
        runCatching {
            val completed = AtomicBoolean(false)
            ttsEngine.speak(directive) { outcome ->
                if (completed.compareAndSet(false, true)) onPlaybackFinished(outcome)
            }
        }.fold(
            onSuccess = { speakRes ->
                when (speakRes) {
                    is AppResult.Success -> speakRes.value
                    is AppResult.Failure -> TtsPlaybackOutcome(
                        messageId = directive.messageId,
                        availabilityState = ttsEngine.availabilityState.value,
                        spoken = false,
                        interrupted = false,
                        failureError = speakRes.error,
                    )
                }
            },
            onFailure = { err ->
                TtsPlaybackOutcome(
                    messageId = directive.messageId,
                    availabilityState = ttsEngine.availabilityState.value,
                    spoken = false,
                    interrupted = false,
                    failureError = DomainError(
                        errorCode = "TTS_PLAYBACK_EXCEPTION",
                        category = ErrorCategory.RUNTIME_ERROR,
                        recoverable = true,
                        retryable = false,
                        recommendedRecovery = RecoveryMechanism.DEGRADE,
                        operationId = directive.messageId,
                        source = "SerializedSpeechPlaybackCoordinator",
                        occurredAtMonotonicMs = clock.monotonicMillis(),
                        diagnosticMessage = "TTS playback threw exception: ${err.message ?: "unknown"}",
                    ),
                )
            },
        )
}
