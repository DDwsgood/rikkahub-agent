package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.richtext.MediaQueryResolver
import me.rerere.rikkahub.ui.components.richtext.RichContentParser
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import java.time.LocalDate
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal const val MAX_SEARCH_ITEM_TEXT_CHARS = 1_500
internal const val MIN_SEARCH_ITEM_TEXT_CHARS = 300
internal const val MAX_SEARCH_ANSWER_CHARS = 3_000
internal const val MAX_SEARCH_BATCH_TOTAL_TEXT_CHARS = 24_000

internal fun capSearchItemText(text: String, maxChars: Int): String {
    val trimmed = text.trim()
    if (trimmed.length <= maxChars) return trimmed
    return trimmed.take(maxChars).trimEnd() + "…"
}

internal fun capSearchResultJson(
    result: JsonObject,
    maxItemChars: Int = MAX_SEARCH_ITEM_TEXT_CHARS,
    maxAnswerChars: Int = MAX_SEARCH_ANSWER_CHARS,
): JsonObject {
    val map = result.toMutableMap()
    val answer = (map["answer"] as? JsonPrimitive)?.contentOrNull
    if (answer != null) {
        map["answer"] = JsonPrimitive(capSearchItemText(answer, maxAnswerChars))
    }
    val items = map["items"] as? JsonArray
    if (items != null) {
        map["items"] = JsonArray(items.map { elem ->
            val itemObj = elem as? JsonObject ?: return@map elem
            val itemText = (itemObj["text"] as? JsonPrimitive)?.contentOrNull ?: return@map elem
            JsonObject(itemObj.toMutableMap().apply {
                put("text", JsonPrimitive(capSearchItemText(itemText, maxItemChars)))
            })
        })
    }
    return JsonObject(map)
}

internal fun capBatchSearchResultsJson(results: List<JsonObject>): List<JsonObject> {
    val totalItems = results.sumOf { (it["items"] as? JsonArray)?.size ?: 0 }.coerceAtLeast(1)
    val perItemCap = (MAX_SEARCH_BATCH_TOTAL_TEXT_CHARS / totalItems)
        .coerceIn(MIN_SEARCH_ITEM_TEXT_CHARS, MAX_SEARCH_ITEM_TEXT_CHARS)
    val perAnswerCap = (MAX_SEARCH_ANSWER_CHARS / results.size.coerceAtLeast(1))
        .coerceAtLeast(600)
    return results.map { capSearchResultJson(it, maxItemChars = perItemCap, maxAnswerChars = perAnswerCap) }
}

