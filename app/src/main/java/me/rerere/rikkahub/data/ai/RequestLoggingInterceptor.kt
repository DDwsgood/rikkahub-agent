package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.common.android.LogEntry
import me.rerere.common.android.Logging
import okhttp3.Interceptor
import okhttp3.Response
import okio.Buffer
import okio.Sink
import okio.Timeout
import okio.buffer

class RequestLoggingInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (!Logging.isRequestLoggingEnabled()) {
            return chain.proceed(chain.request())
        }

        val request = chain.request()
        val startTime = System.currentTimeMillis()

        val requestHeaders = request.headers.toMap()
        val contentType = request.body?.contentType()?.toString()
        val requestBody = captureRequestBody(request.body, contentType)

        val response: Response
        var error: String? = null

        try {
            response = chain.proceed(request)
        } catch (e: Exception) {
            error = RequestLogRedaction.redactText(e.message ?: e.javaClass.simpleName)
            Logging.logRequest(
                LogEntry.RequestLog(
                    tag = "HTTP",
                    url = RequestLogRedaction.redactUrl(request.url.toString()),
                    method = request.method,
                    requestHeaders = requestHeaders,
                    requestBody = requestBody,
                    error = error
                )
            )
            throw e
        }

        val durationMs = System.currentTimeMillis() - startTime
        val responseHeaders = response.headers.toMap()

        Logging.logRequest(
            LogEntry.RequestLog(
                tag = "HTTP",
                url = RequestLogRedaction.redactUrl(request.url.toString()),
                method = request.method,
                requestHeaders = requestHeaders,
                requestBody = requestBody,
                responseCode = response.code,
                responseHeaders = responseHeaders,
                durationMs = durationMs,
                error = error
            )
        )

        return response
    }

    private fun captureRequestBody(body: okhttp3.RequestBody?, contentType: String?): String? {
        if (body == null) return null
        // Writing a one-shot or duplex body just to observe it would consume the stream
        // before OkHttp sends the real request. Never touch those bodies.
        if (body.isOneShot()) return "[request body omitted: one-shot stream]"
        if (body.isDuplex()) return "[request body omitted: duplex stream]"
        val contentLength = runCatching { body.contentLength() }.getOrDefault(-1L)
        if (contentLength > RequestLogRedaction.MAX_REQUEST_BODY_BYTES) {
            return "[request body omitted: $contentLength bytes]"
        }
        val raw = try {
            val capped = CappedSink(RequestLogRedaction.MAX_REQUEST_BODY_BYTES)
            val buffered = capped.buffer()
            body.writeTo(buffered)
            buffered.flush()
            val bytes = capped.buffer.readByteArray()
            val text = bytes.toString(Charsets.UTF_8)
            if (capped.truncated) "$text\n…[truncated]" else text
        } catch (_: Throwable) {
            return "[request body unavailable]"
        }
        return RequestLogRedaction.redactBody(raw, contentType)
    }

    private fun okhttp3.Headers.toMap(): Map<String, String> {
        return names().associateWith { name ->
            if (isSensitiveHeader(name)) {
                "██"
            } else {
                get(name) ?: ""
            }
        }
    }

    companion object {
        private val SENSITIVE_HEADER_NAMES = setOf(
            "authorization",
            "proxy-authorization",
            "x-api-key",
            "api-key",
            "x-goog-api-key",
            "x-auth-token",
            "x-access-token",
            "x-session-token",
            "cookie",
            "set-cookie",
        )

        internal fun isSensitiveHeader(name: String): Boolean {
            val lower = name.lowercase()
            return lower in SENSITIVE_HEADER_NAMES ||
                lower.endsWith("-api-key") ||
                lower.endsWith("-token") ||
                lower.contains("secret") ||
                lower.contains("password") ||
                lower.contains("credential")
        }
    }
}

