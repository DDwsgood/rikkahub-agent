package me.rerere.rikkahub.service

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.accumulated
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.ConversationRedactor

/**
 * Pure presentation helpers shared by TelegramBotService when rendering assistant messages,
 * approval cards, and live-edit footers to Telegram. All functions are state-free — the only
 * input is the message / numeric value being formatted.
 *
 * `tokenUsageFooter` is the one exception: it takes the user's `showTokenUsage` display
 * preference as an explicit parameter instead of reading SettingsStore, so the formatter
 * stays pure and the service is the only thing that touches preferences.
 *
 * Privacy: every tool args/output/hint path is passed through [redactTelegramDisplay]
 * before truncation or display. JSON args are redacted structurally (sensitive keys keep
 * their field names but have their values replaced), while free-form strings also get
 * pattern-based scrubbing for PEM keys, URL userinfo, Bearer/auth headers, cookies, API
 * keys, passwords, and Telegram bot tokens.
 */

private val UNTERMINATED_PEM_REGEX = Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*""")
private val TELEGRAM_BOT_TOKEN_REGEX = Regex("""\d+:[A-Za-z0-9_-]{20,}(?![A-Za-z0-9_-])""")
// Password may itself contain '@' (malformed URL): greedy password group backtracks to the
// last '@' before the host segment (lookahead requires a non-@/non-slash host character).
private val URL_USERINFO_REGEX = Regex("""(?i)([a-z][a-z0-9+.-]*://)([^:@/\s]*):([^/\s?#]+)@(?=[^@/\s?#])""")
private val URL_QUERY_SECRET_REGEX = Regex(
    """(?i)([?&](?:token|access_token|refresh_token|id_token|key|api_key|apikey|secret|signature|sig|password|auth)=)([^&#\s"']+)""",
)
private val BEARER_TOKEN_REGEX = Regex("""(?i)\bBearer[ \t]+[A-Za-z0-9._~+/=-]+""")
private val CLI_SECRET_FLAG_REGEX = Regex(
    """(?i)(--[a-z0-9-]*(?:token|password|passwd|passphrase|secret|api-?key|private-?key)[a-z0-9-]*\s+)(?:"[^"\r\n]*"|'[^'\r\n]*'|\S+)""",
)
private val SENSITIVE_ASSIGNMENT_REGEX = Regex(
    """(?i)((?:["']?(?:authorization|proxy-authorization|www-authenticate|cookie|set-cookie|x-api-key|api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|id[_-]?token|auth[_-]?token|bot[_-]?token|session[_-]?token|csrf[_-]?token|token|secret[_-]?key|client[_-]?secret|webhook[_-]?secret|secret|password|passwd|pwd|passphrase|private[_-]?key|credentials?|auth|sig|signature|bearer)["']?\s*[:=]\s*))(?:"(?:[^"\\\r\n]|\\.)*"|'[^'\r\n]*'|[^\s,;}{\[\]\r\n]+)""",
)

private val SENSITIVE_KEY_EXACT = setOf(
    "token", "tokens", "password", "passwd", "pwd", "passphrase", "passcode",
    "secret", "secrets", "authorization", "proxyauthorization", "cookie", "setcookie",
    "cookies", "privatekey", "apikey", "xapikey", "accesstoken", "refreshtoken",
    "idtoken", "authtoken", "bottoken", "sessiontoken", "csrftoken", "secretkey",
    "clientsecret", "webhooksecret", "credential", "credentials", "privatekeypem",
    "auth", "sig", "signature", "bearer",
)
private val SENSITIVE_KEY_SUFFIXES = listOf(
    "token", "password", "passwd", "passphrase", "secret", "privatekey", "apikey",
    "credential", "credentials", "cookie", "authorization", "auth", "signature",
)
private val SENSITIVE_KEY_CONTAINS = listOf(
    "password", "passphrase", "privatekey", "apikey", "authorization", "cookie",
)
private val SENSITIVE_KEY_WORDS = setOf(
    "secret", "secrets", "token", "tokens", "password", "passwd", "passphrase",
    "auth", "authorization", "sig", "signature", "bearer", "cookie", "apikey",
    "credential", "credentials", "privatekey",
)
// Common token-accounting/limit metadata keys are harmless numbers, not credentials. Keep the
// exact/word/suffix sensitive rules for real token keys (token, auth, bearer, ...).
private val NON_SENSITIVE_TOKEN_METADATA_KEYS = setOf(
    "maxtokens", "maxoutputtokens", "maxcompletiontokens", "maxnewtokens", "maxtokencount",
    "prompttokens", "completiontokens", "totaltokens", "inputtokens", "outputtokens",
    "cachedtokens", "reasoningtokens", "contexttokens", "usedtokens", "remainingtokens",
    "tokencount", "tokencounts", "tokenusage", "tokenbudget", "tokenlimit", "tokensused",
    "prompttokencount", "completiontokencount", "totaltokencount", "inputtokencount",
    "outputtokencount", "maxcontexttokens",
)
private val CAMEL_CASE_BOUNDARY_REGEX = Regex("""([a-z0-9])([A-Z])""")

/**
 * Redact secrets from arbitrary tool args / output text before display to Telegram.
 * JSON objects/arrays are redacted structurally so field names stay readable; non-JSON
 * strings fall back to pattern-based scrubbing. Never returns the raw input if scrubbing
 * itself unexpectedly fails.
 */
internal fun redactTelegramDisplay(raw: String): String {
    if (raw.isEmpty()) return raw
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return raw
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
        if (parsed != null && (parsed is JsonObject || parsed is JsonArray)) {
            return runCatching { redactJsonElement(parsed, parentKeySensitive = false).toString() }
                .getOrElse { redactSensitiveText(raw) }
        }
    }
    return redactSensitiveText(raw)
}

