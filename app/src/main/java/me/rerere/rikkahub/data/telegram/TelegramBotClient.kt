package me.rerere.rikkahub.data.telegram

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Minimal Telegram Bot API client. Direct HTTPS calls per https://core.telegram.org/bots/api —
 * no third-party bot framework. Returns parsed JSON `result` on success, throws TelegramApiException
 * on Telegram-side errors. Long-poll-friendly: getUpdates uses a separate OkHttpClient with a
 * read-timeout long enough to honor the server-side timeout.
 */
/**
 * Telegram Bot API non-2xx envelope. `retryAfterSec` is set when the server returned
 * `parameters: { retry_after }` on a 429 — callers can honor flood-wait timing precisely
 * instead of guessing a backoff.
 */
class TelegramApiException(
    val errorCode: Int,
    val description: String,
    val retryAfterSec: Int? = null,
    cause: Throwable? = null,
) : RuntimeException("Telegram API $errorCode: $description", cause)

/**
 * Resolves a [TelegramBotConfig]'s proxy fields to a [Proxy], scoped to TelegramBotClient's
 * own OkHttp clients only. Returns null when disabled, or when enabled with a blank host or a
 * port outside 1..65535 — callers must log that case and continue without a proxy rather than
 * crash the bot service. Authenticated SOCKS5 is intentionally unsupported (see
 * [TelegramBotConfig] doc); HTTP-proxy basic auth is applied separately via proxyAuthenticator.
 */
internal fun telegramProxyOrNull(cfg: TelegramBotConfig): Proxy? {
    if (!cfg.proxyEnabled) return null
    if (cfg.proxyHost.isBlank() || cfg.proxyPort !in 1..65535) return null
    val type = if (cfg.proxyType == "HTTP") Proxy.Type.HTTP else Proxy.Type.SOCKS
    return Proxy(type, InetSocketAddress.createUnresolved(cfg.proxyHost, cfg.proxyPort))
}

internal data class TelegramHttpClients(
    val shortClient: OkHttpClient,
    val pollClient: OkHttpClient,
)

/** Proxy-relevant config equality: only a real proxy change should rebuild the OkHttp layer. */
internal fun sameTelegramProxyConfig(a: TelegramBotConfig, b: TelegramBotConfig): Boolean =
    a.proxyEnabled == b.proxyEnabled &&
        a.proxyType == b.proxyType &&
        a.proxyHost == b.proxyHost &&
        a.proxyPort == b.proxyPort &&
        a.proxyUsername == b.proxyUsername &&
        a.proxyPassword == b.proxyPassword

private fun safeProxyConfig(provider: () -> TelegramBotConfig): TelegramBotConfig =
    runCatching { provider() }.getOrDefault(TelegramBotConfig())

/**
 * Structured outcome of an editMessageText attempt. The streaming path only needs to know
 * whether an edit was applied, while final delivery must distinguish “already showing the
 * exact text” (not modified — success, do NOT resend) from a soft refusal that needs a
 * delete + chunked resend fallback.
 */
sealed interface TelegramEditOutcome {
    data class Edited(val message: JsonObject) : TelegramEditOutcome
    data object NotModified : TelegramEditOutcome
    data object SoftFailed : TelegramEditOutcome
}

/**
 * Build the pair of OkHttp clients for [cfg]. Extracted as a top-level factory so tests can
 * substitute a fake factory and observe rebuilds / stale-client cleanup without networking.
 */
