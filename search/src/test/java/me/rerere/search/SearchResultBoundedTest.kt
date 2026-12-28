package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchResultBoundedTest {
    @Test
    fun `bounding items also caps positional images`() {
        val result = SearchResult(
            items = (0..5).map { SearchResult.SearchResultItem("t$it", "https://example.org/$it", "text") },
            images = (0..9).map { "https://example.org/$it.jpg" },
        )
        val bounded = result.bounded(maxItems = 3)
        assertEquals(3, bounded.items.size)
        assertEquals(3, bounded.images.size)
        assertEquals(listOf("https://example.org/0.jpg", "https://example.org/1.jpg", "https://example.org/2.jpg"), bounded.images)
    }
}
