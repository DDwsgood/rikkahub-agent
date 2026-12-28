package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.ArrayDeque
import java.util.concurrent.Executor
import me.rerere.rikkahub.data.model.Lorebook
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SettingsOversizedFieldsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun newStore(
        dataStore: DataStore<Preferences>,
        scope: CoroutineScope,
        file: File? = null,
        recovery: File? = null,
    ): SettingsStore = SettingsStore(
        dataStore = dataStore,
        scope = scope,
        settingsFlowRawOverride = null,
        settingsFile = file,
        corruptedSettingsDir = recovery,
    ).apply { onSettingsEmitted = {} }

    private fun dataStore(file: File, scope: CoroutineScope): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(scope = scope) { file }

    /** DataStore releases its active-file registration when the scope job completes, not on cancel(). */
    private suspend fun CoroutineScope.cancelAndJoin() {
        cancel()
        coroutineContext[Job]?.join()
    }

    private class FailingDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw IOException("disk busy") }
        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = throw IOException("disk busy")
    }

    private class ManualExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            queue.addLast(command)
        }
    }

    private fun manualScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + ManualExecutor().asCoroutineDispatcher())

    @Test
    fun `oversized fields allow-list covers bloat-prone settings keys`() {
        assertEquals(5_000_000, SettingsStore.LARGE_SETTINGS_FIELD_MIN_CHARS)
        val names = SettingsStore.STORED_SETTINGS_FIELDS.map { it.name }.toSet()
        val expected = listOf(
            "lorebooks", "assistants", "providers", "mode_injections", "quick_messages",
            "mcp_servers", "sub_agents", "custom_themes", "tts_providers", "asr_providers",
            "display_setting", "network_setting", "search_services", "webdav_config",
            "s3_config", "translation_prompt", "ocr_prompt", "title_prompt",
            "suggestion_prompt", "bot_soul_prompt", "assistant_tags", "context_archive",
        )
        for (name in expected) {
            assertTrue("expected $name in STORED_SETTINGS_FIELDS", name in names)
        }
    }

    @Test
    fun `largeStoredFieldsFlow reports only fields above threshold largest first`() = runBlocking {
        val root = temp.newFolder("detect")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = dataStore(file, dataStoreScope)
        val store = newStore(dataStore, storeScope, file, recovery)
        try {
            val big = Lorebook(name = "big", description = "x".repeat(200_000))
            store.update { it.copy(lorebooks = listOf(big), titlePrompt = "kept") }

            val fields = store.largeStoredFieldsFlow(minChars = 100_000).first()
            assertEquals(listOf(SettingsStore.LOREBOOKS.name), fields.map { it.first })
            assertTrue("char count must reflect raw string length", fields.single().second >= 200_000)
            assertTrue(
                "fields below threshold must not be reported",
                store.largeStoredFieldsFlow(minChars = 500_000).first().isEmpty(),
            )
            val all = store.largeStoredFieldsFlow(minChars = 1).first()
            assertTrue(all.any { it.first == SettingsStore.TITLE_PROMPT.name })
        } finally {
            dataStoreScope.cancel()
            storeScope.cancel()
        }
    }

    @Test
    fun `resetStoredField removes only the oversized key backs up raw file and keeps other settings`() = runBlocking {
        val root = temp.newFolder("reset")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = dataStore(file, dataStoreScope)
        val store = newStore(dataStore, storeScope, file, recovery)
        try {
            val big = Lorebook(name = "big", description = "x".repeat(200_000))
            store.update { it.copy(lorebooks = listOf(big), titlePrompt = "kept", botName = "Before") }
            val beforeBytes = file.readBytes()
            val key = store.largeStoredFieldsFlow(minChars = 100_000).first().single().first
            assertEquals(SettingsStore.LOREBOOKS.name, key)

            store.resetStoredField(key)

            val loaded = withTimeout(5_000L) {
                store.settingsFlow.first { !it.init && it.lorebooks.isEmpty() }
            }
            assertEquals("kept", loaded.titlePrompt)
            assertEquals("Before", loaded.botName)
            assertTrue(store.settingsLoadState.value is SettingsLoadState.Loaded)
            assertTrue(
                "raw key must be removed",
                store.largeStoredFieldsFlow(minChars = 100_000).first().isEmpty(),
            )
            assertNull("removed key must not remain in preferences", dataStore.data.first()[SettingsStore.LOREBOOKS])

            val backups = recovery.walkTopDown()
                .filter { it.isFile && it.name == file.name }
                .toList()
            assertEquals("raw settings file must be preserved before reset", 1, backups.size)
            assertArrayEquals("backup must contain original bytes", beforeBytes, backups.single().readBytes())

            // The next ordinary write must succeed and must not resurrect the cleared field.
            store.update { it.copy(botName = "After") }
            val after = withTimeout(5_000L) {
                store.settingsFlow.first { !it.init && it.botName == "After" }
            }
            assertTrue(after.lorebooks.isEmpty())
            assertEquals("kept", after.titlePrompt)
        } finally {
            dataStoreScope.cancelAndJoin()
            storeScope.cancelAndJoin()
        }

        val reopenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val reopenedDataStore = dataStore(file, reopenScope)
        val reopened = newStore(reopenedDataStore, reopenScope, file, recovery)
        try {
            val loaded = withTimeout(5_000L) { reopened.settingsFlow.first { !it.init } }
            assertTrue("cleared field must stay default after restart", loaded.lorebooks.isEmpty())
            assertEquals("After", loaded.botName)
            assertEquals("kept", loaded.titlePrompt)
        } finally {
            reopenScope.cancel()
        }
    }

    @Test
    fun `resetStoredField before settings load does not persist dummy defaults`() = runBlocking {
        val root = temp.newFolder("pre-load-reset")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedStore = newStore(dataStore(file, seedScope), seedScope, file, recovery)
        try {
            val big = Lorebook(name = "big", description = "y".repeat(200_000))
            seedStore.update { it.copy(lorebooks = listOf(big), titlePrompt = "kept", botName = "Saved") }
        } finally {
            seedScope.cancelAndJoin()
        }

        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = manualScope()
        val dataStore = dataStore(file, dataStoreScope)
        val store = newStore(dataStore, storeScope, file, recovery)
        try {
            assertTrue("fresh store should start with the unloaded placeholder", store.settingsFlow.value.init)
            store.resetStoredField(SettingsStore.LOREBOOKS.name)
            val raw = withTimeout(5_000L) { dataStore.data.first() }
            assertNull("removed key must be gone from DataStore", raw[SettingsStore.LOREBOOKS])
            assertEquals("Saved", raw[SettingsStore.BOT_NAME])
            assertEquals("kept", raw[SettingsStore.TITLE_PROMPT])
        } finally {
            dataStoreScope.cancel()
            storeScope.cancel()
        }
    }

    @Test
    fun `resetStoredField unknown key is a no-op and creates no backup`() = runBlocking {
        val root = temp.newFolder("unknown")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
        try {
            store.update { it.copy(botName = "Keep") }
            val before = file.readBytes()
            store.resetStoredField("not_a_real_settings_key")
            assertArrayEquals(before, file.readBytes())
            assertFalse(recovery.exists())
        } finally {
            dataStoreScope.cancel()
            storeScope.cancel()
        }
    }

    @Test
    fun `corrupted settings make scan empty and reset fail closed while preserving bytes`() = runBlocking {
        val root = temp.newFolder("corrupt")
        val file = File(root, "settings.preferences_pb")
        val garbage = ByteArray(64) { 0xFF.toByte() }
        file.writeBytes(garbage)
        val recovery = File(root, "recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
        try {
            val loadError = runCatching {
                withTimeout(2_000L) { store.awaitLoadedSettings() }
            }.exceptionOrNull()
            assertTrue("expected CorruptionException, got $loadError", loadError is CorruptionException)
            val failedState = store.settingsLoadState.value
            assertTrue(
                "corrupted settings must be reported as a terminal corrupted failure",
                failedState is SettingsLoadState.Failed && failedState.corrupted,
            )

            val fields = withTimeout(2_000L) { store.largeStoredFieldsFlow(1).first() }
            assertTrue("corrupt DataStore scan must emit empty instead of crashing", fields.isEmpty())

            val resetError = runCatching {
                store.resetStoredField(SettingsStore.LOREBOOKS.name)
            }.exceptionOrNull()
            assertTrue("expected CorruptionException, got $resetError", resetError is CorruptionException)
            assertArrayEquals("failed reset must leave corrupt file untouched", garbage, file.readBytes())

            val recovered = store.recoverCorruptedSettings().getOrThrow()
            assertFalse("recovered defaults must be real loaded settings", recovered.init)
            assertTrue(store.settingsLoadState.value is SettingsLoadState.Loaded)
            assertTrue(
                "corrupted original must be quarantined",
                recovery.walkTopDown().any { it.isFile && it.name == file.name },
            )
        } finally {
            dataStoreScope.cancel()
            storeScope.cancel()
        }
    }

    @Test
    fun `io failure during scan returns empty and reset propagates failure`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(FailingDataStore(), scope)
        try {
            val fields = withTimeout(2_000L) { store.largeStoredFieldsFlow(1).first() }
            assertTrue(fields.isEmpty())
            val error = runCatching {
                store.resetStoredField(SettingsStore.LOREBOOKS.name)
            }.exceptionOrNull()
            assertTrue("expected IOException, got $error", error is IOException)
        } finally {
            scope.cancel()
        }
    }
}
