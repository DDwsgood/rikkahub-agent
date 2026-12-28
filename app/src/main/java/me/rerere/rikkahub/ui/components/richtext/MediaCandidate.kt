package me.rerere.rikkahub.ui.components.richtext

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiDataBridge
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.math.min

internal val mediaKinds = setOf("auto", "landmark", "plant", "person", "animal", "photo", "product", "book", "poster", "film", "scene")

private val qualifierPriority = listOf("plant", "poster", "film", "book", "landmark", "animal", "person", "product", "scene", "photo")

private fun Char.isCjk(): Boolean =
    this in '\u3040'..'\u30ff' || this in '\u3400'..'\u4dbf' || this in '\u4e00'..'\u9fff'

private fun String.hasCjk(): Boolean = any { it.isCjk() }

/** Recognized legacy qualifier tokens. Keep these anchored so ordinary titles containing 植物园 etc. stay intact. */
private val chineseQualifierRules = listOf(
    "plant" to Regex("""^(?:蔷薇|薔薇|月季|玫瑰|植物|花卉)(?:属|屬|品种|品種|科|类|類|栽培种|栽培種)?$"""),
    "poster" to Regex("""^(?:电影海报|電影海報|海报|海報)$"""),
    "film" to Regex("""^(?:电影|電影|影片)$"""),
    "book" to Regex("""^(?:图书|圖書|书封|書封|书籍|書籍|图书封面|書籍封面|封面)$"""),
    "landmark" to Regex("""^(?:地标|地標|建筑|建築|地标建筑|地標建築)$"""),
    "animal" to Regex("""^(?:动物|動物)$"""),
    "person" to Regex("""^(?:人物|肖像)$"""),
    "product" to Regex("""^(?:产品|產品|商品)$"""),
    "scene" to Regex("""^(?:风景|風景|场景|場景)$"""),
    "photo" to Regex("""^(?:照片|摄影|攝影)$"""),
)

private val englishQualifierTokens = mapOf(
    "landmark" to "landmark", "building" to "landmark", "architecture" to "landmark",
    "monument" to "landmark", "tower" to "landmark",
    "film" to "film", "movie" to "film",
    "book" to "book",
    "poster" to "poster",
    "plant" to "plant", "rose" to "plant", "flora" to "plant",
    "animal" to "animal", "wildlife" to "animal",
    "person" to "person", "portrait" to "person",
    "product" to "product", "brand" to "product",
    "photo" to "photo", "photograph" to "photo",
    "scene" to "scene", "landscape" to "scene",
)

private fun chineseQualifierKind(token: String): String? =
    chineseQualifierRules.firstOrNull { (_, regex) -> regex.matches(token) }?.first

private fun englishQualifierKind(token: String): String? {
    // Only lowercase English tokens are treated as legacy qualifiers ("The Book" keeps its title).
    if (token.any { it in 'A'..'Z' } || token.none { it in 'a'..'z' }) return null
    return englishQualifierTokens[token]
}

private fun inferKindFromText(text: String): String? {
    if (text.isBlank()) return null
    return when {
        Regex("""蔷薇|薔薇|月季|玫瑰|植物|花卉|(?i)\b(?:plant|cultivar|rose|botanical)\b""").containsMatchIn(text) -> "plant"
        Regex("""电影海报|電影海報|海报|海報|(?i)\b(?:film|movie)\s+poster\b""").containsMatchIn(text) -> "poster"
        Regex("""电影|電影|影片|(?i)\bfilm\b|\bmovie\b""").containsMatchIn(text) -> "film"
        Regex("""图书|圖書|书封|書封|书籍|書籍|图书封面|書籍封面|封面|(?i)\bbook\s+cover\b|\bbook\b""").containsMatchIn(text) -> "book"
        Regex("""地标|地標|建筑|建築|(?i)\blandmark\b|\bbuilding\b|\barchitecture\b""").containsMatchIn(text) -> "landmark"
        Regex("""动物|動物|(?i)\banimal\b|\bwildlife\b""").containsMatchIn(text) -> "animal"
        Regex("""人物|肖像|(?i)\bperson\b|\bportrait\b""").containsMatchIn(text) -> "person"
        Regex("""产品|產品|商品|(?i)\bproduct\b|\bbrand\b""").containsMatchIn(text) -> "product"
        Regex("""风景|風景|场景|場景|(?i)\bscene\b|\blandscape\b""").containsMatchIn(text) -> "scene"
        Regex("""照片|摄影|攝影|(?i)\bphoto\b|\bphotograph\b""").containsMatchIn(text) -> "photo"
        else -> null
    }
}

