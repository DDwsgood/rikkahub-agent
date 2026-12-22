package me.rerere.rikkahub.data.sync.webdav

import android.util.Log
import android.util.Xml
import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.headers
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.util.cio.readChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.WebDavConfig
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private const val TAG = "WebDavClient"
internal const val WEBDAV_MAX_ERROR_BODY_BYTES = 64L * 1024
internal const val WEBDAV_MAX_PROPFIND_RESPONSE_BYTES = 8L * 1024 * 1024
internal const val WEBDAV_MAX_DOWNLOAD_BYTES = 1024L * 1024 * 1024

internal fun readBoundedWebDavBytes(
    input: InputStream,
    maxBytes: Long,
    label: String = "WebDAV response",
): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            throw IllegalStateException("$label exceeds the $maxBytes byte limit")
        }
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}

/**
 * Streams [input] to a sibling temporary file with a hard byte cap, then replaces [targetFile]
 * only on success. On size/IO failure the temporary file is removed and any existing target is
 * left untouched.
 */
internal fun writeWebDavDownloadToFile(
    input: InputStream,
    targetFile: File,
    maxBytes: Long,
    label: String = "WebDAV object",
): Long {
    val parent = targetFile.absoluteFile.parentFile ?: File(".")
    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
        throw IllegalStateException("Cannot create download directory: $parent")
    }
    val tempFile = File.createTempFile("download-", ".part", parent)
    var total = 0L
    try {
        tempFile.outputStream().use { output ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IllegalStateException("$label exceeds the $maxBytes byte limit")
                }
                output.write(buffer, 0, read)
            }
        }
        Files.move(
            tempFile.toPath(),
            targetFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
        return total
    } catch (e: Throwable) {
        tempFile.delete()
        throw e
    }
}

private fun HttpResponse.requireContentLengthWithin(maxBytes: Long, label: String) {
    val declared = headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > maxBytes) {
        throw IllegalStateException("$label exceeds the $maxBytes byte limit (Content-Length: $declared)")
    }
}

private suspend fun HttpResponse.readBoundedWebDavText(maxBytes: Long, label: String): String {
    requireContentLengthWithin(maxBytes, label)
    val bytes = bodyAsChannel().toInputStream().use { input ->
        readBoundedWebDavBytes(input, maxBytes, label)
    }
    return bytes.toString(Charsets.UTF_8)
}

/**
 * WebDAV Basic Auth must never travel over plaintext HTTP. Called both when building the
 * request URL and by tests as a pure validation function.
 */
internal fun requireSecureWebDavAuth(url: String, username: String, password: String) {
    val hasCredentials = username.isNotEmpty() || password.isNotEmpty()
    if (!hasCredentials) return
    val scheme = runCatching { URI(url.trim()).scheme }.getOrNull()?.lowercase()
    require(scheme == "https") {
        "WebDAV Basic Auth requires an https:// URL"
    }
}

private fun logDebug(message: String) {
    if (BuildConfig.DEBUG) Log.d(TAG, message)
}

