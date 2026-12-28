package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchToolsTest {
    @Test
    fun `oversized links drop whole candidates before the tool output truncation threshold`() {
        val items = List(6) { i -> buildJsonObject {
            put("ref", "image$i")
            put("url", "https://example.org/" + "a".repeat(4000))
            put("page", "https://example.org/" + "b".repeat(4000))
        } }
        val bounded = boundedMediaItems(items)
        assertTrue(bounded.toString().length < 28_000)
        assertEquals(items.take(3), bounded.toList())
    }

    @Test
    fun `media discovery accepts qualifiers and a public only source without changing required fields`() {
        val tool = createSearchTools(Settings()).single { it.name == "search_media" }
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("query", "kind"), schema.required)
        assertTrue(schema.properties.keys.containsAll(listOf(
            "subjectType", "canonical", "entity", "context", "ratio", "language", "source",
        )))
    }

    @Test
    fun `exa search tool exposes optional evidence parameters`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val schema = searchTool.parameters() as InputSchema.Obj

        assertEquals(
            // Fork contract: single 'query' OR batch 'queries' — neither is strictly required,
            // so the schema must accept both shapes (see the batch-mode branch in SearchTools).
            emptyList<String>(),
            schema.required,
        )
        assertTrue(schema.properties.containsKey("queries"))
        assertTrue(schema.properties.containsKey("startPublishedDate"))
        assertTrue(schema.properties.containsKey("endPublishedDate"))
        assertTrue(schema.properties.containsKey("includeDomains"))
        assertTrue(schema.properties.containsKey("excludeDomains"))
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `exa scrape tool keeps url required and freshness optional`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        assertTrue(createSearchTools(settings).none { it.name == "scrape_web" })
        val enabled = settings.copy(searchCommonOptions = settings.searchCommonOptions.copy(enableProviderScrape = true))
        val scrapeTool = createSearchTools(enabled).single { it.name == "scrape_web" }
        val schema = scrapeTool.parameters() as InputSchema.Obj

        assertEquals(listOf("url"), schema.required)
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }
}
