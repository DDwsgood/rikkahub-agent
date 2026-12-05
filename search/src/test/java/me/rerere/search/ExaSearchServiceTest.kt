package me.rerere.search

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExaSearchServiceTest {
    @Test
    fun `search request uses bounded highlights instead of unbounded full page text`() {
        val body = ExaSearchService.buildSearchRequestBody(
            params = buildJsonObject {
                put("query", "video llm benchmark")
                put("type", "deep")
            },
            commonOptions = SearchCommonOptions(resultSize = 10),
        )

        assertEquals("video llm benchmark", body["query"]?.jsonPrimitive?.content)
        assertEquals(10, body["numResults"]?.jsonPrimitive?.int)
        assertEquals("deep", body["type"]?.jsonPrimitive?.content)

        val contents = body["contents"]!!.jsonObject
        assertNull("Should not request raw unbounded full-page text", contents["text"])
        val highlights = contents["highlights"]!!.jsonObject
        assertEquals(EXA_SEARCH_MAX_CHARS, highlights["maxCharacters"]?.jsonPrimitive?.int)
    }

    @Test
    fun `mapSearchResponse prefers highlights and caps oversized fallback text and answer`() {
        val hugeText = "a".repeat(80_000)
        val hugeAnswer = "b".repeat(12_000)
        val data = ExaSearchService.ExaData(
            results = listOf(
                ExaSearchService.ExaResult(
                    id = "1",
                    title = "Paper With Highlights",
                    url = "https://example.com/1",
                    publishedDate = null,
                    author = null,
                    text = hugeText,
                    highlights = listOf("Relevant excerpt 1.", "Relevant excerpt 2."),
                ),
                ExaSearchService.ExaResult(
                    id = "2",
                    title = "Fallback Text Only",
                    url = "https://example.com/2",
                    publishedDate = null,
                    author = null,
                    text = hugeText,
                    highlights = null,
                ),
            ),
            output = ExaSearchService.ExaOutput(content = hugeAnswer),
        )

        val mapped = ExaSearchService.mapSearchResponse(data)
        assertEquals("Relevant excerpt 1.\n…\nRelevant excerpt 2.", mapped.items[0].text)
        assertTrue(mapped.items[1].text.length <= EXA_SEARCH_MAX_CHARS + 1)
        assertTrue(mapped.items[1].text.endsWith("…"))
        assertFalse(mapped.items[1].text.length > 2_000)
        assertTrue((mapped.answer ?: "").length <= EXA_ANSWER_MAX_CHARS + 1)
    }

    @Test
    fun `ollama search response caps huge full-page content and respects resultSize`() {
        val response = OllamaSearchService.OllamaSearchResponse(
            results = (1..12).map { i ->
                OllamaSearchService.OllamaSearchResult(
                    title = "Result $i",
                    url = "https://example.com/$i",
                    content = "z".repeat(60_000),
                )
            }
        )

        val mapped = OllamaSearchService.mapSearchResponse(response, maxItems = 5)
        assertEquals(5, mapped.items.size)
        mapped.items.forEach { item ->
            assertTrue(item.text.length <= DEFAULT_SEARCH_ITEM_MAX_CHARS + 1)
            assertTrue(item.text.endsWith("…"))
        }
    }

    @Test
    fun `SearchResult bounded enforces item count, snippet cap, and answer cap uniformly`() {
        val huge = SearchResult(
            answer = "a".repeat(20_000),
            items = (1..15).map { i ->
                SearchResult.SearchResultItem(
                    title = "Doc $i",
                    url = "https://example.com/doc/$i",
                    text = "body ".repeat(20_000),
                )
            },
        )

        val bounded = huge.bounded(maxItems = 8)
        assertEquals(8, bounded.items.size)
        assertTrue((bounded.answer ?: "").length <= DEFAULT_SEARCH_ANSWER_MAX_CHARS + 1)
        bounded.items.forEach { item ->
            assertTrue(item.text.length <= DEFAULT_SEARCH_ITEM_MAX_CHARS + 1)
            assertTrue(item.text.endsWith("…"))
        }
    }
}
