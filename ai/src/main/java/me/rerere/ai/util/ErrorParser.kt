package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private const val MAX_RAW_ERROR_LENGTH = 500

class HttpException(
    message: String,
    val statusCode: Int? = null,
    val retryAfterMs: Long? = null,
    cause: Throwable? = null,
    /** OpenRouter's `error.metadata.limit_source`, e.g. `openrouter_admission_control`. */
    val limitSource: String? = null,
) : RuntimeException(message, cause)

private fun JsonObject.findLimitSource(): String? {
    val metadata = this["metadata"] as? JsonObject
    val direct = (metadata?.get("limit_source") as? JsonPrimitive)?.contentOrNull
    if (direct != null) return direct
    return values.asSequence()
        .mapNotNull { child ->
            when (child) {
                is JsonObject -> child.findLimitSource()
                is JsonArray -> child.asSequence()
                    .mapNotNull { (it as? JsonObject)?.findLimitSource() }
                    .firstOrNull()
                else -> null
            }
        }
        .firstOrNull()
}

private fun StringBuilder.appendBoundedJsonString(value: String, maxLength: Int) {
    append('"')
    for (ch in value) {
        if (length >= maxLength) return
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    if (length < maxLength) append('"')
}

private fun appendBoundedJsonElement(
    out: StringBuilder,
    element: JsonElement,
    depth: Int,
    maxLength: Int,
) {
    if (out.length >= maxLength) return
    when (element) {
        is JsonObject -> {
            if (depth >= 20) {
                out.append('…')
                return
            }
            out.append('{')
            var first = true
            for ((key, value) in element) {
                if (out.length >= maxLength) break
                if (!first) out.append(',')
                first = false
                out.appendBoundedJsonString(key, maxLength)
                if (out.length >= maxLength) break
                out.append(':')
                appendBoundedJsonElement(out, value, depth + 1, maxLength)
            }
            if (out.length < maxLength) out.append('}')
        }

        is JsonArray -> {
            if (depth >= 20) {
                out.append('…')
                return
            }
            out.append('[')
            var first = true
            for (item in element) {
                if (out.length >= maxLength) break
                if (!first) out.append(',')
                first = false
                appendBoundedJsonElement(out, item, depth + 1, maxLength)
            }
            if (out.length < maxLength) out.append(']')
        }

        is JsonPrimitive -> {
            if (element.isString) {
                out.appendBoundedJsonString(element.content, maxLength)
            } else {
                val raw = element.content
                val remaining = maxLength - out.length
                if (remaining > 0) out.append(raw, 0, minOf(raw.length, remaining))
            }
        }
    }
}

/**
 * Bounded compact JSON encoding for error payloads without a standard message field. This
 * avoids materializing a huge Json.encodeToString string before truncation.
 */
private fun JsonElement.boundedJsonString(maxLength: Int = MAX_RAW_ERROR_LENGTH): String {
    val out = StringBuilder(minOf(maxLength, 128))
    appendBoundedJsonElement(out, this, depth = 0, maxLength = maxLength)
    return out.toString().take(maxLength)
}

fun JsonElement.parseErrorDetail(
    statusCode: Int? = null,
    retryAfterMs: Long? = null,
    limitSource: String? = null,
): HttpException {
    return when (this) {
        is JsonObject -> {
            val resolvedLimitSource = limitSource ?: findLimitSource()
            // 尝试获取常见的错误字段
            val errorFields = listOf("error", "detail", "message", "description")

            // 查找第一个存在的错误字段
            val foundField = errorFields.firstOrNull { this[it] != null }

            if (foundField != null) {
                // 递归解析找到的字段值
                this[foundField]!!.parseErrorDetail(
                    statusCode = statusCode,
                    retryAfterMs = retryAfterMs,
                    limitSource = resolvedLimitSource,
                )
            } else {
                // 如果没有找到任何错误字段，有界序列化整个对象（避免先生成无界大字符串）
                HttpException(
                    boundedJsonString(MAX_RAW_ERROR_LENGTH),
                    statusCode = statusCode,
                    retryAfterMs = retryAfterMs,
                    limitSource = resolvedLimitSource,
                )
            }
        }

        is JsonArray -> {
            if (this.isEmpty()) {
                HttpException(
                    "Unknown error: Empty JSON array",
                    statusCode = statusCode,
                    retryAfterMs = retryAfterMs,
                    limitSource = limitSource,
                )
            } else {
                // 递归解析数组的第一个元素
                this.first().parseErrorDetail(
                    statusCode = statusCode,
                    retryAfterMs = retryAfterMs,
                    limitSource = limitSource,
                )
            }
        }

        is JsonPrimitive -> {
            // 对于基本类型，直接使用其内容 (covers JsonNull too — it's a JsonPrimitive subclass)
            HttpException(
                this.jsonPrimitive.content.take(MAX_RAW_ERROR_LENGTH),
                statusCode = statusCode,
                retryAfterMs = retryAfterMs,
                limitSource = limitSource,
            )
        }
    }
}

/**
 * Parse an HTTP `Retry-After` header into a delay in milliseconds. Supports both the
 * delay-seconds form (`Retry-After: 3`) and the IMF-fixdate form
 * (`Retry-After: Wed, 21 Oct 2015 07:28:00 GMT`). Returns null for missing/invalid values.
 */
fun parseRetryAfterMs(value: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    val trimmed = value?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    trimmed.toLongOrNull()?.let { seconds ->
        return if (seconds >= 0L) seconds * 1000L else null
    }
    val timestampMs = runCatching {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
            isLenient = false
        }.parse(trimmed)?.time
    }.getOrNull() ?: return null
    return (timestampMs - nowMs).coerceAtLeast(0L)
}