/**
 * Legacy queries append qualifiers to the exact title after a space. Never blindly treat the
 * first whitespace token as the title: Chinese titles can be multi-word ("纽约 时代广场 地标")
 * and Latin titles can be followed by a Chinese qualifier ("Eiffel Tower 地标").
 * Only tokens that are actually known qualifier words are stripped from the title.
 */
private fun splitLegacyTitle(tokens: List<String>, inferredKind: String): Pair<List<String>, List<String>> {
    if (tokens.size <= 1) return tokens to emptyList()
    if (tokens.none { it.hasCjk() }) {
        if (inferredKind in setOf("film", "poster")) {
            val year = tokens.drop(1).lastOrNull { Regex("""^(?:18|19|20)\d{2}$""").matches(it) }
            if (year != null) return (tokens - year) to listOf(year)
        }
        return tokens to emptyList()
    }
    val first = tokens.first()
    val rest = tokens.drop(1)
    // A short CJK prefix such as 纽约/北京 belongs to the multi-word title itself.
    if (first.hasCjk() && first.count { it.isCjk() } <= 2 && rest.all { it.hasCjk() }) {
        return tokens to emptyList()
    }
    val strongCue = rest.any { token ->
        token.any { it.isDigit() } ||
            token.contains('·') || token.contains('/') || token.contains('(') || token.contains('（') ||
            Regex("""属|屬|科|种|種|品种|品種""").containsMatchIn(token) ||
            (!token.hasCjk() && token.any { it.isLetter() })
    }
    val weakCue = rest.size == 1 && rest[0].hasCjk() && rest[0].count { it.isCjk() } <= 2
    return if (strongCue || weakCue) listOf(first) to rest else tokens to emptyList()
}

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

    fun qualified(): MediaQuery {
        if (canonical.isNotBlank() || entity.isNotBlank()) return this
        val tokens = query.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val tokenKinds = arrayOfNulls<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val lower = tokens[i].lowercase()
            val next = tokens.getOrNull(i + 1)?.lowercase()
            if (lower == "book" && next == "cover" && i + 1 == tokens.lastIndex) {
                tokenKinds[i] = "book"; tokenKinds[i + 1] = "book"; i += 2; continue
            }
            if ((lower == "film" || lower == "movie") && next == "poster" && i + 1 == tokens.lastIndex) {
                tokenKinds[i] = "poster"; tokenKinds[i + 1] = "poster"; i += 2; continue
            }
            tokenKinds[i] = chineseQualifierKind(tokens[i]) ?:
                if (i == tokens.lastIndex) englishQualifierKind(tokens[i]) else null
            i++
        }
        val matchedKinds = tokenKinds.filterNotNull().distinct()
        val suffixTokens = tokens.filterIndexed { idx, _ -> tokenKinds[idx] != null }
        val titleTokens = tokens.filterIndexed { idx, _ -> tokenKinds[idx] == null }
        val contextKind = inferKindFromText(context)
        if (suffixTokens.isEmpty()) {
            if (contextKind == null) return this
            if (kind != "auto" && kind != contextKind) return this
            return copy(kind = contextKind)
        }
        if (titleTokens.isEmpty()) return this
        val inferred = qualifierPriority.firstOrNull { it in matchedKinds } ?: contextKind ?: return this
        if (kind != "auto" && kind != inferred) return this
        val (title, extraContext) = splitLegacyTitle(titleTokens, inferred)
        val suffix = (extraContext + suffixTokens).joinToString(" ").trim()
        val hints = listOf(context.trim(), suffix).filter { it.isNotEmpty() }.joinToString(" ").trim()
        return copy(
            kind = inferred,
            canonical = title.joinToString(" ").trim(),
            context = hints,
        )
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

private fun safeImageUrl(value: String?, requireHttps: Boolean): String? {
    val url = value?.trim()?.takeIf { it.length <= 4096 }?.toHttpUrlOrNull() ?: return null
    if (requireHttps && !url.isHttps) return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.host.trimEnd('.').let { it.equals("localhost", true) || it.endsWith(".localhost", true) } ||
        hostIsBlockedLiteral(url.host)
    ) return null
    return url.toString()
}

