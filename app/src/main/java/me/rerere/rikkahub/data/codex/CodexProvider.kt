package me.rerere.rikkahub.data.codex

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.discovered
import me.rerere.ai.provider.modelCapabilities
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.common.http.await
import me.rerere.rikkahub.AppScope
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.asResponseBody

class CodexProvider(
    private val client: OkHttpClient,
    private val repository: CodexAccountRepository,
    private val json: Json,
    private val scope: AppScope,
) : Provider<ProviderSetting.Codex> {
    private val turnStateStore = CodexTurnStateStore()

    override suspend fun listModels(providerSetting: ProviderSetting.Codex): List<Model> =
        withContext(Dispatchers.IO) {
            val account = repository.acquireAccount()
            val request = Request.Builder()
                .url("$CODEX_API_BASE/models?client_version=$CLIENT_VERSION")
                .codexHeaders(account)
                .get()
                .build()
            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                if (response.code == 401) {
                    turnStateStore.clearForAccount(account.id)
                    repository.markInvalid(account.id)
                }
                error("Failed to get Codex models: ${response.code} ${response.body.string()}")
            }
            parseCodexModels(response.body.string(), json, providerSetting)
        }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Codex,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val account = repository.acquireAccount(params.sessionId)
        val turnState = turnStateStore.prepareAndGet(
            sessionId = params.sessionId,
            turnId = params.turnId,
            accountId = account.id,
            modelId = params.model.modelId,
        )
        return responseApiFor(account, params).generateText(
            providerSetting = syntheticSetting(providerSetting, account),
            messages = withDefaultInstructions(messages),
            params = withCodexParams(params, account, stream = false, turnState = turnState),
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Codex,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val account = repository.acquireAccount(params.sessionId)
        val turnState = turnStateStore.prepareAndGet(
            sessionId = params.sessionId,
            turnId = params.turnId,
            accountId = account.id,
            modelId = params.model.modelId,
        )
        emitAll(
            responseApiFor(account, params).streamText(
                providerSetting = syntheticSetting(providerSetting, account),
                messages = withDefaultInstructions(messages),
                params = withCodexParams(params, account, stream = true, turnState = turnState),
            )
        )
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported by the Codex provider")
    }

    private fun Request.Builder.codexHeaders(account: CodexAccount): Request.Builder {
        return header("Authorization", "Bearer ${account.accessToken}")
            .header("ChatGPT-Account-Id", account.chatgptAccountId)
            .header("OpenAI-Beta", "responses=experimental")
            .header("originator", "codex_cli_rs")
            .header("User-Agent", CODEX_USER_AGENT)
    }

    // apiKey = the account's own OAuth token, so ResponseAPI's normal "Authorization: Bearer
    // <apiKey>" header lands on exactly the token codexHeaders used to set by hand.
    private fun syntheticSetting(providerSetting: ProviderSetting.Codex, account: CodexAccount) =
        ProviderSetting.OpenAI(
            id = providerSetting.id,
            enabled = providerSetting.enabled,
            name = providerSetting.name,
            models = providerSetting.models,
            baseUrl = CODEX_API_BASE,
            apiKey = account.accessToken,
            useResponseApi = true,
            promptCaching = true,
        )

    // The Codex backend needs a system/instructions item to behave; fall back to a generic one
    // when the caller didn't supply a system message, same as the request body used to do by
    // hand via the `instructions` field.
    private fun withDefaultInstructions(messages: List<UIMessage>): List<UIMessage> =
        if (messages.any { it.role == MessageRole.SYSTEM }) {
            messages
        } else {
            listOf(UIMessage.system(DEFAULT_INSTRUCTIONS)) + messages
        }

    private fun withCodexParams(
        params: TextGenerationParams,
        account: CodexAccount,
        stream: Boolean,
        turnState: String?,
    ): TextGenerationParams {
        // ResponseAPI resolves the catalog and serializes the effort exactly once.
        val filteredHeaders = params.customHeaders.filterNot {
            it.name.trim().equals(CODEX_TURN_STATE_HEADER, ignoreCase = true)
        }
        return params.copy(
            customHeaders = filteredHeaders + buildList {
                add(CustomHeader("ChatGPT-Account-Id", account.chatgptAccountId))
                add(CustomHeader("OpenAI-Beta", "responses=experimental"))
                add(CustomHeader("originator", "codex_cli_rs"))
                add(CustomHeader("User-Agent", CODEX_USER_AGENT))
                if (stream) add(CustomHeader("Accept", "text/event-stream"))
                if (!turnState.isNullOrBlank()) add(CustomHeader(CODEX_TURN_STATE_HEADER, turnState))
            },
        )
    }

    /**
     * Wraps [client] with an account-scoped interceptor so the same response that carries the
     * model reply also carries the account's rate-limit headers (quota tracking), the per-turn
     * sticky routing header (`x-codex-turn-state`), and a 401 (invalidated token) signal, without
     * a second network round-trip. Also patches a missing Content-Type so OkHttp's SSE factory
     * recognizes the stream - some Codex backend responses omit it.
     */
    private fun responseApiFor(account: CodexAccount, params: TextGenerationParams): ResponseAPI {
        val codexInterceptor = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            parseCodexUsage(response.headers)?.let { usage ->
                scope.launch { repository.updateUsage(account.id, usage) }
            }
            if (response.isSuccessful) {
                turnStateStore.recordIfAbsent(
                    sessionId = params.sessionId,
                    turnId = params.turnId,
                    accountId = account.id,
                    modelId = params.model.modelId,
                    token = response.header(CODEX_TURN_STATE_HEADER),
                )
            }
            if (response.code == 401) {
                turnStateStore.clearForAccount(account.id)
                scope.launch { repository.markInvalid(account.id) }
            }
            if (response.isSuccessful && response.header("Content-Type") == null) {
                val body = response.body
                response.newBuilder()
                    .header("Content-Type", "text/event-stream")
                    .body(
                        body.source().asResponseBody(
                            contentType = "text/event-stream".toMediaType(),
                            contentLength = body.contentLength(),
                        )
                    )
                    .build()
            } else {
                response
            }
        }
        val accountAwareClient = client.newBuilder()
            .apply { interceptors().add(0, codexInterceptor) }
            .build()
        return ResponseAPI(accountAwareClient)
    }

    private companion object {
        const val CODEX_API_BASE = "${CodexAccountRepository.CODEX_BASE_URL}/codex"
        const val CLIENT_VERSION = "0.180.0"
        const val CODEX_TURN_STATE_HEADER = "x-codex-turn-state"

        // The Codex backend routes newer models (e.g. gpt-6.x, which are gated on
        // minimal_client_version up to 0.177.0) by the codex version advertised in the User-Agent,
        // not just the `client_version` query param on /models. Without a codex-shaped UA the
        // backend resolves the public slug to an unavailable internal engine and returns 404
        // "Model not found". Mirror the codex CLI's UA format: "<originator>/<version> (<os>; <arch>)".
        val CODEX_USER_AGENT =
            "codex_cli_rs/$CLIENT_VERSION (Android ${Build.VERSION.RELEASE ?: "unknown"}; " +
                "${Build.SUPPORTED_ABIS?.firstOrNull() ?: "arm64"})"
        const val DEFAULT_INSTRUCTIONS = "You are a helpful assistant."
    }
}

