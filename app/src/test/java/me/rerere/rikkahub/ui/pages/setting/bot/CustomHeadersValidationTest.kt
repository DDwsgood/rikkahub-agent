package me.rerere.rikkahub.ui.pages.setting.bot

import me.rerere.ai.provider.CustomHeader
import me.rerere.rikkahub.ui.pages.setting.McpValueError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CustomHeadersValidationTest {

    @Test
    fun `normalization trims names and matches the persisted header list`() {
        val raw = listOf(
            CustomHeader(" Authorization ", "Bearer x"),
            CustomHeader("X-Ok", "1"),
        )

        assertNull(validateCustomHeaders(raw))
        assertEquals(
            listOf(
                CustomHeader("Authorization", "Bearer x"),
                CustomHeader("X-Ok", "1"),
            ),
            prepareCustomHeadersForPersistence(raw),
        )
    }

    @Test
    fun `invalid header drafts are rejected and never prepared for persistence`() {
        val internalSpace = listOf(CustomHeader("Bad Name", "1"))
        assertEquals(McpValueError.InvalidHeaderName, validateCustomHeaders(internalSpace))
        assertNull(prepareCustomHeadersForPersistence(internalSpace))

        val controlInName = listOf(CustomHeader("X-A\tB", "1"))
        assertEquals(McpValueError.InvalidHeaderName, validateCustomHeaders(controlInName))
        assertNull(prepareCustomHeadersForPersistence(controlInName))

        val controlInValue = listOf(CustomHeader("X-A", "a\nb"))
        assertEquals(McpValueError.ControlCharacter, validateCustomHeaders(controlInValue))
        assertNull(prepareCustomHeadersForPersistence(controlInValue))
    }

    @Test
    fun `blank keys and duplicate names after trim are rejected`() {
        val blank = listOf(CustomHeader("   ", "1"))
        assertEquals(McpValueError.BlankKey, validateCustomHeaders(blank))
        assertNull(prepareCustomHeadersForPersistence(blank))

        val duplicate = listOf(
            CustomHeader("X-A", "1"),
            CustomHeader(" x-a ", "2"),
        )
        assertEquals(McpValueError.DuplicateKey, validateCustomHeaders(duplicate))
        assertNull(prepareCustomHeadersForPersistence(duplicate))
    }

    @Test
    fun `more than 32 headers are rejected`() {
        val tooMany = List(33) { index -> CustomHeader("X-$index", "$index") }
        assertEquals(McpValueError.TooManyEntries, validateCustomHeaders(tooMany))
        assertNull(prepareCustomHeadersForPersistence(tooMany))
    }
}
