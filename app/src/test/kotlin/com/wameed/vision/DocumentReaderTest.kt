package com.wameed.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentReaderTest {
    @Test
    fun `marks that are not words are not read out`() {
        assertEquals("مخرج الطوارئ\nEXIT 2", cleanReadText("| .\n  مخرج الطوارئ \n—\nEXIT 2\n:\n"))
        assertEquals("", cleanReadText("|\n . — \n"))
    }

    @Test
    fun `a page counts as Arabic by its letters`() {
        assertTrue(isMostlyArabic("مخرج الطوارئ EXIT"))
        assertFalse(isMostlyArabic("Take one tablet بعد"))
    }
}
