package com.wameed.vision.core.coordination

import com.wameed.vision.core.common.DomainError
import com.wameed.vision.core.common.ErrorCategory

/**
 * Returns `true` if this [TaskState] is already terminal or undergoing cancellation.
 */
fun TaskState?.isTerminalOrCancelling(): Boolean =
    this == TaskState.TIMED_OUT ||
        this == TaskState.CANCELLATION_REQUESTED ||
        this == TaskState.CANCELLED ||
        this == TaskState.COMPLETED ||
        this == TaskState.FAILED ||
        this == TaskState.REJECTED

/**
 * Returns `true` if this [TaskRecord] represents a timeout (including native-work
 * `CANCELLATION_REQUESTED` carrying a timeout error).
 */
fun TaskRecord?.isTimedOutRecord(): Boolean {
    if (this == null) return false
    return state == TaskState.TIMED_OUT ||
        (state == TaskState.CANCELLATION_REQUESTED &&
            (terminalError?.category == ErrorCategory.TIMEOUT ||
                terminalError?.errorCode == "TASK_TIMED_OUT"))
}

/**
 * Returns `true` if this [TaskRecord] represents a non-timeout cancellation.
 */
fun TaskRecord?.isCancelledRecord(): Boolean {
    if (this == null) return false
    return state == TaskState.CANCELLED ||
        (state == TaskState.CANCELLATION_REQUESTED && !isTimedOutRecord())
}

/**
 * Preserves this primary [DomainError] while recording a secondary coordinator cleanup failure.
 */
fun DomainError.withCleanupFailureDiagnostic(cleanupFailure: DomainError): DomainError = copy(
    diagnosticMessage = "$diagnosticMessage; " +
        "cleanupFailure=${cleanupFailure.errorCode} (${cleanupFailure.diagnosticMessage})",
)
