package com.wameed.vision.core.common

/**
 * Root marker for typed, non-exception domain and boundary errors across WAMEED-Vision.
 */
sealed interface DomainError {
    val code: String
    val message: String
    val retryable: Boolean

    data class Validation(
        override val code: String,
        override val message: String,
        override val retryable: Boolean = false,
    ) : DomainError

    data class StaleEvidence(
        override val code: String,
        override val message: String,
        override val retryable: Boolean = true,
    ) : DomainError

    data class ResourceUnavailable(
        override val code: String,
        override val message: String,
        override val retryable: Boolean = true,
    ) : DomainError

    data class PolicyViolation(
        override val code: String,
        override val message: String,
        override val retryable: Boolean = false,
    ) : DomainError

    data class Unexpected(
        override val code: String,
        override val message: String,
        override val retryable: Boolean = false,
    ) : DomainError
}
