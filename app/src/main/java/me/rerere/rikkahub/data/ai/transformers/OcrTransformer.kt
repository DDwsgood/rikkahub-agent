package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.generateTextFromStream
import me.rerere.ai.provider.withoutBuiltInTools
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.cache.LruCache
import me.rerere.common.cache.SingleFileCacheStore
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import java.security.MessageDigest
import kotlin.uuid.Uuid

private const val TAG = "OcrTransformer"

// Hard ceiling on a single OCR/vision describe call. Without it, an OCR model that is
// misconfigured, dead, or itself not vision-capable blocks the whole generation forever.
private const val OCR_TIMEOUT_MS = 60_000L
private const val MAX_OCR_CACHE_KEY_PREFIX = 120

internal fun isOcrCandidateUrl(url: String): Boolean =
    url.startsWith("file:") || url.startsWith("content:")

internal fun ocrCacheKey(imageUrl: String, modelId: Uuid, prompt: String): String {
    val promptHash = MessageDigest.getInstance("SHA-256")
        .digest(prompt.toByteArray(Charsets.UTF_8))
        .take(8)
        .joinToString("") { "%02x".format(it) }
    return "v2|${modelId}|$promptHash|$imageUrl"
}

internal fun escapeXmlText(value: String): String = buildString(value.length + 16) {
    for (ch in value) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}

internal fun formatOcrTag(content: String): String = buildString {
    appendLine("<image_file_ocr>")
    appendLine(escapeXmlText(content.trim()))
    append("</image_file_ocr>")
    appendLine()
    append("* The image_file_ocr tag contains a description of an image that the user uploaded to you, not the user's prompt.")
}

/**
 * Which image urls in [messages] still need OCR, i.e. are not covered by [isCached].
 * [isCached] receives the cache key (or url for legacy callers that still pass a
 * url predicate), so callers that supply a key-aware predicate can isolate cache entries
 * by OCR model + prompt. Kept pure so the "should we even show a status / do any work"
 * decision can be unit-tested without a real cache.
 */
internal fun selectUncachedImageUrls(
    messages: List<UIMessage>,
    isCached: (String) -> Boolean,
): List<String> = messages
    .asSequence()
    .flatMap { it.parts.asSequence() }
    .filterIsInstance<UIMessagePart.Image>()
    .map { it.url }
    .filter(::isOcrCandidateUrl)
    .filterNot(isCached)
    .toList()

object OcrTransformer : InputMessageTransformer, KoinComponent {
    private val cache by lazy {
        val context = get<Context>()
        val json = Json { allowStructuredMapKeys = true }
        val store = SingleFileCacheStore(
            file = File(context.cacheDir, "ocr_cache_v2.json"),
            keySerializer = String.serializer(),
            valueSerializer = String.serializer(),
            json = json
        )
        LruCache(
            capacity = 256,
            store = store,
            deleteOnEvict = true,
            preloadFromStore = true,
        )
    }

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (ctx.model.inputModalities.contains(Modality.IMAGE)) {
            return messages
        }

        val hasImages = messages.any { message ->
            message.parts.any { it is UIMessagePart.Image && isOcrCandidateUrl(it.url) }
        }
        if (!hasImages) return messages

