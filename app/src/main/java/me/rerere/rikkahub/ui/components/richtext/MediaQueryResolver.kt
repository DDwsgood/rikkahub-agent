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

/** Shared by the tool, declarative cards and legacy galleries. No provider credentials in the UI. */
internal object MediaQueryResolver {
    private const val COMMONS = "https://commons.wikimedia.org/w/api.php"
    private const val WIKIDATA = "https://www.wikidata.org/w/api.php"
    private const val USER_AGENT = "RikkaHub/2.6 (Android; https://github.com/DDwsgood/rikkahub-agent)"
    private const val MAX_IMAGE = 6L * 1024 * 1024
    private val client by lazy {
        OkHttpClient().withEgressGuard().newBuilder()
            .followSslRedirects(false).callTimeout(5, TimeUnit.SECONDS).build()
    }
    private val permits = Semaphore(4)
    private val imagePermits = Semaphore(3)
    private val locks = Array(32) { Mutex() }
    private fun lock(key: String) = locks[key.hashCode() and 31]
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun bytes(url: String, limit: Long, image: Boolean): ByteArray? = permits.withPermit {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful || response.body.contentLength() > limit) return@use null
            if (image && response.body.contentType()?.type != "image") return@use null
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
        var id = q.entity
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
        if (!id.matches(Regex("Q[1-9][0-9]{0,11}"))) return emptyList()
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

    /** Bounded cache of *positive* results only. Failed lookups and temporary service errors never stick. */
    private fun folder(context: Context) = File(context.cacheDir, "rikka_media_v3").apply { mkdirs() }

    private fun write(file: File, data: ByteArray) {
        val tmp = File.createTempFile("media", ".tmp", file.parentFile)
        try {
            tmp.writeBytes(data)
            check(tmp.renameTo(file))
        } finally {
            tmp.delete()
        }
        val files = file.parentFile?.listFiles()?.filterNot { it.name.endsWith(".tmp") }?.sortedByDescending { it.lastModified() } ?: return
        var size = 0L
        files.forEachIndexed { i, f ->
            size += f.length()
            if (i >= 256 || size > 64L * 1024 * 1024) f.delete()
        }
    }

    suspend fun candidates(
        context: Context?, q: MediaQuery, allowNetwork: Boolean, alternatives: Boolean = false,
    ): List<MediaCandidate> = withContext(Dispatchers.IO) {
        val key = RikkaUiDataBridge.storageKey("query", q.key)
        lock(key).withLock {
            val cache = context?.let { File(folder(it), "$key.json") }
            if (!alternatives && cache != null && cache.isFile && (!allowNetwork || System.currentTimeMillis() - cache.lastModified() < 86_400_000)) {
                runCatching { json.decodeFromString<List<MediaCandidate>>(cache.readText()) }.getOrNull()?.let { return@withLock it }
            }
            if (!allowNetwork) return@withLock emptyList()
            val items = withTimeoutOrNull(10_000) { discover(q.qualified(), alternatives) }.orEmpty()
            if (cache != null && items.isNotEmpty()) runCatching { write(cache, json.encodeToString(items).encodeToByteArray()) }
            items
        }
    }

    /** Download once, bound both bytes and pixels, then give Coil only the local file. */
    suspend fun load(context: Context?, candidate: MediaCandidate, allowNetwork: Boolean): LoadedMedia? = withContext(Dispatchers.IO) {
        val url = publicImageUrl(candidate.url) ?: return@withContext null
        lock(url).withLock { imagePermits.withPermit {
            try {
                val file = context?.let { File(folder(it), RikkaUiDataBridge.storageKey("image", url)) }
                val cached = file?.isFile == true
                val data = when {
                    cached -> file.readBytes()
                    allowNetwork -> bytes(url, MAX_IMAGE, true)
                    else -> null
                } ?: return@withPermit null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                val w = bounds.outWidth
                val h = bounds.outHeight
                if (w < 32 || h < 32 || w.toLong() * h > 40_000_000L) {
                    file?.delete()
                    return@withPermit null
                }
                if (!cached) {
                    val check = BitmapFactory.Options().apply { inSampleSize = (maxOf(w, h) / 128).coerceAtLeast(1) }
                    val preview = BitmapFactory.decodeByteArray(data, 0, data.size, check) ?: return@withPermit null
                    preview.recycle()
                    if (file != null) write(file, data)
                }
                val rotation = runCatching { data.inputStream().use { ExifInterface(it).rotationDegrees } }.getOrDefault(0)
                val oriented = if (rotation == 90 || rotation == 270) candidate.copy(width = h, height = w)
                    else candidate.copy(width = w, height = h)
                LoadedMedia(oriented, file?.absolutePath.orEmpty())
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
            runCatching { json.decodeFromString<MediaCandidate>(File(folder(context), "$key.json").readText()) }.getOrNull()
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
                    runCatching { write(File(folder(context), "$key.json"), json.encodeToString(image.item).encodeToByteArray()) }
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
