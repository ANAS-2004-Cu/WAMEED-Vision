package com.wameed.vision.core.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class AppResultTest {
    @Test
    fun `map transforms success value and preserves failure`() {
        val success: AppResult<Int> = AppResult.Success(21)
        val mappedSuccess = success.map { it * 2 }
        assertEquals(42, mappedSuccess.getOrNull())
        assertNull(mappedSuccess.errorOrNull())

        val error = DomainError(
            errorCode = "INVALID_INPUT",
            category = ErrorCategory.INPUT_ERROR,
            recoverable = false,
            retryable = false,
            recommendedRecovery = RecoveryMechanism.REJECT,
            taskId = TaskId("task-1"),
            operationId = OperationId("op-1"),
            source = "validator",
            occurredAtMonotonicMs = 1_000L,
            diagnosticMessage = "Missing required payload",
        )
        val failure: AppResult<Int> = AppResult.Failure(error)
        val mappedFailure = failure.map { it * 2 }
        assertNull(mappedFailure.getOrNull())
        assertEquals(error, mappedFailure.errorOrNull())
    }

    @Test
    fun `operation outcome preserves explicit execution status and rejects completed with error`() {
        val completed = OperationOutcome.completed("ok")
        assertEquals(ExecutionStatus.COMPLETED, completed.executionStatus)
        assertEquals("ok", completed.value)
        assertNull(completed.error)

        val partial = OperationOutcome.partial(
            value = "partial-data",
            error = DomainError(
                errorCode = "SECONDARY_TIMED_OUT",
                category = ErrorCategory.TIMEOUT,
                recoverable = true,
                retryable = true,
                recommendedRecovery = RecoveryMechanism.DEGRADE,
                source = "coordinator",
                occurredAtMonotonicMs = 2_000L,
                diagnosticMessage = "Secondary branch timed out",
            ),
        )
        assertEquals(ExecutionStatus.PARTIAL, partial.executionStatus)
        assertEquals("partial-data", partial.value)

        assertThrows(IllegalArgumentException::class.java) {
            OperationOutcome(
                executionStatus = ExecutionStatus.COMPLETED,
                value = "ok",
                error = DomainError(
                    errorCode = "ERR",
                    category = ErrorCategory.INTERNAL_ERROR,
                    recoverable = false,
                    retryable = false,
                    recommendedRecovery = RecoveryMechanism.ISOLATE,
                    source = "test",
                    occurredAtMonotonicMs = 100L,
                    diagnosticMessage = "unexpected",
                ),
            )
        }
    }
}