        return withContext(Dispatchers.IO) {
            try {
                val settings = get<SettingsStore>().settingsFlow.value
                val modelId = settings.ocrModelId
                val prompt = settings.ocrPrompt
                fun keyFor(url: String) = ocrCacheKey(url, modelId, prompt)
                val uncachedUrls = selectUncachedImageUrls(messages) { url ->
                    cache.get(keyFor(url)) != null
                }
                if (uncachedUrls.isNotEmpty()) {
                    val uncachedSet = uncachedUrls.toSet()
                    val triggers = messages.flatMap { message ->
                        message.parts
                            .filterIsInstance<UIMessagePart.Image>()
                            .filter { it.url in uncachedSet }
                            .map { "${message.role}:${it.url}" }
                    }
                    Log.i(
                        TAG,
                        "transform: ${triggers.size} uncached image(s) trigger OCR: ${triggers.take(3).map { it.take(MAX_OCR_CACHE_KEY_PREFIX) }}"
                    )
                    ctx.processingStatus.value = ctx.context.getString(R.string.ocr_status_recognizing)
                }
                messages.map { message ->
                    message.copy(
                        parts = message.parts.map { part ->
                            when {
                                part is UIMessagePart.Image && isOcrCandidateUrl(part.url) -> {
                                    UIMessagePart.Text(
                                        performOcr(
                                            part = part,
                                            settings = settings,
                                            cacheKey = keyFor(part.url),
                                            tag = ctx.usageTag?.copy(source = UsageSource.OCR),
                                        )
                                    )
                                }

                                else -> part
                            }
                        }
                    )
                }
            } finally {
                ctx.processingStatus.value = null
            }
        }
    }

    suspend fun performOcr(part: UIMessagePart.Image): String {
        val settings = get<SettingsStore>().settingsFlow.value
        val key = ocrCacheKey(part.url, settings.ocrModelId, settings.ocrPrompt)
        return performOcr(part, settings, key, UsageTag(UsageSource.OCR))
    }

    private suspend fun performOcr(
        part: UIMessagePart.Image,
        settings: Settings,
        cacheKey: String,
        tag: UsageTag?,
    ): String {
        cache.get(cacheKey)?.let { cachedResult ->
            Log.d(TAG, "performOcr: Using cached result for ${part.url.take(MAX_OCR_CACHE_KEY_PREFIX)}")
            return cachedResult
        }

        if (!isOcrCandidateUrl(part.url)) {
            return "[Image: unsupported image URI scheme]"
        }
        val model = settings.findModelById(settings.ocrModelId)
            ?: return "[Image]"
        val providerSetting = model.findProvider(settings.providers)
            ?: return "[Image]"
        val provider = get<UsageRecorder>().wrap(get<ProviderManager>().getProviderByType(providerSetting), tag)
        val imageUrl = try {
            normalizeImageUrlForOcr(part.url)
        } catch (e: SecurityException) {
            Log.w(TAG, "performOcr: permission denied reading ${part.url.take(MAX_OCR_CACHE_KEY_PREFIX)}", e)
            return "[Image: could not access the image (permission denied)]"
        } catch (e: Exception) {
            Log.w(TAG, "performOcr: unable to read ${part.url.take(MAX_OCR_CACHE_KEY_PREFIX)}", e)
            return "[Image: could not read the image (${e.javaClass.simpleName})]"
        }
        val result = try {
            withTimeoutOrNull(OCR_TIMEOUT_MS) {
                provider.generateTextFromStream(
                    providerSetting = providerSetting,
                    messages = listOf(
                        UIMessage.system(settings.ocrPrompt),
                        UIMessage(
                            role = MessageRole.USER,
                            parts = listOf(UIMessagePart.Image(imageUrl))
                        )
                    ),
                    params = TextGenerationParams(
                        model = model.withoutBuiltInTools(),
                        customHeaders = model.customHeaders,
                        customBody = model.customBodies,
                    ),
                )
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: SecurityException) {
            Log.w(TAG, "performOcr: permission denied reading ${part.url.take(MAX_OCR_CACHE_KEY_PREFIX)}", e)
            return "[Image: could not access the image (permission denied)]"
        } catch (e: Exception) {
            Log.w(TAG, "performOcr: OCR call failed for ${part.url.take(MAX_OCR_CACHE_KEY_PREFIX)}", e)
            return "[ERROR, OCR failed: ${e.javaClass.simpleName}]"
        } catch (e: Error) {
            // Never convert OOM / StackOverflowError / linkage errors into a cached OCR
            // failure string; let the process-level failure propagate.
            throw e
        }
        if (result == null) {
            Log.w(TAG, "performOcr: timed out after ${OCR_TIMEOUT_MS}ms for ${part.url.take(MAX_OCR_CACHE_KEY_PREFIX)}")
            // Not cached: a timeout is usually transient/config-related, so a later retry
            // should be allowed to reach the model again.
            return "[Image: could not be read — the OCR model did not respond in time]"
        }
        val content = result.message.toText().trim()
        if (content.isEmpty()) {
            return "[Image: OCR returned no text]"
        }
        // Only log metadata/length: OCR output is user content and must not be printed in
        // plaintext to logcat.
        Log.i(TAG, "performOcr: ${content.length} chars for ${part.url.take(MAX_OCR_CACHE_KEY_PREFIX)}")
        val ocrResult = formatOcrTag(content)

        // Cache the result. The key includes model id + prompt hash + url, so switching the
        // OCR model or editing the prompt cannot reuse an unrelated transcription.
        cache.put(cacheKey, ocrResult)
        return ocrResult
    }

    private fun normalizeImageUrlForOcr(url: String): String {
        if (url.startsWith("file:")) return url
        if (!url.startsWith("content:")) {
            throw IllegalArgumentException("unsupported image URL scheme")
        }
        val context = get<Context>()
        val uri = android.net.Uri.parse(url)
        val resolver = context.contentResolver
        val mime = resolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/png"
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_OCR_IMAGE_BYTES) {
                    throw java.io.IOException("image exceeds ${MAX_OCR_IMAGE_BYTES / (1024 * 1024)}MiB limit")
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw java.io.FileNotFoundException("content URI could not be opened")
        if (bytes.isEmpty()) throw java.io.IOException("image is empty")
        return "data:$mime;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }
}

private const val MAX_OCR_IMAGE_BYTES = 20 * 1024 * 1024
