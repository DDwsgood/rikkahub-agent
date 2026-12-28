package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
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
        assertTrue(
            "all highlighted spans must stay within the original text",
            highlighted.spanStyles.all { it.start in 0..code.length && it.end <= code.length && it.start <= it.end },
        )
    }

    @Test
    fun `bounded span filtering drops malformed ranges and keeps valid ones`() {
        val styled = AnnotatedString(
            text = "abc",
            spanStyles = listOf(
                AnnotatedString.Range(SpanStyle(), 0, 3),
                AnnotatedString.Range(SpanStyle(), 2, 5),
                AnnotatedString.Range(SpanStyle(), -1, 1),
            ),
        )

        val bounded = boundedHighlightStyles(styled, length = 3)

        assertEquals(1, bounded.size)
        assertEquals(0, bounded.single().start)
        assertEquals(3, bounded.single().end)
    }

    @Test
    fun `text sync avoids echo loops while propagating user and external edits`() {
        val sync = CodeTextFieldTextSync("const a = 1;")
        assertEquals(null, sync.onUserInput("const a = 1;"))
        assertEquals(null, sync.onExternalValue("const a = 1;"))

        assertEquals("const b = 2;", sync.onUserInput("const b = 2;"))
        // The parent echoes the value we just sent; it must not replace the field text again.
        assertEquals(null, sync.onExternalValue("const b = 2;"))

        // A genuine external update (for example canonical JSON formatting) replaces the text.
        assertEquals("{\n  \"a\": 1\n}", sync.onExternalValue("{\n  \"a\": 1\n}"))
        // The resulting state update flowing back is already acknowledged.
        assertEquals(null, sync.onUserInput("{\n  \"a\": 1\n}"))
    }
}
