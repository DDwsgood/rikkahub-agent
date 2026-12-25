package me.rerere.rikkahub.data.datastore

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.ReasoningLevel.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.reasoningOptions
import me.rerere.ai.provider.safeReasoning
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.bot.ModelTier
import kotlin.uuid.Uuid

internal fun Model.reasoningChoices(provider: ProviderSetting?) = reasoningOptions(provider)

internal fun Settings.chatReasoning(model: Model): ReasoningLevel {
    val requested = modelReasoningLevels[model.id] ?: defaultChatReasoning
    return model.safeReasoning(model.findProvider(providers), requested)
}

internal fun Settings.taskReasoning(model: Model, modelTier: ModelTier?): ReasoningLevel {
    val requested = when (modelTier) {
        ModelTier.DEEP -> if (deepModelId != null && model.id == deepModelId) deepModelReasoningLevel else null
        ModelTier.FAST -> if (fastModelId != Uuid.NIL && model.id == fastModelId) fastModelReasoningLevel else null
        else -> null
    } ?: modelReasoningLevels[model.id] ?: defaultChatReasoning
    return model.safeReasoning(model.findProvider(providers), requested)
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
