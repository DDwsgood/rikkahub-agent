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

// Also scrub the Telegram Bot API URL shape (including malformed tokens that contain spaces,
// slashes, or non-ASCII characters that the strict token pattern above would not match).
// Parsing is done in [redactTelegramBotUrls] so we can redact the entire token region up to
// the method/file boundary instead of stopping at the first whitespace or slash.
private val TELEGRAM_BOT_URL_PREFIX = Regex("""(?i)api\.telegram\.org/(?:file/)?bot""")
private val TELEGRAM_VALID_TOKEN_PREFIX = Regex("""^\d+:[A-Za-z0-9_-]+""")
// Quotes/angle brackets end a URL embedded in prose; whitespace (including newlines) is allowed
// inside a malformed token region so secret tails after line breaks are still scrubbed.
private val TELEGRAM_URL_HARD_TERMINATORS = charArrayOf('"', '\'', '<', '>', '`')
private val TELEGRAM_URL_SEGMENT_DELIMITERS = charArrayOf('/', '?', '#', ' ', '\t', '\n', '\r')

// Telegram Bot API getFile paths start with one of these directories. Keeping the path only
// when it has a recognizable file-path prefix avoids preserving a malformed token suffix such
// as `file/bot123:abc/defSECRET/file.jpg` after the first slash.
private val TELEGRAM_FILE_PATH_CATEGORIES: Set<String> = setOf(
    "photos", "documents", "videos", "video_notes", "music", "voice", "animations",
    "stickers", "profile_photos", "thumbnails", "files", "passport", "certificates", "temp",
)

// Keep only the documented Bot API getFile shape: <category>/file_<digits>.<ext> (the
// legacy test fixture also allows the extensionless base `file.<ext>`); anything else
// (arbitrary filenames / extra path segments / query) is redacted entirely.
private val TELEGRAM_SAFE_FILE_NAME_REGEX = Regex("""^file(?:_\d+)?(?:\.[A-Za-z0-9]{1,16})?$""")

private fun isSafeTelegramFilePath(afterLeadingSlash: String): Boolean {
    if (afterLeadingSlash.isEmpty() || afterLeadingSlash.length > 128) return false
    if (afterLeadingSlash.any { it.isWhitespace() }) return false
    if ('?' in afterLeadingSlash || '#' in afterLeadingSlash) return false
    val segments = afterLeadingSlash.split('/')
    if (segments.size != 2) return false
    val category = segments[0]
    if (category !in TELEGRAM_FILE_PATH_CATEGORIES) return false
    return TELEGRAM_SAFE_FILE_NAME_REGEX.matches(segments[1])
}

// Methods called by TelegramBotClient (plus common Bot API methods). Used only to locate the
// "/method" boundary after a malformed token so a malformed URL can keep its readable endpoint.
private val TELEGRAM_BOT_METHODS: Set<String> = setOf(
    "getMe", "getUpdates", "setWebhook", "deleteWebhook", "getWebhookInfo",
    "sendMessage", "sendPhoto", "sendAudio", "sendDocument", "sendVideo", "sendAnimation",
    "sendVoice", "sendVideoNote", "sendMediaGroup", "sendLocation", "sendVenue",
    "sendContact", "sendPoll", "sendDice", "sendChatAction", "getUserProfilePhotos",
    "getFile", "banChatMember", "unbanChatMember", "restrictChatMember",
    "promoteChatMember", "setChatAdministratorCustomTitle", "banChatSenderChat",
    "unbanChatSenderChat", "setChatPermissions", "exportChatInviteLink",
    "createChatInviteLink", "editChatInviteLink", "revokeChatInviteLink",
    "approveChatJoinRequest", "declineChatJoinRequest", "setChatPhoto",
    "deleteChatPhoto", "setChatTitle", "setChatDescription", "pinChatMessage",
    "unpinChatMessage", "unpinAllChatMessages", "leaveChat", "getChat",
    "getChatAdministrators", "getChatMemberCount", "getChatMember",
    "setChatStickerSet", "deleteChatStickerSet", "getForumTopicIconStickers",
    "createForumTopic", "editForumTopic", "closeForumTopic", "reopenForumTopic",
    "deleteForumTopic", "unpinAllForumTopicMessages", "editGeneralForumTopic",
    "closeGeneralForumTopic", "reopenGeneralForumTopic", "hideGeneralForumTopic",
    "unhideGeneralForumTopic", "answerCallbackQuery", "setMyCommands",
    "deleteMyCommands", "getMyCommands", "setMyName", "getMyName",
    "setMyDescription", "getMyDescription", "setMyShortDescription",
    "getMyShortDescription", "setChatMenuButton", "getChatMenuButton",
    "setMyDefaultAdministratorRights", "getMyDefaultAdministratorRights",
    "editMessageText", "editMessageCaption", "editMessageMedia",
    "editMessageLiveLocation", "stopMessageLiveLocation", "editMessageReplyMarkup",
    "stopPoll", "deleteMessage", "deleteMessages", "copyMessage", "copyMessages",
    "forwardMessage", "forwardMessages",
)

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
    out = redactTelegramBotUrls(out)
    out = out.replace(TELEGRAM_BOT_TOKEN_IN_TEXT, TELEGRAM_REDACTED)
    return out
}

