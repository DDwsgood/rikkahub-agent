package me.rerere.rikkahub.data.telegram

import java.io.IOException
import kotlinx.coroutines.CancellationException

/**
 * Thrown when a bot token is rejected locally before it can be interpolated into a Telegram
 * URL. The message is deliberately constant and never includes the token value: malformed
 * tokens (whitespace, newlines, control characters, non-ASCII input) must not leak through
 * OkHttp's IllegalArgumentException("unexpected url: ...") or any log/LLM error envelope.
 */
class TelegramTokenFormatException : IllegalArgumentException("Telegram bot token format is invalid")

// BotFather tokens are "<numeric bot id>:<secret>" where the secret is URL-safe base64-like
// characters plus '-' and '_'. Keep this strict: the token is embedded directly in the URL
// path, so whitespace/control characters/non-ASCII characters must never reach OkHttp.
private val TELEGRAM_BOT_TOKEN_REGEX = Regex("^[0-9]+:[A-Za-z0-9_-]+$")

// Defense-in-depth pattern for arbitrary text (e.g. an exception message produced outside
// TelegramBotClient) that may contain a token-like substring. The minimum secret length keeps
// normal API error prose such as "HTTP 401: Unauthorized" untouched.
private val TELEGRAM_BOT_TOKEN_IN_TEXT = Regex("""\d+:[A-Za-z0-9_-]{16,}""")

// Also scrub the Telegram Bot API URL shape (including malformed tokens that contain spaces
// or other characters that the strict token pattern above would not match).
private val TELEGRAM_BOT_URL = Regex("""(?i)(api\.telegram\.org/(?:file/)?bot)[^\s/]+""")

internal const val TELEGRAM_REDACTED = "***REDACTED***"

internal fun isValidTelegramBotToken(token: String): Boolean =
    TELEGRAM_BOT_TOKEN_REGEX.matches(token)

/**
 * Replaces every known secret token plus any token-shaped substring with [TELEGRAM_REDACTED].
 * Longest secrets are replaced first so a shorter token cannot partially mask a longer one.
 */
internal fun redactTelegramSecrets(text: String?, secrets: Collection<String>): String? {
    val initial = text ?: return null
    if (initial.isEmpty()) return initial
    var out: String = initial
    for (secret in secrets.asSequence().filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }) {
        out = out.replace(secret, TELEGRAM_REDACTED)
    }
    out = out.replace(TELEGRAM_BOT_TOKEN_IN_TEXT, TELEGRAM_REDACTED)
    out = TELEGRAM_BOT_URL.replace(out) { match ->
        "${match.groupValues[1]}$TELEGRAM_REDACTED"
    }
    return out
}

/**
 * Recursively scrubs a throwable's message and cause chain. Keeps the TelegramApiException
 * type/code (so callers can still classify 401/404/429/5xx) and restores IOException /
 * IllegalArgumentException where practical. CancellationException is never wrapped.
 */
internal fun redactTelegramThrowable(t: Throwable, secrets: Collection<String>): Throwable =
    redactTelegramThrowableRec(
        t = t,
        secrets = secrets.filter { it.isNotBlank() }.distinct(),
        seen = HashSet(),
        depth = 0,
    )

private fun redactTelegramThrowableRec(
    t: Throwable,
    secrets: List<String>,
    seen: MutableSet<Throwable>,
    depth: Int,
): Throwable {
    if (t is CancellationException) return t
    if (t is TelegramTokenFormatException) return t
    if (!seen.add(t)) return RuntimeException("Telegram request failed (cyclic exception cause)")
    if (depth > 16) {
        return RuntimeException(redactTelegramSecrets(t.message, secrets) ?: "Telegram request failed")
    }
    val rawMessage = t.message
    val redactedMessage = redactTelegramSecrets(rawMessage, secrets)
    val rawCause = t.cause
    val redactedCause = rawCause?.let {
        redactTelegramThrowableRec(it, secrets, seen, depth + 1)
    }
    val messageChanged = redactedMessage != rawMessage
    val causeChanged = rawCause != null && redactedCause !== rawCause

    if (t is TelegramApiException) {
        val redactedDescription = redactTelegramSecrets(t.description, secrets) ?: t.description
        if (!messageChanged && !causeChanged && redactedDescription == t.description) return t
        return TelegramApiException(
            errorCode = t.errorCode,
            description = redactedDescription,
            retryAfterSec = t.retryAfterSec,
            cause = if (causeChanged) redactedCause else t.cause,
        )
    }
    if (!messageChanged && !causeChanged) return t
    return when (t) {
        is IOException -> IOException(redactedMessage, redactedCause)
        is IllegalArgumentException -> IllegalArgumentException(redactedMessage, redactedCause)
        is IllegalStateException -> IllegalStateException(redactedMessage, redactedCause)
        else -> RuntimeException(redactedMessage, redactedCause)
    }
}

/** Safe display string for a throwable: message (or class name) with tokens/patterns scrubbed. */
internal fun sanitizedTelegramErrorMessage(t: Throwable): String {
    val safe = redactTelegramThrowable(t, emptyList())
    return safe.message?.takeIf { it.isNotBlank() } ?: safe::class.simpleName ?: "unknown"
}
