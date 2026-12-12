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
 * Priority, interruption, deduplication, and expiration contract for speech delivery (`P2-INT-003`).
 */
interface SpeechPolicyPort : Port {
    fun submit(directive: SpeechDirective): AppResult<SpeechMessageState>

    fun interruptActiveForCriticalAlert(alertDirective: SpeechDirective): AppResult<SpeechMessageState>

    fun cancelNormalSpeechByUser()

    fun markActiveCompleted()

    fun messageStates(): StateFlow<Map<OperationId, SpeechMessageState>>

    fun activeDirective(): StateFlow<SpeechDirective?>
}
