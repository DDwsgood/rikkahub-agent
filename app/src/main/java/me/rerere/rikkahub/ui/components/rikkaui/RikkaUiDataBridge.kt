package me.rerere.rikkahub.ui.components.rikkaui

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.LinkedHashMap

/**
 * Pure-Kotlin data bridge for declarative `rikka-ui` v2:
 * - Zero-token `<query artifact="..." format="json|csv" into="..." />` parser
 * - `<state persist="scope_key" />` JSON codec with 64 KB single-key quota
 * - In-memory LRU state cache for LazyColumn recycling & branch isolation
 * - RFC-4180 CSV exporter for `<DataTable exportable>` and `exportCard("csv")`
 * - Pure validation model for Android system `intent(kind, payload)` actions
 *
 * Zero Android framework dependencies so all codecs and validators run directly in JVM unit tests.
 */
@Serializable
internal data class PinnedRikkaWidget(
    val id: String,
    val title: String,
    val icon: String = "sparkles",
    val source: String,
    val persistKey: String? = null,
    val pinnedAtMs: Long = 0L,
    val surfaceKey: String? = null,
    val conversationId: String? = null,
    val media: Map<String, me.rerere.rikkahub.ui.components.richtext.MediaCandidate> = emptyMap(),
)

internal sealed interface RikkaUiIntentSpec {
    data class Timer(val seconds: Int, val title: String) : RikkaUiIntentSpec
    data class Calendar(
        val title: String,
        val startMs: Long?,
        val endMs: Long?,
        val location: String?,
        val description: String?,
        val allDay: Boolean,
    ) : RikkaUiIntentSpec
    data class MapQuery(
        val query: String,
        val lat: Double?,
        val lng: Double?,
        val label: String?,
    ) : RikkaUiIntentSpec
    data class Share(val text: String, val title: String?) : RikkaUiIntentSpec

    companion object {
        fun parse(kindRaw: String?, payload: Map<*, *>?): RikkaUiIntentSpec? {
            val kind = kindRaw?.trim()?.lowercase().orEmpty()
            val map = payload ?: emptyMap<Any?, Any?>()
            return when (kind) {
                "timer", "countdown" -> {
                    val sec = RikkaUiExpr.toDouble(map["seconds"] ?: map["duration"] ?: map["sec"])
                    if (!sec.isFinite() || sec <= 0.0) return null
                    val clamped = sec.toInt().coerceIn(1, 86_400)
                    val title = map["title"]?.toString()?.trim()?.take(120)
                        ?: map["label"]?.toString()?.trim()?.take(120)
                        ?: ""
                    Timer(seconds = clamped, title = title)
                }
                "calendar", "event" -> {
                    val title = map["title"]?.toString()?.trim()?.take(160).orEmpty()
                    if (title.isEmpty()) return null
                    val startMs = (map["startMs"] ?: map["beginMs"] ?: map["start"])?.let {
                        val d = RikkaUiExpr.toDouble(it)
                        if (d.isFinite() && d > 0.0) d.toLong() else null
                    }
                    val endMs = (map["endMs"] ?: map["end"])?.let {
                        val d = RikkaUiExpr.toDouble(it)
                        if (d.isFinite() && d > 0.0) d.toLong() else null
                    }
                    val location = map["location"]?.toString()?.trim()?.take(200)?.takeIf { it.isNotEmpty() }
                    val description = map["description"]?.toString()?.trim()?.take(1000)?.takeIf { it.isNotEmpty() }
                    val allDay = RikkaUiExpr.isTruthy(map["allDay"])
                    Calendar(title, startMs, endMs, location, description, allDay)
                }
                "map", "maps", "location" -> {
                    val query = (map["query"] ?: map["address"] ?: map["q"] ?: map["name"])?.toString()?.trim()?.take(240).orEmpty()
                    val lat = map["lat"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() && it in -90.0..90.0 }
                    val lng = (map["lng"] ?: map["lon"])?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() && it in -180.0..180.0 }
                    val label = map["label"]?.toString()?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
                    if (query.isEmpty() && (lat == null || lng == null)) return null
                    MapQuery(query = query, lat = lat, lng = lng, label = label)
                }
                "share" -> {
                    val text = (map["text"] ?: map["content"] ?: map["body"])?.toString()?.trim().orEmpty()
                    if (text.isEmpty()) return null
                    val title = map["title"]?.toString()?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
                    Share(text = text, title = title)
                }
                else -> null
            }
        }
    }
}