internal fun createTelegramHttpClients(cfg: TelegramBotConfig): TelegramHttpClients {
    val resolvedProxy: Proxy? = telegramProxyOrNull(cfg).also { resolved ->
        if (cfg.proxyEnabled && resolved == null) {
            runCatching {
                Log.w("TelegramBotClient", "Telegram proxy enabled but host/port invalid; continuing without a proxy")
            }
        }
    }

    fun OkHttpClient.Builder.applyTelegramProxy(): OkHttpClient.Builder = apply {
        val p = resolvedProxy ?: return@apply
        proxy(p)
        if (cfg.proxyType == "HTTP" && cfg.proxyUsername.isNotBlank()) {
            val credential = Credentials.basic(cfg.proxyUsername, cfg.proxyPassword)
            proxyAuthenticator { _, response ->
                response.request.newBuilder()
                    .header("Proxy-Authorization", credential)
                    .build()
            }
        }
    }

    val short = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // End-to-end cap. readTimeout only catches gaps BETWEEN bytes; downloadFile streams
        // Telegram-hosted files up to the 50 MB cap, so a path that trickles bytes just under
        // the 30s readTimeout window could stay alive far longer than intended. 10 min is
        // generous enough for a large file on slow mobile data yet bounds the worst case so a
        // stuck call can never wedge the request forever.
        .callTimeout(10, TimeUnit.MINUTES)
        .applyTelegramProxy()
        .build()

    val poll = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)   // server-side max 50s + headroom
        // End-to-end cap on the whole call. readTimeout only catches gaps BETWEEN bytes;
        // a hostile/buggy network path can keep the connection alive with periodic single
        // bytes below the readTimeout window and the long-poll never returns. callTimeout
        // is enforced regardless of byte arrival pattern, so the poll-loop can never sit
        // silently for more than ~2 minutes — the catch in pollLoop bumps the backoff and
        // retries. Without this the bot looks dead from the user's POV until the OS
        // eventually evicts the socket.
        .callTimeout(120, TimeUnit.SECONDS)
        .applyTelegramProxy()
        .build()

    return TelegramHttpClients(short, poll)
}

