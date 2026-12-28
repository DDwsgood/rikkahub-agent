package me.rerere.rikkahub.ui.components.richtext

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiDataBridge
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.math.min

internal val mediaKinds = setOf("auto", "landmark", "plant", "person", "animal", "photo", "product", "book", "poster", "film", "scene")

internal data class MediaQuery(
    val query: String,
    val kind: String = "auto",
    val context: String = "",
    val ratio: String = "auto",
    val entity: String = "",
    val canonical: String = "",
    val language: String = "",
) {
    val subject get() = canonical.ifBlank { query }.trim().take(160)
    val year get() = if (kind in setOf("film", "poster")) Regex("""(?<!\d)(?:18|19|20)\d{2}(?!\d)""").find(context)?.value else null
    val lang get() = language.takeIf { it.matches(Regex("[a-z]{2,3}")) } ?: when {
        subject.any { it in '\u3040'..'\u30ff' } -> "ja"
        subject.any { it in '\u4e00'..'\u9fff' } -> "zh"
        else -> "en"
    }
    val book get() = kind == "book" || kind == "auto" &&
        Regex("""(?i)\bbook cover\b|书封|書封|图书封面|書籍封面""").containsMatchIn(query)
    val key get() = listOf(query, kind, context, ratio, entity, canonical, lang)
        .joinToString("") { "${it.length}:$it" }

    /** Legacy queries often append Chinese qualifiers to the exact title after a space. */
    fun qualified(): MediaQuery {
        if (canonical.isNotBlank() || entity.isNotBlank()) return this
        val title = query.substringBefore(' ').trim()
        val suffix = if (title.any { it in '\u4e00'..'\u9fff' }) query.substringAfter(' ', "").trim() else ""
        val hints = "$context $suffix".trim()
        if (hints.isEmpty()) return this
        val inferred = when {
            Regex("蔷薇|薔薇|月季|玫瑰|植物").containsMatchIn(hints) -> "plant"
            Regex("电影海报|電影海報").containsMatchIn(hints) -> "poster"
            Regex("电影|電影").containsMatchIn(hints) -> "film"
            Regex("图书|圖書|书封|書封|书籍|書籍").containsMatchIn(hints) -> "book"
            Regex("地标|地標|建筑|建築").containsMatchIn(hints) -> "landmark"
            else -> return this
        }
        if (kind != "auto" && kind != inferred) return this
        return copy(kind = inferred, canonical = if (suffix.isEmpty()) query else title, context = hints)
    }
}

internal fun mediaRatio(value: String?): Float? = when (value) {
    "16:9" -> 16f / 9
    "4:3" -> 4f / 3
    "3:2" -> 1.5f
    "1:1" -> 1f
    "2:3" -> 2f / 3
    else -> null
}

internal fun publicImageUrl(value: String?): String? {
    val url = value?.takeIf { it.length <= 4096 }?.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.host.trimEnd('.').let { it == "localhost" || it.endsWith(".localhost") } || hostIsBlockedLiteral(url.host)) return null
    return url.toString()
}

@Serializable
internal data class MediaCandidate(
    val url: String,
    val title: String = "",
    val page: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val entity: String = "",
    val author: String = "",
    val license: String = "",
    val licenseUrl: String = "",
    val originalWidth: Int = 0,
    val originalHeight: Int = 0,
) {
    val ref get() = "img_" + RikkaUiDataBridge.storageKey("media", url).take(16)
    val aspect get() = if (width > 0 && height > 0) width.toFloat() / height else null

    fun toolItem() = buildJsonObject {
        Json.encodeToJsonElement(this@MediaCandidate).jsonObject.forEach { (name, value) -> put(name, value) }
        put("ref", ref)
        put("source", RichContentParser.extractDomain(page.ifBlank { url }))
        put("licenseStatus", if (license.isBlank()) "unknown" else "reported")
        put("origin", when {
            license.isNotBlank() -> "commons"
            page.startsWith("https://openlibrary.org/") -> "book_cover"
            else -> "web_thumbnail"
        })
        aspect?.let {
            put("aspectRatio", it)
            put("orientation", when { it > 1.05f -> "landscape"; it < .95f -> "portrait"; else -> "square" })
        }
    }
}

private val mediaJson = Json { ignoreUnknownKeys = true }