/** Strict URL policy for tool-discovered public media: HTTPS only, no private/literal targets. */
internal fun publicImageUrl(value: String?): String? = safeImageUrl(value, requireHttps = true)

/**
 * Direct display URLs may use HTTP legacy content, but still reject userinfo, localhost and
 * private IP literals. Network fetches additionally pass through the egress-guarded client.
 */
internal fun directImageUrl(value: String?): String? = safeImageUrl(value, requireHttps = false)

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
    val normalized = description.trim().lowercase()
    if (normalized.contains("disambiguation", true)) return false
    if (kind in setOf("auto", "photo", "scene", "book") || kind !in mediaKinds) return true
    // Reject paintings, replicas and other works when looking for a concrete entity. Person
    // descriptions legitimately mention film/novel occupations, so skip this exclusion for people.
    if (kind != "person" && kind != "film" && kind != "poster") {
        val work = Regex("""\b(?:painting|drawing|illustration|book|novel|film|movie|song|album|essay|replica|sculpture|artwork)\b""")
        val filmCamera = kind == "product" && Regex("""\bfilm camera\b""").containsMatchIn(normalized)
        if (!filmCamera && work.containsMatchIn(normalized)) return false
    }
    val pattern = when (kind) {
        "plant" -> """\b(?:plant|cultivar|cultivated|rose|rosa|botanical|species|genus|flowering|shrub|tree|herb|flora|taxon)\b"""
        "animal" -> """\b(?:species|genus|taxon|breed|animal|bird|fish|mammal|reptile|insect|amphibian|creature|wildlife|invertebrate|mollusc|arachnid)\b"""
        "landmark" -> """\b(?:tower|landmark|monument|building|palace|temple|bridge|museum|mountain|park|castle|structure|cathedral|church|basilica|chapel|mosque|synagogue|stadium|arena|waterfall|island|lighthouse|monastery|abbey|fort|fortress|ruins|arch|gate|square|plaza|statue|memorial|mausoleum|tomb|pyramid|theatre|theater|opera|library|hall|site|skyscraper|pagoda|shrine|observatory|dam|canal|harbou?r|beach|lake|river|volcano|cave|glacier|desert|valley|peninsula|tourist attraction|world heritage|historic|resort|garden|zoo|aquarium|tower block)\b"""
        "film", "poster" -> """\b(?:film|movie|motion picture|documentary|animated|animation|short subject|feature film|television film|series)\b"""
        "product" -> """\b(?:product|brand|company|corporation|manufacturer|enterprise|business|smartphone|computer|tablet|laptop|device|gadget|model|camera|vehicle|car|automobile|aircraft|airplane|ship|boat|software|application|app|technology|electronics|fashion brand|watch|beverage|food brand|locomotive|train|motorcycle|bicycle|robot|game console|operating system|console|instrument|furniture|clothing)\b"""
        "person" -> """\b(?:actor|actress|artist|writer|author|singer|musician|player|athlete|politician|president|emperor|empress|king|queen|monarch|leader|general|military|scientist|physicist|chemist|biologist|mathematician|engineer|director|producer|composer|poet|novelist|painter|sculptor|philosopher|historian|economist|businessperson|entrepreneur|founder|explorer|astronaut|model|person|human|statesperson|diplomat|judge|lawyer|architect|photographer|dancer|chef|presenter|noble|duke|duchess|prince|princess|revolutionary|officer|commander|ruler)\b"""
        else -> return true
    }
    if (!Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(normalized)) return false
    if (kind == "person" && Regex("""\b(?:fictional|character in|character from|mythological)\b""").containsMatchIn(normalized)) {
        return false
    }
    return true
}

private fun normalizeEntityText(value: String): String = value
    .lowercase()
    .replace(Regex("""[’`´]"""), "'")
    .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
    .trim()

private fun stripParentheticals(value: String): String =
    value.replace(Regex("""\s*\([^)]*\)"""), " ").replace(Regex("""\s+"""), " ").trim()

