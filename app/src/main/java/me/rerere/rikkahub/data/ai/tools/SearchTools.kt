package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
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
import me.rerere.rikkahub.ui.components.richtext.MediaCandidate
import me.rerere.rikkahub.ui.components.richtext.MediaQuery
import me.rerere.rikkahub.ui.components.richtext.MediaQueryTimeoutException
import me.rerere.rikkahub.ui.components.richtext.mediaKinds
import me.rerere.rikkahub.ui.components.richtext.publicImageUrl
import me.rerere.rikkahub.ui.components.richtext.rankMedia
import me.rerere.rikkahub.ui.components.richtext.RichContentParser
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchResult
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import java.time.LocalDate
import kotlin.time.Clock
import kotlin.uuid.Uuid
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val MAX_SEARCH_ITEM_TEXT_CHARS = 1_500
internal const val MIN_SEARCH_ITEM_TEXT_CHARS = 300
internal const val MAX_SEARCH_ANSWER_CHARS = 3_000
internal const val MAX_SEARCH_BATCH_TOTAL_TEXT_CHARS = 24_000
private const val MEDIA_SEARCH_BUDGET_MS = 15_000L
private const val MEDIA_STAGE_TIMEOUT_MS = 10_000L
private const val MEDIA_VERIFY_TIMEOUT_MS = 9_000L

internal fun normalizeMediaKind(raw: String?): String =
    if (raw?.trim()?.lowercase() == "video") "video" else "image"

internal fun normalizeMediaSubjectType(raw: String?): String {
    val value = raw?.trim()?.lowercase().orEmpty()
    if (value in mediaKinds) return value
    return when (value) {
        "building", "architecture", "monument", "tower", "place", "structure" -> "landmark"
        "movie", "cinema" -> "film"
        "book cover", "book-cover", "cover" -> "book"
        "flower", "rose", "cultivar", "flora" -> "plant"
        "people", "celebrity", "portrait" -> "person"
        "wildlife" -> "animal"
        "brand", "gadget", "device", "company" -> "product"
        "photograph", "picture" -> "photo"
        "landscape", "view" -> "scene"
        else -> "auto"
    }
}

internal fun normalizeMediaSource(raw: String?): String {
    return when (raw?.trim()?.lowercase().orEmpty()) {
        "public", "wikimedia", "commons", "openlibrary", "open_library", "book" -> "public"
        "web", "provider", "search", "configured", "service" -> "web"
        else -> "auto"
    }
}

internal fun normalizeMediaRatio(raw: String?): String {
    val value = raw?.trim().orEmpty()
    return value.takeIf { it in setOf("16:9", "4:3", "3:2", "1:1", "2:3") } ?: "auto"
}

/** Safely read an optional tool argument without throwing on model-hallucinated arrays/objects. */
internal fun safeStringArg(obj: JsonObject, name: String, maxChars: Int = 160): String {
    val primitive = obj[name] as? JsonPrimitive ?: return ""
    if (primitive is JsonNull) return ""
    return primitive.contentOrNull?.trim()?.take(maxChars).orEmpty()
}

private sealed interface StageOutcome<out T> {
    data class Ok<T>(val value: T) : StageOutcome<T>
    data object Timeout : StageOutcome<Nothing>
    data object Failed : StageOutcome<Nothing>
}

private data class VerifyBox(val item: MediaCandidate?)

/**
 * Exa/Doubao populate [SearchResult.SearchResultItem.image] per item. A global images list
 * without a provider-level one-to-one alignment guarantee must never be matched by index:
 * missing entries shift the list and misattribute pages/thumbnails.
 */
internal fun selectVideoThumbnail(
    itemImage: String?,
    providerImages: List<String>,
    index: Int,
    providerImagesAlignedWithItems: Boolean,
): String? {
    itemImage?.takeIf { it.isNotBlank() }?.let { return it }
    if (!providerImagesAlignedWithItems) return null
    return providerImages.getOrNull(index)?.takeIf { it.isNotBlank() }
}

