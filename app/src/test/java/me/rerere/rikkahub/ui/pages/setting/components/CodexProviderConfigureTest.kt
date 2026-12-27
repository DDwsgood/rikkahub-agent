package me.rerere.rikkahub.ui.pages.setting.components

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelCapabilities
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.ui.pages.setting.applyManualModelId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CodexProviderConfigureTest {
    @Test
    fun `model refresh preserves local settings and missing models`() {
        val existingId = Uuid.random()
        val existing = Model(
            modelId = "gpt-5-codex",
            displayName = "My Codex",
            id = existingId,
            type = ModelType.EMBEDDING,
            customHeaders = listOf(CustomHeader("X-Test", "value")),
            customBodies = listOf(CustomBody("test", JsonPrimitive(true))),
            inputModalities = listOf(Modality.TEXT),
            abilities = emptyList(),
            tools = setOf(BuiltInTools.Search),
        )
        val missing = Model(modelId = "locally-kept", displayName = "Local model")
        val refreshedCaps = ModelCapabilities(
            input = listOf(Modality.TEXT, Modality.IMAGE),
            output = listOf(Modality.TEXT),
            context = 272_000,
            tools = true,
            reasoning = true,
            efforts = listOf(ReasoningLevel.LOW, ReasoningLevel.HIGH),
        )
        val refreshed = Model(
            modelId = "gpt-5-codex",
            displayName = "Updated name",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            contextLength = 272_000,
            supportedReasoningLevels = listOf(ReasoningLevel.LOW, ReasoningLevel.HIGH),
            advertised = refreshedCaps,
            capabilityScope = "chatgpt.com/backend-api/codex:gpt-5-codex",
        )
        val added = Model(modelId = "gpt-5.1-codex", contextLength = 500_000)

        val merged = mergeCodexModels(
            existing = listOf(existing, missing),
            refreshed = listOf(refreshed, added),
        )

        assertEquals(existingId, merged[0].id)
        assertEquals("My Codex", merged[0].displayName)
        assertEquals(ModelType.EMBEDDING, merged[0].type)
        assertEquals(existing.customHeaders, merged[0].customHeaders)
        assertEquals(existing.customBodies, merged[0].customBodies)
        assertEquals(existing.tools, merged[0].tools)
        assertEquals(refreshed.inputModalities, merged[0].inputModalities)
        assertEquals(refreshed.abilities, merged[0].abilities)
        assertEquals(272_000, merged[0].contextLength)
        assertEquals(listOf(ReasoningLevel.LOW, ReasoningLevel.HIGH), merged[0].supportedReasoningLevels)
        assertEquals(refreshedCaps, merged[0].advertised)
        assertEquals("chatgpt.com/backend-api/codex:gpt-5-codex", merged[0].capabilityScope)
        assertEquals(missing, merged[1])
        assertEquals(added, merged[2])
    }

    @Test
    fun `mergeCodexModels respects providerOverwrite, clears stale reasoning levels and preserves context fallback`() {
        val overwritten = Model(
            modelId = "gpt-6.2-sol",
            displayName = "Overwritten",
            providerOverwrite = ProviderSetting.OpenAI(baseUrl = "https://custom.example/v1"),
            abilities = listOf(ModelAbility.TOOL),
            contextLength = 64_000,
        )
        val noLongerReasoning = Model(
            modelId = "gpt-oss-120b",
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            supportedReasoningLevels = listOf(ReasoningLevel.HIGH),
            contextLength = 128_000,
        )
        val shrunkEfforts = Model(
            modelId = "gpt-5.5",
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            supportedReasoningLevels = listOf(ReasoningLevel.LOW, ReasoningLevel.HIGH),
            contextLength = 272_000,
        )

        val merged = mergeCodexModels(
            existing = listOf(overwritten, noLongerReasoning, shrunkEfforts),
            refreshed = listOf(
                Model(
                    modelId = "gpt-6.2-sol",
                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    contextLength = 500_000,
                ),
                Model(
                    modelId = "gpt-oss-120b",
                    abilities = listOf(ModelAbility.TOOL),
                    supportedReasoningLevels = emptyList(),
                    contextLength = null,
                ),
                Model(
                    modelId = "gpt-5.5",
                    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                    supportedReasoningLevels = emptyList(),
                    advertised = ModelCapabilities(tools = true, reasoning = true, efforts = emptyList()),
                    contextLength = null,
                ),
            ),
        )

        assertEquals(overwritten, merged[0])
        assertEquals(listOf(ModelAbility.TOOL), merged[1].abilities)
        assertTrue(merged[1].supportedReasoningLevels.isEmpty())
        assertEquals(128_000, merged[1].contextLength)
        assertTrue(merged[2].supportedReasoningLevels.isEmpty())
        assertEquals(272_000, merged[2].contextLength)
    }

    @Test
    fun `applyManualModelId inherits remote metadata and resets stale fields on fallback`() {
        val provider = ProviderSetting.Grok()
        val remoteImage = Model(
            modelId = "grok-imagine-image",
            displayName = "Grok Imagine",
            type = ModelType.IMAGE,
            inputModalities = listOf(Modality.TEXT),
            outputModalities = listOf(Modality.IMAGE),
            abilities = emptyList(),
            contextLength = 32_000,
            supportedParameters = listOf("aspect_ratio"),
            pricePromptPerToken = 0.001,
            priceCompletionPerToken = 0.002,
            advertised = ModelCapabilities(context = 32_000),
            capabilityScope = "api.x.ai/v1:grok-imagine-image",
        )

        val matched = applyManualModelId(
            model = Model(),
            id = "grok-imagine-image",
            parentProvider = provider,
            remoteModels = listOf(remoteImage),
        )
        assertEquals(ModelType.IMAGE, matched.type)
        assertEquals(listOf(Modality.IMAGE), matched.outputModalities)
        assertEquals(32_000, matched.contextLength)
        assertEquals(listOf("aspect_ratio"), matched.supportedParameters)
        assertEquals(0.001, matched.pricePromptPerToken)
        assertEquals(0.002, matched.priceCompletionPerToken)

        // Editing away from the image model resets type/modalities/pricing and re-resolves registry defaults.
        val fallback = applyManualModelId(
            model = matched,
            id = "custom-unknown-chat",
            parentProvider = provider,
            remoteModels = listOf(remoteImage),
        )
        assertEquals(ModelType.CHAT, fallback.type)
        assertEquals(listOf(Modality.TEXT), fallback.inputModalities)
        assertEquals(listOf(Modality.TEXT), fallback.outputModalities)
        assertTrue(fallback.abilities.isEmpty())
        assertNull(fallback.contextLength)
        assertTrue(fallback.supportedParameters.isEmpty())
        assertNull(fallback.pricePromptPerToken)
        assertNull(fallback.priceCompletionPerToken)
        assertNull(fallback.advertised)
    }
}
