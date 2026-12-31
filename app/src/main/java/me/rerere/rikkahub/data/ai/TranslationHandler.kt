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
import me.rerere.ai.provider.withoutBuiltInTools
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.STREAM_CHUNK_RESET_METADATA_KEY
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.utils.applyPlaceholders
import java.util.Locale

class TranslationHandler(
    private val usageRecorder: UsageRecorder,
    private val providerManager: ProviderManager,
) {
    fun translateText(
        settings: Settings,
        sourceText: String,
        targetLanguage: Locale,
        usageTag: UsageTag? = UsageTag(UsageSource.TRANSLATION),
        onStreamUpdate: ((String) -> Unit)? = null,
    ): Flow<String> = flow {
        val model = settings.providers.findModelById(settings.translateModeId)
            ?: error("Translation model not found")
        val provider = model.findProvider(settings.providers)
            ?: error("Translation provider not found")

        val providerHandler = usageRecorder.wrap(providerManager.getProviderByType(provider), usageTag)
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
            accumulationMode = plan.accumulationMode,
            onStreamUpdate = onStreamUpdate,
        ).collect { emit(it) }
    }.flowOn(Dispatchers.IO)
}

/**
 * How a translation stream frames its text chunks:
 * - [INCREMENTAL]: each chunk is a new fragment, concatenated losslessly.
 * - [SNAPSHOT]: each chunk is the complete translation so far and replaces the previous text.
 * - [AUTO]: incremental by default, but a gateway may ignore incremental streaming and send
 *   cumulative snapshots. The two contracts are inherently ambiguous from chunk text alone,
 *   so cumulative mode is only switched on after two prefix-chain links from the start with at
 *   least one strict extension. A single overlap such as "的" followed by "的确" stays
 *   lossless; a delta stream that happens to form two prefix links is treated as cumulative
 *   (see [TranslationTextAccumulator]).
 */
internal enum class TranslationAccumulationMode {
    INCREMENTAL,
    SNAPSHOT,
    AUTO,
}

internal data class TranslationRequestPlan(
    val messages: List<UIMessage>,
    val params: TextGenerationParams,
    val accumulationMode: TranslationAccumulationMode,
) {
    val snapshotMode: Boolean
        get() = accumulationMode == TranslationAccumulationMode.SNAPSHOT
}

/**
 * Qwen-MT request/streaming contract (Alibaba Cloud Model Studio / Bailian docs):
 * - The OpenAI-compatible `/compatible-mode/v1/chat/completions` endpoint documents
 *   `translation_options` (sent via `extra_body` in the OpenAI Python SDK) but no top-level
 *   `incremental_output` field. That flag belongs to the native DashScope `parameters` object;
 *   sending it at the top level of a standard chat-completions request can return HTTP 400 on
 *   compatible gateways, so it is intentionally not injected here.
 * - `qwen-mt-flash` / `qwen-mt-lite` support incremental streaming on the compatible endpoint,
 *   while `qwen-mt-plus` (and other non-incremental Qwen-MT variants) only stream cumulative
 *   snapshots: every chunk's `delta.content` is the complete translation generated so far.
 * - Incremental-capable models use [TranslationAccumulationMode.AUTO] because a proxy/gateway
 *   may still return cumulative snapshots despite the model's default incremental streaming.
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
            "target_lang" to translationPromptLanguage(targetLanguage),
        )
        return TranslationRequestPlan(
            messages = listOf(UIMessage.user(prompt)),
            params = TextGenerationParams(
                model = model.withoutBuiltInTools(),
                reasoningLevel = ReasoningLevel.fromBudgetTokens(translateThinkingBudget),
            ),
            accumulationMode = TranslationAccumulationMode.INCREMENTAL,
        )
    }

    val accumulationMode = if (isQwenMtSnapshotModel(model.modelId)) {
        TranslationAccumulationMode.SNAPSHOT
    } else {
        TranslationAccumulationMode.AUTO
    }
    val customBody = listOf(
        CustomBody(
            key = "translation_options",
            value = buildJsonObject {
                put("source_lang", JsonPrimitive("auto"))
                put(
                    "target_lang",
                    JsonPrimitive(targetLanguageEnglishName(targetLanguage)),
                )
            },
        )
    )
    return TranslationRequestPlan(
        messages = listOf(UIMessage.user(sourceText)),
        params = TextGenerationParams(
            model = model.withoutBuiltInTools(),
            temperature = 0.3f,
            topP = 0.95f,
            customBody = customBody,
        ),
        accumulationMode = accumulationMode,
    )
}

/**
 * 翻译目标语言在提示词和结构化参数中统一使用英文语言名，而不是 Locale 代码：
 * 例如 `Locale.ITALIAN.toString()` 是 "it"，模型可能把它当成英文代词而翻错语言。
 * 未知或空 Locale 回退到英文显示名/语言标签，保证占位符不为空白。
 */
