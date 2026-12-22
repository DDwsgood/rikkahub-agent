package me.rerere.rikkahub.ui.pages.extensions

import me.rerere.rikkahub.data.model.AssistantRegex

internal fun isValidRegexPattern(pattern: String, caseSensitive: Boolean = false): Boolean {
    if (pattern.isEmpty()) return true
    return runCatching {
        Regex(pattern, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
    }.isSuccess
}

/**
 * Adds a trimmed keyword if non-blank and not already present. Returns null when rejected so
 * callers can keep the text field untouched and show feedback.
 */
internal fun addPromptKeyword(keywords: List<String>, candidate: String): List<String>? {
    val trimmed = candidate.trim()
    if (trimmed.isEmpty()) return null
    if (keywords.any { it == trimmed }) return null
    return keywords + trimmed
}

internal fun validateAssistantRegex(regex: AssistantRegex): Boolean {
    return regex.name.isNotBlank() &&
        regex.findRegex.isNotBlank() &&
        isValidRegexPattern(regex.findRegex, caseSensitive = true)
}
