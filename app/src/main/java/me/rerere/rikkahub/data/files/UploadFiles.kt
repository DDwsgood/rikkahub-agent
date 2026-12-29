package me.rerere.rikkahub.data.files

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.workspace.WorkspaceSafeFiles
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.uuid.Uuid

internal const val WEB_FILE_OWNERSHIP_PREFS = "web_file_ownership"
internal const val WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY = "web_file_ownership.json"
internal const val WEB_FILE_OWNERSHIP_FORMAT_VERSION = 1
private const val MAX_UPLOAD_PATH_LENGTH = 512

/** Canonicalizes Web upload paths, returning null instead of throwing. */
internal fun normalizeUploadPathOrNull(path: String): String? {
    if (
        path.isEmpty() ||
        path.length > MAX_UPLOAD_PATH_LENGTH ||
        !path.startsWith("upload/") ||
        path.contains('%') ||
        path.contains('\\') ||
        path.any { it.isISOControl() } ||
        path != path.trim()
    ) {
        return null
    }
    val leaf = path.removePrefix("upload/")
    if (
        leaf.isEmpty() ||
        leaf == "." ||
        leaf == ".." ||
        leaf != leaf.trim() ||
        leaf.any { it == '/' || it == '\\' || it.isISOControl() } ||
        leaf.contains('%')
    ) {
        return null
    }
    return "upload/$leaf"
}

/**
 * Explicit ownership of files uploaded through the Web API.
 *
 * Ownership lives in app-private SharedPreferences and is exported/restored with the in-app
 * backup (and included explicitly in Android Auto Backup/Data Extraction rules). Deletions
 * and restore-time pruning keep it in sync with the upload directory.
 */
interface WebFileOwnershipStore {
    suspend fun ownerOf(relativePath: String): Uuid?
    suspend fun claim(relativePath: String, assistantId: Uuid)
    suspend fun release(relativePath: String)
    suspend fun snapshot(): Map<String, Uuid> = emptyMap()
    suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) = Unit
    suspend fun pruneMissing(filesDir: File) = Unit
}

/**
 * Serializes every read/modify/write across all store instances in the process so restore,
 * prune, claim, release and exact rollback snapshots cannot interleave and lose updates or
 * resurrect released entries.
 */
private val webFileOwnershipMutex = Mutex()

internal class SharedPrefsWebFileOwnershipStore(context: Context) : WebFileOwnershipStore {
    private val prefs: SharedPreferences =
        (context.applicationContext ?: context)
            .getSharedPreferences(WEB_FILE_OWNERSHIP_PREFS, Context.MODE_PRIVATE)

    override suspend fun ownerOf(relativePath: String): Uuid? = withContext(Dispatchers.IO) {
        webFileOwnershipMutex.withLock {
            val raw = runCatching { prefs.getString(relativePath, null) }.getOrNull()
                ?: return@withLock null
            runCatching { Uuid.parse(raw) }.getOrNull()
        }
    }

    override suspend fun claim(relativePath: String, assistantId: Uuid) {
        withContext(Dispatchers.IO) {
            webFileOwnershipMutex.withLock {
                val previous = runCatching { prefs.getString(relativePath, null) }.getOrNull()
                val committed = runCatching {
                    prefs.edit().putString(relativePath, assistantId.toString()).commit()
                }.getOrDefault(false)
                if (!committed) {
                    // Android applies commit() changes to the in-memory map before reporting disk
                    // failure; restore the old value so a failed claim cannot leave a phantom owner.
                    restoreSingleValue(relativePath, previous)
                    throw IllegalStateException("Failed to persist Web file ownership for $relativePath")
                }
            }
        }
    }

    override suspend fun release(relativePath: String) {
        withContext(Dispatchers.IO) {
            webFileOwnershipMutex.withLock {
                val previous = runCatching { prefs.getString(relativePath, null) }.getOrNull()
                    ?: return@withLock
                val committed = runCatching {
                    prefs.edit().remove(relativePath).commit()
                }.getOrDefault(false)
                if (!committed) {
                    restoreSingleValue(relativePath, previous)
                    throw IllegalStateException("Failed to release Web file ownership for $relativePath")
                }
            }
        }
    }