/**
 * Redacts Telegram Bot API URLs while keeping the domain prefix and (when recognizable) the
 * trailing `/method` or file path. Handles malformed tokens containing spaces, slashes, or
 * Unicode characters by redacting the complete token region instead of truncating at the
 * first whitespace/slash.
 */
private fun redactTelegramBotUrls(input: String): String {
    val out = StringBuilder(input.length)
    var cursor = 0
    while (cursor < input.length) {
        val match = TELEGRAM_BOT_URL_PREFIX.find(input, cursor) ?: break
        out.append(input, cursor, match.range.first)
        val prefix = match.value
        val isFileUrl = prefix.lowercase().contains("/file/bot")
        out.append(prefix)

        val secretStart = match.range.last + 1
        var hardEnd = secretStart
        while (hardEnd < input.length && input[hardEnd] !in TELEGRAM_URL_HARD_TERMINATORS) {
            hardEnd++
        }
        val region = input.substring(secretStart, hardEnd)

        // Locate a recognizable "/method" boundary inside the region. This works for both
        // well-formed tokens and malformed tokens containing spaces, slashes, or Unicode;
        // everything before the method boundary is redacted.
        var methodSlash = -1
        var methodEndRel = -1
        for (i in region.indices) {
            if (region[i] != '/') continue
            val segmentEnd = region.indexOfAny(
                TELEGRAM_URL_SEGMENT_DELIMITERS,
                startIndex = i + 1,
            ).let { if (it < 0) region.length else it }
            val segment = region.substring(i + 1, segmentEnd)
            if (segment in TELEGRAM_BOT_METHODS) {
                methodSlash = i
                methodEndRel = segmentEnd
            }
        }
        if (methodSlash >= 0) {
            out.append(TELEGRAM_REDACTED)
            out.append(region, methodSlash, methodEndRel)
            // Discard everything after the recognized /method (extra path segments, query,
            // fragment) so a malformed token tail cannot leak through the preserved endpoint.
            cursor = hardEnd
            continue
        }

        // No method boundary: handle already-redacted known secrets and clean token+file URLs.
        if (region.startsWith(TELEGRAM_REDACTED)) {
            val afterMarker = region.removePrefix(TELEGRAM_REDACTED)
            val cleanSuffix = afterMarker.isEmpty() ||
                afterMarker[0] in charArrayOf('?', '#') ||
                (isFileUrl && afterMarker[0] == '/' &&
                    isSafeTelegramFilePath(afterMarker.substring(1)))
            out.append(TELEGRAM_REDACTED)
            if (cleanSuffix) out.append(afterMarker)
            cursor = hardEnd
            continue
        }
        val validToken = TELEGRAM_VALID_TOKEN_PREFIX.find(region)?.takeIf { it.range.first == 0 }
        val tokenEndRel = validToken?.range?.last?.plus(1)
        val cleanTokenBoundary = if (tokenEndRel == null) {
            false
        } else {
            tokenEndRel == region.length ||
                region[tokenEndRel] in charArrayOf('?', '#') ||
                (isFileUrl && region[tokenEndRel] == '/' &&
                    isSafeTelegramFilePath(region.substring(tokenEndRel + 1)))
        }
        if (tokenEndRel != null && cleanTokenBoundary) {
            out.append(TELEGRAM_REDACTED)
            out.append(input, secretStart + tokenEndRel, hardEnd)
            cursor = hardEnd
            continue
        }

        // Malformed token with no recognizable endpoint: redact the entire URL token region.
        out.append(TELEGRAM_REDACTED)
        cursor = hardEnd
    }
    if (cursor < input.length) out.append(input, cursor, input.length)
    return out.toString()
}

