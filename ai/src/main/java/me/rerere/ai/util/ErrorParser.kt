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
                // 如果没有找到任何错误字段，序列化整个对象
                HttpException(
                    Json.encodeToString(JsonElement.serializer(), this),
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
                this.jsonPrimitive.content,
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
                    message = parsed.message ?: "HTTP error",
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

    val message = buildString {
        append("Response stream failed")
        if (httpStatus != null) append(" (HTTP $httpStatus)")
        val detail = responseBody?.trim()?.takeIf { it.isNotEmpty() }
            ?.take(MAX_RAW_ERROR_LENGTH)
            ?: transportFailure?.message?.trim()?.takeIf { it.isNotEmpty() }
                ?.take(MAX_RAW_ERROR_LENGTH)
        if (detail != null) {
            append(": ")
            append(detail)
        }
    }
    return HttpException(
        message = message,
        statusCode = httpStatus,
        retryAfterMs = retryAfter,
        cause = transportFailure,
        limitSource = effectiveLimitSource,
    )
}
