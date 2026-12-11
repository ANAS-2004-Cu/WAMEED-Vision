package com.wameed.vision.core.contracts

/**
 * Lifecycle status of a coordinated task, pipeline stage, or port invocation.
 */
enum class ExecutionStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    DEGRADED,
    CANCELLED,
    FAILED,
}
