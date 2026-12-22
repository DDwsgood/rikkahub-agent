package me.rerere.rikkahub.ui.pages.setting.bot

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.chatReasoning
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.rememberChatModel
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid

/**
 * The Main Bot always runs on the [DEFAULT_ASSISTANT_ID] row, never on `settings.assistantId`.
 * Keeping every Main Bot read/write behind these helpers prevents the UI from drifting to a
 * stale or externally mutated `assistantId`.
 */
fun Settings.mainBotAssistant(): Assistant =
    assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID } ?: getCurrentAssistant()

/** Chat model used by the Main Bot / main conversation (assistant override, else global). */
fun Settings.mainBotChatModel(): Model? =
    findModelById(mainBotAssistant().chatModelId ?: chatModelId)

/** Effective reasoning level for [model], falling back to the global default. */
fun Settings.mainBotReasoning(model: Model? = mainBotChatModel()): ReasoningLevel =
    model?.let { chatReasoning(it) } ?: defaultChatReasoning

/**
 * Updates the Main Bot's chat model and keeps the legacy `settings.chatModelId` mirror in sync
 * inside a single settings transform. Also records the model in the recent-model list.
 */
fun Settings.withMainBotModel(modelId: Uuid): Settings {
    val targetId = mainBotAssistant().id
    return copy(
        chatModelId = modelId,
        assistants = assistants.map { assistant ->
            if (assistant.id == targetId) assistant.copy(chatModelId = modelId) else assistant
        },
    ).rememberChatModel(modelId)
}

/**
 * Updates the Main Bot reasoning level. `modelReasoningLevels` is authoritative per model;
 * `defaultChatReasoning` is mirrored so callers reading the legacy default stay consistent.
 */
fun Settings.withMainBotReasoningLevel(modelId: Uuid, level: ReasoningLevel): Settings =
    copy(
        defaultChatReasoning = level,
        modelReasoningLevels = modelReasoningLevels + (modelId to level),
    )
