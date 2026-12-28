package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class SettingsLoadStateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * Manual-pump scope so the SettingsStore's background `settingsFlow` collector does not
     * race the explicit raw collection under test for DataStore read counts / state updates.
     */
    private class ManualExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            queue.addLast(command)
        }
    }

    private fun manualScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + ManualExecutor().asCoroutineDispatcher())

    private class ScriptedDataStore(
        private val reads: AtomicInteger,
        private val failure: () -> Throwable?,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            reads.incrementAndGet()
            failure()?.let { throw it }
            emit(emptyPreferences())
        }

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = error("not used")
    }

    private fun newStore(
        dataStore: DataStore<Preferences>?,
        scope: CoroutineScope,
        rawOverride: Flow<Settings>? = null,
        settingsFile: File? = null,
        corruptedDir: File? = null,
    ): SettingsStore = SettingsStore(
        dataStore = dataStore,
        scope = scope,
        settingsFlowRawOverride = rawOverride,
        settingsFile = settingsFile,
        corruptedSettingsDir = corruptedDir,
    ).apply { onSettingsEmitted = {} }

    @Test
    fun `awaitLoadedSettings skips dummy emission and returns the first real settings`() = runBlocking {
        val assistantId = Uuid.parse("11111111-1111-1111-1111-111111111111")
        val real = Settings(
            assistants = listOf(Assistant(id = assistantId, localTools = listOf(LocalToolOption.Notification))),
        )
        val scope = manualScope()
        val store = newStore(
            dataStore = null,
            scope = scope,
            rawOverride = flowOf(Settings.dummy(), real),
        )
        try {
            val loaded = store.awaitLoadedSettings()
            assertFalse("awaitLoadedSettings must never return the dummy sentinel", loaded.init)
            assertTrue(LocalToolOption.Notification in loaded.findAssistantById(assistantId)!!.localTools)
            val state = store.settingsLoadState.value
            assertTrue("state must be Loaded after real emission", state is SettingsLoadState.Loaded)
            assertEquals(real.botName, (state as SettingsLoadState.Loaded).settings.botName)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `corruption failure is terminal, not retried, and never reported as dummy settings`() = runBlocking {
        val reads = AtomicInteger(0)
        val scope = manualScope()
        val store = newStore(
            dataStore = ScriptedDataStore(reads) { CorruptionException("corrupted settings file") },
            scope = scope,
        )
        try {
            val firstError = runCatching {
                withTimeout(2_000L) { store.awaitLoadedSettings() }
            }.exceptionOrNull()
            assertTrue(
                "expected CorruptionException, got $firstError",
                firstError is CorruptionException,
            )
            assertEquals("CorruptionException must not be retried as transient IO", 1, reads.get())
            val state = store.settingsLoadState.value
            assertTrue("expected terminal Failed state, got $state", state is SettingsLoadState.Failed)
            state as SettingsLoadState.Failed
            assertTrue("corruption must be marked corrupted", state.corrupted)
            assertFalse("corruption must not be retryable", state.retryable)
            assertTrue("placeholder settingsFlow must remain dummy (init=true)", store.settingsFlow.value.init)

            // Second caller fails closed from the cached terminal error without re-reading
            // (and therefore without an infinite retry loop).
            val secondError = runCatching {
                withTimeout(2_000L) { store.awaitLoadedSettings() }
            }.exceptionOrNull()
            assertTrue(secondError is CorruptionException)
            assertEquals(1, reads.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `transient IO retries with bounded backoff then fails closed without emitting dummy`() = runBlocking {
        val reads = AtomicInteger(0)
        val scope = manualScope()
        val store = newStore(
            dataStore = ScriptedDataStore(reads) { IOException("disk busy") },
            scope = scope,
        )
        try {
            val emitted = mutableListOf<Settings>()
            val error = runCatching {
                withTimeout(10_000L) {
                    store.settingsFlowRaw.collect { emitted += it }
                }
            }.exceptionOrNull()
            assertTrue("expected IOException after retry budget, got $error", error is IOException)
            assertEquals(
                "initial read + MAX_SETTINGS_READ_RETRIES attempts",
                1 + MAX_SETTINGS_READ_RETRIES,
                reads.get(),
            )
            assertTrue("raw flow must not emit dummy settings on transient failure", emitted.isEmpty())
            val state = store.settingsLoadState.value
            assertTrue("expected Failed state, got $state", state is SettingsLoadState.Failed)
            state as SettingsLoadState.Failed
            assertTrue("transient exhaustion is retryable on next load", state.retryable)
            assertFalse("transient IO is not corruption", state.corrupted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `explicit corruption recovery quarantines original and installs a real default settings file`() = runBlocking {
        val dir = tmp.newFolder("datastore")
        val file = File(dir, "settings.preferences_pb").apply { writeBytes(ByteArray(64) { 0xFF.toByte() }) }
        val corruptBackupDir = File(tmp.root, "settings-recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settingsScope = manualScope()
        val dataStore = PreferenceDataStoreFactory.create(scope = dataStoreScope) { file }
        val store = newStore(
            dataStore = dataStore,
            scope = settingsScope,
            settingsFile = file,
            corruptedDir = corruptBackupDir,
        )
        var bootstrapCount = 0
        store.postRecoveryBootstrapHook = { bootstrapCount += 1 }
        try {
            val loadError = runCatching {
                withTimeout(2_000L) { store.awaitLoadedSettings() }
            }.exceptionOrNull()
            assertTrue("expected corruption, got $loadError", loadError is CorruptionException)
            assertTrue(store.settingsLoadState.value is SettingsLoadState.Failed)

            val recovered = store.recoverCorruptedSettings().getOrThrow()
            assertFalse("recovered defaults must be a real loaded Settings", recovered.init)
            assertTrue("corrupted original must be preserved", corruptBackupDir.walkTopDown().any {
                it.isFile && it.name == file.name
            })
            assertTrue("recovered file must be readable as real settings", !store.settingsFlowRaw.first().init)
            assertFalse(
                "settingsFlow must immediately expose recovered settings instead of staying dummy",
                store.settingsFlow.value.init,
            )
            assertFalse(
                "awaitLoadedSettings must return the recovered settings",
                store.awaitLoadedSettings().init,
            )
            assertTrue("state must be Loaded after recovery", store.settingsLoadState.value is SettingsLoadState.Loaded)
            assertEquals("post-recovery Bot bootstrap must run once", 1, bootstrapCount)
        } finally {
            dataStoreScope.cancel()
            settingsScope.cancel()
        }
    }

    @Test
    fun `awaitLoadedSettingsResult returns failure instead of throwing on corruption`() = runBlocking {
        val reads = AtomicInteger(0)
        val scope = manualScope()
        val store = newStore(
            dataStore = ScriptedDataStore(reads) { CorruptionException("corrupted settings file") },
            scope = scope,
        )
        try {
            val result = withTimeout(2_000L) { store.awaitLoadedSettingsResult() }
            assertTrue("safe helper must return failure", result.isFailure)
            assertTrue(
                "expected CorruptionException, got ${result.exceptionOrNull()}",
                result.exceptionOrNull() is CorruptionException,
            )
            assertEquals(1, reads.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `retryable failure retry updates settingsFlow and load state`() = runBlocking {
        val reads = AtomicInteger(0)
        val scope = manualScope()
        var fail = true
        val store = newStore(
            dataStore = ScriptedDataStore(reads) { if (fail) IOException("disk busy") else null },
            scope = scope,
        )
        try {
            val first = withTimeout(10_000L) { store.awaitLoadedSettingsResult() }
            assertTrue(first.isFailure)
            val failedState = store.settingsLoadState.value as SettingsLoadState.Failed
            assertTrue(failedState.retryable)

            fail = false
            val retried = store.retryLoadingSettings().getOrThrow()
            assertFalse(retried.init)
            assertFalse("settingsFlow must expose retried settings", store.settingsFlow.value.init)
            assertTrue(store.settingsLoadState.value is SettingsLoadState.Loaded)
        } finally {
            scope.cancel()
        }
    }
}