class TelegramBotClient internal constructor(
    private val tokenProvider: () -> String,
    private val proxyConfigProvider: () -> TelegramBotConfig,
    private val clientFactory: (TelegramBotConfig) -> TelegramHttpClients,
    private val registerClient: (OkHttpClient) -> Unit,
    private val unregisterClient: (OkHttpClient) -> Unit,
) {
    constructor(
        tokenProvider: () -> String,
        proxyConfigProvider: () -> TelegramBotConfig,
    ) : this(
        tokenProvider = tokenProvider,
        proxyConfigProvider = proxyConfigProvider,
        clientFactory = ::createTelegramHttpClients,
        registerClient = { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) },
        unregisterClient = { me.rerere.rikkahub.utils.NetworkChangeMonitor.unregister(it) },
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val proxyLock = Any()

    /**
     * Proxy config currently baked into [network]. OkHttp bakes the proxy + proxy
     * authenticator into each client at build time, so a config change needs a fresh pair.
     * Kept as an internal swappable pair so every Koin-injected caller keeps the same
     * TelegramBotClient identity (tokenProvider stays dynamic per request).
     */
    @Volatile
    private var appliedProxyConfig: TelegramBotConfig = safeProxyConfig(proxyConfigProvider)

    @Volatile
    private var network: TelegramHttpClients = createAndRegisterNetwork(appliedProxyConfig)

    private val shortClient: OkHttpClient get() = network.shortClient
    private val pollClient: OkHttpClient get() = network.pollClient

    private fun createAndRegisterNetwork(cfg: TelegramBotConfig): TelegramHttpClients {
        val created = clientFactory(cfg)
        linkedSetOf(created.shortClient, created.pollClient).forEach { client ->
            runCatching { registerClient(client) }
        }
        return created
    }

    private fun closeNetwork(clients: TelegramHttpClients) {
        linkedSetOf(clients.shortClient, clients.pollClient).forEach { client ->
            runCatching { unregisterClient(client) }
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.connectionPool.evictAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
        }
    }

    /**
     * Rebuild the OkHttp network layer if the proxy settings changed. Safe to call on every
     * service start / poll-loop start: unchanged configs are a no-op, so the long-poll
     * connection and tools are not disturbed. Returns true when a rebuild happened.
     */
    fun rebuildNetwork(cfg: TelegramBotConfig): Boolean = synchronized(proxyLock) {
        if (sameTelegramProxyConfig(appliedProxyConfig, cfg)) return@synchronized false
        val created = createAndRegisterNetwork(cfg)
        val previous = network
        network = created
        appliedProxyConfig = cfg
        closeNetwork(previous)
        true
    }

    /** Re-read the latest persisted config and rebuild the network layer if proxy changed. */
    fun refreshNetwork(): Boolean {
        val cfg = runCatching { proxyConfigProvider() }.getOrNull() ?: return false
        return rebuildNetwork(cfg)
    }

    /** No-arg alias for callers that just want to refresh from the configured provider. */
    fun rebuildNetwork(): Boolean = refreshNetwork()

    private fun secretsFor(tokenOverride: String?): List<String> = buildList {
        runCatching { tokenProvider() }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { if (it !in this) add(it) }
        tokenOverride?.takeIf { it.isNotBlank() }
            ?.let { if (it !in this) add(it) }
    }

    private fun requireValidToken(token: String): String {
        if (!isValidTelegramBotToken(token)) throw TelegramTokenFormatException()
        return token
    }

    /** Redact known tokens + token-shaped substrings from arbitrary display text. */
    internal fun sanitizedText(text: String?): String? =
        redactTelegramSecrets(text, secretsFor(null))

    /** Return a throwable safe to log / surface to the LLM, with its cause chain scrubbed. */
    internal fun sanitizedThrowable(t: Throwable): Throwable =
        redactTelegramThrowable(t, secretsFor(null))

    internal fun sanitizedErrorMessage(t: Throwable): String {
        val safe = sanitizedThrowable(t)
        return safe.message?.takeIf { it.isNotBlank() } ?: safe::class.simpleName ?: "unknown"
    }

    /** Verify the token by calling getMe. Returns the bot info JSON. */
    suspend fun getMe(tokenOverride: String? = null): JsonObject =
        call(shortClient, "getMe", buildJsonObject {}, tokenOverride).jsonObject

    /**
     * Long-poll for new updates. Suspends up to ~50s on the server side. Returns the array
     * of updates (possibly empty) and the recommended next offset.
     */
    suspend fun getUpdates(offset: Long, timeoutSec: Int = 30, tokenOverride: String? = null): JsonArray {
        val body = buildJsonObject {
            put("offset", offset)
            put("timeout", timeoutSec)
            // We handle: inbound messages, inline-keyboard taps, and bot-membership
            // transitions (so we can detect when the user blocks the bot or removes
            // it from a group — the only signal the Bot API gives us before subsequent
            // sendMessage calls start failing). Everything else is dropped by the poll
            // loop's offset bump.
            put("allowed_updates", buildJsonArray {
                add("message")
                add("callback_query")
                add("my_chat_member")
            })
        }
        val res = call(pollClient, "getUpdates", body, tokenOverride)
        return res.jsonArray
    }

    suspend fun sendMessage(
        chatId: Long,
        text: String,
        parseMode: String? = null,
        replyToMessageId: Long? = null,
        replyMarkup: JsonObject? = null,
    ): JsonObject = call(shortClient, "sendMessage", buildJsonObject {
        put("chat_id", chatId)
        put("text", text)
        if (parseMode != null) put("parse_mode", parseMode)
        // Bot API 7.0 replaced `reply_to_message_id` with the `reply_parameters` object,
        // which carries the same `message_id` plus optional cross-chat / fallback fields.
        // The legacy field is still accepted by the server, but the documented shape is
        // `reply_parameters` and that is what we now send.
        if (replyToMessageId != null) {
            put("reply_parameters", buildJsonObject {
                put("message_id", replyToMessageId)
            })
        }
        // reply_markup carries the inline keyboard JSON used for tool-approval prompts.
        // Format: {"inline_keyboard": [[{"text": "...", "callback_data": "..."}, ...]]}.
        // Telegram caps callback_data at 64 bytes per button.
        if (replyMarkup != null) put("reply_markup", replyMarkup)
    }).jsonObject

    /**
     * Acknowledge a callback_query (inline-keyboard tap). Telegram REQUIRES this within
     * ~15s of the callback or the user sees a perpetual loading spinner on the button.
     * The optional [text] shows as a small toast over the chat for ~5s.
     */
    suspend fun answerCallbackQuery(
        callbackQueryId: String,
        text: String? = null,
        showAlert: Boolean = false,
    ): Boolean = try {
        call(shortClient, "answerCallbackQuery", buildJsonObject {
            put("callback_query_id", callbackQueryId)
            if (text != null) put("text", text)
            put("show_alert", showAlert)
        }).jsonPrimitive.boolean
    } catch (_: Throwable) {
        false  // best-effort; the flow doesn't depend on the ack
    }

    /** Show the "typing..." indicator in the user's Telegram chat. Auto-clears after ~5s on
     *  Telegram's side, so callers should re-send periodically while doing long work.
     *  Telegram returns a bare Bool for this method — calling .jsonObject on a JsonPrimitive
     *  throws, which is why earlier revisions silently swallowed every typing-indicator call. */
    suspend fun sendChatAction(chatId: Long, action: String = "typing"): Boolean =
        call(shortClient, "sendChatAction", buildJsonObject {
            put("chat_id", chatId)
            put("action", action)
        }).jsonPrimitive.boolean

    suspend fun sendPhoto(chatId: Long, file: File, caption: String? = null): JsonObject =
        callMultipart(shortClient, "sendPhoto", chatId, "photo", file, "image/jpeg", caption)

    suspend fun sendDocument(chatId: Long, file: File, caption: String? = null): JsonObject =
        callMultipart(shortClient, "sendDocument", chatId, "document", file, "application/octet-stream", caption)

    /** Telegram returns Bool for setMyCommands / deleteMyCommands. Calling .jsonObject on a
     *  JsonPrimitive throws — that bug surfaced as "issues setting /commands". */
    suspend fun setMyCommands(commands: List<Pair<String, String>>): Boolean =
        call(shortClient, "setMyCommands", buildJsonObject {
            put("commands", buildJsonArray {
                commands.forEach { (cmd, desc) ->
                    addJsonObject {
                        put("command", cmd)
                        put("description", desc)
                    }
                }
            })
        }).jsonPrimitive.boolean

    suspend fun getMyCommands(): JsonArray =
        call(shortClient, "getMyCommands", buildJsonObject {}).jsonArray

    suspend fun deleteMyCommands(): Boolean =
        call(shortClient, "deleteMyCommands", buildJsonObject {}).jsonPrimitive.boolean

    /**
     * Edit a message and preserve the difference between success, “message is not modified”
     * (the requested text is already displayed), and soft failures like message_too_long /
     * rate-limit. Fatal API errors (403 blocked, 401 revoked, 5xx, network) still throw so
     * callers can decide whether to fall back to sending a fresh message.
     */
    suspend fun editMessageTextOutcome(
        chatId: Long,
        messageId: Long,
        text: String,
        parseMode: String? = null,
        replyMarkup: JsonObject? = null,
    ): TelegramEditOutcome = try {
        val message = call(shortClient, "editMessageText", buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
            put("text", text)
            if (parseMode != null) put("parse_mode", parseMode)
            if (replyMarkup != null) put("reply_markup", replyMarkup)
        }).jsonObject
        TelegramEditOutcome.Edited(message)
    } catch (e: TelegramApiException) {
        // Soft failures:
        //   * "message is not modified" — the rendered text equals the previous chunk.
        //   * "message_too_long" / "MESSAGE_TOO_LONG" — chunk overflow.
        // Anything else (403 bot was blocked / kicked, 401 token revoked, 429 flood, 5xx)
        // is re-thrown so the caller can fall back to delete + resend / plain text.
        val desc = e.description.lowercase()
        when {
            e.errorCode == 400 && desc.contains("not modified") -> TelegramEditOutcome.NotModified
            e.errorCode == 400 && (
                desc.contains("message_too_long") || desc.contains("message is too long")
            ) -> TelegramEditOutcome.SoftFailed
            else -> throw e
        }
    }

    /**
     * Edit the text of a previously sent bot message in place. Returns the message object on
     * success. Treats Telegram's "message is not modified" error as a benign no-op — that
     * happens during streaming when the latest chunk equals the previously rendered text.
     * Returns null on rate-limit / "message_too_long" / network failure so the caller can
     * fall back to deleting + resending as chunks.
     */
    suspend fun editMessageText(
        chatId: Long,
        messageId: Long,
        text: String,
        parseMode: String? = null,
        replyMarkup: JsonObject? = null,
    ): JsonObject? = when (val outcome = editMessageTextOutcome(
        chatId = chatId,
        messageId = messageId,
        text = text,
        parseMode = parseMode,
        replyMarkup = replyMarkup,
    )) {
        is TelegramEditOutcome.Edited -> outcome.message
        TelegramEditOutcome.NotModified, TelegramEditOutcome.SoftFailed -> null
    }

    suspend fun deleteMessage(chatId: Long, messageId: Long): Boolean = try {
        call(shortClient, "deleteMessage", buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
        }).jsonPrimitive.boolean
    } catch (_: Throwable) {
        false
    }

    /** Resolve a file_id to a downloadable file_path (Telegram returns it under .result.file_path). */
    suspend fun getFile(fileId: String): JsonObject =
        call(shortClient, "getFile", buildJsonObject { put("file_id", fileId) }).jsonObject

    /** Download a Telegram-hosted file by its relative file_path (returned from getFile). */
    suspend fun downloadFile(filePath: String, dest: File): Unit = withContext(Dispatchers.IO) {
        var secrets = secretsFor(null)
        try {
            val token = tokenProvider()
            if (token.isNotBlank() && token !in secrets) secrets = secrets + token
            val url = "https://api.telegram.org/file/bot${requireValidToken(token)}/$filePath"
            val req = Request.Builder().url(url).get().build()
            network.shortClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("downloadFile $filePath -> HTTP ${resp.code}")
                }
                val body = resp.body
                body.byteStream().use { input ->
                    dest.outputStream().use { out -> input.copyTo(out) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw redactTelegramThrowable(t, secrets)
        }
    }

    /* ------------ low-level dispatch ------------ */

    private suspend fun call(
        client: OkHttpClient,
        method: String,
        body: JsonObject,
        tokenOverride: String? = null,
    ): kotlinx.serialization.json.JsonElement {
        var secrets = secretsFor(tokenOverride)
        try {
            val token = tokenOverride ?: tokenProvider()
            if (token.isNotBlank() && token !in secrets) secrets = secrets + token
            val req = Request.Builder()
                .url("https://api.telegram.org/bot${requireValidToken(token)}/$method")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val raw = client.newCall(req).awaitString(secrets)
            val obj = json.parseToJsonElement(raw).jsonObject
            if (obj["ok"]?.jsonPrimitive?.boolean != true) {
                val code = obj["error_code"]?.jsonPrimitive?.intOrNull ?: -1
                val desc = obj["description"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val retryAfter = obj["parameters"]?.jsonObject?.get("retry_after")
                    ?.jsonPrimitive?.intOrNull
                throw TelegramApiException(code, desc, retryAfter)
            }
            return obj["result"]!!
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw redactTelegramThrowable(t, secrets)
        }
    }

    private suspend fun callMultipart(
        client: OkHttpClient,
        method: String,
        chatId: Long,
        fieldName: String,
        file: File,
        mime: String,
        caption: String?,
    ): JsonObject {
        var secrets = secretsFor(null)
        try {
            val token = tokenProvider()
            if (token.isNotBlank() && token !in secrets) secrets = secrets + token
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId.toString())
                .also { if (caption != null) it.addFormDataPart("caption", caption) }
                .addFormDataPart(fieldName, file.name, file.asRequestBody(mime.toMediaType()))
                .build()
            val req = Request.Builder()
                .url("https://api.telegram.org/bot${requireValidToken(token)}/$method")
                .post(multipart)
                .build()
            val raw = client.newCall(req).awaitString(secrets)
            val obj = json.parseToJsonElement(raw).jsonObject
            if (obj["ok"]?.jsonPrimitive?.boolean != true) {
                val code = obj["error_code"]?.jsonPrimitive?.intOrNull ?: -1
                val desc = obj["description"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val retryAfter = obj["parameters"]?.jsonObject?.get("retry_after")
                    ?.jsonPrimitive?.intOrNull
                throw TelegramApiException(code, desc, retryAfter)
            }
            return obj["result"]!!.jsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw redactTelegramThrowable(t, secrets)
        }
    }

    private suspend fun Call.awaitString(secrets: Collection<String>): String = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Redact the token from any IOException OkHttp surfaces. OkHttp doesn't
                    // typically include the URL in its messages, but a SocketTimeoutException
                    // chain or a debug interceptor could, and the URL contains the bot token.
                    if (cont.isActive) cont.resumeWithException(redactTelegramThrowable(e, secrets))
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        if (cont.isActive) {
                            try {
                                cont.resume(r.body.string())
                            } catch (e: IOException) {
                                cont.resumeWithException(redactTelegramThrowable(e, secrets))
                            }
                        }
                    }
                }
            })
            cont.invokeOnCancellation { try { cancel() } catch (_: Throwable) {} }
        }
    }
}

