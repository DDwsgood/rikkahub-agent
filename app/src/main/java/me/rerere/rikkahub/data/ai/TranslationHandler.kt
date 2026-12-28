package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.utils.applyPlaceholders
import java.util.Locale

class TranslationHandler(
    private val providerManager: ProviderManager,
) {
    fun translateText(
        settings: Settings,
        sourceText: String,
        targetLanguage: Locale,
        onStreamUpdate: ((String) -> Unit)? = null,
    ): Flow<String> = flow {
        val model = settings.providers.findModelById(settings.translateModeId)
            ?: error("Translation model not found")
        val provider = model.findProvider(settings.providers)
            ?: error("Translation provider not found")

        val providerHandler = providerManager.getProviderByType(provider)
        val plan = buildTranslationRequestPlan(
            model = model,
            sourceText = sourceText,
            targetLanguage = targetLanguage,
            translatePrompt = settings.translatePrompt,
            translateThinkingBudget = settings.translateThinkingBudget,
        )

        providerHandler.streamText(
            providerSetting = provider,
            messages = plan.messages,
            params = plan.params,
        ).collectTranslatedText(
            snapshotMode = plan.snapshotMode,
            onStreamUpdate = onStreamUpdate,
        ).collect { emit(it) }
    }.flowOn(Dispatchers.IO)
}

internal data class TranslationRequestPlan(
    val messages: List<UIMessage>,
    val params: TextGenerationParams,
    val snapshotMode: Boolean,
)

/**
 * Qwen-MT has two streaming modes:
 * - `qwen-mt-flash` / `qwen-mt-lite` support incremental streaming only when
 *   `incremental_output=true` is sent in the request body (top-level for HTTP, `extra_body`
 *   in the OpenAI Python SDK).
 * - `qwen-mt-plus` only supports non-incremental streaming: every chunk's `delta.content` is
 *   the complete translation generated so far (a cumulative snapshot, not a delta).
 */
internal fun buildTranslationRequestPlan(
    model: Model,
    sourceText: String,
    targetLanguage: Locale,
    translatePrompt: String,
    translateThinkingBudget: Int,
): TranslationRequestPlan {
    if (!ModelRegistry.QWEN_MT.match(model.modelId)) {
        val prompt = translatePrompt.applyPlaceholders(
            "source_text" to sourceText,
            "target_lang" to targetLanguage.toString(),
        )
        return TranslationRequestPlan(
            messages = listOf(UIMessage.user(prompt)),
            params = TextGenerationParams(
                model = model,
                reasoningLevel = ReasoningLevel.fromBudgetTokens(translateThinkingBudget),
            ),
            snapshotMode = false,
        )
    }

    val snapshotMode = isQwenMtSnapshotModel(model.modelId)
    val customBody = buildList {
        add(
            CustomBody(
                key = "translation_options",
                value = buildJsonObject {
                    put("source_lang", JsonPrimitive("auto"))
                    put(
                        "target_lang",
                        JsonPrimitive(targetLanguage.getDisplayLanguage(Locale.ENGLISH)),
                    )
                },
            )
        )
        if (supportsQwenMtIncrementalOutput(model.modelId)) {
            add(CustomBody(key = "incremental_output", value = JsonPrimitive(true)))
        }
    }
    return TranslationRequestPlan(
        messages = listOf(UIMessage.user(sourceText)),
        params = TextGenerationParams(
            model = model,
            temperature = 0.3f,
            topP = 0.95f,
            customBody = customBody,
        ),
        snapshotMode = snapshotMode,
    )
}

internal fun isQwenMtSnapshotModel(modelId: String): Boolean {
    val normalized = modelId.lowercase(Locale.ROOT)
    return ModelRegistry.QWEN_MT.match(modelId) && "plus" in normalized
}

internal fun supportsQwenMtIncrementalOutput(modelId: String): Boolean {
    val normalized = modelId.lowercase(Locale.ROOT)
    return ModelRegistry.QWEN_MT.match(modelId) &&
        ("flash" in normalized || "lite" in normalized)
}

/**
 * Accumulates translation text chunks from a provider stream.
 *
 * In [snapshotMode] every chunk is the current complete translation, so it replaces the
 * previous text. Otherwise chunks are treated as deltas, while still tolerating a gateway
 * that ignores `incremental_output` and sends cumulative snapshots: a strictly longer chunk
 * starting with the accumulated text is treated as the new snapshot instead of being appended
 * again (which would duplicate the whole prefix).
 */
internal class TranslationTextAccumulator(
    private val snapshotMode: Boolean = false,
) {
    var text: String = ""
        private set

    fun append(incoming: String): String {
        if (incoming.isEmpty()) return text
        text = when {
            snapshotMode -> incoming
            text.isEmpty() -> incoming
            incoming.length > text.length && incoming.startsWith(text) -> incoming
            else -> text + incoming
        }
        return text
    }
}

internal fun Flow<StreamChunk>.collectTranslatedText(
    snapshotMode: Boolean,
    onStreamUpdate: ((String) -> Unit)? = null,
): Flow<String> = flow {
    val accumulator = TranslationTextAccumulator(snapshotMode)
    var lastEmitted = ""
    collect { chunk ->
        if (chunk is StreamChunk.TextDelta) {
            val translatedText = accumulator.append(chunk.text)
            if (translatedText.isNotBlank() && translatedText != lastEmitted) {
                lastEmitted = translatedText
                onStreamUpdate?.invoke(translatedText)
                emit(translatedText)
            }
        }
    }
}