/**
 * Build web image candidates from provider results without positional guesses. Images attached
 * to an item keep that item's page/title; remaining global images are kept as unassociated
 * thumbnails (empty page/title) instead of borrowing another result's metadata.
 */
internal fun webImageCandidates(provider: SearchResult?, allowBookCovers: Boolean = false): List<MediaCandidate> {
    if (provider == null) return emptyList()
    val used = mutableSetOf<String>()
    val candidates = mutableListOf<MediaCandidate>()
    fun add(imageUrl: String?, title: String = "", page: String = "") {
        val safe = publicImageUrl(imageUrl) ?: return
        if (!allowBookCovers && safe.toHttpUrlOrNull()?.host == "covers.openlibrary.org") return
        if (!used.add(safe)) return
        candidates.add(MediaCandidate(safe, title.trim().take(200), publicImageUrl(page).orEmpty()))
    }
    provider.items.forEach { item ->
        add(item.image, item.title, item.url)
    }
    provider.images.forEach { url ->
        add(url)
    }
    return candidates
}

/** Leave room for the envelope under the generation loop's 32 KiB tool-output limit.
 * A truncated JSON result would invalidate every image reference in the message. */
internal fun boundedMediaItems(items: List<JsonObject>): JsonArray {
    var remaining = 28_000
    return JsonArray(items.take(6).filter {
        val size = it.toString().length + 1
        if (size > remaining) false else {
            remaining -= size
            true
        }
    })
}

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
    mediaContext: android.content.Context? = null,
): Set<Tool> = createSearchToolsInternal(
    settings = settings,
    today = today,
    mediaContext = mediaContext,
)