/** Convenience: pull msg id, chat id, sender id, text, and any inbound photo file IDs. */
data class TelegramIncomingMessage(
    val updateId: Long,
    val messageId: Long,
    val chatId: Long,
    val senderId: Long?,
    val text: String,
    val photoFileIds: List<String> = emptyList(),
    /** Non-photo attachments. Populated separately so callers can choose whether to
     *  download them (we currently always do; future surfaces might prefer a metadata-only
     *  prompt instead). */
    val attachments: List<TelegramAttachment> = emptyList(),
    /** Bot API `chat.type`; defaults to PRIVATE for backwards-compatible direct construction. */
    val chatType: TelegramChatType = TelegramChatType.PRIVATE,
)

/** Kind of a non-photo inbound Telegram attachment. */
enum class AttachmentKind { DOCUMENT, AUDIO, VIDEO, VOICE, VIDEO_NOTE }

/** Metadata for a single inbound non-photo attachment. */
data class TelegramAttachment(
    val fileId: String,
    val kind: AttachmentKind,
    val originalFileName: String?,      // null for voice/video_note (Telegram auto-names them)
    val mimeType: String?,
    val sizeBytes: Long?,
    val durationSec: Int?,              // audio / video / voice / video_note only
)

/**
 * Subset of `my_chat_member` we care about: the chat the transition happened in and
 * the new status of the bot account. Everything else (the `from` actor, the old
 * status, the dates) is dropped — the bot only needs to know whether it still has
 * access to this chat.
 */
