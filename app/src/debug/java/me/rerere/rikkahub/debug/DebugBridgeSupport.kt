package me.rerere.rikkahub.debug

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.search.SearchServiceOptions

internal class DebugBridgeException(
    val code: String,
    detail: String? = null,
) : Exception(detail ?: code)

/** Injectable file operations for the non-NIO report replacement fallback (JVM-testable). */
internal data class LegacyReportReplaceOps(
    val rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    val restore: (File, File) -> Boolean = { from, to ->
        runCatching {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.isSuccess
    },
    val createBackupFile: (File, String) -> File = { dir, name ->
        File.createTempFile(".bak-${name}-", ".tmp", dir)
    },
    val delete: (File) -> Boolean = { it.delete() },
    val log: (String) -> Unit = { message ->
        runCatching { Log.w(DebugBridgeSupport.TAG, message) }
    },
)

internal object DebugBridgeSupport {
    const val TAG = "DebugBridge"
    const val REPORT_DIR_NAME = "debug-bridge"
    const val DEFAULT_CONFIG_FILE_NAME = "rikkahub-debug-config.json"
    const val MAX_CONFIG_BYTES = 512L * 1024L

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val actionLocks = mutableMapOf<String, Mutex>()

    fun actionMutex(action: String): Mutex = synchronized(actionLocks) {
        actionLocks.getOrPut(action) { Mutex() }
    }

    fun reportsDir(context: Context): File {
        val dir = context.getExternalFilesDir(REPORT_DIR_NAME)
            ?: File(context.filesDir, REPORT_DIR_NAME)
        dir.mkdirs()
        return dir
    }

    fun defaultConfigFile(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, DEFAULT_CONFIG_FILE_NAME)

    private fun allowedConfigRoots(context: Context): List<File> {
        val raw = buildList {
            context.getExternalFilesDir(null)?.let { add(it) }
            add(context.filesDir)
            runCatching {
                add(File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_DOWNLOADS))
            }
        }
        return raw.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
    }

    /**
     * Resolves a config path to a canonical regular file inside an allowed root (no size check).
     * Callers must track the returned file for fail-safe deletion before size/read/JSON parsing.
     */
    fun resolveAllowedConfigFile(context: Context, rawPath: String?): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val candidate = when {
            rawPath.isNullOrBlank() -> defaultConfigFile(context)
            File(rawPath).isAbsolute -> File(rawPath)
            else -> File(base, rawPath)
        }
        // NOTE: canonicalization is the policy check; a narrow local symlink-swap TOCTOU between
        // this check and readFileBounded's FileInputStream(file) is accepted for this debug-only,
        // DUMP-protected bridge (same trust boundary as adb shell). Reads stay size-bounded.
        val canonical = runCatching { candidate.canonicalFile }.getOrNull()
            ?: throw DebugBridgeException("config_path_invalid")
        val roots = allowedConfigRoots(context)
        val allowed = roots.any { root ->
            canonical.path == root.path || canonical.path.startsWith(root.path + File.separator)
        }
        if (!allowed) throw DebugBridgeException("config_path_not_allowed")
        if (!canonical.isFile) throw DebugBridgeException("config_file_not_found")
        return canonical
    }

    /** Compatibility helper: resolves and pre-checks emptiness/size before reading. */
    fun resolveReadableConfig(context: Context, rawPath: String?): File {
        val canonical = resolveAllowedConfigFile(context, rawPath)
        if (canonical.length() <= 0L) throw DebugBridgeException("config_file_empty")
        if (canonical.length() > MAX_CONFIG_BYTES) throw DebugBridgeException("config_file_too_large")
        return canonical
    }

    fun readFileBounded(file: File, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw DebugBridgeException("config_file_too_large")
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    fun reportFileName(action: String): String = when (action) {
        DebugBridgeReceiver.ACTION_PING -> "result-ping.json"
        DebugBridgeReceiver.ACTION_IMPORT_CONFIG -> "result-import-config.json"
        DebugBridgeReceiver.ACTION_STATUS -> "result-status.json"
        DebugBridgeReceiver.ACTION_SHELL_PROBE -> "result-shell-probe.json"
        DebugBridgeReceiver.ACTION_MODEL_SEARCH_SMOKE -> "result-model-search-smoke.json"
        else -> "result-last.json"
    }

    private fun requestIdSlug(requestId: String?): String? {
        val raw = requestId?.takeIf { it.isNotBlank() } ?: return null
        val safe = buildString {
            raw.forEach { ch ->
                val allowed = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') ||
                    ch == '-' || ch == '_' || ch == '.'
                append(if (allowed) ch else '_')
            }
        }.take(64)
        if (safe == raw && raw.length <= 64) return safe
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = digest.take(6).joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        return safe.take(48) + "-" + hex
    }

    fun requestReportFileName(action: String, requestId: String?): String? {
        val slug = requestIdSlug(requestId) ?: return null
        val canonical = reportFileName(action)
        return (if (canonical.endsWith(".json")) canonical.dropLast(5) else canonical) + "-" + slug + ".json"
    }

    /**
     * Last-resort compatibility path when NIO moves are unavailable. Keeps a backup of any
     * existing target so a failed second rename never destroys the previous report; the backup
     * is only left in place (and logged) if restoring it also fails or deleting it after a
     * successful replacement fails.
     */
    internal fun legacyReplaceWithBackup(
        temp: File,
        file: File,
        dir: File,
        ops: LegacyReportReplaceOps = LegacyReportReplaceOps(),
    ): Boolean {
        if (ops.rename(temp, file)) return true
        if (!file.exists()) return ops.rename(temp, file)
        var backup: File? = null
        fun removeBackup(candidate: File, phase: String) {
            val removed = runCatching { ops.delete(candidate) }.getOrDefault(false)
            if (!removed && candidate.exists()) {
                ops.log("Failed to remove report backup file=${file.name} backup=${candidate.name} phase=$phase")
            }
        }
        try {
            val candidate = ops.createBackupFile(dir, file.name)
            backup = candidate
            val prepared = runCatching { ops.delete(candidate) }.getOrDefault(false)
            if (!prepared) {
                ops.log("Failed to prepare report backup file=${file.name}")
                return false
            }
            if (!ops.rename(file, candidate)) {
                ops.log("Failed to back up existing report file=${file.name}")
                return false
            }
            if (ops.rename(temp, file)) {
                removeBackup(candidate, "success")
                return true
            }
            val restored = runCatching { ops.restore(candidate, file) }.getOrDefault(false)
            if (restored) {
                removeBackup(candidate, "restore")
                ops.log("Failed to replace report; restored previous file=${file.name}")
            } else {
                ops.log("Failed to restore report backup file=${file.name} backup=${candidate.name}")
            }
            return false
        } catch (t: Throwable) {
            ops.log("Report backup replacement failed action=${file.name} type=${t::class.java.simpleName}")
            val candidate = backup
            if (candidate != null && candidate.exists() && !file.exists()) {
                val restored = runCatching { ops.restore(candidate, file) }.getOrDefault(false)
                if (restored) {
                    removeBackup(candidate, "catch-restore")
                    ops.log("Restored previous report after unexpected failure file=${file.name}")
                } else {
                    ops.log("Failed to restore report backup file=${file.name} backup=${candidate.name}")
                }
            }
            return false
        }
    }

    private fun writeReportAtomically(dir: File, file: File, text: String): Boolean {
        var tmp: File? = null
        return try {
            val temp = File.createTempFile(".tmp-${file.name}-", ".tmp", dir)
            tmp = temp
            temp.writeText(text, Charsets.UTF_8)
            var moved = false
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                moved = true
            } catch (_: Exception) {
                moved = false
            }
            if (!moved) {
                moved = runCatching {
                    Files.move(
                        temp.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }.isSuccess
            }
            if (!moved) {
                moved = legacyReplaceWithBackup(temp, file, dir)
            }
            if (!moved) {
                Log.w(TAG, "Failed to atomically replace report file=${file.name}")
            }
            moved
        } catch (t: Throwable) {
            Log.w(TAG, "Report temp write failed action=${file.name} type=${t::class.java.simpleName}")
            false
        } finally {
            val temp = tmp
            if (temp != null && temp.exists()) temp.delete()
        }
    }

    fun writeReport(context: Context, action: String, report: JsonObject): File? =
        runCatching {
            val dir = reportsDir(context)
            val text = JsonInstantPretty.encodeToString(JsonObject.serializer(), report)
            val requestId = (report["requestId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val canonical = File(dir, reportFileName(action))
            val requestName = requestReportFileName(action, requestId)
            var primary: File? = null
            if (requestName != null) {
                val requestFile = File(dir, requestName)
                if (writeReportAtomically(dir, requestFile, text)) {
                    primary = requestFile
                }
            }
            val canonicalOk = writeReportAtomically(dir, canonical, text)
            primary ?: canonical.takeIf { canonicalOk }
        }.onFailure { t ->
            Log.w(TAG, "Failed to write report action=$action type=${t::class.java.simpleName}")
        }.getOrNull()

    fun report(
        action: String,
        requestId: String?,
        startedAtMs: Long,
        ok: Boolean = true,
        body: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = buildJsonObject {
        put("ok", ok)
        put("action", action)
        if (!requestId.isNullOrBlank()) put("requestId", requestId)
        put("startedAtMs", startedAtMs)
        put("finishedAtMs", System.currentTimeMillis())
        body()
    }

    fun errorReport(
        action: String,
        requestId: String?,
        startedAtMs: Long,
        t: Throwable,
    ): JsonObject {
        val code: String
        val detail: String?
        if (t is DebugBridgeException) {
            code = t.code
            detail = t.message?.takeIf { it != t.code }?.take(300)
        } else {
            code = "internal_error"
            detail = t::class.java.simpleName.ifBlank { "unknown" }
        }
        val detailValue = detail
        return buildJsonObject {
            put("ok", false)
            put("action", action)
            if (!requestId.isNullOrBlank()) put("requestId", requestId)
            put("startedAtMs", startedAtMs)
            put("finishedAtMs", System.currentTimeMillis())
            put("error", code)
            if (!detailValue.isNullOrBlank()) put("detail", detailValue.take(300))
        }
    }

    fun providerTypeName(provider: ProviderSetting): String = when (provider) {
        is ProviderSetting.OpenAI -> "openai"
        is ProviderSetting.Google -> "google"
        is ProviderSetting.Claude -> "claude"
        else -> provider::class.java.simpleName.lowercase()
    }

    fun providerHasApiKey(provider: ProviderSetting): Boolean = when (provider) {
        is ProviderSetting.OpenAI -> provider.apiKey.isNotBlank()
        is ProviderSetting.Google -> provider.apiKey.isNotBlank()
        is ProviderSetting.Claude -> provider.apiKey.isNotBlank()
        else -> false
    }

    fun hostOf(url: String): String = runCatching { URI(url).host.orEmpty() }.getOrDefault("")

    fun summarizeProvider(provider: ProviderSetting): JsonObject = buildJsonObject {
        put("id", provider.id.toString())
        put("type", providerTypeName(provider))
        put("name", provider.name)
        put("enabled", provider.enabled)
        put("hasApiKey", providerHasApiKey(provider))
        put("modelCount", provider.models.size)
        putJsonArray("models") {
            provider.models.forEach { model ->
                addJsonObject {
                    put("id", model.id.toString())
                    put("modelId", model.modelId)
                    put("displayName", model.displayName)
                    put("type", model.type.name.lowercase())
                    putJsonArray("abilities") { model.abilities.forEach { add(it.name.lowercase()) } }
                }
            }
        }
        when (provider) {
            is ProviderSetting.OpenAI -> {
                put("baseUrlHost", hostOf(provider.baseUrl))
                put("chatCompletionsPath", provider.chatCompletionsPath)
                put("useResponseApi", provider.useResponseApi)
            }

            is ProviderSetting.Google -> {
                put("baseUrlHost", hostOf(provider.baseUrl))
                put("vertexAI", provider.vertexAI)
            }

            is ProviderSetting.Claude -> {
                put("baseUrlHost", hostOf(provider.baseUrl))
                put("promptCaching", provider.promptCaching)
            }

            else -> Unit
        }
    }

    fun searchTypeName(option: SearchServiceOptions): String = when (option) {
        is SearchServiceOptions.ExaOptions -> "exa"
        is SearchServiceOptions.OllamaOptions -> "ollama"
        is SearchServiceOptions.DuckDuckGoOptions -> "duckduckgo"
        else -> option::class.java.simpleName.removeSuffix("Options").lowercase()
    }

    fun searchHasApiKey(option: SearchServiceOptions): Boolean = when (option) {
        is SearchServiceOptions.ExaOptions -> option.apiKey.isNotBlank()
        is SearchServiceOptions.OllamaOptions -> option.apiKey.isNotBlank()
        else -> false
    }

    fun summarizeSearch(
        options: List<SearchServiceOptions>,
        selectedIndex: Int,
        enableWebFetchTools: Boolean,
    ): JsonObject {
        val idx = selectedIndex.coerceIn(0, maxOf(0, options.size - 1))
        val selected = options.getOrNull(idx)
        return buildJsonObject {
            put("selectedIndex", idx)
            if (selected != null) {
                put("selectedType", searchTypeName(selected))
                put("selectedDisplayName", selected.displayName)
            }
            put("enableWebFetchTools", enableWebFetchTools)
            putJsonArray("services") {
                options.forEach { option ->
                    addJsonObject {
                        put("id", option.id.toString())
                        put("type", searchTypeName(option))
                        put("displayName", option.displayName)
                        put("hasApiKey", searchHasApiKey(option))
                    }
                }
            }
        }
    }
}

internal fun JsonObject.optStringStrict(key: String, path: String = key): String? {
    val el = this[key] ?: return null
    if (el is JsonNull) return null
    val primitive = el as? JsonPrimitive
        ?: throw DebugBridgeException("invalid_config", "$path must be a string")
    if (!primitive.isString) {
        throw DebugBridgeException("invalid_config", "$path must be a string")
    }
    return primitive.content
}

internal fun JsonObject.reqStringStrict(key: String, path: String = key): String =
    optStringStrict(key, path) ?: throw DebugBridgeException("invalid_config", "$path is required")

internal fun JsonObject.optBoolStrict(key: String, path: String = key): Boolean? {
    val el = this[key] ?: return null
    if (el is JsonNull) return null
    val primitive = el as? JsonPrimitive
        ?: throw DebugBridgeException("invalid_config", "$path must be a boolean")
    if (primitive.isString) {
        throw DebugBridgeException("invalid_config", "$path must be a boolean")
    }
    return primitive.booleanOrNull
        ?: throw DebugBridgeException("invalid_config", "$path must be a boolean")
}

internal fun JsonObject.optIntStrict(key: String, path: String = key): Int? {
    val el = this[key] ?: return null
    if (el is JsonNull) return null
    val primitive = el as? JsonPrimitive
        ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
    if (primitive.isString) {
        throw DebugBridgeException("invalid_config", "$path must be an integer")
    }
    return primitive.intOrNull
        ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
}

internal fun JsonObject.optLongStrict(key: String, path: String = key): Long? {
    val el = this[key] ?: return null
    if (el is JsonNull) return null
    val primitive = el as? JsonPrimitive
        ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
    if (primitive.isString) {
        throw DebugBridgeException("invalid_config", "$path must be an integer")
    }
    return primitive.longOrNull
        ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
}

internal fun JsonObject.optObjectStrict(key: String, path: String = key): JsonObject? {
    val el = this[key] ?: return null
    if (el is JsonNull) return null
    return el as? JsonObject
        ?: throw DebugBridgeException("invalid_config", "$path must be an object")
}

internal fun JsonObject.optArrayStrict(key: String, path: String = key): JsonArray? {
    val el = this[key] ?: return null
    if (el is JsonNull) return null
    return el as? JsonArray
        ?: throw DebugBridgeException("invalid_config", "$path must be an array")
}

internal fun JsonObject.isExplicitNull(key: String): Boolean = this[key] is JsonNull

internal fun JsonObject.hasNonNull(key: String): Boolean {
    val el = this[key] ?: return false
    return el !is JsonNull
}
