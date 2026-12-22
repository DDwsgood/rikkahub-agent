package me.rerere.rikkahub.ui.pages.bot

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant

/**
 * Resolves a `search_web` citation id to its URL from executed tool outputs in the transcript.
 * Used by task detail cards so citations in summaries/artifacts remain clickable.
 */
internal fun resolveCitationUrl(messages: List<UIMessage>, citationId: String): String? {
    if (citationId.isBlank()) return null
    for (message in messages) {
        for (part in message.parts) {
            if (part !is UIMessagePart.Tool || part.toolName != "search_web" || !part.isExecuted) continue
            val outputText = part.output.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
            val root = runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject }.getOrNull()
                ?: continue
            val allItems = buildList {
                root["items"]?.jsonArray?.let { addAll(it) }
                root["searches"]?.jsonArray?.forEach { searchEl ->
                    runCatching { searchEl.jsonObject["items"]?.jsonArray }.getOrNull()?.let { addAll(it) }
                }
            }
            for (item in allItems) {
                val obj = runCatching { item.jsonObject }.getOrNull() ?: continue
                val id = obj["id"]?.jsonPrimitive?.content ?: continue
                val url = obj["url"]?.jsonPrimitive?.content ?: continue
                if (id == citationId) return url
            }
        }
    }
    return null
}