    override suspend fun snapshot(): Map<String, Uuid> = withContext(Dispatchers.IO) {
        webFileOwnershipMutex.withLock {
            snapshotLocked()
        }
    }

    override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) {
        withContext(Dispatchers.IO) {
            webFileOwnershipMutex.withLock {
                val rawAll = runCatching { prefs.all }.getOrNull().orEmpty()
                val current = parseOwners(rawAll)
                val merged = LinkedHashMap<String, Uuid>()
                for ((path, owner) in current) {
                    if (isExistingUploadFile(filesDir, path)) merged[path] = owner
                }
                for ((rawPath, owner) in entries) {
                    val canonical = normalizeUploadPathOrNull(rawPath) ?: continue
                    if (isExistingUploadFile(filesDir, canonical)) merged[canonical] = owner
                }
                if (hasInvalidEntries(rawAll) || merged != current) {
                    replaceAllLocked(merged)
                }
            }
        }
    }

    override suspend fun pruneMissing(filesDir: File) {
        withContext(Dispatchers.IO) {
            webFileOwnershipMutex.withLock {
                val rawAll = runCatching { prefs.all }.getOrNull().orEmpty()
                val current = parseOwners(rawAll)
                val kept = current.filterKeys { isExistingUploadFile(filesDir, it) }
                if (hasInvalidEntries(rawAll) || kept != current) {
                    replaceAllLocked(kept)
                }
            }
        }
    }

    /** Exact replacement used when rolling back a failed restore; never resurrects old keys. */
    internal suspend fun replaceAllExact(entries: Map<String, Uuid>) {
        val sanitized = buildMap {
            for ((rawPath, owner) in entries) {
                normalizeUploadPathOrNull(rawPath)?.let { put(it, owner) }
            }
        }
        withContext(Dispatchers.IO) {
            webFileOwnershipMutex.withLock {
                replaceAllLocked(sanitized)
            }
        }
    }

    private fun snapshotLocked(): Map<String, Uuid> =
        parseOwners(runCatching { prefs.all }.getOrNull().orEmpty())

    private fun parseOwners(all: Map<String, *>): Map<String, Uuid> = buildMap {
        for ((rawPath, rawOwner) in all) {
            val canonical = normalizeUploadPathOrNull(rawPath) ?: continue
            val ownerText = rawOwner as? String ?: continue
            val owner = runCatching { Uuid.parse(ownerText) }.getOrNull() ?: continue
            put(canonical, owner)
        }
    }

    private fun hasInvalidEntries(all: Map<String, *>): Boolean =
        all.any { (rawPath, rawOwner) ->
            normalizeUploadPathOrNull(rawPath) != rawPath ||
                rawOwner !is String ||
                runCatching { Uuid.parse(rawOwner) }.getOrNull() == null
        }

    private fun restoreSingleValue(key: String, previous: String?) {
        runCatching {
            val editor = prefs.edit()
            if (previous == null) editor.remove(key) else editor.putString(key, previous)
            editor.commit()
        }
    }

    private fun replaceAllLocked(owners: Map<String, Uuid>) {
        val previous = runCatching { prefs.all }.getOrNull().orEmpty()
        val needsChange = previous.keys.any { it !in owners } ||
            owners.any { (path, owner) -> previous[path] != owner.toString() }
        if (!needsChange) return
        val committed = runCatching {
            val editor = prefs.edit()
            // Remove stale/malformed keys while keeping unchanged entries untouched so the
            // whole update is one atomic Editor transaction (no clear + full rewrite).
            for (rawKey in previous.keys) {
                if (rawKey !in owners) {
                    editor.remove(rawKey)
                }
            }
            owners.entries.sortedBy { it.key }.forEach { (path, owner) ->
                val ownerText = owner.toString()
                if (previous[path] != ownerText) {
                    editor.putString(path, ownerText)
                }
            }
            editor.commit()
        }.getOrDefault(false)
        if (!committed) {
            runCatching {
                val restore = prefs.edit().clear()
                for ((key, value) in previous) {
                    when (value) {
                        is String -> restore.putString(key, value)
                        is Int -> restore.putInt(key, value)
                        is Long -> restore.putLong(key, value)
                        is Float -> restore.putFloat(key, value)
                        is Boolean -> restore.putBoolean(key, value)
                        is Set<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            (value as? Set<String>)?.let { restore.putStringSet(key, it.toMutableSet()) }
                        }
                    }
                }
                restore.commit()
            }
            throw IllegalStateException("Failed to persist Web file ownership")
        }
    }
}

