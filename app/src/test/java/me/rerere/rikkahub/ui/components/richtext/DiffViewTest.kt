package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffViewTest {
    @Test
    fun `line within limit is unchanged`() {
        val line = "+" + "a".repeat(DIFF_LINE_MAX_CHARS - 1)
        assertEquals(line, truncateDiffLine(line))
        assertEquals("", truncateDiffLine(""))
        assertEquals("+", truncateDiffLine("+", maxChars = 1))
    }

    @Test
    fun `long line is truncated with omitted count`() {
        assertEquals("+abc… +3 chars", truncateDiffLine("+abcdef", maxChars = 4))
    }

    @Test
    fun `surrogate pair is not split`() {
        assertEquals("+a… +3 chars", truncateDiffLine("+a\uD83D\uDE00b", maxChars = 3))
        assertEquals("+a\uD83D\uDE00… +1 chars", truncateDiffLine("+a\uD83D\uDE00b", maxChars = 4))
    }

    @Test
    fun `emoji line stops at a complete surrogate pair`() {
        val line = "+" + "\uD83D\uDE00".repeat(DIFF_LINE_MAX_CHARS)
        val truncated = truncateDiffLine(line)
        val prefix = truncated.substringBefore("… +")
        // limit 1000 lands in the middle of the 500th emoji, so it backs off one code unit
        assertEquals(999, prefix.length)
        assertEquals('+', prefix.first())
        assertFalse(prefix.last().isHighSurrogate())
        assertTrue(truncated.endsWith("… +${line.length - 999} chars"))
    }

    @Test
    fun `zero or negative max chars never crashes`() {
        assertEquals("… +3 chars", truncateDiffLine("abc", maxChars = 0))
        assertEquals("… +3 chars", truncateDiffLine("abc", maxChars = -5))
    }

    @Test
    fun `empty line keeps a space placeholder and long line is truncated for display`() {
        assertEquals(" ", diffLineDisplayText(""))
        assertEquals("+short", diffLineDisplayText("+short"))
        assertEquals("+abc… +3 chars", diffLineDisplayText("+abcdef", maxChars = 4))
    }

    @Test
    fun `parseDiffStats still counts raw long lines`() {
        val diff = buildString {
            appendLine("--- a/bundle.js")
            appendLine("+++ b/bundle.js")
            appendLine("@@ -1,2 +1,2 @@")
            appendLine("+" + "A".repeat(200_000))
            appendLine("-" + "B".repeat(50_000))
            append(" " + "C".repeat(20_000))
        }
        assertEquals(DiffStats(additions = 1, deletions = 1), parseDiffStats(diff))
    }
}
