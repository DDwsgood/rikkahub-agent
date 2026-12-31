package me.rerere.ai.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.ReasoningLevel.*
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class ModelCapabilitiesTest {
    private val deepseek = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1")
    private val gateway = ProviderSetting.OpenAI(baseUrl = "https://gateway.invalid/v1")
    private val model = Model(modelId = "deepseek-flash", abilities = listOf(ModelAbility.REASONING))
    private fun row(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun `alias manual settings persist, survive refresh and restore the newest automatic values`() {
        val alias = Model(modelId = "team-alpha")
        val edited = alias.withManualCapabilities(gateway, 65536, true, listOf(LOW, HIGH))
        val restored = Json.decodeFromString<Model>(Json.encodeToString(edited)).resolveCapabilities(gateway)
        assertEquals(65536, restored.contextLength)
        assertEquals(listOf(AUTO, LOW, HIGH), restored.reasoningOptions(gateway))
        val params = TextGenerationParams(model = restored, reasoningLevel = HIGH)
        assertEquals("\"high\"", chat(gateway, params)["reasoning_effort"].toString())
        assertEquals("\"team-alpha\"", chat(gateway, params)["model"].toString())
        assertTrue(runCatching { row("""{"reasoning_effort":"max"}""").checkReasoningOverrides(restored, gateway) }.isFailure)
        val remote = alias.discovered(gateway, row("""{"context_window":32000,"reasoning":false}"""))
        val refreshed = gateway.copy(models = listOf(restored)).refreshAdvertisedModels(listOf(remote)).models.single()
        assertEquals(65536, refreshed.contextLength)
        assertEquals(listOf(AUTO, LOW, HIGH), refreshed.reasoningOptions(gateway))
        val automatic = refreshed.withManualCapabilities(gateway, null, null, emptyList())
        assertEquals(32000, automatic.contextLength)
        assertTrue(automatic.reasoningOptions(gateway).isEmpty())
        assertNull(restored.withManualCapabilities(gateway, null, false, emptyList()).contextLength)
        assertTrue(runCatching { alias.withManualCapabilities(gateway, 0, null, emptyList()) }.isFailure)
    }

    @Test fun `manual settings are scoped to provider endpoint protocol and id`() {
        val alias = Model(modelId = "team-alpha")
        val edited = alias.withManualCapabilities(gateway, 65536, true, listOf(LOW, HIGH))
        val responses = gateway.copy(useResponseApi = true)
        for (other in listOf(responses, gateway.copy(baseUrl = "https://gateway.invalid/v2"),
            gateway.copy(id = kotlin.uuid.Uuid.random()))) {
            val changed = edited.resolveCapabilities(other)
            assertFalse(changed.manualMatches(other))
            assertNotEquals(65536, changed.contextLength)
            assertFalse(HIGH in changed.reasoningOptions(other))
        }
        assertFalse(edited.copy(modelId = "team-beta").manualMatches(gateway))
        val updated = edited.withManualCapabilities(responses, null, true, listOf(HIGH))
        val params = TextGenerationParams(model = updated, reasoningLevel = HIGH)
        val body = ResponseAPI(OkHttpClient(), KeyRoulette.default()).createRequestBody(responses, emptyList(), params, false)
        assertEquals("\"high\"", body.getValue("reasoning").jsonObject["effort"].toString())
    }

    @Test fun `manual levels follow the transport and respect toggle only backends`() {
        val alias = Model(modelId = "team-alpha")
        val codex = ProviderSetting.Codex()
        val model = alias.withManualCapabilities(codex, 65536, true, listOf(HIGH))
        val transport = ProviderSetting.OpenAI(id = codex.id, baseUrl = "https://chatgpt.com/backend-api/codex", useResponseApi = true)
        assertEquals(HIGH, model.safeReasoning(transport, HIGH))
        for (provider in listOf(ProviderSetting.LlamaCppLocal(), gateway.copy(baseUrl = "https://api.moonshot.cn/v1"))) {
            val toggle = alias.withManualCapabilities(provider, null, true, listOf(OFF, HIGH))
            assertEquals(listOf(OFF, AUTO), toggle.reasoningOptions(provider))
        }
    }

    private fun chat(provider: ProviderSetting.OpenAI, params: TextGenerationParams): JsonObject {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val build = api.javaClass.getDeclaredMethod("buildChatCompletionRequest", List::class.java,
            TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType)
        build.isAccessible = true
        return build.invoke(api, listOf(UIMessage.user("test")), params, provider, false) as JsonObject
    }

    @Test fun `provider overrides individual catalog fields including explicit negatives`() {
        val catalog = ModelsDevCatalog.parse("""{
          "deepseek":{"api":"https://api.deepseek.com","models":{"deepseek-flash":{
          "modalities":{"input":["text","image"],"output":["text"]},"limit":{"context":1048576},
          "tool_call":true,"reasoning":true,"reasoning_options":[{"type":"toggle"},
          {"type":"effort","values":["low","high","max"]}]}}}}
        """.byteInputStream()).getValue("api.deepseek.com").getValue("deepseek-flash")
        assertEquals(listOf(LOW, HIGH, MAX), catalog.efforts)
        assertEquals(true, catalog.toggle)
        val limited = row("""{"input_modalities":["text"],"tool_call":false,"effort":{"supported_levels":["low"]}}""")
            .modelCapabilities().fallback(catalog)
        assertEquals(listOf(Modality.TEXT), limited.input)
        assertEquals(1048576, limited.context)
        assertEquals(false, limited.tools)
        assertEquals(listOf(LOW), limited.efforts)
        val off = row("""{"reasoning":false,"context_window":2048}""").modelCapabilities().fallback(catalog)
        assertEquals(false, off.reasoning)
        assertEquals(2048, off.context)
        assertEquals(listOf(Modality.TEXT, Modality.IMAGE), off.input)
    }

    @Test fun `DeepSeek distinguishes toggle and real efforts and rejects stale choices before sending`() {
        val m = model.discovered(deepseek, row("""{"effort":{"supported_levels":["low","high","max"]}}"""))
        assertEquals(listOf(OFF, AUTO, LOW, HIGH, MAX), m.reasoningOptions(deepseek))
        val old = TextGenerationParams(model = m, reasoningLevel = XHIGH)
        assertFalse("reasoning_effort" in chat(deepseek, old))
        val response = ResponseAPI(OkHttpClient(), KeyRoulette.default()).createRequestBody(deepseek, emptyList(), old, false)
        assertFalse("effort" in response.getValue("reasoning").jsonObject)
        assertEquals("\"max\"", chat(deepseek, old.copy(reasoningLevel = MAX))["reasoning_effort"].toString())
        assertEquals("\"disabled\"", chat(deepseek, old.copy(reasoningLevel = OFF)).getValue("thinking").jsonObject["type"].toString())
        assertEquals(listOf(AUTO), m.reasoningOptions(gateway))
        assertFalse("reasoning_effort" in chat(gateway, old.copy(reasoningLevel = MAX)))
    }

    @Test fun `unknown remote never assumes low on disable and rejects unsupported custom effort`() {
        val params = TextGenerationParams(model = model, reasoningLevel = OFF)
        assertFalse("reasoning_effort" in chat(gateway, params))
        val explicit = model.discovered(gateway, row("""{"supported_reasoning_levels":["none","low","high"]}"""))
        assertEquals("\"none\"", chat(gateway, params.copy(model = explicit))["reasoning_effort"].toString())
        assertTrue(runCatching {
            row("""{"reasoning":{"effort":"xhigh"}}""").checkReasoningOverrides(explicit, gateway)
        }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun `catalog refresh shrinks old efforts without changing the users model identity`() {
        val old = model.copy(displayName = "Work", supportedReasoningLevels = listOf(XHIGH, HIGH))
        val configured = gateway.copy(models = listOf(old))
        val incoming = model.discovered(configured, row("""{"context_window":32000,"effort":{"supported_levels":["high"]},"tool_call":false}"""))
        val refreshed = configured.refreshAdvertisedModels(listOf(incoming)).models.single()
        assertEquals(old.id, refreshed.id)
        assertEquals("Work", refreshed.displayName)
        assertEquals(32000, refreshed.contextLength)
        assertEquals(listOf(AUTO, HIGH), refreshed.reasoningOptions(configured))
        assertEquals(AUTO, refreshed.safeReasoning(configured, XHIGH))
    }

    @Test fun `Codex discovery and refresh preserve context window, tool ability and reasoning levels`() {
        val codex = ProviderSetting.Codex(
            models = listOf(
                Model(
                    modelId = "gpt-6.2-sol",
                    displayName = "My Sol",
                    abilities = emptyList(),
                    contextLength = null,
                )
            )
        )
        val caps = row(
            """{"context_window":500000,"max_context_window":872000,"input_modalities":["text","image"],"supported_reasoning_levels":[{"effort":"low"},{"effort":"high"},{"effort":"max"},{"effort":"ultra"}]}"""
        ).modelCapabilities().copy(tools = true, reasoning = true)
        val discovered = Model(modelId = "gpt-6.2-sol").discovered(codex, caps)
        assertEquals(500_000, discovered.contextLength)
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), discovered.abilities)
        assertEquals(listOf(LOW, HIGH, MAX), discovered.supportedReasoningLevels)
        assertEquals("chatgpt.com/backend-api/codex:gpt-6.2-sol", discovered.capabilityScope)

        val refreshed = codex.refreshAdvertisedModels(listOf(discovered)).models.single()
        assertEquals("My Sol", refreshed.displayName)
        assertEquals(500_000, refreshed.contextLength)
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), refreshed.abilities)
        assertEquals(listOf(AUTO, LOW, HIGH, MAX), refreshed.reasoningOptions(codex))

        val maxOnly = row("""{"max_context_window":872000}""").modelCapabilities()
        assertEquals(872_000, maxOnly.context)
    }
}
