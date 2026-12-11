package com.wameed.vision

import org.junit.Assert.assertEquals
import org.junit.Test

class ApplicationShellTest {
    @Test
    fun `application package matches com wameed vision`() {
        assertEquals("com.wameed.vision", WameedApplication::class.java.`package`?.name)
    }
}