/**
 * Turn-scoped store for Codex's `x-codex-turn-state` sticky-routing token.
 *
 * Mirrors `codex-rs`'s `ResponsesTurnState`: capture the first token returned on a turn,
 * replay it unchanged for retries and multi-step tool continuations within that turn, and
 * reset it whenever a new turn, account, or model starts so routing state never leaks across
 * turns or auth owners.
 */
internal class CodexTurnStateStore(private val maxEntries: Int = 64) {
    private data class Entry(
        val turnId: String,
        val accountId: String,
        val modelId: String,
        var token: String? = null,
    )

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries
    }

    fun prepareAndGet(
        sessionId: String?,
        turnId: String?,
        accountId: String,
        modelId: String,
    ): String? {
        val session = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val turn = turnId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        synchronized(lock) {
            val existing = entries[session]
            if (
                existing != null &&
                existing.turnId == turn &&
                existing.accountId == accountId &&
                existing.modelId == modelId
            ) {
                return existing.token
            }
            entries[session] = Entry(
                turnId = turn,
                accountId = accountId,
                modelId = modelId,
                token = null,
            )
            return null
        }
    }

    fun recordIfAbsent(
        sessionId: String?,
        turnId: String?,
        accountId: String,
        modelId: String,
        token: String?,
    ) {
        val session = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val turn = turnId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val value = token?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(lock) {
            val existing = entries[session]
            if (
                existing != null &&
                existing.turnId == turn &&
                existing.accountId == accountId &&
                existing.modelId == modelId &&
                existing.token == null
            ) {
                existing.token = value
            }
        }
    }

    fun clearForAccount(accountId: String) {
        synchronized(lock) {
            entries.entries.removeAll { it.value.accountId == accountId }
        }
    }
}