internal object RikkaUiDataBridge {
    const val MAX_PERSIST_BYTES = 64 * 1024
    private const val MAX_QUERY_BYTES = 512 * 1024
    private const val MAX_QUERY_ROWS = 2_000
    private val NUMERIC_CELL_REGEX = Regex("""^-?(?:0|[1-9]\d*)(?:\.\d+)?$""")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun sanitizePersistKey(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return trimmed.takeIf { it.length <= 256 && it.none(Char::isISOControl) }
    }

    // Length-prefix the namespace to make arbitrary Unicode keys unambiguous. Only the
    // digest is used in a filename; model-provided strings never become path components.
    fun storageKey(namespace: String, key: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest("${namespace.length}:$namespace$key".toByteArray(Charsets.UTF_8)).toHexString()

    // Group opaque filenames by owner so deletion doesn't need to re-evaluate model output.
    fun storagePrefix(conversation: String, message: String? = null): String =
        "kv_${storageKey("conversation", conversation)}_" +
            (message?.let { "${storageKey("message", it)}_" } ?: "")

    fun storageFileName(namespace: String, key: String): String {
        val conversation = namespace.substringBefore(':')
        val owner = namespace.substringAfter(':').substringBefore('_')
        return storagePrefix(conversation, owner) + storageKey(namespace, key) + ".json"
    }

    /** Keep only a complete, independently addressable card and its document declarations. */
    fun pinSource(source: String, doc: RikkaDoc, card: RikkaNode.ElementNode): String? {
        val text = RikkaUiParser.prepare(source).text
        val nodes = doc.children.filterIsInstance<RikkaNode.ElementNode>()
        val target = nodes.singleOrNull { it.pos == card.pos && it.name == "card" } ?: return null
        if (!target.closed || target.endExclusive !in (target.pos + 1)..text.length) return null
        val declarations = setOf("state", "derive", "define", "timer", "query")
        return (nodes.filter { it.name in declarations && it.closed && it.endExclusive in (it.pos + 1)..text.length } + target)
            .joinToString("\n") { text.substring(it.pos, it.endExclusive) }
    }

    /** Encodes reactive state map to JSON, returning null if it exceeds the 64 KB quota. */
    fun encodeStateMap(values: Map<String, Any?>): String? {
        val obj = toJsonElement(values, depth = 0) as? JsonObject ?: return null
        val encoded = json.encodeToString(JsonObject.serializer(), obj)
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_PERSIST_BYTES) return null
        return encoded
    }

    /** Reject unsupported or oversized fields instead of silently truncating a form. */
    fun encodeReplyData(data: Any?): String? {
        if (data !is Map<*, *>) return null
        var budget = MAX_PERSIST_BYTES
        fun valid(value: Any?, depth: Int): Boolean {
            if (depth > 16 || --budget < 0) return false
            return when (value) {
                null, is Boolean -> true
                is Number -> value.toDouble().isFinite()
                is String -> {
                    budget -= value.length
                    budget >= 0
                }
                is List<*> -> value.size <= MAX_QUERY_ROWS && value.all { valid(it, depth + 1) }
                is Map<*, *> -> value.size <= 500 && value.all { (key, item) ->
                    key is String && valid(key, depth) && valid(item, depth + 1)
                }
                else -> false
            }
        }
        if (!valid(data, 0)) return null
        @Suppress("UNCHECKED_CAST")
        return encodeStateMap(data as Map<String, Any?>)
    }

