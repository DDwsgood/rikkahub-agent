package me.rerere.rikkahub.data.datastore

import me.rerere.ai.core.ReasoningLevel.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.withManualCapabilities
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatModelPreferencesTest {
    private val first = Model(modelId = "model-a", abilities = listOf(ModelAbility.REASONING),
        supportedReasoningLevels = listOf(LOW, MEDIUM, HIGH, XHIGH))
    private val second = first.copy(id = Uuid.random(), modelId = "model-b")
    private val active = Assistant(chatModelId = first.id)
    private val settings = Settings(
        providers = listOf(ProviderSetting.OpenAI(models = listOf(first, second))),
        chatModelId = first.id,
        assistants = listOf(active, Assistant(), Assistant(chatModelId = second.id)),
        assistantId = active.id,
        defaultChatReasoning = MEDIUM,
    )

    @Test
    fun `restored alias keeps independent fast and deep choices and context budget`() {
        val gateway = ProviderSetting.OpenAI(baseUrl = "https://gateway.invalid/v1", enabled = true)
        val alias = Model(modelId = "team-alpha").withManualCapabilities(gateway, 65536, true, listOf(LOW, HIGH))
        val saved = settings.copy(
            providers = listOf(gateway.copy(models = listOf(alias))),
            chatModelId = alias.id, fastModelId = alias.id, deepModelId = alias.id,
            fastModelReasoningLevel = LOW, deepModelReasoningLevel = HIGH,
            modelReasoningLevels = mapOf(alias.id to XHIGH),
            autoCompactionThresholdMode = AutoCompactionThresholdMode.PERCENT,
        )
        val restored = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(saved)).normalizeForRestore()
        val model = restored.findModelById(alias.id)!!
        assertEquals(65536, restored.getCompactionContextLength(model))
        assertEquals(AUTO, restored.chatReasoning(model))
        assertEquals(LOW, restored.taskReasoning(model, ModelTier.FAST))
        assertEquals(HIGH, restored.taskReasoning(model, ModelTier.DEEP))
    }

    @Test
    fun `same model shares an override and explicit auto survives a new global default and reload`() {
        val saved = settings.copy(modelReasoningLevels = mapOf(first.id to AUTO))
        val restored = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(saved))
        assertEquals(listOf(AUTO, AUTO, HIGH), restored.copy(defaultChatReasoning = HIGH)
            .withChatReasoning().assistants.map { it.reasoningLevel })
        assertEquals(HIGH, saved.copy(modelReasoningLevels = mapOf(first.id to HIGH)).chatReasoning(first))
        assertEquals(MEDIUM, saved.chatReasoning(second))
    }

    @Test
    fun `legacy migration prefers active assistant and never pins untouched defaults`() {
        val old = settings.copy(assistants = listOf(active.copy(reasoningLevel = LOW),
            Assistant(reasoningLevel = HIGH), Assistant(chatModelId = second.id)))
        val migrated = old.withChatReasoning(importLegacy = true)
        assertEquals(mapOf(first.id to LOW), migrated.modelReasoningLevels)
        assertEquals(listOf(LOW, LOW, MEDIUM), migrated.assistants.map { it.reasoningLevel })
        assertEquals(HIGH, migrated.copy(defaultChatReasoning = HIGH).withChatReasoning().chatReasoning(second))
    }

    @Test
    fun `catalog overrides provider fallback and unsupported efforts resolve to a usable choice`() {
        val limited = first.copy(supportedReasoningLevels = listOf(HIGH, LOW, LOW))
        assertEquals(listOf(AUTO, LOW, HIGH), limited.reasoningChoices(ProviderSetting.Codex()))
        assertEquals(AUTO, settings.copy(defaultChatReasoning = MAX).chatReasoning(limited))
        assertEquals(listOf(AUTO), first.copy(supportedReasoningLevels = emptyList()).reasoningChoices(null))
        assertEquals(AUTO, settings.copy(defaultChatReasoning = OFF).chatReasoning(limited))
        assertEquals(XHIGH, first.reasoningChoices(ProviderSetting.Codex()).last())
        assertTrue(Model().reasoningChoices(null).isEmpty())
    }

    @Test
    fun `recent shortcuts omit current unavailable duplicate and non-chat models and keep five`() {
        val other = List(6) { Model(modelId = "other-$it") }
        val disabled = Model()
        val image = Model(type = ModelType.IMAGE)
        val s = settings.copy(
            providers = listOf(ProviderSetting.OpenAI(models = other + first + image),
                ProviderSetting.OpenAI(enabled = false, models = listOf(disabled))),
            recentChatModelIds = listOf(first.id, image.id, disabled.id, Uuid.random(), other.first().id) +
                other.map { it.id },
        )
        assertEquals(other.take(5), s.recentChatModels())
        val remembered = other.fold(settings) { acc, model -> acc.rememberChatModel(model.id) }
            .rememberChatModel(other[1].id).rememberChatModel(first.id)
        assertEquals(6, remembered.recentChatModelIds.size)
        assertEquals(listOf(first.id, other[1].id, other.last().id), remembered.recentChatModelIds.take(3))
    }

    @Test
    fun `restoring a legacy backup preserves assistant reasoning levels`() {
        val legacyBackup = settings.copy(
            defaultChatReasoning = AUTO,
            modelReasoningLevels = emptyMap(),
            assistants = listOf(active.copy(reasoningLevel = HIGH), Assistant(chatModelId = second.id, reasoningLevel = LOW)),
        )
        val restored = legacyBackup.normalizeForRestore()
        assertEquals(mapOf(first.id to HIGH, second.id to LOW), restored.modelReasoningLevels)
        assertEquals(HIGH, restored.chatReasoning(first))
        assertEquals(LOW, restored.chatReasoning(second))
    }
}