internal fun parseCodexModels(
    body: String,
    json: Json,
    providerSetting: ProviderSetting.Codex,
): List<Model> {
    val models = (json.parseToJsonElement(body) as? JsonObject)
        ?.get("models") as? JsonArray
        ?: return emptyList()
    val existingModelIds = providerSetting.models.mapTo(mutableSetOf(), Model::modelId)
    return models.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val slug = item["slug"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val visibility = item["visibility"]?.jsonPrimitive?.contentOrNull
        val isListed = visibility == null || visibility == "list"
        if (!isListed && slug !in existingModelIds) {
            return@mapNotNull null
        }
        val rawCapabilities = item.modelCapabilities()
        val inputModalities = if (item["input_modalities"] is JsonArray) {
            rawCapabilities.input ?: listOf(Modality.TEXT)
        } else {
            rawCapabilities.input ?: listOf(Modality.TEXT, Modality.IMAGE)
        }
        val supportsReasoningSummaries =
            item["supports_reasoning_summaries"]?.jsonPrimitive?.booleanOrNull == true
        val hasReasoning = rawCapabilities.reasoning == true || supportsReasoningSummaries
        val capabilities = rawCapabilities.copy(
            input = inputModalities,
            output = rawCapabilities.output ?: listOf(Modality.TEXT),
            tools = rawCapabilities.tools ?: true,
            reasoning = hasReasoning,
        )
        Model(
            modelId = slug,
            displayName = item["display_name"]?.jsonPrimitive?.contentOrNull ?: slug,
        ).discovered(providerSetting, capabilities)
    }
}

internal fun codexReasoningEffort(level: ReasoningLevel): String? {
    return when (level) {
        ReasoningLevel.AUTO -> null
        ReasoningLevel.LOW -> "low"
        ReasoningLevel.MEDIUM -> "medium"
        ReasoningLevel.HIGH -> "high"
        ReasoningLevel.XHIGH -> "xhigh"
        // Codex's API tops out at "xhigh"; mirror XHIGH rather than sending an effort it doesn't know.
        ReasoningLevel.MAX -> "xhigh"
        ReasoningLevel.OFF -> "none"
    }
}

internal fun parseCodexIncompleteMessage(payload: JsonObject): String {
    val reason = runCatching {
        payload["response"]?.jsonObject
            ?.get("incomplete_details")?.jsonObject
            ?.get("reason")?.jsonPrimitive?.contentOrNull
            ?: payload["incomplete_details"]?.jsonObject
                ?.get("reason")?.jsonPrimitive?.contentOrNull
    }.getOrNull()
    return if (reason.isNullOrBlank()) {
        "Codex response incomplete"
    } else {
        "Codex response incomplete: $reason"
    }
}