fun createSearchTools(
    settings: Settings,
    today: LocalDate = LocalDate.now(),
): Set<Tool> {
    return buildSet {
        add(
            Tool(
                name = "search_web",
                description = """
                    Search the web for up-to-date or specific information. Use focused keywords,
                    or pass `queries` (array of strings, up to 10) to run multiple searches
                    concurrently in one call.
                    Do not treat result order as proof of freshness. Prefer primary sources and
                    inspect each result's title, URL, publication date, and content before making
                    a current claim. Use the optional publication-date and domain filters only
                    when they match the question. If a date or primary source is missing, or
                    sources conflict, run another focused search or use an available page reader to verify the
                    most relevant source before answering.
                    Today is ${today.toLocalString(true)}.

                    Response format:
                    - retrievedAt is the local retrieval time, never a publication date
                    - items[].id (short id), index, title, url, publishedDate (if supplied),
                      highlights (if supplied), text
                    - images[]: image urls related to the query (may be empty)
                    - batch mode (`queries`): searches[] holds one entry per query, each with
                      `query` plus items/error

                    Citations: append `[citation,domain](id)` after sentences that use results;
                    omit if none cited.
                    Images: embed 2-4 relevant images[] urls with Markdown `![](url)`; never
                    fabricate or alter urls.

                    Example: The capital of France is Paris. [citation,example.com](abc123)
                    """.trimIndent(),
                parameters = {
                    val options = settings.searchServices.getOrElse(
                        index = settings.searchServiceSelected,
                        defaultValue = { SearchServiceOptions.DEFAULT })
                    val service = SearchService.getService(options)
                    val base = service.parameters(options)
                    if (base is InputSchema.Obj) {
                        InputSchema.Obj(
                            properties = buildJsonObject {
                                base.properties.forEach { (k, v) -> put(k, v) }
                                put("queries", buildJsonObject {
                                    put("type", "array")
                                    put("description", "Multiple search queries to run concurrently in one call (up to 10).")
                                    put("items", buildJsonObject { put("type", "string") })
                                })
                            },
                            required = emptyList(),
                        )
                    } else {
                        base
                    }
                },
                execute = { input ->
                    val options = settings.searchServices.getOrElse(
                        index = settings.searchServiceSelected,
                        defaultValue = { SearchServiceOptions.DEFAULT })
                    val service = SearchService.getService(options)
                    val obj = input.jsonObject
                    val queries = (obj["queries"] as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { q -> q.isNotEmpty() } }

                    suspend fun runSingle(params: JsonObject): JsonObject {
                        val result = service.search(
                            params = params,
                            commonOptions = settings.searchCommonOptions,
                            serviceOptions = options,
                        )
                        return JsonInstantPretty.encodeToJsonElement(
                            result.getOrThrow().copy(retrievedAt = Clock.System.now().toString()),
                        ).jsonObject.let { json ->
                            val map = json.toMutableMap()
                            map["items"] =
                                JsonArray(map["items"]!!.jsonArray.mapIndexed { index, item ->
                                    JsonObject(item.jsonObject.toMutableMap().apply {
                                        put("id", JsonPrimitive(Uuid.random().toString().take(6)))
                                        put("index", JsonPrimitive(index + 1))
                                    })
                                })
                            JsonObject(map)
                        }
                    }

                    if (queries != null) {
                        require(queries.isNotEmpty()) { "queries must not be empty" }
                        require(queries.size <= 10) { "queries supports at most 10 searches per call" }
                        val sem = Semaphore(4)
                        val batchResults = coroutineScope {
                            queries.map { q ->
                                async(Dispatchers.IO) {
                                    sem.withPermit {
                                        val singleParams = JsonObject(
                                            obj.toMutableMap().apply {
                                                remove("queries")
                                                put("query", JsonPrimitive(q))
                                            }
                                        )
                                        try {
                                            val res = runSingle(singleParams)
                                            JsonObject(res.toMutableMap().apply {
                                                put("query", JsonPrimitive(q))
                                            })
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (t: Throwable) {
                                            buildJsonObject {
                                                put("query", q)
                                                put("error", (t.message ?: t.javaClass.simpleName).take(500))
                                            }
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                        val cappedBatch = capBatchSearchResultsJson(batchResults)
                        listOf(
                            UIMessagePart.Text(
                                buildJsonObject {
                                    put("searches", JsonArray(cappedBatch))
                                }.toString()
                            )
                        )
                    } else {
                        val results = capSearchResultJson(runSingle(obj))
                        listOf(UIMessagePart.Text(results.toString()))
                    }
                }
            )
        )

        add(
            Tool(
                name = "search_media",
                description = """
                    Search verified real images (book covers, scenery, products) or YouTube/Bilibili videos.
                    Returns real URLs and thumbnails for <media-card>, <gallery>, and <video-card>.
                    Never fabricate image or video URLs.
                """.trimIndent(),
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("query", buildJsonObject {
                                put("type", "string")
                                put("description", "Focused search keywords (English for books/western topics, native keywords for landmarks)")
                            })
                            put("kind", buildJsonObject {
                                put("type", "string")
                                put("description", "Media type: image or video")
                                put("enum", buildJsonArray {
                                    add(JsonPrimitive("image"))
                                    add(JsonPrimitive("video"))
                                })
                            })
                        },
                        required = listOf("query", "kind"),
                    )
                },
                execute = { input ->
                    val query = input.jsonObject["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val kind = input.jsonObject["kind"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: "image"
                    val options = settings.searchServices.getOrElse(
                        index = settings.searchServiceSelected,
                        defaultValue = { SearchServiceOptions.DEFAULT },
                    )
                    val service = SearchService.getService(options)
                    val items = mutableListOf<JsonObject>()
                    val seen = mutableSetOf<String>()

                    if (kind == "video") {
                        val searchQuery = if (query.contains("youtube", true) || query.contains("bilibili", true)) {
                            query
                        } else {
                            "$query youtube OR bilibili"
                        }
                        val res = runCatching {
                            service.search(
                                params = buildJsonObject { put("query", JsonPrimitive(searchQuery)) },
                                commonOptions = SearchCommonOptions(resultSize = 6),
                                serviceOptions = options,
                            ).getOrNull()
                        }.getOrNull()
                        res?.items?.forEachIndexed { idx, item ->
                            val url = RichContentParser.normalizeExternalUrl(item.url)
                            val lower = url.lowercase()
                            val isVideo = lower.contains("youtube.com/watch") ||
                                lower.contains("youtu.be/") ||
                                lower.contains("bilibili.com/video/")
                            if (isVideo && seen.add(url)) {
                                val rawThumb = res.images.getOrNull(idx)
                                val thumb = RichContentParser.resolveVideoThumb(url, rawThumb)
                                val source = when {
                                    lower.contains("bilibili.com") -> "Bilibili"
                                    lower.contains("youtu") -> "YouTube"
                                    else -> RichContentParser.extractDomain(url)
                                }
                                items.add(buildJsonObject {
                                    put("title", JsonPrimitive(item.title))
                                    put("url", JsonPrimitive(url))
                                    put("source", JsonPrimitive(source))
                                    if (thumb.isNotEmpty()) put("thumb", JsonPrimitive(thumb))
                                })
                            }
                        }
                    } else {
                        // 1. Keyless high-res covers / encyclopedia photos (Open Library + Wikipedia)
                        val keyless = runCatching { MediaQueryResolver.fetchKeylessImage(query) }.getOrNull()
                        if (!keyless.isNullOrEmpty() && seen.add(keyless)) {
                            items.add(buildJsonObject {
                                put("url", JsonPrimitive(keyless))
                                put("title", JsonPrimitive(query))
                                put("source", JsonPrimitive(RichContentParser.extractDomain(keyless)))
                            })
                        }
                        // 2. Configured SearchService images (Exa / Tavily / etc.)
                        val res = runCatching {
                            service.search(
                                params = buildJsonObject { put("query", JsonPrimitive(query)) },
                                commonOptions = SearchCommonOptions(resultSize = 6),
                                serviceOptions = options,
                            ).getOrNull()
                        }.getOrNull()
                        res?.images?.forEach { rawImg ->
                            val img = RichContentParser.normalizeExternalUrl(rawImg)
                            if (img.isNotEmpty() && !img.endsWith(".svg", true) && seen.add(img)) {
                                items.add(buildJsonObject {
                                    put("url", JsonPrimitive(img))
                                    put("title", JsonPrimitive(query))
                                    put("source", JsonPrimitive(RichContentParser.extractDomain(img)))
                                })
                            }
                        }
                    }

                    val payload = buildJsonObject {
                        put("kind", JsonPrimitive(kind))
                        put("query", JsonPrimitive(query))
                        put("items", JsonArray(items.take(6)))
                    }
                    listOf(UIMessagePart.Text(payload.toString()))
                },
            )
        )

        val options = settings.searchServices.getOrElse(
            index = settings.searchServiceSelected,
            defaultValue = { SearchServiceOptions.DEFAULT })
        val service = SearchService.getService(options)
        if (settings.searchCommonOptions.enableProviderScrape && service.scrapingParameters(options) != null) {
            add(
                Tool(
                    name = "scrape_web",
                    description = """
                        Scrape a URL for detailed page content.
                        Use this when the user requests content from a specific page, when search snippets are insufficient,
                        or when a current claim needs verification against a specific source.
                        Avoid using it for common questions unless the user asks.
                        """.trimIndent(),
                    parameters = {
                        val options = settings.searchServices.getOrElse(
                            index = settings.searchServiceSelected,
                            defaultValue = { SearchServiceOptions.DEFAULT })
                        val service = SearchService.getService(options)
                        service.scrapingParameters(options)
                    },
                    execute = {
                        val options = settings.searchServices.getOrElse(
                            index = settings.searchServiceSelected,
                            defaultValue = { SearchServiceOptions.DEFAULT })
                        val service = SearchService.getService(options)
                        val result = service.scrape(
                            params = it.jsonObject,
                            commonOptions = settings.searchCommonOptions,
                            serviceOptions = options,
                        ).getOrThrow().copy(retrievedAt = Clock.System.now().toString())
                        val payload = JsonInstantPretty.encodeToJsonElement(result).jsonObject
                        listOf(UIMessagePart.Text(payload.toString()))
                    }
                ))
        }
    }
}
