package me.rerere.ai.provider

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** No provider credentials, URLs or model identifiers are sent to the public catalog. */
object ModelsDevCatalog {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val client by lazy { OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build() }
    @Volatile private var index: Map<String, Map<String, ModelCapabilities>> = emptyMap()
    private var lastAttempt = 0L
    private val revisions = MutableStateFlow(0)
    val revision = revisions.asStateFlow()

    @Serializable private data class Provider(val api: String? = null, val models: Map<String, Entry> = emptyMap())
    @Serializable private data class Entry(
        val modalities: Map<String, List<String>>? = null,
        val limit: Limit? = null,
        val tool_call: Boolean? = null,
        val reasoning: Boolean? = null,
        val reasoning_options: List<Option>? = null,
    )
    @Serializable private data class Limit(val context: Int? = null)
    @Serializable private data class Option(val type: String = "", val values: List<String?>? = null)

    private fun String.normalized() = trimEnd('/').removeSuffix("/v1").removeSuffix("/v1beta")

    fun lookup(provider: ProviderSetting, id: String): ModelCapabilities? =
        provider.endpoint()?.let { index[it.normalized()]?.get(id) }

    @OptIn(ExperimentalSerializationApi::class)
    internal fun parse(stream: InputStream): Map<String, Map<String, ModelCapabilities>> {
        val providers = json.decodeFromStream<Map<String, Provider>>(stream)
        val result = mutableMapOf<String, Map<String, ModelCapabilities>>()
        for ((name, provider) in providers) {
            val endpoint = when (name) {
                "openai" -> "api.openai.com"
                "anthropic" -> "api.anthropic.com"
                "google" -> "generativelanguage.googleapis.com"
                "xai" -> "api.x.ai"
                else -> provider.api?.toHttpUrlOrNull()?.let { url ->
                    if (url.port != 443 || !url.isHttps) null else (url.host + url.encodedPath).normalized()
                } ?: continue
            }
            val models = provider.models.mapValues { (_, row) ->
                val options = row.reasoning_options
                val efforts = options?.firstOrNull { it.type == "effort" }?.values?.filterNotNull()?.effortLevels()
                ModelCapabilities(
                    input = row.modalities?.get("input")?.modalities(),
                    output = row.modalities?.get("output")?.modalities(),
                    context = row.limit?.context?.takeIf { it > 0 },
                    tools = row.tool_call,
                    reasoning = row.reasoning,
                    efforts = efforts,
                    toggle = options?.any { it.type == "toggle" }?.takeIf { it },
                    budget = options?.any { it.type == "budget_tokens" },
                )
            }
            result[endpoint] = models + result[endpoint].orEmpty()
        }
        return result
    }

    /** Refresh off the UI thread. Never invalidate a working cache on network or parse failure. */
    suspend fun load(cacheDir: File, refresh: Boolean): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cache = File(cacheDir, "models-dev.json")
            val previous = index
            if (index.isEmpty() && cache.isFile) {
                runCatching { cache.inputStream().buffered().use(::parse) }.getOrNull()?.let { index = it }
            }
            val now = System.currentTimeMillis()
            if (refresh && (index.isEmpty() || now - cache.lastModified() >= TimeUnit.DAYS.toMillis(1)) &&
                now - lastAttempt >= TimeUnit.MINUTES.toMillis(5)) {
                lastAttempt = now
                val tmp = File(cacheDir, "models-dev.download")
                try {
                    client.newCall(Request.Builder().url("https://models.dev/api.json").build()).execute().use { response ->
                        check(response.isSuccessful)
                        val source = response.body.byteStream()
                        tmp.outputStream().buffered().use { out ->
                            val buffer = ByteArray(16 * 1024)
                            var size = 0
                            while (true) {
                                val count = source.read(buffer)
                                if (count < 0) break
                                size += count
                                check(size <= 24 * 1024 * 1024)
                                out.write(buffer, 0, count)
                            }
                        }
                    }
                    val next = tmp.inputStream().buffered().use(::parse)
                    check(next.isNotEmpty())
                    index = next
                    tmp.renameTo(cache)
                } catch (_: java.io.IOException) {
                    // Offline: continue using the last successfully decoded catalog.
                } catch (_: IllegalArgumentException) {
                    // Invalid response.
                } catch (_: IllegalStateException) {
                    // Bad HTTP status, empty or over-size response.
                } finally {
                    tmp.delete()
                }
            }
            if (index !== previous) revisions.value++
            index !== previous
        }
    }
}
