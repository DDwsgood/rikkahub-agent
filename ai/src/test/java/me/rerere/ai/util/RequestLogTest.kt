package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestLogTest {
    @Test
    fun `debug log content keeps short payloads untouched and caps oversized payloads`() {
        val short = "x".repeat(MAX_LOG_CONTENT_CHARS)
        assertEquals(short, truncateLogContent(short))

        val truncated = truncateLogContent(short + "y".repeat(100))
        assertTrue(truncated.startsWith(short))
        assertTrue(truncated.endsWith("... [100 chars truncated]"))
        assertTrue(truncated.length < short.length + 100)
    }
}
