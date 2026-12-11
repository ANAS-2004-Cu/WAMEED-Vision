package com.wameed.vision.core.common

/**
 * Standardized error taxonomy across WAMEED-Vision modules (`Phase 2 Detailed Technical Design v1.3`, Sec. 5).
 */
enum class ErrorCategory {
    INPUT_ERROR,
    PERMISSION_ERROR,
    RESOURCE_ERROR,
    RUNTIME_ERROR,
    TIMEOUT,
    DATA_ERROR,
    INTERNAL_ERROR,
}

/**
 * Recommended recovery action attached to a [DomainError].
 */
enum class RecoveryMechanism {
    RETRY,
    FALLBACK,
    DEGRADE,
    REJECT,
    RECOVER,
    ISOLATE,
}

/**
 * Typed, non-exception boundary error carried across WAMEED-Vision modules.
 *
 * [diagnosticMessage] MUST remain strictly PII-free (no raw camera frames, audio buffers,
 * face/object embeddings, or user identifiers).
 */
data class DomainError(
    val errorCode: String,
    val category: ErrorCategory,
    val recoverable: Boolean,
    val retryable: Boolean,
    val recommendedRecovery: RecoveryMechanism,
    val taskId: TaskId? = null,
    val operationId: OperationId? = null,
    val source: String,
    val occurredAtMonotonicMs: Long,
    val diagnosticMessage: String,
) {
    init {
        require(errorCode.isNotBlank()) { "errorCode must not be blank" }
        require(source.isNotBlank()) { "source must not be blank" }
    }
}
