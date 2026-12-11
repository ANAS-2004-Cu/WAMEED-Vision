package com.wameed.vision.core.common

/**
 * Explicit outcome wrapper representing either a typed success [value] or a typed [DomainError].
 */
sealed interface AppResult<out T> {
    data class Success<out T>(val value: T) : AppResult<T>
    data class Failure(val error: DomainError) : AppResult<Nothing>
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
