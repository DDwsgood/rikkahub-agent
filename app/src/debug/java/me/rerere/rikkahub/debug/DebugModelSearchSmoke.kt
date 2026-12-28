package me.rerere.rikkahub.debug

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.generateTextFromStream
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchService
import org.koin.core.context.GlobalContext

internal object DebugModelSearchSmoke {
    private inline fun <reified T : Any> koinGet(): T? =
        runCatching { GlobalContext.get().get<T>() }.getOrNull()

    suspend fun run(context: Context, intent: Intent): JsonObject {
        val startedAt = System.currentTimeMillis()
        val requestId = intent.getStringExtra("requestId")
        val requestedModelId = intent.getStringExtra("modelId")?.trim()?.takeIf { it.isNotEmpty() }
        val settingsStore = koinGet<SettingsStore>()
            ?: throw DebugBridgeException("invalid_state", "settings store unavailable")
        val settings = settingsStore.awaitLoadedSettings()

        val allPairs = settings.providers.flatMap { provider ->
            provider.models.map { model -> provider to model }
        }
        val selectedPair = when {
            requestedModelId != null -> {
                allPairs.firstOrNull { it.second.modelId == requestedModelId && it.first.enabled }
                    ?: allPairs.firstOrNull { it.second.modelId == requestedModelId }
            }

            else -> {
                val currentId = settings.assistants
                    .firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
                    ?.chatModelId
                    ?: settings.chatModelId
                allPairs.firstOrNull { it.second.id == currentId }
                    ?: allPairs.firstOrNull { it.second.id == settings.chatModelId }
            }
        }
        if (selectedPair == null) {
            return DebugBridgeSupport.report(
                action = DebugBridgeReceiver.ACTION_MODEL_SEARCH_SMOKE,
                requestId = requestId,
                startedAtMs = startedAt,
                ok = false,
            ) {
                put("error", "no_model_configured")
            }
        }
        val (provider, model) = selectedPair

        var modelError: String? = null
        val modelOk = runCatching {
            withTimeout(90_000L) {
                val manager = GlobalContext.get().get<ProviderManager>()
                val response = manager.getProviderByType(provider).generateTextFromStream(
                    provider,
                    listOf(UIMessage.user("Reply with exactly RIKKA_OK")),
                    TextGenerationParams(model = model, maxTokens = 256),
                )
                response.message.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .any { it.text.contains("RIKKA_OK") }
            }
        }.onFailure { modelError = it::class.java.simpleName }.getOrDefault(false)

        val searchOption = settings.searchServices.getOrNull(settings.searchServiceSelected)
            ?: settings.searchServices.firstOrNull()
        var searchError: String? = null
        val searchOk = if (searchOption == null) {
            searchError = "search_not_configured"
            false
        } else {
            runCatching {
                withTimeout(45_000L) {
                    SearchService.getService(searchOption).search(
                        buildJsonObject { put("query", "Android Developers Jetpack Compose") },
                        SearchCommonOptions(resultSize = 2),
                        searchOption,
                    ).getOrThrow().items.any { it.title.isNotBlank() && it.url.startsWith("https://") }
                }
            }.onFailure { searchError = it::class.java.simpleName }.getOrDefault(false)
        }

        return DebugBridgeSupport.report(
            action = DebugBridgeReceiver.ACTION_MODEL_SEARCH_SMOKE,
            requestId = requestId,
            startedAtMs = startedAt,
            ok = modelOk && searchOk,
        ) {
            put("modelOk", modelOk)
            put("searchOk", searchOk)
            put("modelId", model.modelId)
            put("providerType", DebugBridgeSupport.providerTypeName(provider))
            put("searchType", searchOption?.let { DebugBridgeSupport.searchTypeName(it) } ?: "none")
            modelError?.let { put("modelError", it) }
            searchError?.let { put("searchError", it) }
            put("durationMs", System.currentTimeMillis() - startedAt)
        }
    }
}
