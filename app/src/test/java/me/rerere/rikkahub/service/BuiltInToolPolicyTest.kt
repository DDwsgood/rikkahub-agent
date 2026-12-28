package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.tools.resolveEffectiveBuiltInTools
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInToolPolicyTest {

    private fun model(vararg tools: BuiltInTools) = Model(
        modelId = "test-model",
        tools = tools.toSet(),
    )

    @Test
    fun `auto review keeps explicit supported built in tools instead of stripping them`() {
        val m = model(BuiltInTools.Search)
        assertEquals(
            setOf(BuiltInTools.Search),
            resolveEffectiveBuiltInTools(m, ProviderSetting.Google(), ChatPermissionMode.AUTO_REVIEW, false),
        )
        assertEquals(
            setOf(BuiltInTools.Search),
            resolveEffectiveBuiltInTools(m, ProviderSetting.Claude(), ChatPermissionMode.AUTO_REVIEW, false),
        )
        assertEquals(
            setOf(BuiltInTools.Search),
            resolveEffectiveBuiltInTools(m, ProviderSetting.OpenAI(useResponseApi = true), ChatPermissionMode.AUTO_REVIEW, false),
        )
        assertEquals(
            setOf(BuiltInTools.Search),
            resolveEffectiveBuiltInTools(m, ProviderSetting.Google(), ChatPermissionMode.FULL_ACCESS, false),
        )
        assertEquals(
            setOf(BuiltInTools.Search),
            resolveEffectiveBuiltInTools(m, ProviderSetting.Google(), null, false),
        )
        assertTrue(
            "Chat Completions provider does not serialize built-ins; filter them out",
            resolveEffectiveBuiltInTools(
                m,
                ProviderSetting.OpenAI(useResponseApi = false),
                ChatPermissionMode.AUTO_REVIEW,
                false,
            ).isEmpty(),
        )
    }

    @Test
    fun `manual mode disables server built ins until explicit user consent`() {
        val googleModel = model(BuiltInTools.Search, BuiltInTools.UrlContext, BuiltInTools.ImageGeneration)
        assertTrue(
            resolveEffectiveBuiltInTools(googleModel, ProviderSetting.Google(), ChatPermissionMode.MANUAL, false)
                .isEmpty(),
        )
        assertEquals(
            setOf(BuiltInTools.Search, BuiltInTools.UrlContext),
            resolveEffectiveBuiltInTools(googleModel, ProviderSetting.Google(), ChatPermissionMode.MANUAL, true),
        )
        val openAiModel = model(BuiltInTools.Search, BuiltInTools.ImageGeneration)
        assertEquals(
            setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration),
            resolveEffectiveBuiltInTools(
                openAiModel,
                ProviderSetting.OpenAI(useResponseApi = true),
                ChatPermissionMode.MANUAL,
                true,
            ),
        )
    }

    @Test
    fun `local search fallback mounts whenever built in search is unavailable or disabled`() {
        val builtInModel = model(BuiltInTools.Search)
        val assistantLocalOff = Assistant(enableWebSearch = false)
        val assistantLocalOn = Assistant(enableWebSearch = true)

        assertTrue(
            "manual default falls back to local search_web",
            shouldUseExternalWebSearch(
                assistantLocalOff,
                builtInModel,
                ProviderSetting.Google(),
                ChatPermissionMode.MANUAL,
                allowRemoteBuiltInToolsInManual = false,
            ),
        )
        assertFalse(
            "explicit manual consent allows provider built-in search",
            shouldUseExternalWebSearch(
                assistantLocalOff,
                builtInModel,
                ProviderSetting.Google(),
                ChatPermissionMode.MANUAL,
                allowRemoteBuiltInToolsInManual = true,
            ),
        )
        assertFalse(
            "auto review honors explicit built-in search",
            shouldUseExternalWebSearch(
                assistantLocalOff,
                builtInModel,
                ProviderSetting.Google(),
                ChatPermissionMode.AUTO_REVIEW,
                allowRemoteBuiltInToolsInManual = false,
            ),
        )
        assertTrue(
            "unsupported provider falls back to local search",
            shouldUseExternalWebSearch(
                assistantLocalOff,
                builtInModel,
                ProviderSetting.OpenAI(useResponseApi = false),
                ChatPermissionMode.AUTO_REVIEW,
                allowRemoteBuiltInToolsInManual = false,
            ),
        )
        assertTrue(
            "assistant local search enabled without built-in mounts local search",
            shouldUseExternalWebSearch(
                assistantLocalOn,
                model(),
                ProviderSetting.Google(),
                ChatPermissionMode.AUTO_REVIEW,
                allowRemoteBuiltInToolsInManual = false,
            ),
        )
        assertFalse(
            "no search intent mounts nothing",
            shouldUseExternalWebSearch(
                assistantLocalOff,
                model(),
                ProviderSetting.Google(),
                ChatPermissionMode.AUTO_REVIEW,
                allowRemoteBuiltInToolsInManual = false,
            ),
        )
        assertTrue(
            "task sessions keep forced local search unless built-in search is active",
            shouldUseExternalWebSearch(
                assistantLocalOff,
                model(),
                ProviderSetting.Google(),
                ChatPermissionMode.AUTO_REVIEW,
                allowRemoteBuiltInToolsInManual = false,
                forceTaskSearch = true,
            ),
        )
    }

    @Test
    fun `background auxiliary generation params strip built in tools`() {
        val customHeaders = listOf(CustomHeader("X-Test", "1"))
        val customBodies = listOf(CustomBody("flag", JsonPrimitive(true)))
        val m = Model(
            modelId = "m",
            tools = setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration),
            customHeaders = customHeaders,
            customBodies = customBodies,
        )
        val params = backgroundTextGenerationParams(m)
        assertTrue(params.model.tools.isEmpty())
        assertEquals(customHeaders, params.customHeaders)
        assertEquals(customBodies, params.customBody)
    }
}
