package com.wameed.vision.core.contracts

/**
 * Canonical execution outcome status of a coordinated task, pipeline stage, or port operation.
 *
 * Strictly separated from envelope schema/delivery status (`EventEnvelope.status`).
 * Values: `COMPLETED`, `PARTIAL`, `FAILED`, `REJECTED`, `TIMED_OUT`, `CANCELLED`.
 */
typealias ExecutionStatus = com.wameed.vision.core.common.ExecutionStatus
