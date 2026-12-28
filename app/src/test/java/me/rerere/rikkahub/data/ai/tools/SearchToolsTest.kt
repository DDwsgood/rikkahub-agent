package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        val subjectType = schema.properties["subjectType"]!!.jsonObject
        assertTrue(subjectType["enum"]!!.jsonArray.any { it.jsonPrimitive.content == "landmark" })
        val source = schema.properties["source"]!!.jsonObject
        assertEquals(
            setOf("auto", "public", "web"),
            source["enum"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet(),
        )
    }

    @Test
    fun `unknown subject and source values normalize instead of throwing`() {
        assertEquals("landmark", normalizeMediaSubjectType("building"))
        assertEquals("landmark", normalizeMediaSubjectType(" Landmark "))
        assertEquals("auto", normalizeMediaSubjectType("mystery"))
        assertEquals("plant", normalizeMediaSubjectType("flower"))
        assertEquals("public", normalizeMediaSource("PUBLIC"))
        assertEquals("public", normalizeMediaSource("wikimedia"))
        assertEquals("web", normalizeMediaSource("provider"))
        assertEquals("auto", normalizeMediaSource("wiki"))
        assertEquals("auto", normalizeMediaSource("unknown"))
        assertEquals("video", normalizeMediaKind(" VIDEO "))
        assertEquals("image", normalizeMediaKind("audio"))
        assertEquals("auto", normalizeMediaRatio("bogus"))
        assertEquals("16:9", normalizeMediaRatio("16:9"))
    }

    @Test
    fun `malformed optional search_media arguments do not fail the tool`() = runBlocking {
        val tool = createSearchTools(Settings()).single { it.name == "search_media" }
        val blockedByPipe = buildJsonObject {
            put("query", JsonPrimitive("bad|query"))
            put("kind", JsonPrimitive("image"))
            put("subjectType", JsonArray(listOf(JsonPrimitive("building"))))
            put("source", buildJsonObject { put("x", JsonPrimitive("wiki")) })
            put("context", JsonArray(emptyList()))
            put("ratio", JsonPrimitive("bogus"))
        }
        val result = tool.execute(blockedByPipe)
        val payload = Json.parseToJsonElement((result.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("image", payload["kind"]!!.jsonPrimitive.content)
        assertTrue(payload["status"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(0, payload["items"]!!.jsonArray.size)

        // With public-only source the malformed optional args never reach the provider and stay empty.
        val publicOnly = tool.execute(buildJsonObject {
            put("query", JsonPrimitive("bad|query"))
            put("kind", JsonPrimitive("image"))
            put("subjectType", JsonArray(listOf(JsonPrimitive("building"))))
            put("source", JsonPrimitive("PUBLIC"))
            put("context", JsonArray(emptyList()))
        })
        val publicPayload = Json.parseToJsonElement((publicOnly.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("no_verified_match", publicPayload["status"]!!.jsonPrimitive.content)
        assertEquals(0, publicPayload["items"]!!.jsonArray.size)

        val blankQuery = tool.execute(buildJsonObject {
            put("query", JsonPrimitive(" "))
            put("kind", JsonPrimitive("image"))
        })
        val blankPayload = Json.parseToJsonElement((blankQuery.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("invalid_query", blankPayload["status"]!!.jsonPrimitive.content)
        assertEquals(0, blankPayload["items"]!!.jsonArray.size)
        assertEquals("", safeStringArg(buildJsonObject { put("context", JsonArray(emptyList())) }, "context"))
    }

    @Test
    fun `video thumbnails prefer per item images and keep legacy provider fallback`() {
        assertEquals(
            "https://example.org/a.jpg",
            selectVideoThumbnail("https://example.org/a.jpg", listOf("https://example.org/b.jpg"), 1, true),
        )
        // Exa-like per-item providers must not borrow a shifted global thumbnail for a missing item.
        assertNull(selectVideoThumbnail(null, listOf("https://example.org/b.jpg"), 0, true))
        // Global-only providers still fall back positionally, including after truncation.
        assertEquals(
            "https://example.org/b.jpg",
            selectVideoThumbnail(null, listOf("https://example.org/a.jpg", "https://example.org/b.jpg"), 1, false),
        )
        assertNull(selectVideoThumbnail(null, listOf("https://example.org/a.jpg"), 1, false))
        assertNull(selectVideoThumbnail(" ", emptyList(), 0, false))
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