private fun redactJsonElement(element: JsonElement, parentKeySensitive: Boolean): JsonElement = when (element) {
    is JsonObject -> {
        val nameSensitive = (element["name"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?.let(::isSensitiveTelegramKey) == true ||
            (element["key"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.contentOrNull
                ?.let(::isSensitiveTelegramKey) == true
        JsonObject(element.mapValues { (key, value) ->
            val childSensitive = parentKeySensitive || isSensitiveTelegramKey(key) ||
                (key.equals("value", ignoreCase = true) && nameSensitive)
            redactJsonElement(value, childSensitive)
        })
    }
    is JsonArray -> JsonArray(element.map { value ->
        redactJsonElement(value, parentKeySensitive)
    })
    is JsonPrimitive -> when {
        parentKeySensitive -> JsonPrimitive("[REDACTED]")
        element.isString -> JsonPrimitive(redactSensitiveText(element.content))
        else -> element
    }
}

private fun isSensitiveTelegramKey(key: String): Boolean {
    val normalized = key.lowercase().filter { it.isLetterOrDigit() }
    if (normalized.isEmpty()) return false
    if (normalized in NON_SENSITIVE_TOKEN_METADATA_KEYS) return false
    if (normalized in SENSITIVE_KEY_EXACT) return true
    if (SENSITIVE_KEY_SUFFIXES.any { normalized.endsWith(it) }) return true
    if (SENSITIVE_KEY_CONTAINS.any { normalized.contains(it) }) return true
    // Whole-word matching avoids false positives such as "secretary" while still catching
    // snake_case/kebab-case and camelCase variants like "db_secret_value" / "secretValue".
    val words = CAMEL_CASE_BOUNDARY_REGEX.replace(key, "\$1 \$2")
        .lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.isNotEmpty() }
    return words.any { it in SENSITIVE_KEY_WORDS }
}

private fun redactSensitiveText(raw: String): String {
    if (raw.isEmpty()) return raw
    return runCatching {
        var out = ConversationRedactor.redact(raw)
        out = UNTERMINATED_PEM_REGEX.replace(out, "[REDACTED_PRIVATE_KEY]")
        out = TELEGRAM_BOT_TOKEN_REGEX.replace(out, "[REDACTED_TOKEN]")
        out = URL_USERINFO_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]:[REDACTED]@" }
        out = URL_QUERY_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = BEARER_TOKEN_REGEX.replace(out, "Bearer [REDACTED]")
        out = CLI_SECRET_FLAG_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = SENSITIVE_ASSIGNMENT_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out
    }.getOrElse { "[REDACTED]" }
}

private fun elideTelegramDisplay(text: String, limit: Int): String {
    if (limit <= 0) return ""
    if (text.length <= limit) return text
    var end = limit
    if (text[end - 1].isHighSurrogate() && end < text.length && text[end].isLowSurrogate()) {
        end -= 1
    }
    if (end <= 0) end = minOf(limit, text.length)
    return text.substring(0, end) + "…"
}

internal fun assistantToolSummary(m: UIMessage): String = runCatching {
    buildAssistantToolSummary(m)
}.getOrElse {
    plainAssistantToolSummary(m)
}

private fun buildAssistantToolSummary(m: UIMessage): String {
    val tools = m.parts.filterIsInstance<UIMessagePart.Tool>()
    if (tools.isEmpty()) return ""
    val summary = buildString {
        append("🔧 Tools used:\n")
        tools.forEachIndexed { idx, t ->
            val outText = t.output.filterIsInstance<UIMessagePart.Text>()
                .joinToString("") { it.text }
            val (icon, hint) = classifyToolOutput(t.isExecuted, outText)
            val isLast = idx == tools.lastIndex
            val safeToolName = redactTelegramDisplay(t.toolName)
            if (!isLast) {
                // Earlier tool: compact one-liner.
                append(icon).append(' ').append(safeToolName)
                if (hint.isNotEmpty()) append(" — ").append(hint)
                append('\n')
            } else {
                // Latest tool: expanded view with redacted args + truncated output.
                append(icon).append(' ').append(safeToolName)
                if (hint.isNotEmpty()) append(" — ").append(hint)
                append('\n')
                val argsBlock = formatArgsForDisplay(t.input)
                if (argsBlock.isNotEmpty()) {
                    append("```\nin: ").append(argsBlock).append("\n```\n")
                }
                val outBlock = formatOutputForDisplay(outText, executed = t.isExecuted)
                if (outBlock.isNotEmpty()) {
                    append("```\nout: ").append(outBlock).append("\n```")
                }
            }
        }
    }.trimEnd()
    return redactTelegramDisplay(summary)
}

/** Last-resort summary used if structured classification/redaction ever throws. */
internal fun plainAssistantToolSummary(m: UIMessage): String = runCatching {
    val tools = m.parts.filterIsInstance<UIMessagePart.Tool>()
    if (tools.isEmpty()) {
        ""
    } else {
        buildString {
            append("🔧 Tools used:\n")
            tools.forEach { t ->
                val outText = t.output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
                val icon = if (!t.isExecuted) "🔄" else "✅"
                append(icon).append(' ').append(redactTelegramDisplay(t.toolName))
                if (outText.isBlank() && t.isExecuted) append(" — ok")
                append('\n')
            }
        }.trimEnd()
    }
}.getOrDefault("")

/**
 * Trim a tool's input JSON for display. Empty / "{}" args render as nothing so we
 * don't waste a code-block on a noise line. Secrets are redacted first, then anything
 * longer than 200 chars gets tail-elided.
 */
internal fun formatArgsForDisplay(rawInput: String): String {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty() || trimmed == "{}" || trimmed == "null") return ""
    val redacted = redactTelegramDisplay(trimmed)
    return elideTelegramDisplay(redacted, 200)
}

/**
 * Trim a tool's output for display. Returns "running…" while the tool is still in
 * flight (no output yet). Secrets are redacted before truncation to ~300 chars.
 */
internal fun formatOutputForDisplay(outText: String, executed: Boolean): String {
    if (!executed) return "running…"
    val trimmed = outText.trim()
    if (trimmed.isEmpty()) return ""
    val redacted = redactTelegramDisplay(trimmed)
    return elideTelegramDisplay(redacted, 300)
}

/**
 * Token-usage footer for the final reply. Mirrors the in-app ChatMessageNerdLine:
 * input tokens (with cached annotation if any), output tokens, tok/s, wall-clock.
 * Returns empty string when usage is missing or [showTokenUsage] is false.
 */
internal fun tokenUsageFooter(m: UIMessage, showTokenUsage: Boolean): String {
    val usage = m.usage?.accumulated() ?: return ""
    if (!showTokenUsage) return ""
    val parts = mutableListOf<String>()
    val input = if (usage.cachedTokens > 0) {
        "${compactNumber(usage.promptTokens)}↑ (${compactNumber(usage.cachedTokens)} cached)"
    } else {
        "${compactNumber(usage.promptTokens)}↑"
    }
    parts.add(input)
    parts.add("${compactNumber(usage.completionTokens)}↓")
    // tok/s + duration: only when both timestamps and a positive duration exist.
    val finishedAt = m.finishedAt
    val createdAt = m.createdAt
    if (finishedAt != null) {
        val zone = TimeZone.currentSystemDefault()
        val durMs = finishedAt.toInstant(zone).toEpochMilliseconds() -
            createdAt.toInstant(zone).toEpochMilliseconds()
        if (durMs > 0 && usage.completionTokens > 0) {
            val tps = usage.completionTokens.toDouble() / durMs.toDouble() * 1000.0
            parts.add(String.format(java.util.Locale.US, "%.1f tok/s", tps))
        }
        if (durMs > 0) {
            parts.add(formatDurationCompact(durMs))
        }
    }
    return "📊 " + parts.joinToString(" · ")
}

/** 1234 → "1.2K", 12_345_678 → "12.3M". Below 1000 returns the raw number. */
internal fun compactNumber(n: Int): String {
    if (n < 1_000) return n.toString()
    if (n < 1_000_000) return String.format(java.util.Locale.US, "%.1fK", n / 1_000.0)
    return String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0)
}