/**
 * Restores the ownership map to the exact pre-restore snapshot. The production store replaces
 * the map in one locked Editor transaction; other implementations release entries added after
 * the snapshot and then merge the snapshot owners back on top.
 */
internal suspend fun WebFileOwnershipStore.restoreExactSnapshot(
    entries: Map<String, Uuid>,
    filesDir: File,
) {
    if (this is SharedPrefsWebFileOwnershipStore) {
        replaceAllExact(entries)
        return
    }
    val target = buildMap {
        for ((rawPath, owner) in entries) {
            normalizeUploadPathOrNull(rawPath)?.let { put(it, owner) }
        }
    }
    val current = snapshot()
    for (path in current.keys) {
        if (path !in target) {
            release(path)
        }
    }
    restoreFromBackup(target, filesDir)
}

internal fun isExistingUploadFile(filesDir: File, relativePath: String): Boolean {
    val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
    return runCatching {
        WorkspaceSafeFiles.statEntryNoFollow(filesDir, canonical).isRegularFile
    }.getOrDefault(false)
}

internal object WebFileOwnershipCodec {
    fun encode(json: Json, owners: Map<String, Uuid>): String {
        val root = buildJsonObject {
            put("version", WEB_FILE_OWNERSHIP_FORMAT_VERSION)
            put("owners", buildJsonObject {
                owners.entries.sortedBy { it.key }.forEach { (rawPath, owner) ->
                    val canonical = normalizeUploadPathOrNull(rawPath)
                        ?: throw IllegalArgumentException("Invalid Web file ownership path: $rawPath")
                    put(canonical, owner.toString())
                }
            })
        }
        return json.encodeToString(JsonObject.serializer(), root)
    }

