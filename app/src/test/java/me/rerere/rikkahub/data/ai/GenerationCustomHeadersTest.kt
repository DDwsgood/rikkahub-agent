package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.util.toHeaders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GenerationCustomHeadersTest {

    @Test
    fun `merge drops malformed headers and lets model override assistant duplicates`() {
        val merged = mergeCustomHeaders(
            assistantHeaders = listOf(
                CustomHeader("X-Common", "assistant"),
                CustomHeader("Bad Name", "bad"),
                CustomHeader("X-Assistant", "a"),
            ),
            modelHeaders = listOf(
                CustomHeader("x-common", "model"),
                CustomHeader("X-Newline", "bad\nvalue"),
                CustomHeader("X-Model", "m"),
            ),
        )

        assertEquals(
            listOf(
                CustomHeader("X-Common", "model"),
                CustomHeader("X-Assistant", "a"),
                CustomHeader("X-Model", "m"),
            ),
            merged,
        )
        val headers = merged.toHeaders()
        assertEquals("model", headers["X-Common"])
        assertNull(headers["Bad Name"])
        assertNull(headers["X-Newline"])
    }
}
