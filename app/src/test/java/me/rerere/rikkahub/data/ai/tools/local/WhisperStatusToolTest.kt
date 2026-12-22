package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the `whisper_status` tool.
 *
 * The tool probes embedded Termux via filesystem checks (`TermuxEnvironment`) and only shells
 * out when the bootstrap is installed, so on the JVM we can execute the real tool body against
 * a fake package context (Termux not installed) and assert the actual JSON envelope, schema,
 * availability gating, and model/CLI constants. On-device integration coverage is still needed
 * for the READY branch (whisper-cli/model discovery via the embedded runner).
 */
class WhisperStatusToolTest {

    private class FakePackageContext(
        private val packageName: String = "me.rerere.rikkahub.unittest",
    ) : ContextWrapper(null) {
        override fun getPackageName(): String = packageName
    }

    private fun settings(
        botModeMigrated: Boolean = false,
        localTools: List<LocalToolOption> = listOf(LocalToolOption.Termux),
        packs: Set<CapabilityPack> = emptySet(),
    ) = Settings(
        botModeMigrated = botModeMigrated,
        assistantId = DEFAULT_ASSISTANT_ID,
        assistants = listOf(
            Assistant(
                id = DEFAULT_ASSISTANT_ID,
                name = "Main Bot",
                localTools = localTools,
            ),
        ),
        enabledCapabilityPacks = packs,
    )