    fun decode(json: Json, text: String): Map<String, Uuid> {
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: throw IllegalArgumentException("Backup web_file_ownership.json is not a valid object")
        val version = (root["version"] as? JsonPrimitive)?.intOrNull
            ?: throw IllegalArgumentException("Backup web_file_ownership.json is missing version")
        require(version == WEB_FILE_OWNERSHIP_FORMAT_VERSION) {
            "Unsupported Web file ownership backup version: $version"
        }
        val owners = root["owners"] as? JsonObject
            ?: throw IllegalArgumentException("Backup web_file_ownership.json is missing owners")
        return buildMap {
            for ((rawPath, ownerElement) in owners) {
                val canonical = normalizeUploadPathOrNull(rawPath)
                    ?: throw IllegalArgumentException("Invalid Web file ownership path: $rawPath")
                val ownerText = (ownerElement as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.contentOrNull
                    ?: throw IllegalArgumentException("Invalid Web file ownership assistant id for $rawPath")
                val owner = runCatching { Uuid.parse(ownerText) }.getOrNull()
                    ?: throw IllegalArgumentException("Invalid Web file ownership assistant id for $rawPath")
                put(canonical, owner)
            }
        }
    }
}

internal data class UploadFileReferenceNeedles(
    val raw: String,
    val urlEncoded: String,
)

/**
 * Raw and Android-`Uri.fromFile`-compatible encoded forms of an upload relative path.
 * Android's path encoder preserves `/` and the unreserved URL characters (`! ' ( ) ~` etc.)
 * while encoding spaces, non-ASCII and other reserved characters as uppercase `%XX`.
 */
internal fun uploadFileReferenceNeedles(relativePath: String): UploadFileReferenceNeedles {
    val encoded = androidUriEncodePath(relativePath)
    return UploadFileReferenceNeedles(raw = relativePath, urlEncoded = encoded)
}

/**
 * Finds the canonical `upload/<leaf>` path represented by a full local filesystem path or
 * `file://` URI for this app's [filesDir]. Bare relative paths (`upload/x`), external URLs and
 * paths outside [filesDir]/upload are rejected. Percent decoding is RFC 3986-style (`+` stays
 * literal), not form-url-encoded.
 */
internal fun localUploadPathFromReference(raw: String, filesDir: File): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val pathPart = when {
        trimmed.startsWith("file://", ignoreCase = true) -> {
            val remainder = trimmed.substring("file://".length)
            // Android Uri.fromFile produces file:///absolute/path (empty authority).
            if (!remainder.startsWith("/")) return null
            remainder
        }
        trimmed.startsWith("/") -> trimmed
        else -> return null
    }
    if (pathPart.any { it == '\\' || it.isISOControl() }) return null
    val decoded = percentDecodeUtf8(pathPart) ?: return null
    if (decoded.any { it == '\\' || it.isISOControl() }) return null
    if (!decoded.startsWith("/")) return null
    val segments = decoded.split('/')
    if (segments.first() != "") return null
    if (segments.drop(1).any { it.isEmpty() || it == "." || it == ".." }) return null
    val normalizedPath = "/" + segments.drop(1).joinToString("/")
    for (root in filesDirRootCandidates(filesDir)) {
        val prefix = "$root/"
        if (normalizedPath.startsWith(prefix)) {
            val relative = normalizedPath.removePrefix(prefix)
            return normalizeUploadPathOrNull(relative)
        }
    }
    return null
}

internal fun urlReferencesUploadPath(url: String, relativePath: String, filesDir: File): Boolean {
    val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
    return localUploadPathFromReference(url, filesDir) == canonical
}

/**
 * True when [text] contains an exact, boundary-delimited local upload path or `file://` URI
 * for [relativePath] under [filesDir]. Bare relative `upload/<leaf>` text, external URLs,
 * suffix lookalikes (`upload/x.bak`) and paths outside this app's filesDir never match.
 */
internal fun textReferencesUploadPath(text: String, relativePath: String, filesDir: File): Boolean {
    val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
    if (text.isEmpty()) return false
    val candidates = uploadTextReferenceCandidates(canonical, filesDir)
    fun scan(value: String): Boolean = candidates.any { containsTokenWithBoundaries(value, it) }
    if (scan(text)) return true
    // Tool arguments/model JSON sometimes escape forward slashes as `\/`.
    if ("\\/" in text) {
        val normalized = text.replace("\\/", "/")
        if (normalized != text && scan(normalized)) return true
    }
    return false
}

internal fun jsonElementReferencesUploadPath(
    element: JsonElement,
    relativePath: String,
    filesDir: File,
    depth: Int = 0,
): Boolean {
    return when (element) {
        is JsonPrimitive -> {
            if (!element.isString) return false
            val content = element.content
            if (textReferencesUploadPath(content, relativePath, filesDir)) return true
            if (depth < 4 && (content.trimStart().startsWith("{") || content.trimStart().startsWith("["))) {
                val nested = runCatching { Json.parseToJsonElement(content) }.getOrNull()
                nested != null &&
                    nested !is JsonPrimitive &&
                    jsonElementReferencesUploadPath(nested, relativePath, filesDir, depth + 1)
            } else {
                false
            }
        }
        is JsonArray -> element.any { jsonElementReferencesUploadPath(it, relativePath, filesDir, depth) }
        is JsonObject -> element.values.any { jsonElementReferencesUploadPath(it, relativePath, filesDir, depth) }
        else -> false
    }
}