/** 1234 → "1.2s", 65_432 → "1m05s", 3_725_000 → "1h02m". */
internal fun formatDurationCompact(ms: Long): String {
    val totalSec = ms / 1000
    return when {
        totalSec < 60 -> String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
        totalSec < 3600 -> String.format(java.util.Locale.US, "%dm%02ds", totalSec / 60, totalSec % 60)
        else -> String.format(java.util.Locale.US, "%dh%02dm", totalSec / 3600, (totalSec % 3600) / 60)
    }
}

/**
 * Drops the noisy "/data/data/com.termux/files/usr/bin/bash: line N: " prefix that
 * Termux's bash adds to every stderr line. Without this every shell error reads:
 *   "/data/data/com.termux/files/usr/bin/bash: line 1: npm: command not found"
 * which buries the actual signal ("npm: command not found"). Best-effort regex; if no
 * match, returns the line unchanged.
 */
internal fun trimShellPrefix(line: String): String {
    val rx = Regex("""^(?:/[^:]*?bash|sh|/bin/[a-z]+):\s*line\s+\d+:\s*""")
    return rx.replaceFirst(line, "")
}

private fun JsonElement?.safePrimitiveContentOrNull(): String? =
    (this as? JsonPrimitive)?.contentOrNull

private fun JsonElement?.safePrimitiveIntOrNull(): Int? =
    (this as? JsonPrimitive)?.intOrNull