class WebDavClient(
    private val config: WebDavConfig,
    private val httpClient: HttpClient,
) {
    private fun WebDavConfig.buildUrl(vararg segments: String): String {
        val base = url.trimEnd('/')
        requireSecureWebDavAuth(base, username, password)
        val rawSegments = buildList {
            if (path.isNotBlank()) add(path)
            addAll(segments)
        }
        val pathSegments = rawSegments
            .flatMap { it.split('/') }
            .filter { it.isNotEmpty() }
        for (segment in pathSegments) {
            validateWebDavPathSegment(segment)
        }

        return if (pathSegments.isEmpty()) {
            base
        } else {
            "$base/${pathSegments.joinToString("/") { it.encodeWebDavSegment() }}"
        }
    }
    suspend fun put(
        path: String,
        data: ByteArray,
        contentType: String = "application/octet-stream",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            logDebug("PUT")

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Put
                if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                    basicAuth(config.username, config.password)
                }
                headers {
                    append("Content-Type", contentType)
                    append("Content-Length", data.size.toString())
                }
                setBody(data)
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readBoundedWebDavText(
                    WEBDAV_MAX_ERROR_BODY_BYTES,
                    "WebDAV put error response (${response.status})",
                )
                Log.e(TAG, "put failed: ${response.status}")
                throw WebDavException("Failed to put: ${response.status}", response.status.value, errorBody)
            }

            logDebug("put success")
            Unit
        }
    }

    suspend fun put(
        path: String,
        file: File,
        contentType: String = "application/octet-stream",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            logDebug("PUT (stream file)")

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Put
                if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                    basicAuth(config.username, config.password)
                }
                headers {
                    append("Content-Type", contentType)
                    append("Content-Length", file.length().toString())
                }
                // Stream file content to avoid loading the whole backup zip into heap.
                setBody(file.readChannel())
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readBoundedWebDavText(
                    WEBDAV_MAX_ERROR_BODY_BYTES,
                    "WebDAV put(file) error response (${response.status})",
                )
                Log.e(TAG, "put(file) failed: ${response.status}")
                throw WebDavException("Failed to put file: ${response.status}", response.status.value, errorBody)
            }

            logDebug("put(file) success (${file.length()} bytes)")
            Unit
        }
    }

    internal fun collectionUrl(): String = config.buildUrl("")

    suspend fun downloadToFile(
        path: String,
        targetFile: File,
        maxBytes: Long = WEBDAV_MAX_DOWNLOAD_BYTES,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            logDebug("GET (download to file)")

            httpClient.prepareRequest(url) {
                method = HttpMethod.Get
                if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                    basicAuth(config.username, config.password)
                }
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    val errorBody = response.readBoundedWebDavText(
                        WEBDAV_MAX_ERROR_BODY_BYTES,
                        "WebDAV download error response (${response.status})",
                    )
                    Log.e(TAG, "downloadToFile failed: ${response.status}")
                    throw WebDavException("Failed to download: ${response.status}", response.status.value, errorBody)
                }

                response.requireContentLengthWithin(maxBytes, "WebDAV object")
                response.bodyAsChannel().toInputStream().use { input ->
                    writeWebDavDownloadToFile(input, targetFile, maxBytes, "WebDAV object")
                }
                logDebug("downloadToFile success: downloaded ${targetFile.length()} bytes")
            }
            Unit
        }
    }

    suspend fun delete(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            logDebug("DELETE")

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Delete
                if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                    basicAuth(config.username, config.password)
                }
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readBoundedWebDavText(
                    WEBDAV_MAX_ERROR_BODY_BYTES,
                    "WebDAV delete error response (${response.status})",
                )
                Log.e(TAG, "delete failed: ${response.status}")
                throw WebDavException("Failed to delete: ${response.status}", response.status.value, errorBody)
            }

            logDebug("delete success")
            Unit
        }
    }

    suspend fun mkcol(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            logDebug("MKCOL")

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod("MKCOL")
                if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                    basicAuth(config.username, config.password)
                }
            }

            // 201 Created or 405 Method Not Allowed (already exists) are acceptable
            if (!response.status.isSuccess() && response.status != HttpStatusCode.MethodNotAllowed) {
                val errorBody = response.readBoundedWebDavText(
                    WEBDAV_MAX_ERROR_BODY_BYTES,
                    "WebDAV mkcol error response (${response.status})",
                )
                Log.e(TAG, "mkcol failed: ${response.status}")
                throw WebDavException("Failed to create collection: ${response.status}", response.status.value, errorBody)
            }

            logDebug("mkcol success")
            Unit
        }
    }

    suspend fun propfind(
        path: String = "",
        depth: Int = 1,
    ): Result<List<WebDavResourceInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            logDebug("PROPFIND depth=$depth")

            val propfindBody = """<?xml version="1.0" encoding="UTF-8"?>
                |<D:propfind xmlns:D="DAV:">
                |  <D:prop>
                |    <D:displayname/>
                |    <D:getcontentlength/>
                |    <D:getcontenttype/>
                |    <D:getlastmodified/>
                |    <D:resourcetype/>
                |  </D:prop>
                |</D:propfind>
            """.trimMargin()

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod("PROPFIND")
                if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                    basicAuth(config.username, config.password)
                }
                headers {
                    append("Content-Type", "application/xml; charset=utf-8")
                    append("Depth", depth.toString())
                }
                setBody(propfindBody)
            }

            if (!response.status.isSuccess() && response.status.value != 207) {
                val errorBody = response.readBoundedWebDavText(
                    WEBDAV_MAX_ERROR_BODY_BYTES,
                    "WebDAV propfind error response (${response.status})",
                )
                Log.e(TAG, "propfind failed: ${response.status}")
                throw WebDavException("Failed to propfind: ${response.status}", response.status.value, errorBody)
            }

            val xmlBody = response.readBoundedWebDavText(
                WEBDAV_MAX_PROPFIND_RESPONSE_BYTES,
                "WebDAV propfind XML response",
            )
            parsePropfindResponse(xmlBody, url)
        }
    }

    suspend fun ensureCollectionExists(path: String = ""): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val targetUrl = config.buildUrl(path)
            logDebug("Ensuring collection exists")

            // Try propfind first to check if it exists
            val propfindResult = propfind(path, depth = 0)
            if (propfindResult.isSuccess) {
                logDebug("Collection already exists")
                return@runCatching
            }

            // Create collection if not exists
            mkcol(path).getOrThrow()
        }
    }

    suspend fun list(path: String = ""): Result<List<WebDavResourceInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val targetUrl = config.buildUrl(path)
            val result = propfind(path, depth = 1).getOrThrow()
            // Filter out the requested collection itself by identity, not by position:
            // some servers omit it or return entries in a different order, and a blind
            // drop(1) would hide a real backup file.
            result.filterNot { isWebDavSelfCollection(it, targetUrl) }
        }
    }

    private fun parsePropfindResponse(xml: String, baseUrl: String): List<WebDavResourceInfo> {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))

        val resources = mutableListOf<WebDavResourceInfo>()
        var currentHref: String? = null
        var currentDisplayName: String? = null
        var currentContentLength: Long = 0
        var currentContentType: String? = null
        var currentLastModified: Instant? = null
        var currentIsCollection = false
        var currentTag: String? = null
        var inResponse = false
        val textBuilder = StringBuilder()

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name.substringAfter(":")
                    textBuilder.setLength(0)
                    when (currentTag) {
                        "response" -> {
                            inResponse = true
                            currentHref = null
                            currentDisplayName = null
                            currentContentLength = 0
                            currentContentType = null
                            currentLastModified = null
                            currentIsCollection = false
                        }
                        "collection" -> {
                            currentIsCollection = true
                        }
                    }
                }

                XmlPullParser.TEXT -> {
                    // Servers may split a value across multiple TEXT events; accumulate.
                    parser.text?.let { textBuilder.append(it) }
                }

                XmlPullParser.END_TAG -> {
                    val tagName = parser.name.substringAfter(":")
                    val text = textBuilder.toString().trim()
                    if (text.isNotEmpty() && inResponse) {
                        when (tagName) {
                            "href" -> currentHref = text
                            "displayname" -> currentDisplayName = text
                            "getcontentlength" -> currentContentLength = text.toLongOrNull() ?: 0
                            "getcontenttype" -> currentContentType = text
                            "getlastmodified" -> currentLastModified = parseLastModified(text)
                        }
                    }
                    if (tagName == "response" && currentHref != null) {
                        // The server fully controls <displayname>. Reduce it to a bare basename
                        // here so a malicious server can't smuggle "../" segments into UI labels
                        // or any local file naming derived from displayName.
                        val displayName = sanitizeWebDavDisplayName(
                            currentDisplayName ?: currentHref.trimEnd('/').substringAfterLast("/")
                        )

                        resources.add(
                            WebDavResourceInfo(
                                href = currentHref,
                                displayName = displayName,
                                contentLength = currentContentLength,
                                contentType = currentContentType ?: "application/octet-stream",
                                lastModified = currentLastModified,
                                isCollection = currentIsCollection,
                            )
                        )
                        inResponse = false
                    }
                    currentTag = null
                    textBuilder.setLength(0)
                }
            }
            parser.next()
        }

        return resources
    }

    private fun parseLastModified(dateString: String?): Instant? {
        if (dateString.isNullOrBlank()) return null

        return try {
            // RFC 1123 format: "Tue, 15 Nov 1994 08:12:31 GMT"
            ZonedDateTime.parse(dateString, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        } catch (e: Exception) {
            try {
                // RFC 850 format: "Tuesday, 15-Nov-94 08:12:31 GMT"
                ZonedDateTime.parse(dateString, DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss zzz")).toInstant()
            } catch (e: Exception) {
                try {
                    // ISO 8601
                    Instant.parse(dateString)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse date: $dateString")
                    null
                }
            }
        }
    }
}

/**
 * Reduce a server-supplied PROPFIND <displayname> (or href fallback) to a bare filename:
 * strip any path separators and reject "." / "..". Top-level so it's testable without
 * constructing a [WebDavClient] (which needs a live [io.ktor.client.HttpClient]).
 */
internal fun sanitizeWebDavDisplayName(raw: String): String {
    val baseName = raw.substringAfterLast('/').substringAfterLast('\\')
    return if (baseName.isBlank() || baseName == "." || baseName == "..") "" else baseName
}

internal fun validateWebDavPathSegment(segment: String) {
    val decoded = runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment)
    val candidates = listOf(segment, decoded).flatMap { value ->
        value.replace('\\', '/').split('/')
    }
    require(candidates.none { it == "." || it == ".." }) {
        "WebDAV path must not contain '.' or '..' segments"
    }
}