/**
 * Build a non-null, classification-friendly exception for a failed SSE/HTTP stream.
 *
 * When the response carries an HTTP status (for example the non-2xx response that OkHttp
 * reports to `EventSourceListener.onFailure` with a null throwable), the returned
 * [HttpException] keeps both `statusCode` and `retryAfterMs` so retry policies can tell a
 * deterministic 400/401/403 apart from a retryable 429/5xx. Non-JSON/HTML error bodies are
 * preserved in the message instead of turning into an empty successful stream.
 */
fun buildStreamFailureException(
    transportFailure: Throwable?,
    statusCode: Int?,
    responseBody: String?,
    retryAfterMs: Long? = null,
    limitSource: String? = null,
): Throwable {
    val existingHttp = transportFailure as? HttpException
    val httpStatus = statusCode?.takeIf { it > 0 } ?: existingHttp?.statusCode
    val retryAfter = retryAfterMs ?: existingHttp?.retryAfterMs
    val effectiveLimitSource = limitSource ?: existingHttp?.limitSource

    if (!responseBody.isNullOrBlank()) {
        val parsed = runCatching {
            val trimmedBody = responseBody.trim()
            val element = Json.parseToJsonElement(trimmedBody)
            // Non-JSON bodies (HTML/plain text) can be parsed as a bare JsonPrimitive by
            // kotlinx.serialization; only structured JSON objects/arrays are provider errors.
            if (element !is JsonObject && element !is JsonArray) {
                return@runCatching null
            }
            element.parseErrorDetail(
                statusCode = httpStatus,
                retryAfterMs = retryAfter,
                limitSource = effectiveLimitSource,
            )
        }.getOrNull()
        if (parsed != null) {
            return if (transportFailure != null) {
                HttpException(
                    message = (parsed.message ?: "HTTP error").take(MAX_RAW_ERROR_LENGTH),
                    statusCode = parsed.statusCode ?: httpStatus,
                    retryAfterMs = parsed.retryAfterMs ?: retryAfter,
                    cause = transportFailure,
                    limitSource = parsed.limitSource ?: effectiveLimitSource,
                )
            } else {
                parsed
            }
        }
    }

    if (responseBody.isNullOrBlank() && statusCode == null) {
        return transportFailure ?: IOException("Response stream failed")
    }

    val header = buildString {
        append("Response stream failed")
        if (httpStatus != null) append(" (HTTP $httpStatus)")
    }
    val rawDetail = responseBody?.trim()?.takeIf { it.isNotEmpty() }
        ?: transportFailure?.message?.trim()?.takeIf { it.isNotEmpty() }
    val message = if (rawDetail != null) {
        val separator = ": "
        val detailBudget = (MAX_RAW_ERROR_LENGTH - header.length - separator.length).coerceAtLeast(0)
        header + separator + rawDetail.take(detailBudget)
    } else {
        header
    }.take(MAX_RAW_ERROR_LENGTH)
    return HttpException(
        message = message,
        statusCode = httpStatus,
        retryAfterMs = retryAfter,
        cause = transportFailure,
        limitSource = effectiveLimitSource,
    )
}