/**
 * Recursively scrubs a throwable's message, cause chain, and suppressed chain. Keeps the
 * TelegramApiException type/code (so callers can still classify 401/404/429/5xx) and restores
 * IOException / IllegalArgumentException where practical. CancellationException is never wrapped.
 */
internal fun redactTelegramThrowable(t: Throwable, secrets: Collection<String>): Throwable =
    redactTelegramThrowableRec(
        t = t,
        secrets = secrets.filter { it.isNotBlank() }.distinct(),
        path = HashSet(),
        depth = 0,
    )

private fun redactTelegramThrowableRec(
    t: Throwable,
    secrets: List<String>,
    path: MutableSet<Throwable>,
    depth: Int,
): Throwable {
    if (t is CancellationException) return t
    if (t is TelegramTokenFormatException) return t
    if (!path.add(t)) return RuntimeException("Telegram request failed (cyclic exception cause)")
    try {
        if (depth > 16) {
            return RuntimeException(
                redactTelegramSecrets(t.message, secrets) ?: "Telegram request failed",
            )
        }
        val rawMessage = t.message
        val redactedMessage = redactTelegramSecrets(rawMessage, secrets)
        val rawCause = t.cause
        val redactedCause = rawCause?.let {
            redactTelegramThrowableRec(it, secrets, path, depth + 1)
        }
        val rawSuppressed = t.suppressed
        val redactedSuppressed = rawSuppressed.map { suppressed ->
            redactTelegramThrowableRec(suppressed, secrets, path, depth + 1)
        }
        val messageChanged = redactedMessage != rawMessage
        val causeChanged = rawCause != null && redactedCause !== rawCause
        val suppressedChanged = rawSuppressed.indices.any { redactedSuppressed[it] !== rawSuppressed[it] }

        if (t is TelegramApiException) {
            val redactedDescription = redactTelegramSecrets(t.description, secrets) ?: t.description
            if (!messageChanged && !causeChanged && !suppressedChanged && redactedDescription == t.description) {
                return t
            }
            val rebuilt = TelegramApiException(
                errorCode = t.errorCode,
                description = redactedDescription,
                retryAfterSec = t.retryAfterSec,
                cause = if (causeChanged) redactedCause else t.cause,
            )
            copySuppressed(rebuilt, redactedSuppressed)
            return rebuilt
        }
        if (!messageChanged && !causeChanged && !suppressedChanged) return t
        val rebuilt = when (t) {
            is IOException -> IOException(redactedMessage, redactedCause)
            is IllegalArgumentException -> IllegalArgumentException(redactedMessage, redactedCause)
            is IllegalStateException -> IllegalStateException(redactedMessage, redactedCause)
            else -> RuntimeException(redactedMessage, redactedCause)
        }
        copySuppressed(rebuilt, redactedSuppressed)
        return rebuilt
    } finally {
        path.remove(t)
    }
}

private fun copySuppressed(target: Throwable, suppressed: List<Throwable>) {
    for (child in suppressed) {
        if (child === target) continue
        runCatching { target.addSuppressed(child) }
    }
}

/** Safe display string for a throwable: message (or class name) with tokens/patterns scrubbed. */
internal fun sanitizedTelegramErrorMessage(t: Throwable): String {
    val safe = redactTelegramThrowable(t, emptyList())
    return safe.message?.takeIf { it.isNotBlank() } ?: safe::class.simpleName ?: "unknown"
}