internal fun textOrJsonReferencesUploadPath(
    text: String,
    relativePath: String,
    filesDir: File,
): Boolean {
    val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
    val trimmed = text.trimStart()
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
        if (parsed != null && jsonElementReferencesUploadPath(parsed, canonical, filesDir)) return true
    }
    return textReferencesUploadPath(text, canonical, filesDir)
}

/**
 * Scans a serialized message-node `messages` JSON array. With [selectedIndex] != null only that
 * selected branch is inspected (visibility); null inspects every branch (delete protection).
 */
internal fun messageJsonReferencesUploadPath(
    messagesJson: String,
    relativePath: String,
    filesDir: File,
    selectedIndex: Int?,
): Boolean {
    val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
    if (selectedIndex != null && selectedIndex < 0) return false
    val parsed = runCatching { Json.parseToJsonElement(messagesJson) }.getOrNull()
    if (parsed != null) {
        if (selectedIndex != null) {
            // Malformed/out-of-range selectIndex must fail closed rather than falling back to
            // branch 0, which may be a different (unselected) message branch.
            val array = parsed as? JsonArray ?: return false
            if (selectedIndex !in array.indices) return false
            return jsonElementReferencesUploadPath(array[selectedIndex], canonical, filesDir)
        }
        return jsonElementReferencesUploadPath(parsed, canonical, filesDir)
    }
    return textReferencesUploadPath(messagesJson, canonical, filesDir)
}

/**
 * Conservative delete-protection counterpart of [messageJsonReferencesUploadPath]: true when
 * any message branch other than the selected [selectedIndex] references the upload. Invalid or
 * missing selected indexes scan every branch rather than dropping potential references.
 */
internal fun messageJsonReferencesUploadPathOutsideSelectedBranch(
    messagesJson: String,
    relativePath: String,
    filesDir: File,
    selectedIndex: Int?,
): Boolean {
    val canonical = normalizeUploadPathOrNull(relativePath) ?: return false
    val parsed = runCatching { Json.parseToJsonElement(messagesJson) }.getOrNull()
    if (parsed == null) return textReferencesUploadPath(messagesJson, canonical, filesDir)
    if (parsed !is JsonArray) {
        return jsonElementReferencesUploadPath(parsed, canonical, filesDir)
    }
    val selected = selectedIndex?.takeIf { it in parsed.indices }
    return parsed.indices.any { index ->
        index != selected && jsonElementReferencesUploadPath(parsed[index], canonical, filesDir)
    }
}

/**
 * Alphanumeric invariant prefix that survives every supported percent-encoding form. Empty
 * means callers must scan all candidate rows (fail-safe rather than missing a reference).
 */