private fun translationPromptLanguage(locale: Locale): String {
    if (locale.language == "zh") {
        when (locale.script) {
            "Hant" -> return "Traditional Chinese"
            "Hans" -> return "Simplified Chinese"
        }
        when (locale.country) {
            "TW", "HK", "MO" -> return "Traditional Chinese"
            "CN", "SG" -> return "Simplified Chinese"
        }
    }
    return targetLanguageEnglishName(locale)
}

internal fun targetLanguageEnglishName(targetLanguage: Locale): String {
    val displayLanguage = targetLanguage.getDisplayLanguage(Locale.ENGLISH).trim()
    if (displayLanguage.isNotEmpty() && !displayLanguage.equals(targetLanguage.language, ignoreCase = true)) {
        return displayLanguage
    }

    val displayName = targetLanguage.getDisplayName(Locale.ENGLISH).trim()
    if (displayName.isNotEmpty()) return displayName

    return targetLanguage.toLanguageTag().trim()
        .ifEmpty { targetLanguage.language.trim() }
        .ifEmpty { "und" }
}

internal fun isQwenMtSnapshotModel(modelId: String): Boolean =
    ModelRegistry.QWEN_MT.match(modelId) && !isQwenMtIncrementalModel(modelId)

internal fun isQwenMtIncrementalModel(modelId: String): Boolean {
    val normalized = modelId.lowercase(Locale.ROOT)
    return ModelRegistry.QWEN_MT.match(modelId) &&
        ("flash" in normalized || "lite" in normalized)
}

/**
 * Accumulates translation text chunks from a provider stream.
 *
 * In [TranslationAccumulationMode.SNAPSHOT] every chunk is the current complete translation,
 * so it replaces the previous text (including repeated final frames). In
 * [TranslationAccumulationMode.INCREMENTAL] every chunk is appended losslessly. In
 * [TranslationAccumulationMode.AUTO] chunks are appended until the heuristic detects
 * cumulative snapshots: at least two consecutive prefix-chain links between successive chunks,
 * with at least one strict extension. From that point on chunks replace the text as snapshots.
 *
 * A single prefix overlap (which is all an ordinary delta stream such as "的" + "的确"
 * produces) never switches modes and is kept lossless. Two limitations remain because chunk
 * text alone cannot distinguish delta fragments from cumulative snapshots:
 * - A delta stream whose chunks form two consecutive prefix links (for example
 *   ["的", "的确", "的确好"]) is misclassified as cumulative and later flushes only "的确好".
 * - Two equal frames before any strict extension (for example ["你好", "你好"]) are ambiguous
 *   with repeated delta tokens (["哈", "哈"]). AUTO keeps them lossless and flushes
 *   "你好你好"; repeated frames are only deduplicated after a prefix chain confirms cumulative
 *   mode.
 */
