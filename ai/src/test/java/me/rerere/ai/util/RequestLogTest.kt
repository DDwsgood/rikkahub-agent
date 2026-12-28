package me.rerere.ai.util

import me.rerere.common.android.Logging
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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

    @Test
    fun `truncateLogContent handles empty boundary and tiny limits`() {
        assertEquals("", truncateLogContent("", maxChars = 0))
        assertEquals("", truncateLogContent(""))
        assertEquals("... [1 chars truncated]", truncateLogContent("x", maxChars = 0))
        assertEquals("a... [2 chars truncated]", truncateLogContent("abc", maxChars = 1))
        assertThrows(IllegalArgumentException::class.java) {
            truncateLogContent("abc", maxChars = -1)
        }
    }

    @Test
    fun `truncateLogContent boundary around max content chars`() {
        val under = "a".repeat(MAX_LOG_CONTENT_CHARS - 1)
        assertEquals(under, truncateLogContent(under))
        val over = "b".repeat(MAX_LOG_CONTENT_CHARS + 1)
        assertEquals(
            "b".repeat(MAX_LOG_CONTENT_CHARS) + "... [1 chars truncated]",
            truncateLogContent(over),
        )
    }

    @Test
    fun `release stream parse log omits exception message while debug includes it`() {
        val error = IllegalArgumentException("malformed payload: secret-response-body")
        val release = streamParseFailureLogMessage(error, debug = false)
        assertEquals("onEvent: skipping malformed chunk (IllegalArgumentException)", release)
        assertFalse(release.contains("secret-response-body"))

        val debug = streamParseFailureLogMessage(error, debug = true)
        assertEquals("onEvent: skipping malformed chunk (malformed payload: secret-response-body)", debug)
    }

    @Test
    fun `payload logging helpers do not evaluate bodies when debug logging is disabled`() {
        val previous = Logging.isDebugLoggingEnabled()
        try {
            Logging.setDebugLoggingEnabled(false)
            var requestBodyEvaluated = false
            var responseBodyEvaluated = false
            logRequestBody("Tag", "request") {
                requestBodyEvaluated = true
                "request-body"
            }
            logResponseContent("Tag") {
                responseBodyEvaluated = true
                "response-body"
            }
            assertFalse(requestBodyEvaluated)
            assertFalse(responseBodyEvaluated)
        } finally {
            Logging.setDebugLoggingEnabled(previous)
        }
    }

    @Test
    fun `payload logging helpers evaluate bodies on the debug path`() {
        val previous = Logging.isDebugLoggingEnabled()
        try {
            Logging.setDebugLoggingEnabled(true)
            var requestBodyEvaluated = false
            var responseBodyEvaluated = false
            logRequestBody("Tag", "request") {
                requestBodyEvaluated = true
                "x".repeat(MAX_LOG_CONTENT_CHARS + 10)
            }
            logResponseContent("Tag") {
                responseBodyEvaluated = true
                "y".repeat(MAX_LOG_CONTENT_CHARS + 10)
            }
            assertTrue(requestBodyEvaluated)
            assertTrue(responseBodyEvaluated)
        } finally {
            Logging.setDebugLoggingEnabled(previous)
        }
    }
}
