package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class MarkdownParseCacheTest {
    @Test
    fun `identical markdown content reuses the cached parse result`() {
        val content = "## Title\n\nSome **bold** text with `code`."
        val first = parseMarkdown(content)
        val second = parseMarkdown(content)
        assertSame(first, second)
    }

    @Test
    fun `cache evicts least recently used entry beyond capacity`() {
        val cache = MarkdownParseCache(
            maxEntries = 2,
            maxTotalChars = 100_000L,
            maxEntryChars = 10_000,
        )
        val a = parseMarkdownTree("alpha")
        val b = parseMarkdownTree("beta")
        val c = parseMarkdownTree("gamma")

        cache.put("a", a)
        cache.put("b", b)
        // Touch "a" so "b" becomes the least-recently-used entry.
        assertSame(a, cache.get("a"))
        cache.put("c", c)

        assertNull(cache.get("b"))
        assertSame(a, cache.get("a"))
        assertSame(c, cache.get("c"))
    }

    @Test
    fun `cache skips oversized entries and trims by total character budget`() {
        val cache = MarkdownParseCache(
            maxEntries = 10,
            maxTotalChars = 8L,
            maxEntryChars = 6,
        )
        val small = parseMarkdownTree("small")
        val alsoSmall = parseMarkdownTree("tiny")
        val oversized = parseMarkdownTree("0123456789")

        cache.put("small", small)
        cache.put("tiny", alsoSmall)
        // "small"(5) + "tiny"(4) exceeds the 8-char budget, so the older entry is evicted.
        assertNull(cache.get("small"))
        assertNotNull(cache.get("tiny"))

        cache.put("0123456789", oversized)
        assertNull(cache.get("0123456789"))
    }
}
