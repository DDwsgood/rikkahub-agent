package me.rerere.ai.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInToolSupportTest {

    @Test
    fun `provider capability matrix matches provider serialization support`() {
        assertEquals(
            setOf(BuiltInTools.Search, BuiltInTools.UrlContext),
            ProviderSetting.Google().supportedBuiltInTools(),
        )
        assertEquals(
            setOf(BuiltInTools.Search, BuiltInTools.UrlContext),
            ProviderSetting.GeminiOAuth().supportedBuiltInTools(),
        )
        assertEquals(
            setOf(BuiltInTools.Search),
            ProviderSetting.Claude().supportedBuiltInTools(),
        )
        assertEquals(
            setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration),
            ProviderSetting.OpenAI(useResponseApi = true).supportedBuiltInTools(),
        )
        assertTrue(ProviderSetting.OpenAI(useResponseApi = false).supportedBuiltInTools().isEmpty())
        for (provider in listOf(
            ProviderSetting.Codex(),
            ProviderSetting.Grok(),
            ProviderSetting.AICore(),
            ProviderSetting.LiteRtLocal(),
            ProviderSetting.LlamaCppLocal(),
        )) {
            assertTrue(
                "${provider::class.simpleName} should not claim built-in server tool support",
                provider.supportedBuiltInTools().isEmpty(),
            )
        }
    }

    @Test
    fun `withoutBuiltInTools strips server tools but preserves other model fields`() {
        val plain = Model(modelId = "plain")
        assertSame(plain, plain.withoutBuiltInTools())

        val model = Model(
            modelId = "gemini",
            displayName = "Gemini",
            tools = setOf(BuiltInTools.Search, BuiltInTools.UrlContext),
            customHeaders = listOf(CustomHeader("X-Test", "1")),
            customBodies = listOf(CustomBody("test", kotlinx.serialization.json.JsonPrimitive(true))),
        )
        val stripped = model.withoutBuiltInTools()
        assertTrue(stripped.tools.isEmpty())
        assertEquals(model.modelId, stripped.modelId)
        assertEquals(model.id, stripped.id)
        assertEquals(model.customHeaders, stripped.customHeaders)
        assertEquals(model.customBodies, stripped.customBodies)
    }
}