internal fun uploadReferencePrefilterText(relativePath: String): String {
    val canonical = normalizeUploadPathOrNull(relativePath) ?: return ""
    val leaf = canonical.substringAfter('/')
    return leaf.takeWhile { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
}

internal fun androidUriEncodePath(path: String): String =
    percentEncodeUtf8(path, lowercaseHex = false) { c ->
        c == '/' || c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "_-!.~'()*"
    }

private fun rfc3986EncodePath(path: String, lowercaseHex: Boolean): String =
    percentEncodeUtf8(path, lowercaseHex) { c ->
        c == '/' || c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~"
    }

private fun urlEncoderPath(path: String): String =
    path.split('/').joinToString("/") { segment ->
        java.net.URLEncoder.encode(segment, Charsets.UTF_8.name()).replace("+", "%20")
    }

private fun percentEncodeUtf8(
    value: String,
    lowercaseHex: Boolean,
    isAllowed: (Char) -> Boolean,
): String {
    val out = StringBuilder(value.length + 16)
    var i = 0
    while (i < value.length) {
        val codePoint = value.codePointAt(i)
        val charCount = Character.charCount(codePoint)
        if (codePoint < 0x80 && isAllowed(codePoint.toChar())) {
            out.append(codePoint.toChar())
        } else {
            val bytes = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
            for (byte in bytes) {
                val unsigned = byte.toInt() and 0xFF
                out.append('%')
                val hi = unsigned ushr 4
                val lo = unsigned and 0x0F
                out.append(hexDigit(hi, lowercaseHex))
                out.append(hexDigit(lo, lowercaseHex))
            }
        }
        i += charCount
    }
    return out.toString()
}

private fun hexDigit(nibble: Int, lowercase: Boolean): Char {
    val digit = "0123456789ABCDEF"[nibble]
    return if (lowercase) digit.lowercaseChar() else digit
}

private fun lowercasePercentHex(value: String): String = buildString(value.length) {
    var i = 0
    while (i < value.length) {
        val c = value[i]
        append(c)
        if (c == '%' && i + 2 < value.length) {
            append(value[i + 1].lowercaseChar())
            append(value[i + 2].lowercaseChar())
            i += 3
        } else {
            i += 1
        }
    }
}

internal fun androidFileUri(absolutePath: String): String = "file://" + androidUriEncodePath(absolutePath)

internal fun fileUriString(file: File): String = androidFileUri(file.absolutePath)

private fun percentDecodeUtf8(value: String): String? {
    val out = ByteArrayOutputStream(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%') {
            if (i + 2 >= value.length) return null
            val hi = hexValue(value[i + 1]) ?: return null
            val lo = hexValue(value[i + 2]) ?: return null
            out.write((hi shl 4) or lo)
            i += 3
        } else {
            val codePoint = value.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            out.write(String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8))
            i += charCount
        }
    }
    return out.toString(Charsets.UTF_8.name())
}

private fun hexValue(c: Char): Int? = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> null
}

private fun filesDirRootCandidates(filesDir: File): Set<String> {
    val roots = linkedSetOf<String>()
    fun addRoot(raw: String) {
        val normalized = runCatching {
            File(raw).toPath().toAbsolutePath().normalize().toString()
        }.getOrNull() ?: return
        val root = normalized.trimEnd('/')
        if (root.isEmpty()) return
        roots += root
        // Android exposes the same app data dir through /data/data and /data/user/0 aliases.
        if (root.startsWith("/data/user/0/")) {
            roots += "/data/data/" + root.removePrefix("/data/user/0/")
        } else if (root.startsWith("/data/data/")) {
            roots += "/data/user/0/" + root.removePrefix("/data/data/")
        }
    }
    addRoot(filesDir.absolutePath)
    runCatching { filesDir.canonicalPath }.getOrNull()?.let(::addRoot)
    return roots
}

private fun uploadTextReferenceCandidates(relativePath: String, filesDir: File): Set<String> {
    val encodedForms = linkedSetOf(
        relativePath,
        androidUriEncodePath(relativePath),
        rfc3986EncodePath(relativePath, lowercaseHex = false),
        rfc3986EncodePath(relativePath, lowercaseHex = true),
        urlEncoderPath(relativePath),
    )
    val allRelForms = linkedSetOf<String>().apply {
        for (form in encodedForms) {
            add(form)
            add(lowercasePercentHex(form))
        }
    }
    val candidates = linkedSetOf<String>()
    for (root in filesDirRootCandidates(filesDir)) {
        val rawRoot = root
        for (rel in allRelForms) {
            val absolute = "$rawRoot/$rel"
            candidates += absolute
            candidates += "file://$absolute"
        }
    }
    return candidates
}

private fun containsTokenWithBoundaries(text: String, token: String): Boolean {
    if (token.isEmpty()) return false
    var index = text.indexOf(token)
    while (index >= 0) {
        val end = index + token.length
        val beforeOk = index == 0 || isReferenceStartBoundary(text[index - 1])
        val afterOk = end == text.length || isReferenceEndBoundary(text[end])
        if (beforeOk && afterOk) return true
        index = text.indexOf(token, index + 1)
    }
    return false
}

private fun isReferenceStartBoundary(c: Char): Boolean =
    c.isWhitespace() || c in "\"'([{<=,;>"

private fun isReferenceEndBoundary(c: Char): Boolean =
    c.isWhitespace() || c in "\"')]},;>"