internal fun createSearchToolsInternal(
    settings: Settings,
    today: LocalDate = LocalDate.now(),
    mediaContext: android.content.Context? = null,
    searchServiceOverride: SearchService<SearchServiceOptions>? = null,
    mediaBudgetMs: Long = MEDIA_SEARCH_BUDGET_MS,
    mediaStageTimeoutMs: Long = MEDIA_STAGE_TIMEOUT_MS,
    mediaVerifyTimeoutMs: Long = MEDIA_VERIFY_TIMEOUT_MS,
    nowNanos: () -> Long = { System.nanoTime() },
): Set<Tool> {
    val defaultOptions = settings.searchServices.getOrElse(
        index = settings.searchServiceSelected,
        defaultValue = { SearchServiceOptions.DEFAULT })
    val defaultService = searchServiceOverride ?: SearchService.getService(defaultOptions)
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
                    Images: page thumbnails can be unrelated or broken. Prefer search_media to
                    check candidates and dimensions when illustrating an answer. Never fabricate URLs.

                    Example: The capital of France is Paris. [citation,example.com](abc123)
                    """.trimIndent(),
                parameters = {
                    val options = defaultOptions
                    val service = defaultService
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
                    val options = defaultOptions
                    val service = defaultService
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
                    Find candidate images or YouTube/Bilibili videos. For images use a precise subject,
                    specify subjectType and context to disambiguate. For ambiguous names use search_web
                    first to identify the canonical name, Wikidata QID, author/ISBN or year.
                    Image source auto checks public reference images first, then uses the configured
                    search service only on a miss. Set source=public to avoid that fallback or
                    source=web for explicit web discovery. A web result is a page thumbnail.
                    Image results include readable dimensions, source and ref for <Media ref="...">.
                    Check any provided title, page and license; web thumbnails may omit page metadata.
                    Successful download does not prove identity or rights.
                """.trimIndent(),
                parameters = {
                    val subjectTypes = buildJsonArray { mediaKinds.forEach { add(JsonPrimitive(it)) } }
                    val sources = buildJsonArray {
                        add(JsonPrimitive("auto")); add(JsonPrimitive("public")); add(JsonPrimitive("web"))
                    }
                    val ratios = buildJsonArray {
                        listOf("auto", "16:9", "4:3", "3:2", "1:1", "2:3").forEach { add(JsonPrimitive(it)) }
                    }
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
                            for ((name, hint) in mapOf(
                                "subjectType" to "Image intent: ${mediaKinds.joinToString()}. Unknown values fall back to auto. Only book enables the cover service.",
                                "context" to "Qualifiers such as country, creator, cultivar, film year or view",
                                "canonical" to "Exact canonical title or cultivar name; ISBN for book covers",
                                "entity" to "Verified Wikidata ID for this subject, e.g. Q243",
                                "language" to "Language of the canonical title: en, zh, ja, fr, ...",
                                "ratio" to "Preferred composition: auto, 16:9, 4:3, 3:2, 1:1, 2:3",
                                "source" to "Image sources: auto (default), public (Wikimedia or book covers), web (configured search provider). Unknown values fall back to auto.",
                            )) put(name, buildJsonObject {
                                put("type", "string")
                                put("description", hint)
                                when (name) {
                                    "subjectType" -> put("enum", subjectTypes)
                                    "source" -> put("enum", sources)
                                    "ratio" -> put("enum", ratios)
                                }
                            })
                        },
                        required = listOf("query", "kind"),
                    )
                },
                execute = execute@{ input ->
                    val obj = input.jsonObject
                    val query = safeStringArg(obj, "query", 512)
                    val kind = normalizeMediaKind(safeStringArg(obj, "kind", 16))
                    val options = defaultOptions
                    val service = defaultService
                    val items = mutableListOf<JsonObject>()
                    val seen = mutableSetOf<String>()
                    var status: String? = null

                    if (query.isBlank()) {
                        val payload = buildJsonObject {
                            put("kind", JsonPrimitive(kind))
                            put("query", JsonPrimitive(""))
                            put("status", JsonPrimitive("invalid_query"))
                            put("items", JsonArray(emptyList()))
                        }
                        return@execute listOf(UIMessagePart.Text(payload.toString()))
                    }

                    val deadlineNanos = nowNanos() + mediaBudgetMs * 1_000_000L
                    fun remainingMs(): Long = ((deadlineNanos - nowNanos()) / 1_000_000L).coerceAtLeast(0L)
                    suspend fun <T> withinStage(block: suspend () -> T): StageOutcome<T> {
                        val remaining = remainingMs()
                        if (remaining <= 0L) return StageOutcome.Timeout
                        return try {
                            val value = withTimeoutOrNull(minOf(mediaStageTimeoutMs, remaining)) { block() }
                            if (value == null) StageOutcome.Timeout else StageOutcome.Ok(value)
                        } catch (e: MediaQueryTimeoutException) {
                            StageOutcome.Timeout
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            StageOutcome.Failed
                        }
                    }

                    if (kind == "video") {
                        val searchQuery = if (query.contains("youtube", true) || query.contains("bilibili", true)) {
                            query
                        } else {
                            "$query youtube OR bilibili"
                        }
                        when (val outcome = withinStage {
                            service.search(
                                params = buildJsonObject { put("query", JsonPrimitive(searchQuery)) },
                                commonOptions = SearchCommonOptions(resultSize = 6),
                                serviceOptions = options,
                            ).getOrThrow()
                        }) {
                            is StageOutcome.Timeout -> status = "timeout"
                            is StageOutcome.Failed -> status = "provider_unavailable"
                            is StageOutcome.Ok -> {
                                val res = outcome.value
                                res.items.forEachIndexed { idx, item ->
                                    val url = RichContentParser.normalizeExternalUrl(item.url)
                                    val lower = url.lowercase()
                                    val isVideo = lower.contains("youtube.com/watch") ||
                                        lower.contains("youtu.be/") ||
                                        lower.contains("bilibili.com/video/")
                                    if (isVideo && seen.add(url)) {
                                        val rawThumb = selectVideoThumbnail(
                                            item.image,
                                            res.images,
                                            idx,
                                            res.imagesAlignedWithItems,
                                        )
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
                            }
                        }
                    } else {
                        val request = MediaQuery(
                            query.take(160),
                            normalizeMediaSubjectType(safeStringArg(obj, "subjectType")),
                            safeStringArg(obj, "context"),
                            normalizeMediaRatio(safeStringArg(obj, "ratio")),
                            safeStringArg(obj, "entity"),
                            safeStringArg(obj, "canonical"),
                            safeStringArg(obj, "language"),
                        ).qualified()
                        val source = normalizeMediaSource(safeStringArg(obj, "source"))

                        suspend fun verify(candidates: List<MediaCandidate>): Pair<List<MediaCandidate>, Boolean> = coroutineScope {
                            val outcomes = candidates.distinctBy { it.url }.take(6).map { candidate ->
                                async {
                                    val remaining = remainingMs()
                                    if (remaining <= 0L) return@async StageOutcome.Timeout
                                    try {
                                        val box = withTimeoutOrNull(minOf(mediaVerifyTimeoutMs, remaining)) {
                                            VerifyBox(MediaQueryResolver.load(mediaContext, candidate, true)?.item)
                                        }
                                        if (box == null) StageOutcome.Timeout else StageOutcome.Ok(box.item)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Throwable) {
                                        StageOutcome.Failed
                                    }
                                }
                            }.awaitAll()
                            val loaded = outcomes.mapNotNull { (it as? StageOutcome.Ok)?.value }
                            val timedOut = outcomes.any { it is StageOutcome.Timeout }
                            loaded to timedOut
                        }

                        var stageStatus: String? = null
                        var publicTimedOut = false
                        var verifyTimedOut = false
                        val publicOutcome = if (source == "web") {
                            StageOutcome.Ok(emptyList<MediaCandidate>())
                        } else {
                            withinStage {
                                MediaQueryResolver.candidates(
                                    mediaContext, request, true, failOnTimeout = true,
                                )
                            }
                        }
                        if (publicOutcome is StageOutcome.Timeout) publicTimedOut = true
                        val public = (publicOutcome as? StageOutcome.Ok)?.value.orEmpty()
                        val publicVerify = verify(public)
                        var checked = publicVerify.first
                        if (publicVerify.second) verifyTimedOut = true
                        var hasCandidates = public.isNotEmpty()
                        if (checked.isEmpty() && source != "public") {
                            if (remainingMs() <= 0L) {
                                stageStatus = "timeout"
                            } else {
                                val providerOutcome = withinStage {
                                    val terms = listOf(
                                        request.query, request.canonical, request.context,
                                        request.kind.takeUnless { it == "auto" }.orEmpty(),
                                    ).filter(String::isNotBlank).distinct()
                                    service.search(
                                        params = buildJsonObject { put("query", JsonPrimitive(terms.joinToString(" "))) },
                                        commonOptions = SearchCommonOptions(resultSize = 6),
                                        serviceOptions = options,
                                    ).getOrThrow()
                                }
                                when (providerOutcome) {
                                    is StageOutcome.Timeout -> stageStatus = "timeout"
                                    is StageOutcome.Failed -> stageStatus = "provider_unavailable"
                                    is StageOutcome.Ok -> {
                                        val web = webImageCandidates(providerOutcome.value, allowBookCovers = request.book)
                                        hasCandidates = hasCandidates || web.isNotEmpty()
                                        val webVerify = verify(web)
                                        checked = webVerify.first
                                        if (webVerify.second) verifyTimedOut = true
                                    }
                                }
                            }
                        }
                        status = when {
                            checked.isNotEmpty() -> "ok"
                            hasCandidates -> if (verifyTimedOut) "timeout" else "unreadable"
                            stageStatus != null -> stageStatus
                            publicTimedOut || verifyTimedOut || remainingMs() <= 0L -> "timeout"
                            else -> "no_verified_match"
                        }
                        rankMedia(checked, request.ratio).take(6).forEach { items.add(it.toolItem()) }
                    }

                    val payload = buildJsonObject {
                        put("kind", JsonPrimitive(kind))
                        put("query", JsonPrimitive(query.take(512)))
                        status?.let { put("status", it) }
                        put("items", boundedMediaItems(items))
                    }
                    listOf(UIMessagePart.Text(payload.toString()))
                },
            )
        )

        val options = defaultOptions
        val service = defaultService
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
                        defaultService.scrapingParameters(defaultOptions)
                    },
                    execute = {
                        val options = defaultOptions
                        val service = defaultService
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
