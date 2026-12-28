package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import me.rerere.rikkahub.data.sync.RecoveryErrors
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class SettingsFieldDecodeLoggingTest {
    private class StaticDataStore(private val prefs: Preferences) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(prefs)
        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = prefs
    }

    private class CapturingSink : RecoveryErrors.LogSink {
        // The store collector and the direct flow reader can decode concurrently on IO threads.
        val errors = CopyOnWriteArrayList<String>()
        val warnings = CopyOnWriteArrayList<String>()
        override fun error(tag: String, message: String) {
            errors += "$tag:$message"
        }

        override fun warn(tag: String, message: String) {
            warnings += "$tag:$message"
        }
    }

    private suspend fun CoroutineScope.cancelAndAwait() {
        cancel()
        coroutineContext[Job]?.join()
    }

    @Test
    fun `malformed settings fields never log secret json fragments`() = runBlocking {
        val secret = "SYNTHETIC_DECODE_SECRET_7f6e5d4c3b2a"
        val badObject = "{\"apiKey\":\"$secret\""
        val badList = "[{\"apiKey\":\"$secret\""
        val prefs = preferencesOf(
            SettingsStore.FAVORITE_MODELS to badList,
            SettingsStore.ASSISTANT_TAGS to badList,
            SettingsStore.DELETED_BUNDLED_SKILLS to badList,
            SettingsStore.AUTO_ENABLED_DEFAULT_SKILLS to badList,
            SettingsStore.ASSISTANTS to badList,
            SettingsStore.CUSTOM_THEMES to badList,
            SettingsStore.DISPLAY_SETTING to badObject,
            SettingsStore.NETWORK_SETTING to "{\"proxyPassword\":\"$secret\"",
            SettingsStore.SEARCH_SERVICES to badList,
            SettingsStore.SEARCH_COMMON to badObject,
            SettingsStore.MCP_SERVERS to badList,
            SettingsStore.SUB_AGENTS to badList,
            SettingsStore.WEBDAV_CONFIG to "{\"password\":\"$secret\"",
            SettingsStore.S3_CONFIG to "{\"secretKey\":\"$secret\"",
            SettingsStore.TTS_PROVIDERS to badList,
            SettingsStore.ASR_PROVIDERS to badList,
            SettingsStore.MODE_INJECTIONS to badList,
            SettingsStore.LOREBOOKS to badList,
            SettingsStore.QUICK_MESSAGES to badList,
            SettingsStore.BACKUP_REMINDER_CONFIG to badObject,
            SettingsStore.INITIAL_EXPOSED_TOOLS to badList,
            SettingsStore.PROVIDERS to """[{"type":"unknown-$secret","apiKey":"$secret"}]""",
        )
        val sink = CapturingSink()
        RecoveryErrors.logSink = sink
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = SettingsStore(
                dataStore = StaticDataStore(prefs),
                scope = scope,
                settingsFlowRawOverride = null,
            ).apply { onSettingsEmitted = {} }
            withTimeout(5_000L) { store.settingsFlowRaw.first() }

            val warningsSnapshot = sink.warnings.toList()
            assertTrue("decode failures must be logged safely: $warningsSnapshot", warningsSnapshot.isNotEmpty())
            for (expectedStage in listOf(
                "decode_webDavConfig",
                "decode_s3Config",
                "decode_mcpServers",
                "decode_searchServices",
                "decode_ttsProviders",
                "decode_asrProviders",
                "decode_networkSetting",
                "decode_provider_entry",
            )) {
                assertTrue(
                    "missing safe decode log for $expectedStage: $warningsSnapshot",
                    warningsSnapshot.any { it.contains(expectedStage) },
                )
            }
            val allLogs = sink.errors.toList() + warningsSnapshot
            for (line in allLogs) {
                assertFalse("log line leaked synthetic secret: $line", line.contains(secret))
                assertFalse("log line leaked raw JSON input: $line", line.contains("JSON input"))
            }
            assertTrue("log sink must not emit errors for fallback decode", sink.errors.isEmpty())
        } finally {
            RecoveryErrors.resetLogSinkForTest()
            scope.cancelAndAwait()
        }
    }

    @Test
    fun `RecoveryErrors summary never includes serialization exception message`() {
        val secret = "SYNTHETIC_SUMMARY_SECRET_1122334455"
        val error = SerializationException("JSON input: {\"apiKey\":\"$secret\"}")
        val summary = RecoveryErrors.logSummary("decode_test", error)
        assertFalse(summary.contains(secret))
        assertFalse(summary.contains("JSON input"))
        assertTrue(summary.contains("stage=decode_test"))
        assertTrue(summary.contains("type=SerializationException"))
    }
}
