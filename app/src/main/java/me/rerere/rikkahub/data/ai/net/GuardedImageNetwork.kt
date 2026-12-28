package me.rerere.rikkahub.data.ai.net

import android.content.Context
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.ui.components.richtext.directImageUrl
import me.rerere.rikkahub.utils.detectImageFileFormat
import me.rerere.rikkahub.utils.readFileHeader
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * Network boundary for model/untrusted images and direct-image downloads.
 *
 * - Untrusted URLs use a guarded client with a dedicated connection pool, no user proxy, and
 *   DNS/literal validation on every hop (connection reuse/DNS rebinding stay inside the guard).
 * - User-configured avatars/backgrounds keep using the shared application client, so LAN URLs
 *   configured explicitly by the user keep working.
 */
@OptIn(coil3.annotation.ExperimentalCoilApi::class)
internal object GuardedImageNetwork {
    const val MAX_SAVE_BYTES = 64L * 1024 * 1024
    private const val MAX_REDIRECTS = 5
    private const val USER_AGENT = "RikkaHub/2.6 (Android; https://github.com/DDwsgood/rikkahub-agent)"

    internal fun buildClient(base: OkHttpClient, manualRedirects: Boolean): OkHttpClient =
        base.withEgressGuard(allowPrivate = false, allowLoopback = false, useProxy = false).newBuilder()
            .followRedirects(!manualRedirects)
            .followSslRedirects(!manualRedirects)
            .callTimeout(if (manualRedirects) 45 else 120, TimeUnit.SECONDS)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(if (manualRedirects) 30 else 60, TimeUnit.SECONDS)
            .build()

    internal val client: OkHttpClient by lazy { buildClient(OkHttpClient(), manualRedirects = false) }
    private val downloadClient: OkHttpClient by lazy { buildClient(OkHttpClient(), manualRedirects = true) }

    internal val fetcherFactory by lazy {
        OkHttpNetworkFetcherFactory(
            callFactory = { client },
            cacheStrategy = { CacheControlCacheStrategy() },
        )
    }

    /**
     * Validate a redirect target before dialing it. Allows public HTTP targets (legacy content)
     * and HTTP->HTTPS upgrades, but rejects private literals/hosts and HTTPS downgrade.
     */
    internal fun redirectTarget(current: HttpUrl, location: String): HttpUrl {
        val resolved = current.resolve(location) ?: throw IOException("blocked_image_redirect")
        if (current.isHttps && !resolved.isHttps) {
            throw IOException("blocked_protocol_downgrade: ${resolved.host}")
        }
        val safe = directImageUrl(resolved.toString()) ?: throw IOException("blocked_image_redirect")
        return safe.toHttpUrl()
    }

    private suspend fun <T> executeCancellable(
        client: OkHttpClient,
        request: Request,
        read: (Response) -> T,
    ): T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            val result = runCatching { call.execute().use(read) }
            continuation.resumeWith(result)
        }
    }

    /** Download an untrusted image to [target], bounding redirects, size and content type. */
    internal suspend fun downloadToFile(
        url: String,
        target: File,
        maxBytes: Long = MAX_SAVE_BYTES,
        client: OkHttpClient = downloadClient,
    ): File {
        var current = (directImageUrl(url) ?: throw IOException("blocked_image_url")).toHttpUrl()
        val directory = target.absoluteFile.parentFile ?: File(".")
        if (!directory.isDirectory) directory.mkdirs()
        var redirects = 0
        while (true) {
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val next = executeCancellable(client, request) { response ->
                if (response.isRedirect) {
                    val location = response.header("Location")
                        ?: throw IOException("redirect_without_location")
                    redirectTarget(response.request.url, location)
                } else {
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val contentType = response.body.contentType()
                    if (contentType != null) {
                        val type = contentType.type.lowercase()
                        val subtype = contentType.subtype.lowercase()
                        if (type != "image" && subtype != "octet-stream") {
                            throw IOException("unexpected_content_type: $contentType")
                        }
                    }
                    val declaredLength = response.body.contentLength()
                    if (declaredLength > maxBytes) throw IOException("image_too_large")
                    // Stream into a unique sibling temp file and publish it only after all
                    // size/format validation passes, so mid-stream or format failures never
                    // truncate or leave a corrupt target file behind.
                    val temp = File.createTempFile("${target.name}.part-", ".tmp", directory)
                    try {
                        var total = 0L
                        response.body.source().use { source ->
                            temp.outputStream().use { output ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = source.read(buffer)
                                    if (count == -1) break
                                    total += count
                                    if (total > maxBytes) throw IOException("image_too_large")
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                        val format = detectImageFileFormat(readFileHeader(temp, 1024))
                        val declaredImage = contentType?.type.equals("image", ignoreCase = true)
                        if (format == null && !declaredImage) {
                            throw IOException("unsupported_image_format")
                        }
                        replaceTargetAtomically(temp, target)
                    } finally {
                        if (temp.exists()) {
                            runCatching { temp.delete() }
                        }
                    }
                    null
                }
            }
            if (next == null) return target
            redirects++
            if (redirects > MAX_REDIRECTS) throw IOException("too_many_redirects")
            current = next
        }
    }

    private fun replaceTargetAtomically(temp: File, target: File) {
        val source = temp.toPath()
        val destination = target.toPath()
        try {
            Files.move(
                source,
                destination,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: UnsupportedOperationException) {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            // Some Android file providers reject ATOMIC_MOVE + REPLACE_EXISTING when the
            // target already exists; fall back to a same-directory replace move.
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** Build a guarded Coil model for an untrusted remote image URL; local/data models pass through. */
internal fun guardedImageModel(context: Context, model: Any?): Any? {
    val url = (model as? String)?.trim().orEmpty()
    val remote = url.startsWith("http://", ignoreCase = true) ||
        url.startsWith("https://", ignoreCase = true)
    if (!remote) return model
    return ImageRequest.Builder(context)
        .data(model)
        .guardUntrustedImage(url)
        .build()
}

/** Attach the untrusted egress-guarded fetcher to remote image requests only. */
internal fun ImageRequest.Builder.guardUntrustedImage(model: String?): ImageRequest.Builder {
    val value = model?.trim().orEmpty()
    val remote = value.startsWith("http://", ignoreCase = true) ||
        value.startsWith("https://", ignoreCase = true)
    if (!remote) return this
    val safe = directImageUrl(value)
    if (safe == null) {
        // Fail closed for private/literal targets; keep non-network models on the default loader.
        data(null)
        return this
    }
    fetcherFactory(GuardedImageNetwork.fetcherFactory, coil3.Uri::class)
    memoryCacheKey("untrusted:$safe")
    diskCacheKey("untrusted:$safe")
    return this
}