    private fun <T> withSettingsStore(
        settings: Settings,
        block: suspend (SettingsStore) -> T,
    ): T = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = SettingsStore(
                dataStore = null,
                scope = scope,
                settingsFlowRawOverride = flowOf(settings),
            ).apply { onSettingsEmitted = {} }
            withTimeout(2_000L) {
                store.settingsFlow.first { !it.init && it.botModeMigrated == settings.botModeMigrated }
            }
            block(store)
        } finally {
            scope.cancel()
        }
    }

    private fun executeWhisperStatus(
        settings: Settings,
        invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    ): JsonObject = withSettingsStore(settings) { store ->
        val tool = whisperStatusTool(FakePackageContext(), store, invocationContext)
        val result = tool.execute(JsonObject(emptyMap()))
        val text = (result.single() as UIMessagePart.Text).text
        Json.parseToJsonElement(text).jsonObject
    }

    // ---------------------------------------------------------------------------
    // Schema / constants — assert the real production values and tool contract
    // ---------------------------------------------------------------------------

    @Test
    fun `preferred model name is ggml-tiny bin`() {
        assertEquals("ggml-tiny.bin", PREFERRED_MODEL_NAME)
    }

    @Test
    fun `model search paths target the embedded Termux home cache`() {
        val paths = WHISPER_MODEL_SEARCH_PATHS
        assertTrue(paths.isNotEmpty())
        assertTrue(
            "first model search path must be ~/.cache/whisper-models in embedded Termux home: $paths",
            paths.first().endsWith("/files/termux/home/.cache/whisper-models"),
        )
        assertTrue(
            "expected the user-reported whisper-models path to be searched",
            paths.any { it.endsWith("/.cache/whisper-models") },
        )
        assertFalse(
            "external com.termux paths must not remain after the embedded Termux migration",
            paths.any { it.startsWith("/data/data/com.termux") },
        )
    }

    @Test
    fun `tool schema takes no parameters and needs no approval`() {
        withSettingsStore(settings(botModeMigrated = true)) { store ->
            val tool = whisperStatusTool(FakePackageContext(), store)
            assertEquals("whisper_status", tool.name)
            assertFalse(tool.needsApproval(JsonObject(emptyMap())))
            val schema = tool.parameters()
            assertNotNull(schema)
            val obj = schema as InputSchema.Obj
            assertTrue("whisper_status must take no parameters", obj.properties.isEmpty())
            assertNull(obj.required)
        }
    }

    // ---------------------------------------------------------------------------
    // Real tool execution envelopes
    // ---------------------------------------------------------------------------

    @Test
    fun `legacy mode enabled probe reports Termux missing and full install guidance`() {
        val payload = executeWhisperStatus(
            settings(botModeMigrated = false, localTools = listOf(LocalToolOption.Termux)),
        )
        assertTrue(payload["termux_enabled_in_assistant"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(payload["termux_app_installed"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(payload["whisper_cli_installed"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(JsonNull, payload["whisper_cli_path"])
        assertFalse(payload["model_present"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(JsonNull, payload["model_path"])
        assertFalse(payload["ready_to_transcribe"]!!.jsonPrimitive.content.toBoolean())

        val missing = payload["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("enable_termux_toggle should not be reported when enabled", "enable_termux_toggle" !in missing)
        assertEquals(listOf("install_termux", "install_whisper", "download_model"), missing)

        val commands = payload["install_commands"]!!.jsonObject
        assertTrue(commands["build_whisper_from_source"]!!.jsonPrimitive.content.contains("whisper.cpp"))
        val download = commands["download_tiny_model"]!!.jsonPrimitive.content
        assertTrue(download.contains(PREFERRED_MODEL_NAME))
        assertTrue(download.contains(".cache/whisper-models"))
    }

    @Test
    fun `legacy mode disabled probe asks to enable the Termux toggle`() {
        val payload = executeWhisperStatus(
            settings(botModeMigrated = false, localTools = listOf(LocalToolOption.TimeInfo)),
        )
        assertFalse(payload["termux_enabled_in_assistant"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(payload["ready_to_transcribe"]!!.jsonPrimitive.content.toBoolean())
        val missing = payload["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("enable_termux_toggle" in missing)
        assertTrue("install_termux" in missing)
        assertTrue("install_whisper" in missing)
        assertTrue("download_model" in missing)
    }

    @Test
    fun `bot mode treats PHONE_DAILY capability pack as Termux enabled`() {
        // Regression: Bot mode never writes assistant.localTools; a PHONE_DAILY worker used
        // to report enable_termux_toggle and ready_to_transcribe=false despite having the tool.
        val payload = executeWhisperStatus(
            settings(
                botModeMigrated = true,
                localTools = listOf(LocalToolOption.TimeInfo),
                packs = setOf(CapabilityPack.PHONE_DAILY),
            ),
        )
        assertTrue(payload["termux_enabled_in_assistant"]!!.jsonPrimitive.content.toBoolean())
        val missing = payload["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("enable_phone_daily_pack" !in missing)
        assertTrue("enable_termux_toggle" !in missing)
        assertTrue("install_termux" in missing)
    }

    @Test
    fun `bot mode reports capability pack guidance instead of removed local tools toggle`() {
        val payload = executeWhisperStatus(
            settings(
                botModeMigrated = true,
                localTools = listOf(LocalToolOption.TimeInfo),
                packs = emptySet(),
            ),
        )
        assertFalse(payload["termux_enabled_in_assistant"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(payload["ready_to_transcribe"]!!.jsonPrimitive.content.toBoolean())
        val missing = payload["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("enable_phone_daily_pack" in missing)
        assertFalse("enable_termux_toggle" in missing)
    }

    @Test
    fun `bot mode uses live tool authorization for one-time capability grants`() {
        val granted = executeWhisperStatus(
            settings(botModeMigrated = true),
            ToolInvocationContext(isToolAuthorized = { it == "whisper_status" }),
        )
        assertTrue(granted["termux_enabled_in_assistant"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(
            granted["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content }.contains("enable_phone_daily_pack")
        )

        val revoked = executeWhisperStatus(
            settings(
                botModeMigrated = true,
                localTools = listOf(LocalToolOption.Termux),
                packs = setOf(CapabilityPack.PHONE_DAILY),
            ),
            ToolInvocationContext(isToolAuthorized = { false }),
        )
        assertFalse(revoked["termux_enabled_in_assistant"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(
            revoked["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content }.contains("enable_phone_daily_pack")
        )
    }

    // ---------------------------------------------------------------------------
    // Envelope builder — production response shapes
    // ---------------------------------------------------------------------------

    private fun parseEnvelope(json: String): JsonObject =
        Json.parseToJsonElement(json).jsonObject

    @Test
    fun `ready envelope reports all checks true and empty missing steps`() {
        val payload = parseEnvelope(
            buildWhisperStatusEnvelope(
                termuxEnabledInAssistant = true,
                termuxAppInstalled = true,
                whisperCliInstalled = true,
                whisperCliPath = "/data/data/me.rerere.rikkahub/files/termux/usr/bin/whisper-cli",
                modelPresent = true,
                modelPath = "/data/data/me.rerere.rikkahub/files/termux/home/.cache/whisper-models/ggml-tiny.bin",
                missingSteps = emptyList(),
            )
        )
        assertTrue(payload["termux_enabled_in_assistant"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(payload["termux_app_installed"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(payload["whisper_cli_installed"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(payload["model_present"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(payload["ready_to_transcribe"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(payload["missing_steps"]!!.jsonArray.isEmpty())
        assertTrue(payload["whisper_cli_path"]!!.jsonPrimitive.content.endsWith("/whisper-cli"))
        assertTrue(payload["model_path"]!!.jsonPrimitive.content.endsWith("/ggml-tiny.bin"))
        assertNotNull(payload["install_commands"]!!.jsonObject["build_whisper_from_source"])
        assertNotNull(payload["install_commands"]!!.jsonObject["download_tiny_model"])
    }

    @Test
    fun `incomplete envelopes report false ready and structured missing steps`() {
        val disabled = parseEnvelope(
            buildWhisperStatusEnvelope(
                termuxEnabledInAssistant = false,
                termuxAppInstalled = false,
                whisperCliInstalled = false,
                whisperCliPath = null,
                modelPresent = false,
                modelPath = null,
                missingSteps = listOf(
                    "enable_termux_toggle",
                    "install_termux",
                    "install_whisper",
                    "download_model",
                ),
            )
        )
        assertFalse(disabled["termux_enabled_in_assistant"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(disabled["ready_to_transcribe"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(JsonNull, disabled["whisper_cli_path"])
        assertEquals(JsonNull, disabled["model_path"])
        assertEquals(
            listOf("enable_termux_toggle", "install_termux", "install_whisper", "download_model"),
            disabled["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        val noCli = parseEnvelope(
            buildWhisperStatusEnvelope(
                termuxEnabledInAssistant = true,
                termuxAppInstalled = true,
                whisperCliInstalled = false,
                whisperCliPath = null,
                modelPresent = false,
                modelPath = null,
                missingSteps = listOf("install_whisper", "download_model"),
            )
        )
        assertFalse(noCli["whisper_cli_installed"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(noCli["ready_to_transcribe"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(listOf("install_whisper", "download_model"), noCli["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content })

        val noModel = parseEnvelope(
            buildWhisperStatusEnvelope(
                termuxEnabledInAssistant = true,
                termuxAppInstalled = true,
                whisperCliInstalled = true,
                whisperCliPath = "/usr/bin/whisper-cli",
                modelPresent = false,
                modelPath = null,
                missingSteps = listOf("download_model"),
            )
        )
        assertFalse(noModel["model_present"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(noModel["ready_to_transcribe"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(listOf("download_model"), noModel["missing_steps"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNotNull(noModel["install_commands"]!!.jsonObject["download_tiny_model"])
    }

    // ---------------------------------------------------------------------------
    // Availability resolution (pure resolver contract)
    // ---------------------------------------------------------------------------

    @Test
    fun `legacy resolver reads the assistant Termux local tool toggle`() {
        val enabled = resolveWhisperTermuxAvailability(
            botModeMigrated = false,
            localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.Termux),
            enabledCapabilityPacks = emptySet(),
        )
        assertTrue(enabled.termuxEnabled)
        assertNull(enabled.missingStep)

        val disabled = resolveWhisperTermuxAvailability(
            botModeMigrated = false,
            localTools = listOf(LocalToolOption.TimeInfo),
            enabledCapabilityPacks = setOf(CapabilityPack.PHONE_DAILY),
        )
        assertFalse(disabled.termuxEnabled)
        assertEquals("enable_termux_toggle", disabled.missingStep)
    }

    @Test
    fun `bot resolver treats PHONE_DAILY capability pack as Termux enabled`() {
        val resolved = resolveWhisperTermuxAvailability(
            botModeMigrated = true,
            localTools = listOf(LocalToolOption.TimeInfo),
            enabledCapabilityPacks = setOf(CapabilityPack.PHONE_DAILY),
        )
        assertTrue(resolved.termuxEnabled)
        assertNull(resolved.missingStep)
    }

    @Test
    fun `bot resolver respects live tool authorization for one time capability grants`() {
        val grantedOnce = resolveWhisperTermuxAvailability(
            botModeMigrated = true,
            localTools = listOf(LocalToolOption.TimeInfo),
            enabledCapabilityPacks = emptySet(),
            isToolAuthorized = { it == "whisper_status" },
        )
        assertTrue(grantedOnce.termuxEnabled)
        assertNull(grantedOnce.missingStep)

        val revoked = resolveWhisperTermuxAvailability(
            botModeMigrated = true,
            localTools = listOf(LocalToolOption.Termux),
            enabledCapabilityPacks = setOf(CapabilityPack.PHONE_DAILY),
            isToolAuthorized = { false },
        )
        assertFalse(revoked.termuxEnabled)
        assertEquals("enable_phone_daily_pack", revoked.missingStep)
    }

    @Test
    fun `bot resolver reports capability pack guidance instead of the removed local tools toggle`() {
        val resolved = resolveWhisperTermuxAvailability(
            botModeMigrated = true,
            localTools = listOf(LocalToolOption.TimeInfo),
            enabledCapabilityPacks = emptySet(),
        )
        assertFalse(resolved.termuxEnabled)
        assertEquals("enable_phone_daily_pack", resolved.missingStep)
        assertFalse(resolved.missingStep == "enable_termux_toggle")
    }
}
