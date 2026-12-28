package me.rerere.rikkahub.ui.components.richtext

import android.content.Context
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import me.rerere.common.http.await
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiDataBridge
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

internal data class LoadedMedia(val item: MediaCandidate, val localUri: String)

internal class MediaQueryTimeoutException : Exception("media query timed out")

/** Shared by the tool, declarative cards and legacy galleries. No provider credentials in the UI. */
internal object MediaQueryResolver {
    private const val COMMONS = "https://commons.wikimedia.org/w/api.php"
    private const val WIKIDATA = "https://www.wikidata.org/w/api.php"
    private const val USER_AGENT = "RikkaHub/2.6 (Android; https://github.com/DDwsgood/rikkahub-agent)"
    private const val MAX_IMAGE = 6L * 1024 * 1024
    private const val MAX_QUERY_CACHE = 512L * 1024
    private val QID_REGEX = Regex("""Q[1-9][0-9]{0,11}""")
    private val client by lazy {
        OkHttpClient().withEgressGuard().newBuilder()
            .followSslRedirects(false).callTimeout(5, TimeUnit.SECONDS).build()
    }
    private val permits = Semaphore(4)
    private val imagePermits = Semaphore(3)
    private val locks = Array(32) { Mutex() }
    private fun lock(key: String) = locks[key.hashCode() and 31]
    private val json = Json { ignoreUnknownKeys = true }

    private data class ImageDimensions(val width: Int, val height: Int, val rotation: Int)

