package me.rerere.rikkahub.data.datastore

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.ReasoningLevel.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ModelRegistry
import kotlin.math.abs
import kotlin.uuid.Uuid

/** Prefer the model catalog. Older saved models fall back to the provider's effort mapping. */
internal fun Model.reasoningChoices(provider: ProviderSetting?): List<ReasoningLevel> {
    if (ModelAbility.REASONING !in abilities) return emptyList()
    if (supportedReasoningLevels.isNotEmpty()) {
        return ReasoningLevel.entries.filter { it == AUTO || it in supportedReasoningLevels }
    }
    return when (provider) {
        is ProviderSetting.Codex -> ReasoningLevel.entries - MAX
        is ProviderSetting.Grok -> listOf(OFF, AUTO, LOW, MEDIUM, HIGH)
        is ProviderSetting.Google, is ProviderSetting.GeminiOAuth ->
            if (ModelRegistry.GEMINI_3_SERIES.match(modelId)) ReasoningLevel.entries - MAX else ReasoningLevel.entries
        is ProviderSetting.OpenAI -> {
            val host = provider.baseUrl.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
            when {
                host == "api.openai.com" && modelId.startsWith("gpt-5") -> ReasoningLevel.entries - MAX
                provider.useResponseApi -> ReasoningLevel.entries
                host == "api.deepseek.com" -> ReasoningLevel.entries - MEDIUM
                host == "integrate.api.nvidia.com" &&
                    modelId.contains("deepseek-v4", ignoreCase = true) -> listOf(OFF, AUTO, HIGH, MAX)
                host == "api.mistral.ai" -> emptyList()
                host in setOf("ark.cn-beijing.volces.com", "chat.intern-ai.org.cn", "api.siliconflow.cn",
                    "aiping.cn", "open.bigmodel.cn", "api.xiaomimimo.com", "token-plan-cn.xiaomimimo.com",
                    "api.moonshot.cn") -> listOf(OFF, AUTO)
                else -> ReasoningLevel.entries
            }
        }
        else -> ReasoningLevel.entries
    }
}

internal fun Settings.chatReasoning(model: Model): ReasoningLevel {
    val requested = modelReasoningLevels[model.id] ?: defaultChatReasoning
    val choices = model.reasoningChoices(model.findProvider(providers))
    if (choices.isEmpty()) return AUTO
    if (requested in choices) return requested
    if (requested == OFF) return AUTO
    return choices.filter { it != AUTO && it != OFF }.minByOrNull { abs(it.ordinal - requested.ordinal) } ?: AUTO
}

/** Legacy assistant-level values are imported once, preferring the active assistant on conflicts. */
internal fun Settings.withChatReasoning(importLegacy: Boolean = false): Settings {
    val levels = if (!importLegacy) modelReasoningLevels else buildMap {
        assistants.sortedBy { it.id == assistantId }.forEach { assistant ->
            if (assistant.reasoningLevel != AUTO) put(assistant.chatModelId ?: chatModelId, assistant.reasoningLevel)
        }
    }
    val updated = if (importLegacy) copy(modelReasoningLevels = levels) else this
    return updated.copy(assistants = assistants.map { assistant ->
        val model = findModelById(assistant.chatModelId ?: chatModelId) ?: return@map assistant
        val level = updated.chatReasoning(model)
        if (assistant.reasoningLevel == level) assistant else assistant.copy(reasoningLevel = level)
    })
}

/** Preserve assistant-level reasoning values when restoring a backup created before per-model persistence. */
internal fun Settings.normalizeForRestore(): Settings = withChatReasoning(
    importLegacy = modelReasoningLevels.isEmpty() && assistants.any { it.reasoningLevel != AUTO },
)

internal fun Settings.rememberChatModel(id: Uuid): Settings =
    copy(recentChatModelIds = (listOf(id) + recentChatModelIds).distinct().take(6))

internal fun Settings.recentChatModels(): List<Model> {
    val active = getCurrentChatModel()?.id
    return recentChatModelIds.distinct().asSequence().filterNot { it == active }
        .mapNotNull { findModelById(it) }
        .filter { it.type == ModelType.CHAT && it.findProvider(providers, checkOverwrite = false)?.enabled == true }
        .take(5).toList()
}
