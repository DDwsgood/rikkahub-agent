package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.time.Clock
import kotlin.time.Instant

// Matches only a leading think block; a loop below consumes multiple consecutive leading
// blocks while leaving literal <think> occurrences in the visible answer intact.
private val THINKING_REGEX = Regex("\\A\\s*<think>([\\s\\S]*?)(</think>|$)")

// 部分供应商不会返回reasoning parts, 所以需要这个transformer
object ThinkTagTransformer : OutputMessageTransformer {
    override suspend fun visualTransform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.transformThinkTags(
            now = Clock.System.now(),
            generationFinished = false,
        )
    }

    override suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.transformThinkTags(
            now = Clock.System.now(),
            generationFinished = true,
        )
    }
}

internal fun List<UIMessage>.transformThinkTags(
    now: Instant,
    generationFinished: Boolean,
): List<UIMessage> = map { message ->
    if (message.role != MessageRole.ASSISTANT) {
        return@map message
    }
    val working = if (generationFinished && message.hasPart<UIMessagePart.Reasoning>()) {
        message.copy(
            parts = message.parts.map { part ->
                if (part is UIMessagePart.Reasoning && part.finishedAt == null) {
                    part.copy(finishedAt = now)
                } else {
                    part
                }
            }
        )
    } else {
        message
    }

    val textPartIndex = working.parts.indexOfFirst { part ->
        part is UIMessagePart.Text && part.text.isNotBlank()
    }
    val textPart = working.parts.getOrNull(textPartIndex) as? UIMessagePart.Text
        ?: return@map working
    // Visual transforms run on every stream tick; ordinary answers without a leading tag
    // should not run the multiline regex over the growing text.
    if (!textPart.text.hasLeadingThinkTag()) return@map working

    var remaining = textPart.text
    val reasoningBlocks = mutableListOf<String>()
    var sawClosed = false
    loop@ while (true) {
        val match = THINKING_REGEX.find(remaining) ?: break@loop
        val closed = match.groups[2]?.value == "</think>"
        val block = match.groupValues[1]
        if (block.isNotEmpty() || closed) reasoningBlocks += block.trim()
        sawClosed = sawClosed || closed
        remaining = remaining.removeRange(match.range)
        if (!closed) break@loop
    }

    if (reasoningBlocks.isEmpty()) {
        return@map working
    }

    val reasoning = UIMessagePart.Reasoning(
        reasoning = reasoningBlocks.joinToString("\n").trim(),
        createdAt = working.createdAt.toInstant(timeZone = TimeZone.UTC),
        finishedAt = if (generationFinished || sawClosed) now else null,
    )
    val strippedText = remaining.trimStart()
    val newParts = buildList {
        addAll(working.parts.subList(0, textPartIndex))
        add(reasoning)
        if (strippedText.isNotEmpty()) {
            add(textPart.copy(text = strippedText))
        }
        addAll(working.parts.subList(textPartIndex + 1, working.parts.size))
    }
    working.copy(parts = newParts)
}

private fun String.hasLeadingThinkTag(): Boolean {
    var index = 0
    while (index < length && this[index].isWhitespace()) index++
    return startsWith("<think>", index)
}