internal fun String.encodeWebDavSegment(): String =
    URLEncoder.encode(this, "UTF-8")
        .replace("+", "%20")
        .replace("*", "%2A")
        .replace("%7E", "~")

/**
 * True when [resource] is the collection that was requested at [targetUrl], so [WebDavClient.list]
 * can exclude it without blindly dropping the first response entry.
 */
internal fun isWebDavSelfCollection(resource: WebDavResourceInfo, targetUrl: String): Boolean {
    if (!resource.isCollection) return false
    val targetPath = runCatching { URI(targetUrl).path }.getOrNull()
    val hrefPath = runCatching {
        val hrefUri = URI(resource.href)
        when {
            hrefUri.isAbsolute -> hrefUri.path
            resource.href.startsWith("/") -> hrefUri.path
            else -> URI(targetUrl.trimEnd('/') + "/").resolve(resource.href).path
        }
    }.getOrNull()
    if (targetPath != null && hrefPath != null) {
        return targetPath.trimEnd('/').ifEmpty { "/" } == hrefPath.trimEnd('/').ifEmpty { "/" }
    }
    val normTarget = targetUrl.substringBefore('?').trimEnd('/').ifEmpty { "/" }
    val normHref = resource.href.substringBefore('?').trimEnd('/').ifEmpty { "/" }
    return normTarget == normHref
}

data class WebDavResourceInfo(
    val href: String,
    val displayName: String,
    val contentLength: Long,
    val contentType: String,
    val lastModified: Instant?,
    val isCollection: Boolean,
)

class WebDavException(
    message: String,
    val statusCode: Int,
    val responseBody: String,
) : Exception(message)
