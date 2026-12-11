package com.wameed.vision.core.common

/**
 * Canonical execution outcome status of a coordinated task, pipeline stage, or operation.
 */
enum class ExecutionStatus {
    COMPLETED,
    PARTIAL,
    FAILED,
    REJECTED,
    TIMED_OUT,
    CANCELLED,
}

/**
 * Explicit outcome wrapper representing either a typed success [value] or a typed [DomainError].
 */
sealed interface AppResult<out T> {
    data class Success<out T>(val value: T) : AppResult<T>
    data class Failure(val error: DomainError) : AppResult<Nothing>
}

/**
 * Coordinated operation outcome carrying explicit [executionStatus] alongside optional [value] and [error].
 *
 * Strictly distinct from envelope delivery/schema status (`event.status`).
 */
data class OperationOutcome<out T>(
    val executionStatus: ExecutionStatus,
    val value: T? = null,
    val error: DomainError? = null,
) {
    init {
        if (executionStatus == ExecutionStatus.COMPLETED) {
            require(error == null) { "COMPLETED OperationOutcome must not carry a DomainError" }
        }
    }

    companion object {
        fun <T> completed(value: T): OperationOutcome<T> =
            OperationOutcome(executionStatus = ExecutionStatus.COMPLETED, value = value, error = null)

        fun <T> partial(value: T?, error: DomainError? = null): OperationOutcome<T> =
            OperationOutcome(executionStatus = ExecutionStatus.PARTIAL, value = value, error = error)

        fun failed(error: DomainError): OperationOutcome<Nothing> =
            OperationOutcome(executionStatus = ExecutionStatus.FAILED, value = null, error = error)

        fun rejected(error: DomainError): OperationOutcome<Nothing> =
            OperationOutcome(executionStatus = ExecutionStatus.REJECTED, value = null, error = error)

        fun timedOut(error: DomainError? = null): OperationOutcome<Nothing> =
            OperationOutcome(executionStatus = ExecutionStatus.TIMED_OUT, value = null, error = error)

        fun cancelled(error: DomainError? = null): OperationOutcome<Nothing> =
            OperationOutcome(executionStatus = ExecutionStatus.CANCELLED, value = null, error = error)
    }
}

inline fun <T, R> AppResult<T>.map(transform: (T) -> R): AppResult<R> =
    when (this) {
        is AppResult.Success -> AppResult.Success(transform(value))
        is AppResult.Failure -> this
    }

fun <T> AppResult<T>.getOrNull(): T? =
    when (this) {
        is AppResult.Success -> value
        is AppResult.Failure -> null
    }

fun <T> AppResult<T>.errorOrNull(): DomainError? =
    when (this) {
        is AppResult.Success -> null
        is AppResult.Failure -> error
    }