private fun entityNameMatchesExact(row: JsonObject, subject: String): Boolean {
    val target = normalizeEntityText(subject)
    if (target.isEmpty()) return false
    val candidates = listOf(
        row.child("match").string("text"),
        row.string("label"),
        row.child("display").string("label"),
    ).filter { it.isNotBlank() }
    return candidates.any { raw ->
        val normalized = normalizeEntityText(raw)
        normalized == target || stripParentheticals(normalized) == target
    }
}

private fun entityNameMatchesFuzzy(row: JsonObject, subject: String): Boolean {
    val targetNormalized = normalizeEntityText(subject)
    val targetTokens = targetNormalized.split(' ').filter { it.isNotEmpty() }
    if (targetTokens.isEmpty()) return false
    val names = listOf(
        row.child("match").string("text"),
        row.string("label"),
        row.child("display").string("label"),
    ).filter { it.isNotBlank() }
    return names.any { raw ->
        val normalized = normalizeEntityText(raw)
        if (normalized == targetNormalized) return@any true
        val tokens = normalized.split(' ').filter { it.isNotEmpty() }
        when {
            tokens.size >= 2 && tokens.all { it in targetTokens } -> true
            tokens.size == 1 && tokens[0].hasCjk() && tokens[0].length >= 2 && normalized in targetNormalized -> true
            else -> false
        }
    }
}

private val contextGlossary = mapOf(
    "法国" to listOf("france", "french"), "巴黎" to listOf("paris"),
    "英国" to listOf("united kingdom", "british", "england", "english"), "伦敦" to listOf("london"),
    "美国" to listOf("united states", "american", "usa"), "纽约" to listOf("new york"),
    "中国" to listOf("china", "chinese"), "北京" to listOf("beijing"),
    "日本" to listOf("japan", "japanese"), "东京" to listOf("tokyo"),
    "德国" to listOf("germany", "german"), "意大利" to listOf("italy", "italian"),
    "西班牙" to listOf("spain", "spanish"), "俄罗斯" to listOf("russia", "russian"),
    "月季" to listOf("rose", "rosa", "cultivar"), "玫瑰" to listOf("rose", "rosa"),
    "蔷薇" to listOf("rose", "rosa"), "植物" to listOf("plant", "botanical"),
    "建筑" to listOf("building", "landmark", "architecture", "tower"),
    "地标" to listOf("landmark", "monument", "tower"),
    "电影" to listOf("film", "movie"), "图书" to listOf("book", "novel"),
)

private fun contextTermGroups(raw: String): List<List<String>> {
    val tokens = raw.lowercase()
        .split(Regex("""[^\p{L}\p{N}]+"""))
        .filter { it.length >= 2 }
    return tokens.map { term ->
        val aliases = linkedSetOf(term)
        contextGlossary.forEach { (key, english) ->
            if (term.contains(key)) aliases.addAll(english)
        }
        if (Regex("""^(?:18|19|20)\d{2}年$""").matches(term)) aliases.add(term.removeSuffix("年"))
        aliases.toList()
    }
}

internal fun matchWikidata(rows: List<JsonObject>, subject: String, q: MediaQuery): String? {
    fun eligible(row: JsonObject, fuzzy: Boolean): Boolean {
        val description = row.string("description")
        val nameOk = if (fuzzy) entityNameMatchesFuzzy(row, subject) else entityNameMatchesExact(row, subject)
        return nameOk &&
            matchesEntity(q.kind, description) &&
            q.year?.let { description.contains(it) } != false
    }
    val exact = rows.filter { eligible(it, fuzzy = false) }
    val candidates = exact.ifEmpty { rows.filter { eligible(it, fuzzy = true) } }
    if (candidates.isEmpty()) return null
    val termGroups = contextTermGroups(q.context)
    if (termGroups.isEmpty()) return candidates.first().string("id").takeIf { it.isNotBlank() }
    fun score(row: JsonObject): Int {
        val haystack = listOf(
            row.string("description"),
            row.string("label"),
            row.child("match").string("text"),
        ).joinToString(" ").lowercase()
        return termGroups.count { aliases -> aliases.any { haystack.contains(it) } }
    }
    val scored = candidates.map { it to score(it) }
    val bestScore = scored.maxOf { it.second }
    val top = scored.filter { it.second == bestScore }.map { it.first }
    if (top.size != 1) return null
    return top.first().string("id").takeIf { it.isNotBlank() }
}
