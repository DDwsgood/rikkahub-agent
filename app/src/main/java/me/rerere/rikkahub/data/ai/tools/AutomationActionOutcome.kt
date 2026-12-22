package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.UIMessagePart

/**
 * Reason a tool reported failure in its own result, or null when the action succeeded.
 *
 * Tools return expected failures (permission off, file missing) as a JSON envelope instead of
 * throwing. Only top-level status fields of that envelope count: plain text and nested data may
 * legitimately contain words such as "error".
 */
internal fun automationActionFailure(output: List<UIMessagePart>): String? =
    output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { part ->
        val text = part.text.trim()
        if (!text.startsWith("{")) return@firstNotNullOfOrNull null
        (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject)?.let(::envelopeFailure)
    }

private fun envelopeFailure(envelope: JsonObject): String? {
    val explicit = envelope.boolean("success") ?: envelope.boolean("ok")
    val error = envelope["error"]?.takeIf(::isErrorValue)
    val exitCode = ((envelope["exit_code"] ?: envelope["exitCode"]) as? JsonPrimitive)?.intOrNull
    val timedOut = envelope.boolean("timedOut") ?: envelope.boolean("timed_out")
    val failedItems = (envelope["failed"] as? JsonArray)?.size ?: 0
    val failed = when {
        explicit != null -> !explicit
        else -> error != null || timedOut == true || (exitCode != null && exitCode != 0) || failedItems > 0
    }
    if (!failed) return null
    val detail = listOf("detail", "reason").firstNotNullOfOrNull { key ->
        (envelope[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }
    val summary = when {
        error != null -> (error as? JsonPrimitive)?.contentOrNull ?: error.toString()
        timedOut == true -> "timed out"
        exitCode != null && exitCode != 0 -> "exit code $exitCode"
        failedItems > 0 -> "$failedItems item(s) failed"
        else -> "tool reported failure"
    }
    return if (detail != null && detail != summary) "$summary ($detail)" else summary
}

private fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun isErrorValue(value: JsonElement): Boolean = when (value) {
    is JsonNull -> false
    is JsonPrimitive -> value.contentOrNull.let { !it.isNullOrBlank() && it != "false" }
    else -> true
}
