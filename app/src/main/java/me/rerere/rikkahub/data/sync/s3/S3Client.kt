package me.rerere.rikkahub.data.sync.s3

import android.util.Log
import android.util.Xml
import java.io.ByteArrayOutputStream
import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.util.cio.readChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import me.rerere.rikkahub.BuildConfig

private const val TAG = "S3Client"
internal const val S3_MAX_GET_OBJECT_BYTES = 64L * 1024 * 1024
internal const val S3_MAX_DOWNLOAD_OBJECT_BYTES = 1024L * 1024 * 1024
internal const val S3_MAX_ERROR_BODY_BYTES = 64L * 1024
internal const val S3_MAX_LIST_RESPONSE_BYTES = 8L * 1024 * 1024

internal fun readBoundedS3Bytes(
    input: InputStream,
    maxBytes: Long,
    label: String = "S3 object",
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

internal fun readS3ObjectBytes(input: InputStream, maxBytes: Long): ByteArray =
    readBoundedS3Bytes(input, maxBytes, "S3 object")

/**
 * Streams [input] to a sibling temporary file with a hard byte cap, then replaces [targetFile]
 * only on success. On size/IO failure the temporary file is removed and any existing target is
 * left untouched.
 */
internal fun writeS3DownloadToFile(
    input: InputStream,
    targetFile: File,
    maxBytes: Long,
    label: String = "S3 object",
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

private suspend fun HttpResponse.readBoundedS3Text(maxBytes: Long, label: String): String {
    requireContentLengthWithin(maxBytes, label)
    val bytes = bodyAsChannel().toInputStream().use { input ->
        readBoundedS3Bytes(input, maxBytes, label)
    }
    return bytes.toString(Charsets.UTF_8)
}

class S3Client(
    private val config: S3Config,
    private val httpClient: HttpClient,
) {
    suspend fun putObject(
        key: String,
        data: ByteArray,
        contentType: String = "application/octet-stream",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            config.requireValidEndpoint()
            val path = "/${key.trimStart('/')}"
            val signed = AwsSignatureV4.sign(
                config = config,
                method = "PUT",
                path = path,
                payload = data,
                contentType = contentType,
            )

            val response: HttpResponse = httpClient.request(signed.url) {
                method = HttpMethod.Put
                headers {
                    signed.headers.forEach { (k, v) -> append(k, v) }
                }
                setBody(data)
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readBoundedS3Text(
                    S3_MAX_ERROR_BODY_BYTES,
                    "S3 putObject error response (${response.status})",
                )
                Log.e(TAG, "putObject failed: ${response.status}")
                throw S3Exception("Failed to put object: ${response.status}", errorBody)
            }

            if (BuildConfig.DEBUG) Log.d(TAG, "putObject success")
            Unit
        }
    }

    suspend fun putObject(
        key: String,
        file: File,
        contentType: String = "application/octet-stream",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            config.requireValidEndpoint()
            val path = "/${key.trimStart('/')}"
            val fileSha256 = file.sha256Hex()
            val signed = AwsSignatureV4.sign(
                config = config,
                method = "PUT",
                path = path,
                payloadHash = fileSha256,
                contentLength = file.length(),
                contentType = contentType,
            )

            val response: HttpResponse = httpClient.request(signed.url) {
                method = HttpMethod.Put
                headers {
                    signed.headers.forEach { (k, v) -> append(k, v) }
                }
                // Stream large files to avoid loading backup archives into heap.
                setBody(file.readChannel())
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readBoundedS3Text(
                    S3_MAX_ERROR_BODY_BYTES,
                    "S3 putObject(file) error response (${response.status})",
                )
                Log.e(TAG, "putObject(file) failed: ${response.status}")
                throw S3Exception("Failed to put object: ${response.status}", errorBody)
            }

            if (BuildConfig.DEBUG) Log.d(TAG, "putObject(file) success (${file.length()} bytes)")
            Unit
        }
    }

    suspend fun getObject(
        key: String,
        maxBytes: Long = S3_MAX_GET_OBJECT_BYTES,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            config.requireValidEndpoint()
            val path = "/${key.trimStart('/')}"
            val signed = AwsSignatureV4.sign(
                config = config,
                method = "GET",
                path = path,
            )

            val response: HttpResponse = httpClient.request(signed.url) {
                method = HttpMethod.Get
                headers {
                    signed.headers.forEach { (k, v) -> append(k, v) }
                }
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readBoundedS3Text(
                    S3_MAX_ERROR_BODY_BYTES,
                    "S3 getObject error response (${response.status})",
                )
                Log.e(TAG, "getObject failed: ${response.status}")
                throw S3Exception("Failed to get object: ${response.status}", errorBody)
            }
            response.requireContentLengthWithin(maxBytes, "S3 object")

            response.bodyAsChannel().toInputStream().use { input ->
                readS3ObjectBytes(input, maxBytes)
            }
        }
    }

    suspend fun downloadObjectToFile(
        key: String,
        targetFile: File,
        maxBytes: Long = S3_MAX_DOWNLOAD_OBJECT_BYTES,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            config.requireValidEndpoint()
            val path = "/${key.trimStart('/')}"
            val signed = AwsSignatureV4.sign(
                config = config,
                method = "GET",
                path = path,
            )

            if (BuildConfig.DEBUG) Log.d(TAG, "GET (download to file)")

            httpClient.prepareRequest(signed.url) {
                method = HttpMethod.Get
                headers {
                    signed.headers.forEach { (k, v) -> append(k, v) }
                }
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    val errorBody = response.readBoundedS3Text(
                        S3_MAX_ERROR_BODY_BYTES,
                        "S3 downloadObjectToFile error response (${response.status})",
                    )
                    Log.e(TAG, "downloadObjectToFile failed: ${response.status}")
                    throw S3Exception("Failed to download object: ${response.status}", errorBody)
                }

                response.requireContentLengthWithin(maxBytes, "S3 object")
                response.bodyAsChannel().toInputStream().use { input ->
                    writeS3DownloadToFile(input, targetFile, maxBytes, "S3 object")
                }
                if (BuildConfig.DEBUG) Log.d(TAG, "downloadObjectToFile success: downloaded ${targetFile.length()} bytes")
            }
            Unit
        }
    }

    suspend fun deleteObject(key: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            config.requireValidEndpoint()
            val path = "/${key.trimStart('/')}"
            val signed = AwsSignatureV4.sign(
                config = config,
                method = "DELETE",
                path = path,
            )

            val response: HttpResponse = httpClient.request(signed.url) {
                method = HttpMethod.Delete
                headers {
                    signed.headers.forEach { (k, v) -> append(k, v) }
                }
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readBoundedS3Text(
                    S3_MAX_ERROR_BODY_BYTES,
                    "S3 deleteObject error response (${response.status})",
                )
                Log.e(TAG, "deleteObject failed: ${response.status}")
                throw S3Exception("Failed to delete object: ${response.status}", errorBody)
            }

            if (BuildConfig.DEBUG) Log.d(TAG, "deleteObject success")
            Unit
        }
    }

    suspend fun listObjects(
        prefix: String = "",
        delimiter: String = "",
        maxKeys: Int = 1000,
        continuationToken: String? = null,
    ): Result<S3ListResult> = withContext(Dispatchers.IO) {
        runCatching {
            config.requireValidEndpoint()
            val queryParams = mutableMapOf(
                "list-type" to "2",
                "max-keys" to maxKeys.toString(),
            )
            if (prefix.isNotEmpty()) queryParams["prefix"] = prefix
            if (delimiter.isNotEmpty()) queryParams["delimiter"] = delimiter
            continuationToken?.let { queryParams["continuation-token"] = it }

            val signed = AwsSignatureV4.sign(
                config = config,
                method = "GET",
                path = "/",
                queryParams = queryParams,
            )

            val response: HttpResponse = httpClient.request(signed.url) {
                method = HttpMethod.Get
                headers {
                    signed.headers.forEach { (k, v) -> append(k, v) }
                }
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readBoundedS3Text(
                    S3_MAX_ERROR_BODY_BYTES,
                    "S3 listObjects error response (${response.status})",
                )
                Log.e(TAG, "listObjects failed: ${response.status}")
                throw S3Exception("Failed to list objects: ${response.status}", errorBody)
            }

            val xmlBody = response.readBoundedS3Text(
                S3_MAX_LIST_RESPONSE_BYTES,
                "S3 listObjects XML response",
            )
            parseListObjectsResponse(xmlBody)
        }
    }

    private fun File.sha256Hex(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun parseListObjectsResponse(xml: String): S3ListResult {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))

        val objects = mutableListOf<S3Object>()
        val commonPrefixes = mutableListOf<String>()
        var isTruncated = false
        var nextContinuationToken: String? = null
        var keyCount = 0

        var currentKey: String? = null
        var currentSize: Long = 0
        var currentEtag: String? = null
        var currentLastModified: Instant? = null
        var currentStorageClass: String? = null
        var currentPrefix: String? = null

        var inContents = false
        var inCommonPrefixes = false
        var currentTag: String? = null
        val textBuilder = StringBuilder()

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name
                    textBuilder.setLength(0)
                    when (parser.name) {
                        "Contents" -> {
                            inContents = true
                            currentKey = null
                            currentSize = 0
                            currentEtag = null
                            currentLastModified = null
                            currentStorageClass = null
                        }

                        "CommonPrefixes" -> {
                            inCommonPrefixes = true
                            currentPrefix = null
                        }
                    }
                }

                XmlPullParser.TEXT -> {
                    // XML parsers may split a text node across multiple TEXT events
                    // (entities, CDATA, chunk boundaries); accumulate before consuming.
                    parser.text?.let { textBuilder.append(it) }
                }

                XmlPullParser.END_TAG -> {
                    val tag = parser.name
                    val text = textBuilder.toString().trim()
                    if (text.isNotEmpty()) {
                        when {
                            inContents -> {
                                when (tag) {
                                    "Key" -> currentKey = text
                                    "Size" -> currentSize = text.toLongOrNull() ?: 0
                                    "ETag" -> currentEtag = text.trim('"')
                                    "LastModified" -> currentLastModified =
                                        runCatching { Instant.parse(text) }.getOrNull()

                                    "StorageClass" -> currentStorageClass = text
                                }
                            }

                            inCommonPrefixes -> {
                                if (tag == "Prefix") currentPrefix = text
                            }

                            else -> {
                                when (tag) {
                                    "IsTruncated" -> isTruncated = text.toBoolean()
                                    "NextContinuationToken" -> nextContinuationToken = text
                                    "KeyCount" -> keyCount = text.toIntOrNull() ?: 0
                                }
                            }
                        }
                    }
                    when (tag) {
                        "Contents" -> {
                            currentKey?.let { key ->
                                objects.add(
                                    S3Object(
                                        key = key,
                                        size = currentSize,
                                        etag = currentEtag,
                                        lastModified = currentLastModified,
                                        storageClass = currentStorageClass,
                                    )
                                )
                            }
                            inContents = false
                        }

                        "CommonPrefixes" -> {
                            currentPrefix?.let { commonPrefixes.add(it) }
                            inCommonPrefixes = false
                        }
                    }
                    currentTag = null
                    textBuilder.setLength(0)
                }
            }
            parser.next()
        }

        return S3ListResult(
            objects = objects,
            commonPrefixes = commonPrefixes,
            isTruncated = isTruncated,
            nextContinuationToken = nextContinuationToken,
            keyCount = if (keyCount > 0) keyCount else objects.size,
        )
    }
}

data class S3Object(
    val key: String,
    val size: Long,
    val etag: String?,
    val lastModified: Instant?,
    val storageClass: String?,
)

data class S3ListResult(
    val objects: List<S3Object>,
    val commonPrefixes: List<String>,
    val isTruncated: Boolean,
    val nextContinuationToken: String?,
    val keyCount: Int,
)

class S3Exception(
    message: String,
    val responseBody: String,
) : Exception(message)