data class TelegramMyChatMember(
    val updateId: Long,
    val chatId: Long,
    val newStatus: String,
)

/** Returns the parsed my_chat_member transition if [update] is one, else null. */
fun parseMyChatMember(update: JsonObject): TelegramMyChatMember? {
    val updateId = update["update_id"]?.jsonPrimitive?.longOrNull ?: return null
    val mcm = update["my_chat_member"]?.jsonObject ?: return null
    val chatId = mcm["chat"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull ?: return null
    val newStatus = mcm["new_chat_member"]?.jsonObject?.get("status")
        ?.jsonPrimitive?.contentOrNull ?: return null
    return TelegramMyChatMember(updateId, chatId, newStatus)
}

/** Inline-keyboard button tap. We use these for tool-approval prompts only. */
data class TelegramCallbackQuery(
    val updateId: Long,
    val callbackQueryId: String,
    val chatId: Long,
    val messageId: Long,
    val senderId: Long?,
    val data: String,
    /** Bot API `chat.type` of the message carrying the inline keyboard. */
    val chatType: TelegramChatType = TelegramChatType.PRIVATE,
)

/** Returns the parsed callback_query if [update] is one, else null. */
fun parseCallbackQuery(update: JsonObject): TelegramCallbackQuery? {
    val updateId = update["update_id"]?.jsonPrimitive?.longOrNull ?: return null
    val cq = update["callback_query"]?.jsonObject ?: return null
    val cqId = cq["id"]?.jsonPrimitive?.contentOrNull ?: return null
    val msg = cq["message"]?.jsonObject ?: return null
    val messageId = msg["message_id"]?.jsonPrimitive?.longOrNull ?: return null
    val chat = msg["chat"]?.jsonObject
    val chatId = chat?.get("id")?.jsonPrimitive?.longOrNull ?: return null
    val chatType = parseTelegramChatType(chat?.get("type")?.jsonPrimitive?.contentOrNull)
    val senderId = cq["from"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull
    val data = cq["data"]?.jsonPrimitive?.contentOrNull ?: ""
    return TelegramCallbackQuery(updateId, cqId, chatId, messageId, senderId, data, chatType)
}

fun parseIncoming(update: JsonObject): TelegramIncomingMessage? {
    val updateId = update["update_id"]?.jsonPrimitive?.longOrNull ?: return null
    val msg = update["message"]?.jsonObject ?: return null
    val messageId = msg["message_id"]?.jsonPrimitive?.longOrNull ?: return null
    val chat = msg["chat"]?.jsonObject
    val chatId = chat?.get("id")?.jsonPrimitive?.longOrNull ?: return null
    val chatType = parseTelegramChatType(chat?.get("type")?.jsonPrimitive?.contentOrNull)
    val senderId = msg["from"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull

    // Telegram sends photo as an array of PhotoSize entries, ordered smallest -> largest.
    // Take the last entry (highest resolution) from a single inbound photo. Multi-photo
    // messages arrive as separate "media group" updates, so this single-array shape is enough.
    val photoFileIds = msg["photo"]?.jsonArray?.lastOrNull()?.jsonObject
        ?.get("file_id")?.jsonPrimitive?.contentOrNull?.let { listOf(it) }
        ?: emptyList()

    // Extract non-photo attachments (document, audio, video, voice, video_note).
    val attachments = buildList {
        msg["document"]?.jsonObject?.let { doc ->
            val fileId = doc["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.DOCUMENT,
                originalFileName = doc["file_name"]?.jsonPrimitive?.contentOrNull,
                mimeType = doc["mime_type"]?.jsonPrimitive?.contentOrNull,
                sizeBytes = doc["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = null,
            ))
        }
        msg["audio"]?.jsonObject?.let { audio ->
            val fileId = audio["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.AUDIO,
                originalFileName = audio["file_name"]?.jsonPrimitive?.contentOrNull,
                mimeType = audio["mime_type"]?.jsonPrimitive?.contentOrNull,
                sizeBytes = audio["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = audio["duration"]?.jsonPrimitive?.intOrNull,
            ))
        }
        msg["video"]?.jsonObject?.let { video ->
            val fileId = video["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VIDEO,
                originalFileName = video["file_name"]?.jsonPrimitive?.contentOrNull,
                mimeType = video["mime_type"]?.jsonPrimitive?.contentOrNull,
                sizeBytes = video["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = video["duration"]?.jsonPrimitive?.intOrNull,
            ))
        }
        msg["voice"]?.jsonObject?.let { voice ->
            val fileId = voice["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VOICE,
                originalFileName = null,  // Telegram does not provide a user-visible name
                mimeType = voice["mime_type"]?.jsonPrimitive?.contentOrNull,
                sizeBytes = voice["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = voice["duration"]?.jsonPrimitive?.intOrNull,
            ))
        }
        msg["video_note"]?.jsonObject?.let { vn ->
            val fileId = vn["file_id"]?.jsonPrimitive?.contentOrNull ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VIDEO_NOTE,
                originalFileName = null,
                mimeType = "video/mp4",
                sizeBytes = vn["file_size"]?.jsonPrimitive?.longOrNull,
                durationSec = vn["duration"]?.jsonPrimitive?.intOrNull,
            ))
        }
    }

    // Captions ride alongside photos/documents/etc. Plain-text messages use the "text" field.
    val caption = msg["caption"]?.jsonPrimitive?.contentOrNull
    val plain = msg["text"]?.jsonPrimitive?.contentOrNull
    val text = caption ?: plain ?: ""

    // Drop the update only if there is nothing actionable: no text, no photos, no attachments.
    if (text.isEmpty() && photoFileIds.isEmpty() && attachments.isEmpty()) return null

    return TelegramIncomingMessage(
        updateId = updateId,
        messageId = messageId,
        chatId = chatId,
        senderId = senderId,
        text = text,
        photoFileIds = photoFileIds,
        attachments = attachments,
        chatType = chatType,
    )
}