/**
 * Caps how much of an outgoing request body is read into the in-memory log, preventing
 * large uploads/streaming requests from being buffered in full just for logging.
 */
private class CappedSink(private val maxBytes: Int) : Sink {
    val buffer = Buffer()
    var truncated: Boolean = false
        private set

    override fun write(source: Buffer, byteCount: Long) {
        val remaining = (maxBytes.toLong() - buffer.size).coerceAtLeast(0L)
        if (remaining > 0L) {
            val toRead = minOf(byteCount, remaining)
            buffer.write(source, toRead)
            if (toRead < byteCount) {
                source.skip(byteCount - toRead)
                truncated = true
            }
        } else {
            source.skip(byteCount)
            truncated = true
        }
    }

    override fun flush() = Unit
    override fun timeout(): Timeout = Timeout.NONE
    override fun close() = Unit
}

/**
 * Shared redaction/limits for request logs. Applied at capture time in
 * [RequestLoggingInterceptor] and defensively again in the log viewer/copy path so a raw
 * URL token, query secret or request body secret never reaches the UI or clipboard.
 */
internal object RequestLogRedaction {
    const val MAX_REQUEST_BODY_BYTES: Int = 64 * 1024
    const val MAX_REQUEST_BODY_CHARS: Int = 16 * 1024
    private const val MAX_ERROR_CHARS: Int = 1_000

    private val SENSITIVE_KEY_REGEX = Regex(
        "(?:pass(?:word)?|secret|token|credential|cookie|authorization|api[_-]?key|private[_-]?key|access[_-]?key|session[_-]?token|core[_-]?memory|\\bkey\\b)",
        RegexOption.IGNORE_CASE,
    )
    private val PRIVATE_KEY_REGEX = Regex(
        "-----BEGIN (?:[A-Z ]+)?PRIVATE KEY-----[\\s\\S]*?-----END (?:[A-Z ]+)?PRIVATE KEY-----",
    )
    private val AUTH_SCHEME_REGEX = Regex("\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]+", RegexOption.IGNORE_CASE)
    private val SENSITIVE_JSON_REGEX = Regex(
        "(\"[^\"]*(?:pass(?:word)?|secret|token|credential|cookie|authorization|api[_-]?key|private[_-]?key|\\bkey\\b)[^\"]*\"\\s*:\\s*)\"[^\"]*\"",
        RegexOption.IGNORE_CASE,
    )
    private val SENSITIVE_HEADER_LINE_REGEX = Regex(
        "(?im)^([ \\t]*(?:cookie|set-cookie|x-api-key|api-key|x-goog-api-key|authorization|proxy-authorization|x-auth-token|x-access-token|x-gitlab-token|private-token)[ \\t]*:[ \\t]*).*$"
    )
    private val SENSITIVE_ASSIGNMENT_REGEX = Regex(
        "((?:access[_-]?token|api[_-]?key|token|password|secret|auth|signature|cookie)\\s*=\\s*)(?:\"[^\"]*\"|'[^']*'|[^&\\s]+)",
        RegexOption.IGNORE_CASE,
    )

