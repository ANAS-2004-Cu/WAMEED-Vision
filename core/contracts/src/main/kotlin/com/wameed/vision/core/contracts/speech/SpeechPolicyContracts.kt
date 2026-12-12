package com.wameed.vision.core.contracts.speech

import com.wameed.vision.core.common.AppResult
import com.wameed.vision.core.common.CorrelationId
import com.wameed.vision.core.common.OperationId
import com.wameed.vision.core.contracts.ContractPayload
import com.wameed.vision.core.contracts.Port
import kotlinx.coroutines.flow.StateFlow

/**
 * Speech urgency tiers (`Phase 2 Detailed Technical Design v1.3`, Sec. 10.3).
 */
enum class SpeechPriorityClass {
    CRITICAL_SAFETY_ALERT,
    HIGH_PRIORITY_SAFETY_UPDATE,
    USER_COMMAND_DIALOGUE,
    AMBIENT_DESCRIPTION,
}

/**
 * Lifecycle state of an individual speech directive (`Phase 2`, Sec. 10.3).
 */
enum class SpeechMessageState {
    QUEUED,
    STARTED,
    INTERRUPTED,
    COMPLETED,
    CANCELLED,
    EXPIRED,
}

/**
 * Priority-governed speech output directive (`FR-043`, `FR-050`, `FR-065`, `AT-12`).
 */
data class SpeechDirective(
    val messageId: OperationId,
    val correlationId: CorrelationId,
    val priorityClass: SpeechPriorityClass,
    val interruptible: Boolean,
    val deduplicationKey: String,
    val textPayload: String,
    val createdAtMonotonicMs: Long,
    val validUntilMonotonicMs: Long? = null,
    val escalationRank: Int = 0,
) : ContractPayload {
    init {
        require(deduplicationKey.isNotBlank()) { "deduplicationKey must not be blank" }
        require(textPayload.isNotBlank()) { "textPayload must not be blank" }
    }
}

/**
 * Callback notified whenever a previously [SpeechMessageState.QUEUED] directive is promoted
 * to [SpeechMessageState.STARTED] after an active higher-priority or prior directive ends.
 */
fun interface SpeechPromotionListener {
    fun onDirectivePromoted(directive: SpeechDirective)
}

/**
 * Callback notified whenever a previously [SpeechMessageState.QUEUED] directive is discarded
 * (expired, duplicate-suppressed, or cancelled while queued) without entering playback.
 */
fun interface SpeechDiscardListener {
    fun onDirectiveDiscarded(directive: SpeechDirective, finalState: SpeechMessageState)
}

/**
 * Priority, interruption, deduplication, and expiration contract for speech delivery (`P2-INT-003`).
 */
interface SpeechPolicyPort : Port {
    fun submit(directive: SpeechDirective): AppResult<SpeechMessageState>

    fun interruptActiveForCriticalAlert(alertDirective: SpeechDirective): AppResult<SpeechMessageState>

    fun cancelNormalSpeechByUser()

    fun markActiveCompleted()

    /**
     * Completes the currently active directive only if its [SpeechDirective.messageId] matches
     * [messageId], preventing callers from clearing another component's or preempting alert's directive.
     */
    fun completeIfActive(messageId: OperationId): Boolean {
        if (activeDirective().value?.messageId != messageId) return false
        markActiveCompleted()
        return true
    }

    /**
     * Cancels the currently active directive (e.g., on TTS failure, expiration, or cooldown skip)
     * only if its [SpeechDirective.messageId] matches [messageId], without removing queued
     * directives.
     *
     * Concrete implementations supporting targeted cancellation must override this method; the
     * safe default returns `false` without mutating active or queued directives.
     */
    fun cancelIfActive(messageId: OperationId): Boolean = false

    /**
     * Registers a listener notified when a queued directive is promoted to [SpeechMessageState.STARTED].
     */
    fun registerPromotionListener(listener: SpeechPromotionListener): AutoCloseable = AutoCloseable { }

    /**
     * Registers a listener notified when a queued directive is discarded from the queue without playing.
     */
    fun registerDiscardListener(listener: SpeechDiscardListener): AutoCloseable = AutoCloseable { }

    fun messageStates(): StateFlow<Map<OperationId, SpeechMessageState>>

    fun activeDirective(): StateFlow<SpeechDirective?>
}
