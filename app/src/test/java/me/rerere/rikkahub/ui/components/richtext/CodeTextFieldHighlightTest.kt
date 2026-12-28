package me.rerere.rikkahub.ui.components.richtext

import me.rerere.highlight.CodeHighlighter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeTextFieldHighlightTest {
    private val highlighter = CodeHighlighter()

    @Test
    fun `highlighting is skipped for empty and oversized inputs`() {
        assertEquals(false, shouldHighlightCode(0))
        assertEquals(true, shouldHighlightCode(1))
        assertEquals(true, shouldHighlightCode(MAX_HIGHLIGHTED_LENGTH))
        assertEquals(false, shouldHighlightCode(MAX_HIGHLIGHTED_LENGTH + 1))
    }

    @Test
    fun `buildHighlightedCode returns null above threshold and preserves text below it`() {
        assertNull(
            buildHighlightedCode(
                text = "a".repeat(MAX_HIGHLIGHTED_LENGTH + 1),
                language = "javascript",
                highlighter = highlighter,
                darkMode = true,
            )
        )

        val code = "const value = 1;"
        val highlighted = buildHighlightedCode(
            text = code,
            language = "javascript",
            highlighter = highlighter,
            darkMode = false,
        )
        assertNotNull(highlighted)
        assertEquals(code, highlighted!!.text)
        assertTrue("expected syntax spans for JS input", highlighted.spanStyles.isNotEmpty())
    }
}