    fun decodeStateMap(raw: String?): Map<String, Any?>? {
        if (raw.isNullOrBlank()) return null
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_PERSIST_BYTES * 2) return null
        val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
        @Suppress("UNCHECKED_CAST")
        return fromJsonElement(parsed, depth = 0) as? Map<String, Any?>
    }

    /**
     * Parses a Worker artifact payload (JSON, CSV, TSV, or plain text) into `RikkaUiExpr`-native values
     * (`List<Any?>`, `Map<String, Any?>`, `Double`, `Boolean`, `String`) for `<query artifact="..." />`.
     */
    fun parseArtifactPayload(raw: String?, format: String? = null, hint: String? = null): Any? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList<Any?>()
        val bounded = if (text.length > MAX_QUERY_BYTES) text.substring(0, MAX_QUERY_BYTES) else text
        val fmt = resolveFormat(bounded, format, hint)
        return when (fmt) {
            "json" -> runCatching {
                fromJsonElement(json.parseToJsonElement(bounded), depth = 0)
            }.getOrNull() ?: emptyList<Any?>()
            "csv" -> parseDelimited(bounded, ',')
            "tsv" -> parseDelimited(bounded, '\t')
            else -> bounded
        }
    }

    private fun resolveFormat(content: String, explicit: String?, hint: String?): String {
        val exp = explicit?.trim()?.lowercase().orEmpty()
        if (exp in setOf("json", "csv", "tsv", "text")) return exp
        val h = hint?.trim()?.lowercase().orEmpty()
        when {
            h.contains("json") || h.endsWith(".json") -> return "json"
            h.contains("tsv") || h.endsWith(".tsv") -> return "tsv"
            h.contains("csv") || h.endsWith(".csv") -> return "csv"
        }
        val first = content.firstOrNull()
        if (first == '{' || first == '[') return "json"
        val firstLine = content.lineSequence().firstOrNull().orEmpty()
        if (firstLine.contains('\t')) return "tsv"
        if (firstLine.contains(',')) return "csv"
        return "text"
    }

    internal fun parseDelimited(content: String, delimiter: Char): List<Map<String, Any?>> {
        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        val clean = content.removePrefix("\uFEFF")
        val n = clean.length
        while (i < n) {
            val ch = clean[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < n && clean[i + 1] == '"') {
                        cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> if (cell.isEmpty()) inQuotes = true else cell.append(ch)
                    delimiter -> {
                        currentRow.add(cell.toString())
                        cell.clear()
                    }
                    '\r' -> {
                        if (i + 1 < n && clean[i + 1] == '\n') i++
                        currentRow.add(cell.toString())
                        cell.clear()
                        if (currentRow.any { it.isNotBlank() }) rows.add(currentRow.toList())
                        currentRow.clear()
                        if (rows.size >= MAX_QUERY_ROWS + 1) break
                    }
                    '\n' -> {
                        currentRow.add(cell.toString())
                        cell.clear()
                        if (currentRow.any { it.isNotBlank() }) rows.add(currentRow.toList())
                        currentRow.clear()
                        if (rows.size >= MAX_QUERY_ROWS + 1) break
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(cell.toString())
            if (currentRow.any { it.isNotBlank() }) rows.add(currentRow.toList())
        }
        if (rows.size < 2) return emptyList()
        val headers = rows.first().mapIndexed { idx, h ->
            h.trim().ifEmpty { "col_${idx + 1}" }
        }
        return rows.drop(1).take(MAX_QUERY_ROWS).map { values ->
            val map = LinkedHashMap<String, Any?>(headers.size)
            headers.forEachIndexed { idx, h ->
                val rawVal = values.getOrNull(idx)?.trim().orEmpty()
                map[h] = coerceDelimitedCell(rawVal)
            }
            map
        }
    }

    private fun coerceDelimitedCell(raw: String): Any {
        if (raw.equals("true", ignoreCase = true)) return true
        if (raw.equals("false", ignoreCase = true)) return false
        if (NUMERIC_CELL_REGEX.matches(raw)) {
            val d = raw.toDoubleOrNull()
            if (d != null && d.isFinite()) return d
        }
        return raw
    }

    /** Formats tabular data as UTF-8 BOM RFC-4180 CSV so spreadsheets open CJK cleanly. */
    fun toCsv(rows: List<Map<*, *>>, columns: List<Pair<String, String>>? = null): String {
        val cols = columns?.takeIf { it.isNotEmpty() }
            ?: rows.firstOrNull()?.keys?.map { it.toString() to it.toString() }.orEmpty()
        if (cols.isEmpty()) return ""
        fun escapeCsv(raw: String): String {
            val needsQuote = raw.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
            return if (!needsQuote) raw else "\"${raw.replace("\"", "\"\"")}\""
        }
        return buildString {
            append('\uFEFF')
            appendLine(cols.joinToString(",") { escapeCsv(it.second) })
            for (row in rows) {
                appendLine(
                    cols.joinToString(",") { (key, _) ->
                        val cell = RikkaUiExpr.displayValue(row[key]) ?: row[key]?.toString().orEmpty()
                        escapeCsv(cell)
                    }
                )
            }
        }
    }

    private fun toJsonElement(value: Any?, depth: Int): JsonElement {
        if (depth > 16 || value == null) return JsonNull
        return when (value) {
            is Boolean -> JsonPrimitive(value)
            is Number -> {
                val d = value.toDouble()
                if (d.isFinite()) JsonPrimitive(d) else JsonNull
            }
            is String -> JsonPrimitive(value)
            is List<*> -> JsonArray(value.take(MAX_QUERY_ROWS).map { toJsonElement(it, depth + 1) })
            is Map<*, *> -> JsonObject(
                buildMap {
                    value.entries.take(500).forEach { (k, v) ->
                        if (k != null) put(k.toString(), toJsonElement(v, depth + 1))
                    }
                }
            )
            else -> JsonPrimitive(value.toString())
        }
    }

    private fun fromJsonElement(el: JsonElement, depth: Int): Any? {
        if (depth > 16) return null
        return when (el) {
            is JsonNull -> null
            is JsonPrimitive -> when {
                el.isString -> el.content
                el.booleanOrNull != null -> el.booleanOrNull
                el.doubleOrNull != null -> el.doubleOrNull
                else -> el.content
            }
            is JsonArray -> el.take(MAX_QUERY_ROWS).map { fromJsonElement(it, depth + 1) }
            is JsonObject -> LinkedHashMap<String, Any?>(el.size).apply {
                el.entries.take(500).forEach { (k, v) ->
                    put(k, fromJsonElement(v, depth + 1))
                }
            }
        }
    }
}

/**
 * Process-scoped LRU state cache keyed by surface/message branch ID so scrolling a chat
 * LazyColumn never loses user slider/toggle/checklist state while branch switching isolates state.
 */
internal object RikkaUiMemoryCache {
    private const val MAX_ENTRIES = 128
    private val map = object : LinkedHashMap<String, Map<String, Any?>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, Any?>>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun get(key: String): Map<String, Any?>? = map[key]?.toMap()

    @Synchronized
    fun put(key: String, snapshot: Map<String, Any?>) {
        if (key.isBlank() || key == "anon") return
        map[key] = snapshot.toMap()
    }

    @Synchronized
    fun clear() {
        map.clear()
    }

    @Synchronized
    fun removeOwner(conversation: String, message: String?) {
        val prefix = "$conversation:" + (message?.let { "${it}_" } ?: "")
        map.keys.removeAll { it.startsWith(prefix) }
    }
}
