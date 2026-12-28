package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-12 / P3-01: markdown-aware chunking keeps fenced code blocks independently valid
 * across chunk boundaries, prefers natural boundaries, and protects surrogate pairs.
 */
class TelegramChunkerMarkdownTest {

    private fun fenceLineCount(text: String): Int =
        text.lines().count { line -> line.trimStart().startsWith("```") || line.trimStart().startsWith("~~~") }

    @Test
    fun `long fenced code block spans multiple independently valid chunks`() {
        val codeLines = (1..40).map { line -> "val value$line = \"${"x".repeat(30)}\"" }
        val input = "```kotlin\n${codeLines.joinToString("\n")}\n```"
        val chunks = chunkForTelegram(input, 120)
        assertTrue("expected multiple chunks, got ${chunks.size}", chunks.size >= 3)
        for (chunk in chunks) {
            assertTrue("chunk exceeds cap: ${chunk.length}", chunk.length <= 120)
            assertEquals("chunk must contain balanced fences:\n$chunk", 2, fenceLineCount(chunk))
            assertTrue("reopened code block must keep language", chunk.lines().any { it == "```kotlin" })
        }
        assertTrue(chunks.drop(1).all { it.startsWith("```kotlin\n") })
        assertTrue(chunks.dropLast(1).all { it.trimEnd().endsWith("```") })
        for (line in codeLines) {
            assertTrue("line should be preserved: $line", chunks.any { it.contains(line) })
        }
    }

    @Test
    fun `short fenced code block is not modified`() {
        val input = "```kotlin\nval x = 1\n```"
        assertEquals(listOf(input), chunkForTelegram(input, 120))
    }

    @Test
    fun `tilde fence is closed and reopened across chunks`() {
        val input = "~~~python\n" + (1..20).joinToString("\n") { "print(${'$'}x$it)" } + "\n~~~"
        val chunks = chunkForTelegram(input, 80)
        assertTrue(chunks.size >= 2)
        for (chunk in chunks) {
            assertTrue(chunk.length <= 80)
            assertEquals(2, fenceLineCount(chunk))
        }
        assertTrue(chunks.drop(1).all { it.startsWith("~~~python\n") })
    }

    @Test
    fun `long url hard cut stays within cap and preserves content`() {
        val input = "https://example.com/" + "a".repeat(300)
        val chunks = chunkForTelegram(input, 100)
        assertTrue(chunks.size >= 4)
        assertTrue(chunks.all { it.isNotEmpty() && it.length <= 100 })
        assertEquals(input, chunks.joinToString(""))
    }

    @Test
    fun `long bold line stays within cap and preserves all characters`() {
        val input = "**" + "x".repeat(250) + "**"
        val chunks = chunkForTelegram(input, 100)
        assertTrue(chunks.all { it.length <= 100 })
        assertEquals(input, chunks.joinToString(""))
    }