internal class TranslationTextAccumulator(
    private val mode: TranslationAccumulationMode = TranslationAccumulationMode.AUTO,
) {
    constructor(snapshotMode: Boolean) : this(
        if (snapshotMode) TranslationAccumulationMode.SNAPSHOT
        else TranslationAccumulationMode.AUTO
    )

    var text: String = ""
        private set

    /**
     * True while an AUTO-mode prefix overlap could still turn out to be a cumulative snapshot.
     * Collectors can defer emitting this intermediate text; direct callers still get the
     * lossless delta text, and the stream-end flush always emits the final [text].
     */
    internal val isProvisional: Boolean
        get() = mode == TranslationAccumulationMode.AUTO && !cumulativeConfirmed && prefixLinkCount > 0

    private var previousIncoming: String? = null
    private var prefixLinkCount: Int = 0
    private var prefixChainHasStrictExtension: Boolean = false
    private var cumulativeConfirmed: Boolean = false
    private var incrementalConfirmed: Boolean = false

    fun append(incoming: String): String {
        if (incoming.isEmpty()) return text
        text = when (mode) {
            TranslationAccumulationMode.SNAPSHOT -> incoming
            TranslationAccumulationMode.INCREMENTAL -> text + incoming
            TranslationAccumulationMode.AUTO -> appendAuto(incoming)
        }
        return text
    }

    private fun appendAuto(incoming: String): String {
        if (incrementalConfirmed) return text + incoming
        if (cumulativeConfirmed) {
            previousIncoming = incoming
            return incoming
        }
        val previous = previousIncoming
        if (previous != null && incoming.startsWith(previous)) {
            prefixLinkCount += 1
            if (incoming.length > previous.length) prefixChainHasStrictExtension = true
        } else {
            // A cumulative stream must extend from the first frame. Repeated newlines or
            // words midway through a delta stream must never replace the preceding text.
            if (previous != null) incrementalConfirmed = true
            prefixLinkCount = 0
            prefixChainHasStrictExtension = false
        }
        previousIncoming = incoming
        if (prefixLinkCount >= CUMULATIVE_CONFIRMATION_LINKS && prefixChainHasStrictExtension) {
            // Documented trade-off: a real delta chain with the same prefix links is
            // indistinguishable from snapshots and is treated as cumulative from here on.
            cumulativeConfirmed = true
            return incoming
        }
        // Never drop incoming delta content while cumulative semantics are unproven.
        return text + incoming
    }

    private companion object {
        const val CUMULATIVE_CONFIRMATION_LINKS = 2
    }
}

internal fun Flow<StreamChunk>.collectTranslatedText(
    accumulationMode: TranslationAccumulationMode,
    onStreamUpdate: ((String) -> Unit)? = null,
): Flow<String> = flow {
    if (accumulationMode == TranslationAccumulationMode.INCREMENTAL) {
        val segments = linkedMapOf<String, StringBuilder>()
        var last = ""
        collect { chunk ->
            when (chunk) {
                is StreamChunk.TextStart -> {
                    if (chunk.metadata?.get(STREAM_CHUNK_RESET_METADATA_KEY) != JsonPrimitive(true)) return@collect
                    segments[chunk.id] = StringBuilder()
                }
                is StreamChunk.TextDelta -> segments.getOrPut(chunk.id) { StringBuilder() }.append(chunk.text)
                else -> return@collect
            }
            val text = segments.values.joinToString("")
            if (text != last && (text.isNotBlank() || last.isNotEmpty())) {
                last = text
                onStreamUpdate?.invoke(text)
                emit(text)
            }
        }
        return@flow
    }
    val accumulator = TranslationTextAccumulator(accumulationMode)
    var lastEmitted = ""
    collect { chunk ->
        if (chunk is StreamChunk.TextDelta) {
            val translatedText = accumulator.append(chunk.text)
            if (!accumulator.isProvisional &&
                translatedText.isNotBlank() &&
                translatedText != lastEmitted
            ) {
                lastEmitted = translatedText
                onStreamUpdate?.invoke(translatedText)
                emit(translatedText)
            }
        }
    }
    // An unresolved prefix overlap at end of stream is treated as incremental (lossless),
    // so make sure the caller still receives the final translated text.
    val finalText = accumulator.text
    if (finalText.isNotBlank() && finalText != lastEmitted) {
        onStreamUpdate?.invoke(finalText)
        emit(finalText)
    }
}

internal fun Flow<StreamChunk>.collectTranslatedText(
    snapshotMode: Boolean,
    onStreamUpdate: ((String) -> Unit)? = null,
): Flow<String> = collectTranslatedText(
    accumulationMode = if (snapshotMode) {
        TranslationAccumulationMode.SNAPSHOT
    } else {
        TranslationAccumulationMode.AUTO
    },
    onStreamUpdate = onStreamUpdate,
)
