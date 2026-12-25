package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * Pure helpers for ChatService.generateTitle and zero-LLM scratchpad auto-titling.
 * Extracted so a title always ends up set, even when the fast model is unavailable,
 * fails, or intentionally skipped (e.g. Scratchpad sessions).
 */
internal const val TITLE_FALLBACK_MAX_CHARS = 60
internal const val SCRATCHPAD_TITLE_MAX_CHARS = 20

private val DEFAULT_SCRATCHPAD_TITLES = setOf(
    "temporary chat",
    "临时对话",
    "臨時對話",
    "一时チャット",
    "一時チャット",
    "임시 대화",
    "временный чат",
)

/** First non-blank line of the first USER message, trimmed and capped; null when none. */
internal fun titleFallbackFrom(messages: List<UIMessage>): String? {
    val firstUserMessage = messages.firstOrNull { it.role == MessageRole.USER } ?: return null
    val firstNonBlankLine = firstUserMessage.toText()
        .lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() }
        ?: return null
    return firstNonBlankLine
        .replace(Regex("\\s+"), " ")
        .take(TITLE_FALLBACK_MAX_CHARS)
}

/**
 * Derives a concise scratchpad title directly from the user's first message without
 * invoking any LLM. Takes the first non-blank line, collapses whitespace, and caps to
 * [maxChars] characters (appending an ellipsis when truncated).
 */
internal fun scratchpadTitleFromParts(
    parts: List<UIMessagePart>,
    maxChars: Int = SCRATCHPAD_TITLE_MAX_CHARS,
): String? {
    val textLine = parts
        .filterIsInstance<UIMessagePart.Text>()
        .asSequence()
        .flatMap { it.text.lineSequence() }
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() }
        ?.replace(Regex("\\s+"), " ")
    if (!textLine.isNullOrBlank()) {
        return if (textLine.length > maxChars) {
            textLine.take(maxChars).trimEnd() + "…"
        } else {
            textLine
        }
    }
    val docName = parts.filterIsInstance<UIMessagePart.Document>()
        .firstOrNull { it.fileName.isNotBlank() }
        ?.fileName
        ?.trim()
    if (!docName.isNullOrBlank()) {
        return if (docName.length > maxChars) docName.take(maxChars).trimEnd() + "…" else docName
    }
    return null
}

/** Returns true when a scratchpad still holds no user-meaningful title yet. */
internal fun isUnsetScratchpadTitle(title: String?): Boolean {
    val normalized = title?.trim().orEmpty()
    return normalized.isEmpty() || normalized.lowercase() in DEFAULT_SCRATCHPAD_TITLES
}

/** Background generation must not clobber a title the user or an earlier run already set. */
internal fun shouldWriteTitle(force: Boolean, storedTitle: String): Boolean = force || storedTitle.isBlank()
