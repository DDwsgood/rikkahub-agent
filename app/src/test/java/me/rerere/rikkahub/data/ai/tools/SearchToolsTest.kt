package me.rerere.rikkahub.data.ai.tools

import androidx.compose.runtime.Composable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
import me.rerere.search.ScrapedResult
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchResult
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeSearchService(
    var result: Result<SearchResult> = Result.success(SearchResult(items = emptyList())),
    var delayMs: Long = 0,
) : SearchService<SearchServiceOptions> {
    override val name: String = "fake"
    override fun parameters(options: SearchServiceOptions): InputSchema? = InputSchema.Obj(buildJsonObject { }, emptyList())
    override fun scrapingParameters(options: SearchServiceOptions): InputSchema? = null
    @Composable
    override fun Description() {}
    override suspend fun search(
        params: kotlinx.serialization.json.JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions,
    ): Result<SearchResult> {
        if (delayMs > 0) delay(delayMs)
        return result
    }
    override suspend fun scrape(
        params: kotlinx.serialization.json.JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions,
    ): Result<ScrapedResult> = Result.failure(UnsupportedOperationException("scrape"))
}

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
        val tool = createSearchToolsInternal(
            settings = Settings(),
            searchServiceOverride = FakeSearchService(),
        ).single { it.name == "search_media" }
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
    fun `video thumbnails prefer per item images and never positionally guess global lists`() {
        assertEquals(
            "https://example.org/a.jpg",
            selectVideoThumbnail("https://example.org/a.jpg", listOf("https://example.org/b.jpg"), 1, true),
        )
        // Per-item providers with unaligned/compacted global images never borrow a shifted thumbnail.
        assertNull(selectVideoThumbnail(null, listOf("https://example.org/b.jpg"), 0, false))
        // Independent global lists (Tavily/Doubao extras) are never mapped by index.
        assertNull(
            selectVideoThumbnail(null, listOf("https://example.org/a.jpg", "https://example.org/b.jpg"), 1, false),
        )
        assertNull(selectVideoThumbnail(null, listOf("https://example.org/a.jpg"), 1, false))
        // Positional fallback is only enabled by an explicit aligned-provider contract.
        assertEquals(
            "https://example.org/b.jpg",
            selectVideoThumbnail(null, listOf("https://example.org/a.jpg", "https://example.org/b.jpg"), 1, true),
        )
        assertNull(selectVideoThumbnail(" ", emptyList(), 0, false))
    }

    @Test
    fun `provider image candidates keep item pages and leave independent images unassociated`() {
        val exaItems = (0..5).map { i ->
            SearchResult.SearchResultItem(
                title = "item$i",
                url = "https://example.org/page$i",
                text = "",
                image = if (i == 5) null else "https://example.org/img$i.jpg",
            )
        }
        val exaImages = (0..4).map { "https://example.org/img$it.jpg" } + "https://example.org/img6.jpg"
        val exa = webImageCandidates(SearchResult(items = exaItems, images = exaImages))
        assertEquals(6, exa.size)
        assertEquals("item0", exa[0].title)
        assertEquals("https://example.org/page0", exa[0].page)
        assertEquals("https://example.org/img6.jpg", exa[5].url)
        assertEquals("", exa[5].title)
        assertEquals("", exa[5].page)

        val doubao = webImageCandidates(SearchResult(
            items = listOf(
                SearchResult.SearchResultItem("doc0", "https://example.org/doc0", "text", image = null),
                SearchResult.SearchResultItem("doc1", "https://example.org/doc1", "text", image = "https://example.org/doc1.jpg"),
            ),
            images = listOf("https://example.org/doc1.jpg", "https://example.org/extra.jpg"),
        ))
        assertEquals(2, doubao.size)
        assertEquals("doc1", doubao[0].title)
        assertEquals("https://example.org/doc1", doubao[0].page)
        assertEquals("https://example.org/extra.jpg", doubao[1].url)
        assertEquals("", doubao[1].title)
        assertEquals("", doubao[1].page)

        val tavily = webImageCandidates(SearchResult(
            items = listOf(
                SearchResult.SearchResultItem("a", "https://example.org/a", "text"),
                SearchResult.SearchResultItem("b", "https://example.org/b", "text"),
            ),
            images = listOf("https://example.org/one.jpg", "https://example.org/two.jpg"),
        ))
        assertEquals(2, tavily.size)
        tavily.forEach { candidate ->
            assertEquals("", candidate.title)
            assertEquals("", candidate.page)
        }
    }

    @Test
    fun `provider failure and timeout map to distinct statuses`() = runBlocking {
        val failing = createSearchToolsInternal(
            settings = Settings(),
            searchServiceOverride = FakeSearchService(result = Result.failure(IllegalStateException("down"))),
            mediaBudgetMs = 1_000,
            mediaStageTimeoutMs = 500,
            mediaVerifyTimeoutMs = 300,
        ).single { it.name == "search_media" }
        val failedPayload = Json.parseToJsonElement(
            (failing.execute(buildJsonObject {
                put("query", JsonPrimitive("bad|query"))
                put("kind", JsonPrimitive("image"))
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        assertEquals("provider_unavailable", failedPayload["status"]!!.jsonPrimitive.content)

        val slow = createSearchToolsInternal(
            settings = Settings(),
            searchServiceOverride = FakeSearchService(delayMs = 5_000),
            mediaBudgetMs = 300,
            mediaStageTimeoutMs = 120,
            mediaVerifyTimeoutMs = 100,
        ).single { it.name == "search_media" }
        val started = System.nanoTime()
        val timeoutPayload = Json.parseToJsonElement(
            (slow.execute(buildJsonObject {
                put("query", JsonPrimitive("bad|query"))
                put("kind", JsonPrimitive("image"))
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("timeout", timeoutPayload["status"]!!.jsonPrimitive.content)
        assertTrue("expected bounded timeout, took ${elapsedMs}ms", elapsedMs < 2_000)

        val videoSlow = createSearchToolsInternal(
            settings = Settings(),
            searchServiceOverride = FakeSearchService(delayMs = 5_000),
            mediaBudgetMs = 300,
            mediaStageTimeoutMs = 120,
            mediaVerifyTimeoutMs = 100,
        ).single { it.name == "search_media" }
        val videoStarted = System.nanoTime()
        val videoPayload = Json.parseToJsonElement(
            (videoSlow.execute(buildJsonObject {
                put("query", JsonPrimitive("cats"))
                put("kind", JsonPrimitive("video"))
            }).single() as UIMessagePart.Text).text,
        ).jsonObject
        val videoElapsed = (System.nanoTime() - videoStarted) / 1_000_000
        assertEquals("timeout", videoPayload["status"]!!.jsonPrimitive.content)
        assertTrue("expected bounded video timeout, took ${videoElapsed}ms", videoElapsed < 2_000)
    }

    @Test
    fun `video search cancellation propagates instead of being swallowed`() = runBlocking {
        val tool = createSearchToolsInternal(
            settings = Settings(),
            searchServiceOverride = FakeSearchService(delayMs = 5_000),
            mediaBudgetMs = 10_000,
            mediaStageTimeoutMs = 10_000,
        ).single { it.name == "search_media" }
        val outcome = withTimeoutOrNull(150) {
            tool.execute(buildJsonObject {
                put("query", JsonPrimitive("cats"))
                put("kind", JsonPrimitive("video"))
            })
        }
        assertNull(outcome)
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