    @Test
    fun `table rows split at newline boundaries and keep every row`() {
        val rows = (1..20).map { i -> "| row$i | ${"value$i".padEnd(30, '.')} |" }
        val input = "| a | b |\n| --- | --- |\n" + rows.joinToString("\n")
        val chunks = chunkForTelegram(input, 120)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.length <= 120 })
        for (row in rows) {
            assertTrue("row must be preserved: $row", chunks.any { it.contains(row) })
        }
    }

    @Test
    fun `emoji in code block is never split at a boundary`() {
        val input = "```\n" + ("😀".repeat(1000)) + "\n```"
        val chunks = chunkForTelegram(input, 100)
        for (chunk in chunks) {
            assertTrue(chunk.length <= 100)
            assertFalse(chunk.endsWith("\uD83D"))
            assertFalse(chunk.startsWith("\uDE00"))
            assertEquals(0, chunk.count { it.isHighSurrogate() } - chunk.count { it.isLowSurrogate() })
        }
        val emojiRegex = Regex("😀")
        val emojiCount = chunks.sumOf { chunk -> emojiRegex.findAll(chunk).count() }
        assertEquals("all emojis must be preserved across chunks", 1000, emojiCount)
    }

    @Test
    fun `truncateForTelegramLiveEdit protects surrogate pair at cut boundary`() {
        val input = "a".repeat(93) + "😀" + "b".repeat(50)
        val result = truncateForTelegramLiveEdit(input, 100)
        assertTrue(result.length <= 100)
        assertTrue("must not end with an orphan high surrogate: $result", !result.contains("\uD83D\n…"))
        assertEquals("a".repeat(93) + "\n…", result)
    }

    @Test
    fun `truncateForTelegramLiveEdit closes open code fence`() {
        val input = "```kotlin\nline1\n" + "a".repeat(50) + "\nline2\n" + "b".repeat(200)
        val result = truncateForTelegramLiveEdit(input, 100)
        assertTrue(result.length <= 100)
        assertTrue(result.endsWith("line2\n```\n…"))
        assertTrue(result.startsWith("```kotlin"))
    }

    @Test
    fun `truncateForTelegramLiveEdit ignores inline triple backticks`() {
        val input = "prefix ```not a fence```\n" + "x".repeat(200)
        val result = truncateForTelegramLiveEdit(input, 100)
        assertTrue(result.length <= 100)
        assertTrue(result.endsWith("\n…"))
        assertFalse("inline backticks must not trigger a closing fence", result.contains("\n```\n…"))
    }

    @Test
    fun `truncateForTelegramLiveEdit returns short input unchanged`() {
        val input = "short reply"
        assertEquals(input, truncateForTelegramLiveEdit(input, 100))
    }

    @Test
    fun `long fence info line and marker never exceed requested chunk cap`() {
        val longInfo = "```" + "x".repeat(120) + "\ncode line\n```"
        for (n in listOf(20, 50, 100)) {
            val chunks = chunkForTelegram(longInfo, n)
            assertTrue(chunks.isNotEmpty())
            assertTrue("n=$n produced over-cap chunk(s): ${chunks.map { it.length }}", chunks.all { it.length <= n })
        }

        val marker = "`".repeat(40)
        val longMarker = "$marker\ncode\n$marker"
        val chunks = chunkForTelegram(longMarker, 15)
        assertTrue(chunks.isNotEmpty())
        assertTrue("long marker chunks must respect cap: ${chunks.map { it.length }}", chunks.all { it.length <= 15 })
        assertEquals(
            "long-marker content must be preserved apart from trimmed newline boundaries",
            longMarker.filter { it != '\n' },
            chunks.joinToString("").filter { it != '\n' },
        )
    }

    @Test
    fun `four space indented fence line does not close code block`() {
        val input = "```\nline1\n    ```\nline2\n" + "x".repeat(80) + "\n```"
        val chunks = chunkForTelegram(input, 24)
        assertTrue(chunks.isNotEmpty())
        assertTrue("chunks must respect cap: ${chunks.map { it.length }}", chunks.all { it.length <= 24 })
        assertTrue("indented fence line must stay inside fenced chunks", chunks.any { it.contains("    ```") })
        assertTrue("fence must be reopened after crossing a chunk boundary", chunks.count { it.contains("```") } >= 2)
    }

    @Test
    fun `n equals one with fences terminates within cap and preserves content`() {
        val input = "```\nabc\n```"
        val chunks = chunkForTelegram(input, 1)
        assertTrue(chunks.isNotEmpty())
        assertTrue(chunks.all { it.length <= 1 })
        assertEquals(input, chunks.joinToString(""))
    }

    @Test
    fun `small widths two through eight preserve emoji and fenced content within cap`() {
        val input = "```json\n" + "😀".repeat(20) + "\n{\"a\":1}\n```\n尾😀尾"
        val emojiRegex = Regex("😀")
        val expectedEmoji = emojiRegex.findAll(input).count()
        for (n in 2..8) {
            val chunks = chunkForTelegram(input, n)
            assertTrue("n=$n produced no chunks", chunks.isNotEmpty())
            assertTrue(
                "n=$n exceeded cap: ${chunks.map { it.length }}",
                chunks.all { it.isNotEmpty() && it.length <= n },
            )
            for (chunk in chunks) {
                assertFalse("n=$n orphan low surrogate", chunk.first().isLowSurrogate())
                assertFalse("n=$n orphan high surrogate", chunk.last().isHighSurrogate())
            }
            assertEquals(
                "n=$n must preserve all non-newline content",
                input.filter { it != '\n' },
                chunks.joinToString("").filter { it != '\n' },
            )
            assertEquals(
                "n=$n must preserve every emoji",
                expectedEmoji,
                chunks.sumOf { chunk -> emojiRegex.findAll(chunk).count() },
            )
        }
    }

    @Test
    fun `small widths do not split surrogate pairs at tiny budgets`() {
        val input = "a😀b😀c"
        for (n in 2..4) {
            val chunks = chunkForTelegram(input, n)
            assertTrue(chunks.all { it.isNotEmpty() && it.length <= n })
            for (chunk in chunks) {
                assertFalse(chunk.first().isLowSurrogate())
                assertFalse(chunk.last().isHighSurrogate())
            }
            assertEquals(input, chunks.joinToString("").filter { it != '\n' })
        }
    }
}
