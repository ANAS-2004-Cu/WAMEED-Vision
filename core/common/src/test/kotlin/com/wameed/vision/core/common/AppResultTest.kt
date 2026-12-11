package com.wameed.vision.core.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AppResultTest {
    @Test
    fun `map transforms success value and preserves failure`() {
        val success: AppResult<Int> = AppResult.Success(21)
        val mappedSuccess = success.map { it * 2 }
        assertEquals(42, mappedSuccess.getOrNull())
        assertNull(mappedSuccess.errorOrNull())

        val error = DomainError.Validation(code = "INVALID", message = "bad input")
        val failure: AppResult<Int> = AppResult.Failure(error)
        val mappedFailure = failure.map { it * 2 }
        assertNull(mappedFailure.getOrNull())
        assertEquals(error, mappedFailure.errorOrNull())
    }
}
