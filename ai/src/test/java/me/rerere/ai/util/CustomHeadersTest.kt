package me.rerere.ai.util

import me.rerere.ai.provider.CustomHeader
import me.rerere.common.android.Logging
import okhttp3.Headers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomHeadersTest {

    @Test
    fun `okhttp headers builder rejects malformed raw names and values`() {
        assertThrows(IllegalArgumentException::class.java) {
            Headers.Builder().add(" Authorization ", "Bearer x").build()
        }
        assertThrows(IllegalArgumentException::class.java) {
            Headers.Builder().add("Bad Name", "x").build()
        }
        assertThrows(IllegalArgumentException::class.java) {
            Headers.Builder().add("X-Newline", "line\nbreak").build()
        }
        assertEquals(
            "Bearer x",
            Headers.Builder().add("Authorization", "Bearer x").build()["Authorization"],
        )
    }

    @Test
    fun `toHeaders trims names drops invalid entries and keeps last duplicate value`() {
        Logging.clear()
        val secret = "Bearer super-secret-token"
        val headers = listOf(
            CustomHeader(" Authorization ", secret),
            CustomHeader("X-Mode", "first"),
            CustomHeader("x-mode", "last"),
            CustomHeader("Bad Name", "nope"),
            CustomHeader("X-Newline", "line\nbreak"),
            CustomHeader("", "blank"),
            CustomHeader("X-EmptyValue", ""),
        )

        val result = headers.toHeaders()

        assertEquals(secret, result["Authorization"])
        assertEquals(listOf("last"), result.values("x-mode"))
        assertEquals("", result["X-EmptyValue"])
        assertNull(result["Bad Name"])
        assertNull(result["X-Newline"])
        assertEquals(3, result.size)

        val logs = Logging.getTextLogs().filter { it.tag == "CustomHeaders" }
        assertTrue("invalid and duplicate headers must be logged", logs.size >= 4)
        assertFalse("header values must never be logged", logs.any { it.message.contains(secret) })
    }

    @Test
    fun `sanitizeCustomHeaders keeps only the last valid value for duplicate names`() {
        val sanitized = listOf(
            CustomHeader(" X-A ", "1"),
            CustomHeader("X-B", "2"),
            CustomHeader("x-a", "3"),
            CustomHeader("Bad Name", "4"),
        ).sanitizeCustomHeaders()

        assertEquals(
            listOf(CustomHeader("X-A", "3"), CustomHeader("X-B", "2")),
            sanitized,
        )
    }
}