    private suspend fun bytes(url: String, limit: Long, image: Boolean): ByteArray? = permits.withPermit {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful || response.body.contentLength() > limit) return@use null
            if (image) {
                // Some CDNs omit Content-Type or serve image bytes as application/octet-stream.
                // Reject clearly non-image responses (HTML/JSON) and rely on magic/decode checks.
                val contentType = response.body.contentType()
                if (contentType != null) {
                    val type = contentType.type.lowercase()
                    val subtype = contentType.subtype.lowercase()
                    if (type != "image" && subtype != "octet-stream") return@use null
                }
            }
            val source = response.body.source()
            if (source.request(limit + 1)) null else source.readByteArray()
        }
    }

    private suspend fun api(base: String, vararg params: Pair<String, String>): JsonObject {
        val url = base.toHttpUrl().newBuilder().addQueryParameter("format", "json")
        params.forEach { (key, value) -> url.addQueryParameter(key, value) }
        return try {
            val raw = bytes(url.build().toString(), 1024 * 1024L, false) ?: return JsonObject(emptyMap())
            json.parseToJsonElement(raw.decodeToString()).jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            JsonObject(emptyMap())
        }
    }

    private suspend fun commons(entity: String, vararg params: Pair<String, String>): List<MediaCandidate> {
        val response = api(COMMONS, "action" to "query", "formatversion" to "2", "prop" to "imageinfo",
            "iiprop" to "url|size|mime|extmetadata", "iiurlwidth" to "960",
            "iiextmetadatafilter" to "Artist|LicenseShortName|LicenseUrl", *params)
        return parseCommons(response, entity)
    }

    private suspend fun bookCovers(q: MediaQuery): List<MediaCandidate> {
        val title = q.subject.replace(Regex("""(?i)\bbook cover\b|图书封面|書籍封面|书封|書封"""), "").trim()
        val isbn = title.replace("-", "").takeIf { it.matches(Regex("""(?:\d{9}[\dXx]|\d{13})""")) }
        if (isbn != null) return listOf(MediaCandidate(
            "https://covers.openlibrary.org/b/isbn/$isbn-L.jpg?default=false", "ISBN $isbn", "https://openlibrary.org/isbn/$isbn",
        ))
        if (title.isBlank()) return emptyList()
        val author = q.context.replace(Regex("""(?i)\bbook cover\b|图书|圖書|书籍|書籍|书封|書封|封面"""), "").trim()
        val terms = mutableListOf("title" to title, "limit" to "5", "fields" to "key,cover_i,title,author_name")
        if (author.isNotEmpty()) terms.add("author" to author)
        val result = api("https://openlibrary.org/search.json", *terms.toTypedArray())
        return result.objects("docs").mapNotNull { doc ->
            val id = doc.string("cover_i").toLongOrNull() ?: return@mapNotNull null
            if (!doc.string("title").equals(title, true)) return@mapNotNull null
            val key = doc.string("key").takeIf { it.startsWith("/works/") } ?: return@mapNotNull null
            MediaCandidate("https://covers.openlibrary.org/b/id/$id-L.jpg?default=false",
                doc.string("title"), "https://openlibrary.org$key",
                author = ((doc["author_name"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull.orEmpty())
        }
    }

    private suspend fun entityId(q: MediaQuery): String? {
        suspend fun search(name: String, lang: String) = api(WIKIDATA, "action" to "wbsearchentities",
            "language" to lang, "uselang" to "en", "search" to name, "limit" to "12").objects("search")
        val matches = search(q.subject, q.lang)
        matchWikidata(matches, q.subject, q)?.let { return it }
        // A translated cultivar name often only labels the more famous namesake on Wikidata.
        if (q.kind == "plant" && !q.subject.startsWith("Rosa ", true)) {
            val english = if (q.lang == "en") q.subject else matches.firstOrNull {
                it.child("match").string("text").equals(q.subject, true)
            }?.string("label")?.takeIf { it.isNotBlank() } ?: return null
            if (q.lang != "en") matchWikidata(search(english, "en"), english, q)?.let { return it }
            if (Regex("""(?i)蔷薇|薔薇|月季|玫瑰|\b(rose|rosa)\b""").containsMatchIn(q.context)) {
                val cultivar = "Rosa '$english'"
                return matchWikidata(search(cultivar, "en"), cultivar, q)
            }
        }
        return null
    }

    private suspend fun discover(q: MediaQuery, alternatives: Boolean): List<MediaCandidate> {
        if (q.subject.isBlank() || '|' in q.subject || q.kind !in mediaKinds) return emptyList()
        if (q.book) return bookCovers(q)
        if (q.kind == "scene") return commons("", "generator" to "search", "gsrnamespace" to "6",
            "gsrsearch" to "${q.subject} ${q.context} filetype:bitmap", "gsrlimit" to "6")
        var id = q.entity.takeIf { QID_REGEX.matches(it) }.orEmpty()
        var file = ""
        if (id.isEmpty() && q.kind in setOf("auto", "photo") && q.context.isBlank()) {
            val result = api("https://${q.lang}.wikipedia.org/w/api.php", "action" to "query",
                "formatversion" to "2", "prop" to "pageimages|pageprops", "ppprop" to "wikibase_item|disambiguation",
                "pilicense" to "free", "piprop" to "name", "redirects" to "1", "titles" to q.subject)
            val page = result.child("query").objects("pages").singleOrNull()
            if (page != null && "disambiguation" !in page.child("pageprops")) {
                id = page.child("pageprops").string("wikibase_item")
                file = page.string("pageimage")
            }
        }
        if (!alternatives && file.isNotBlank() && q.ratio == "auto") {
            val exact = commons(id, "titles" to "File:$file")
            if (exact.isNotEmpty()) return exact
        }
        if (id.isEmpty()) id = entityId(q) ?: return emptyList()
        if (!QID_REGEX.matches(id)) return emptyList()
        val entity = api(WIKIDATA, "action" to "wbgetentities", "ids" to id,
            "props" to "claims|descriptions", "languages" to "en").child("entities").child(id)
        val desc = entity.child("descriptions").child("en").string("value")
        if (entity.isEmpty() || "missing" in entity || !matchesEntity(q.kind, desc) ||
            q.year?.let { it !in desc } == true) return emptyList()
        fun claim(key: String) = entity.child("claims").objects(key).firstOrNull { it.string("rank") != "deprecated" }
            ?.child("mainsnak")?.child("datavalue")?.string("value").orEmpty()
        val names = listOf(file, claim("P18")).filter { it.isNotBlank() }.distinct()
        val primary = if (names.isEmpty()) emptyList() else commons(id, "titles" to names.joinToString("|") { "File:$it" })
        if (q.kind == "poster") return primary.filter { Regex("(?i)poster|affiche|plakat|海报|海報").containsMatchIn(it.title) }
        val category = claim("P373")
        if (category.isBlank() || q.kind == "film" ||
            (!alternatives && primary.isNotEmpty() && q.ratio == "auto" && q.kind != "plant")) return primary
        val others = commons(id, "generator" to "categorymembers", "gcmtitle" to "Category:$category",
            "gcmtype" to "file", "gcmlimit" to "8")
        return rankMedia(primary + others.filter { matchesMediaCategory(category, it.title) }, q.ratio)
    }

    private fun folder(context: Context): File = File(context.cacheDir, "rikka_media_v3").apply { mkdirs() }

    internal fun readCacheFile(file: File, maxBytes: Long = MAX_IMAGE): ByteArray? {
        return try {
            if (!file.isFile) return null
            val length = file.length()
            if (length <= 0L || length > maxBytes) return null
            file.readBytes().takeIf { it.isNotEmpty() && it.size.toLong() <= maxBytes }
        } catch (_: Exception) {
            null
        }
    }

    private fun pruneCache(file: File) {
        val files = runCatching {
            file.parentFile?.listFiles()
                ?.filterNot { it.name.endsWith(".tmp") }
                ?.sortedByDescending { it.lastModified() }
        }.getOrNull() ?: return
        var size = 0L
        files.forEachIndexed { i, f ->
            size += f.length()
            if (i >= 256 || size > 64L * 1024 * 1024) runCatching { f.delete() }
        }
    }

    /** Best-effort atomic cache write. Returns false instead of throwing on read-only/full storage. */
    internal fun writeCacheFile(file: File, data: ByteArray): Boolean {
        val parent = file.parentFile ?: return false
        var tmp: File? = null
        return try {
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return false
            tmp = File.createTempFile("media", ".tmp", parent)
            tmp.writeBytes(data)
            var renamed = tmp.renameTo(file)
            if (!renamed && file.exists() && file.delete()) {
                renamed = tmp.renameTo(file)
            }
            if (renamed) pruneCache(file)
            renamed
        } catch (_: Exception) {
            false
        } finally {
            runCatching { tmp?.delete() }
        }
    }

    suspend fun candidates(
        context: Context?, q: MediaQuery, allowNetwork: Boolean, alternatives: Boolean = false,
        failOnTimeout: Boolean = false,
    ): List<MediaCandidate> = withContext(Dispatchers.IO) {
        val key = RikkaUiDataBridge.storageKey("query", q.key)
        lock(key).withLock {
            val cache = context?.let { File(folder(it), "$key.json") }
            if (!alternatives && cache != null && cache.isFile &&
                (!allowNetwork || System.currentTimeMillis() - cache.lastModified() < 86_400_000)
            ) {
                val cached = runCatching {
                    if (cache.length() !in 1..MAX_QUERY_CACHE) null else cache.readText()
                }.getOrNull()?.let { raw ->
                    runCatching { json.decodeFromString<List<MediaCandidate>>(raw) }.getOrNull()
                }
                if (cached != null) return@withLock cached
                // Drop oversized/corrupt cache files so a retry can recover.
                runCatching { cache.delete() }
            }
            if (!allowNetwork) return@withLock emptyList()
            val items = if (failOnTimeout) {
                discover(q.qualified(), alternatives)
            } else {
                withTimeoutOrNull(10_000) { discover(q.qualified(), alternatives) }.orEmpty()
            }
            // Alternatives are only a retry hint; never overwrite the primary query cache.
            if (!alternatives && cache != null && items.isNotEmpty()) {
                writeCacheFile(cache, json.encodeToString(items).encodeToByteArray())
            }
            items
        }
    }

    private fun inspectImage(data: ByteArray): ImageDimensions? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w < 32 || h < 32 || w.toLong() * h > 40_000_000L) return null
        val check = BitmapFactory.Options().apply { inSampleSize = (maxOf(w, h) / 128).coerceAtLeast(1) }
        val preview = BitmapFactory.decodeByteArray(data, 0, data.size, check) ?: return null
        preview.recycle()
        val rotation = runCatching { data.inputStream().use { ExifInterface(it).rotationDegrees } }.getOrDefault(0)
        return ImageDimensions(w, h, rotation)
    }

    /** Download once, bound both bytes and pixels, then give Coil only the local file. */
    suspend fun load(context: Context?, candidate: MediaCandidate, allowNetwork: Boolean): LoadedMedia? = withContext(Dispatchers.IO) {
        val url = publicImageUrl(candidate.url) ?: return@withContext null
        lock(url).withLock { imagePermits.withPermit {
            try {
                val file = context?.let { File(folder(it), RikkaUiDataBridge.storageKey("image", url)) }
                var data: ByteArray? = null
                var dimensions: ImageDimensions? = null
                if (file?.isFile == true) {
                    val cached = readCacheFile(file)
                    if (cached == null) {
                        runCatching { file.delete() }
                    } else {
                        val info = runCatching { inspectImage(cached) }.getOrNull()
                        if (info == null) {
                            // Drop corrupt/stale cache so a later retry can recover.
                            runCatching { file.delete() }
                        } else {
                            data = cached
                            dimensions = info
                        }
                    }
                }
                var localUri = if (data != null) file?.absolutePath.orEmpty() else ""
                if (data == null) {
                    if (!allowNetwork) return@withPermit null
                    val downloaded = bytes(url, MAX_IMAGE, true) ?: return@withPermit null
                    val info = runCatching { inspectImage(downloaded) }.getOrNull() ?: return@withPermit null
                    data = downloaded
                    dimensions = info
                    if (file != null && writeCacheFile(file, downloaded)) {
                        localUri = file.absolutePath
                    }
                }
                val info = dimensions ?: return@withPermit null
                val oriented = if (info.rotation == 90 || info.rotation == 270) {
                    candidate.copy(width = info.height, height = info.width)
                } else {
                    candidate.copy(width = info.width, height = info.height)
                }
                // A cache write failure must not turn a validated image into an unreadable result.
                LoadedMedia(oriented, localUri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } }
    }

    /** Retry within the same entity only. Direct links and explicit refs never change identity. */
    suspend fun resolve(
        context: Context, q: MediaQuery, allowNetwork: Boolean, rejected: Set<String> = emptySet(),
        owner: String? = null,
        onCandidate: (MediaCandidate) -> Unit = {},
    ): LoadedMedia? = withTimeoutOrNull(18_000) {
        resolveBound(context, q.qualified(), allowNetwork, rejected, owner, onCandidate)
    }

    private suspend fun resolveBound(
        context: Context, q: MediaQuery, allowNetwork: Boolean, rejected: Set<String>,
        owner: String?, onCandidate: (MediaCandidate) -> Unit,
    ): LoadedMedia? {
        // Reopening the same message (including its pinned copy) reuses the selected file.
        val key = owner?.let { RikkaUiDataBridge.storageKey("selection:$it", q.key) }
        val selected = if (key == null) null else withContext(Dispatchers.IO) {
            runCatching {
                val file = File(folder(context), "$key.json")
                if (file.length() !in 1..MAX_QUERY_CACHE) {
                    runCatching { file.delete() }
                    return@runCatching null
                }
                json.decodeFromString<MediaCandidate>(file.readText())
            }.getOrNull()
        }
        if (selected != null && selected.url !in rejected) {
            onCandidate(selected)
            load(context, selected, allowNetwork)?.let { return it }
        }
        val attempted = rejected.toMutableSet()
        selected?.let { attempted.add(it.url) }
        suspend fun tryImages(items: List<MediaCandidate>): LoadedMedia? {
            for (item in items) {
                if (attempted.size >= 3) break
                if (!attempted.add(item.url)) continue
                onCandidate(item)
                val image = load(context, item, allowNetwork) ?: continue
                if (key != null) withContext(Dispatchers.IO) {
                    writeCacheFile(File(folder(context), "$key.json"), json.encodeToString(image.item).encodeToByteArray())
                }
                return image
            }
            return null
        }
        val request = selected?.entity?.takeIf { it.isNotBlank() }?.let { q.copy(entity = it) } ?: q
        val first = candidates(context, request, allowNetwork)
        tryImages(first)?.let { return it }
        val id = first.firstOrNull()?.entity.orEmpty()
        if (!allowNetwork || id.isEmpty() || attempted.size >= 3 || q.kind in setOf("film", "poster")) return null
        return tryImages(candidates(context, q.copy(entity = id), true, alternatives = true))
    }

}