/** Only resolve a tool reference from the current assistant message, including after history replay. */
internal fun mediaReferences(parts: List<UIMessagePart>): Map<String, MediaCandidate> = buildMap {
    for (tool in parts.filterIsInstance<UIMessagePart.Tool>()) {
        if (tool.toolName != "search_media") continue
        for (output in tool.output.filterIsInstance<UIMessagePart.Text>()) {
            if (output.text.length > 128_000) continue
            val payload = runCatching { mediaJson.parseToJsonElement(output.text).jsonObject }.getOrNull() ?: continue
            if (payload.string("kind") != "image") continue
            for (entry in payload.objects("items").take(6)) {
                val candidate = runCatching { mediaJson.decodeFromJsonElement<MediaCandidate>(entry) }.getOrNull() ?: continue
                if (entry.string("ref") == candidate.ref && publicImageUrl(candidate.url) != null) put(candidate.ref, candidate)
            }
        }
    }
}

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun JsonObject.objects(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
internal fun JsonObject.child(key: String) = get(key) as? JsonObject ?: JsonObject(emptyMap())

internal fun rankMedia(items: List<MediaCandidate>, ratio: String): List<MediaCandidate> {
    val target = mediaRatio(ratio)
    return items.distinctBy { it.url }.sortedByDescending { item ->
        val aspect = item.aspect
        val fit = if (target == null || aspect == null) 0f else min(aspect / target, target / aspect)
        // Composition never promotes an unverified page thumbnail over an identified subject.
        fit + if (item.entity.isNotEmpty() || item.license.isNotEmpty()) 2f else 0f
    }
}

/** Broad categories also contain tickets, documents and incidental scenes. Only admit named alternatives. */
internal fun matchesMediaCategory(category: String, title: String): Boolean {
    fun normalize(s: String) = s.lowercase().replace(Regex("""[^\p{L}\d]+"""), " ").trim()
    val file = normalize(title.substringBeforeLast('.'))
    val name = normalize(category.removePrefix("Rosa '").removeSuffix("'"))
    return name.isNotBlank() && " $name " in " $file "
}

internal fun parseCommons(response: JsonObject, entity: String = ""): List<MediaCandidate> =
    response.child("query").objects("pages").sortedBy { it.string("index").toIntOrNull() ?: 0 }.mapNotNull { file ->
        val image = file.objects("imageinfo").firstOrNull() ?: return@mapNotNull null
        val title = file.string("title").removePrefix("File:")
        if (image.string("mime") !in setOf("image/jpeg", "image/png", "image/webp") ||
            Regex("""(?i)\b(logo|icon|flag)\b""").containsMatchIn(title)) return@mapNotNull null
        val metadata = image.child("extmetadata")
        fun field(name: String) = metadata.child(name).string("value").replace(Regex("<[^>]*>"), "")
            .replace("&amp;", "&").trim().take(200)
        val license = field("LicenseShortName")
        if (license.isBlank() || license.contains("fair use", true)) return@mapNotNull null
        val w = image.string("width").toIntOrNull() ?: 0
        val h = image.string("height").toIntOrNull() ?: 0
        MediaCandidate(
            url = publicImageUrl(image.string("thumburl").ifEmpty { image.string("url") }) ?: return@mapNotNull null,
            title = title, page = image.string("descriptionurl"),
            width = w, height = h, originalWidth = w, originalHeight = h,
            entity = entity, author = field("Artist"), license = license, licenseUrl = field("LicenseUrl"),
        )
    }

internal fun matchesEntity(kind: String, description: String): Boolean {
    if (description.contains("disambiguation", true)) return false
    val pattern = when (kind) {
        "plant" -> "plant|cultivar|rose|botanical|species of (tree|flower)"
        "animal" -> "species|breed|animal"
        "landmark" -> "tower|landmark|monument|building|palace|temple|bridge|museum|mountain|park|castle|structure|cathedral|statue|site"
        "film", "poster" -> "film|movie"
        "product" -> "product|smartphone|computer|device|model|camera|vehicle|car"
        "person" -> "actor|artist|writer|author|singer|player|politician|scientist|physicist|engineer|director|musician"
        else -> return true
    }
    if (kind !in setOf("film", "poster") &&
        Regex("""(?i)\b(painting|book|novel|film|song|album|essay|replica)\b""").containsMatchIn(description)) return false
    return Regex("""(?i)\b(?:$pattern)\b""").containsMatchIn(description)
}

internal fun matchWikidata(rows: List<JsonObject>, subject: String, q: MediaQuery): String? {
    val terms = q.context.lowercase().split(Regex("""[^\p{L}\d]+""")).filter { it.length > 2 }
    return rows.filter { row ->
        val description = row.string("description")
        (row.child("match").string("text").equals(subject, true) || row.string("label").equals(subject, true)) &&
            matchesEntity(q.kind, description) && q.year?.let { description.contains(it) } != false
    }.maxByOrNull { row -> terms.count { row.string("description").contains(it, true) } }?.string("id")
}