/**
 * Picks a status icon + one-line hint for a single tool result. Reads only well-known
 * envelope keys (success / error / exit_code / count / reason / file_path) so the
 * summary stays consistent across tools. Returns ("🔄", "running") for in-flight calls.
 *
 * Non-primitive values (object/array/bool/null/number) are handled without throwing;
 * the final hint is always redacted before returning.
 */
internal fun classifyToolOutput(executed: Boolean, raw: String): Pair<String, String> {
    if (!executed) return "🔄" to "running"
    if (raw.isBlank()) return "✅" to ""
    return runCatching {
        classifyToolOutputInternal(raw)
    }.getOrElse {
        // Redact the complete text FIRST so a secret crossing the 80-char elide boundary is
        // still recognized and scrubbed as a whole before truncation.
        val safe = redactTelegramDisplay(raw).replace('\n', ' ').trim()
        "✅" to elideTelegramDisplay(safe, 80)
    }
}

private fun classifyToolOutputInternal(raw: String): Pair<String, String> {
    // The output is conventionally a single JSON object string. Best-effort parse;
    // if it's not JSON we fall back to a length-capped preview.
    val obj = runCatching {
        Json.parseToJsonElement(raw).jsonObject
    }.getOrNull()
    if (obj == null) {
        val safe = redactTelegramDisplay(raw).replace('\n', ' ').trim()
        return "✅" to elideTelegramDisplay(safe, 80)
    }
    // Error envelope wins: error key (primitive or structured) OR success:false.
    val errorElement = obj["error"]
    val errorVal = errorElement.safePrimitiveContentOrNull()
    if (!errorVal.isNullOrBlank()) {
        val reason = obj["reason"].safePrimitiveContentOrNull()
        val tail = if (!reason.isNullOrBlank()) "$errorVal ($reason)" else errorVal
        return "❌" to elideTelegramDisplay(redactTelegramDisplay(tail), 100)
    }
    if (errorElement != null && errorElement !is JsonNull && errorVal == null) {
        val preview = redactTelegramDisplay(errorElement.toString())
        return "❌" to elideTelegramDisplay(preview, 100)
    }
    val successPrim = obj["success"].safePrimitiveContentOrNull()
    val explicitFalse = successPrim == "false"
    // Exit-code based: shell tools surface a numeric exit_code. Non-zero is a soft fail.
    val exit = obj["exit_code"].safePrimitiveIntOrNull()
    if (exit != null && exit != 0) {
        val rawStderr = obj["stderr"].safePrimitiveContentOrNull()
        val stderr = rawStderr?.let { redactTelegramDisplay(it) }
            ?.lineSequence()
            ?.firstOrNull { it.isNotBlank() }
            ?.let { trimShellPrefix(it) }
            ?.let { elideTelegramDisplay(it, 80) }
        return "⚠️" to ("exit $exit" + (if (!stderr.isNullOrBlank()) " · $stderr" else ""))
    }
    if (explicitFalse) {
        val reason = obj["reason"].safePrimitiveContentOrNull()?.let(::redactTelegramDisplay)
        return "❌" to ("failed" + (if (!reason.isNullOrBlank()) " (${elideTelegramDisplay(reason, 100)})" else ""))
    }
    // Success path: surface the most informative scalar we can find without dumping JSON.
    val count = obj["count"].safePrimitiveIntOrNull()
        ?: obj["total_in_buffer"].safePrimitiveIntOrNull()
        ?: (obj["jobs"] as? JsonArray)?.size
        ?: (obj["notifications"] as? JsonArray)?.size
        ?: (obj["matches"] as? JsonArray)?.size
        ?: (obj["apps"] as? JsonArray)?.size
        ?: (obj["nodes"] as? JsonArray)?.size
    val stdoutSnippet = obj["stdout"].safePrimitiveContentOrNull()
        ?.let(::redactTelegramDisplay)
        ?.lineSequence()?.firstOrNull { it.isNotBlank() }
        ?.let { trimShellPrefix(it) }
        ?.let { elideTelegramDisplay(it, 80) }
    val filePath = obj["file_path"].safePrimitiveContentOrNull()?.let(::redactTelegramDisplay)
    val hint = when {
        count != null -> if (count == 1) "1 result" else "$count results"
        !stdoutSnippet.isNullOrBlank() -> stdoutSnippet
        !filePath.isNullOrBlank() -> "saved ${filePath.substringAfterLast('/')}"
        successPrim == "true" -> "ok"
        else -> ""
    }
    return "✅" to redactTelegramDisplay(hint)
}