    fun redactUrl(raw: String): String {
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd < 0) return redactUnboundedText(raw)
        val authorityStart = schemeEnd + 3
        val slash = raw.indexOf('/', startIndex = authorityStart).let { if (it < 0) raw.length else it }
        val queryStart = raw.indexOf('?', startIndex = authorityStart).let { if (it < 0) raw.length else it }
        val fragmentStart = raw.indexOf('#', startIndex = authorityStart).let { if (it < 0) raw.length else it }
        val authorityEnd = minOf(slash, queryStart, fragmentStart)
        val at = raw.indexOf('@', startIndex = authorityStart)
        val beforeQuery = if (at in authorityStart until authorityEnd) {
            raw.substring(0, authorityStart) + "***@" + raw.substring(at + 1, queryStart)
        } else {
            raw.substring(0, queryStart)
        }
        if (queryStart >= raw.length) {
            return redactUnboundedText(beforeQuery + raw.substring(queryStart))
        }
        val queryEnd = queryStart + 1
        val query = raw.substring(queryEnd, fragmentStart)
        val redactedQuery = query.split('&').joinToString("&") { pair ->
            val separator = pair.indexOf('=')
            if (separator < 0) pair else {
                val name = pair.substring(0, separator)
                val value = pair.substring(separator + 1)
                val decodedName = runCatching { java.net.URLDecoder.decode(name, "UTF-8") }
                    .getOrDefault(name)
                if (SENSITIVE_KEY_REGEX.containsMatchIn(decodedName) ||
                    SENSITIVE_KEY_REGEX.containsMatchIn(value)
                ) {
                    "$name=[REDACTED]"
                } else {
                    pair
                }
            }
        }
        return redactUnboundedText(beforeQuery + "?" + redactedQuery + raw.substring(fragmentStart))
    }

    private fun redactUnboundedText(raw: String): String =
        raw
            .replace(PRIVATE_KEY_REGEX, "[REDACTED PRIVATE KEY]")
            .replace(AUTH_SCHEME_REGEX, "$1 [REDACTED]")
            .replace(SENSITIVE_JSON_REGEX, "$1\"[REDACTED]\"")
            .replace(SENSITIVE_HEADER_LINE_REGEX, "$1[REDACTED]")
            .replace(SENSITIVE_ASSIGNMENT_REGEX, "$1[REDACTED]")

    fun redactText(raw: String): String {
        val redacted = redactUnboundedText(raw)
        return if (redacted.length > MAX_ERROR_CHARS) {
            redacted.take(MAX_ERROR_CHARS) + " [TRUNCATED]"
        } else {
            redacted
        }
    }

    fun redactBody(raw: String?, contentType: String?): String? {
        if (raw == null) return null
        val lowerType = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val isBinaryType = lowerType.startsWith("image/") ||
            lowerType.startsWith("audio/") ||
            lowerType.startsWith("video/") ||
            lowerType == "application/octet-stream" ||
            lowerType == "application/pdf" ||
            lowerType == "application/zip" ||
            lowerType.startsWith("multipart/")
        if (isBinaryType && !raw.startsWith("[")) {
            return "[binary request body omitted: ${raw.length} chars]"
        }
        val trimmed = raw.trimStart()
        val looksJson = lowerType.contains("json") || trimmed.startsWith("{") || trimmed.startsWith("[")
        val redacted = if (looksJson) {
            runCatching {
                val element = Json.parseToJsonElement(raw)
                redactJsonElement(element).toString()
            }.getOrElse { redactUnboundedText(raw) }
        } else {
            redactUnboundedText(raw)
        }
        return if (redacted.length > MAX_REQUEST_BODY_CHARS) {
            redacted.take(MAX_REQUEST_BODY_CHARS) + " [TRUNCATED]"
        } else {
            redacted
        }
    }

    private fun redactJsonElement(element: JsonElement, key: String? = null): JsonElement {
        if (key != null && SENSITIVE_KEY_REGEX.containsMatchIn(key)) {
            return JsonPrimitive("[REDACTED]")
        }
        return when (element) {
            is JsonObject -> {
                val headerName = (element["name"] as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.content
                val sensitiveHeader = headerName != null && SENSITIVE_KEY_REGEX.containsMatchIn(headerName)
                JsonObject(element.mapValues { (childKey, childValue) ->
                    if (sensitiveHeader && childKey == "value") JsonPrimitive("[REDACTED]")
                    else redactJsonElement(childValue, childKey)
                })
            }

            is JsonArray -> JsonArray(element.map { redactJsonElement(it) })
            is JsonPrimitive -> if (element.isString) JsonPrimitive(redactUnboundedText(element.content)) else element
            JsonNull -> JsonNull
        }
    }
}
