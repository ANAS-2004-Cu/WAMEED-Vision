package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory
import com.wameed.vision.core.common.RecoveryMechanism
import com.wameed.vision.core.common.SessionId
import com.wameed.vision.core.contracts.DeadLetterOrIsolatedResultSink
import com.wameed.vision.core.contracts.IsolatedResultRecord

internal object CoordinationErrors {
    fun build(
        code: String,
        category: ErrorCategory,
        source: String,
        nowMs: Long,
        message: String,
    ): DomainError = DomainError(
        errorCode = code,
        category = category,
        recoverable = category == ErrorCategory.RESOURCE_ERROR || category == ErrorCategory.TIMEOUT,
        retryable = false,
        recommendedRecovery = when (category) {
            ErrorCategory.RESOURCE_ERROR -> RecoveryMechanism.DEGRADE
            ErrorCategory.INPUT_ERROR -> RecoveryMechanism.REJECT
            else -> RecoveryMechanism.ISOLATE
        },
        taskId = null,
        source = source,
        occurredAtMonotonicMs = nowMs,
        diagnosticMessage = message,
    )

    fun isolate(
        sink: DeadLetterOrIsolatedResultSink,
        sessionId: SessionId?,
        reasonCode: String,
        payloadType: String?,
        error: DomainError,
    ) {
        sink.isolate(
            IsolatedResultRecord(
                taskId = error.taskId,
                operationId = error.operationId,
                sessionId = sessionId,
                reasonCode = reasonCode,
                receivedAtMonotonicMs = error.occurredAtMonotonicMs,
                payloadType = payloadType,
                error = error,
            ),
        )
    }
}
