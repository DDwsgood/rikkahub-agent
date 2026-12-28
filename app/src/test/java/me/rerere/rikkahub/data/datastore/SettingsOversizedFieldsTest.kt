package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.ArrayDeque
import java.util.concurrent.Executor
import me.rerere.rikkahub.AppStartupGate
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
    private suspend fun CoroutineScope.cancelAndAwait() {
        cancel()
        coroutineContext[Job]?.join()
    }

    private class FailingDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw IOException("disk busy") }
        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = throw IOException("disk busy")
    }

    private class FailingWriteDataStore(
        private val delegate: DataStore<Preferences>,
        private val failure: () -> Throwable,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = delegate.data
        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = throw failure()
    }

    private class ManualExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            queue.addLast(command)
        }
    }

    private fun manualScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + ManualExecutor().asCoroutineDispatcher())

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    @Test
    fun `oversized fields allow-list exactly matches every stringPreferencesKey`() {
        assertEquals(5_000_000, SettingsStore.LARGE_SETTINGS_FIELD_MIN_CHARS)
        val names = SettingsStore.STORED_SETTINGS_FIELDS.map { it.name }
        assertEquals("allow-list must not contain duplicate keys", names.size, names.toSet().size)
        // Scan the real PreferencesStore source so any future new stringPreferencesKey fails
        // unless it is also added to STORED_SETTINGS_FIELDS.
        val source = repoFile(
            "src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt"
        ).readText()
        val occurrences = Regex("""stringPreferencesKey\("([^"]+)"\)""")
            .findAll(source)
            .map { it.groupValues[1] }
            .toList()
        assertTrue("source scan must find stringPreferencesKey definitions", occurrences.isNotEmpty())
        assertTrue("source scan must include providers", "providers" in occurrences)
        assertEquals(
            "PreferencesStore must not define duplicate stringPreferencesKey names",
            occurrences.size,
            occurrences.toSet().size,
        )
        val allStringKeys = occurrences.toSet()
        assertEquals(
            "STORED_SETTINGS_FIELDS must cover every stringPreferencesKey",
            allStringKeys,
            names.toSet(),
        )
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
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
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
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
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
            reopenScope.cancelAndAwait()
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
            seedScope.cancelAndAwait()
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
            dataStoreScope.cancelAndAwait()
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
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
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
            // Recovery must restart the settings collector so later changes propagate.
            store.update { it.copy(botName = "AfterRecovery") }
            val afterRecovery = withTimeout(5_000L) {
                store.settingsFlow.first { !it.init && it.botName == "AfterRecovery" }
            }
            assertEquals("AfterRecovery", afterRecovery.botName)
        } finally {
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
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
            scope.cancelAndAwait()
        }
    }

    private suspend fun seedOversizedSettings(file: File, recovery: File, botName: String) {
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seedStore = newStore(dataStore(file, seedScope), seedScope, file, recovery)
        try {
            val big = Lorebook(name = "big", description = "x".repeat(200_000))
            seedStore.update { it.copy(lorebooks = listOf(big), botName = botName) }
        } finally {
            seedScope.cancelAndAwait()
        }
    }

    @Test
    fun `reset write failure removes the newly created pre-reset backup and keeps settings bytes`() = runBlocking {
        val root = temp.newFolder("reset-write-fail")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        seedOversizedSettings(file, recovery, "Before")
        val before = file.readBytes()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val delegate = dataStore(file, dataStoreScope)
        val failing = FailingWriteDataStore(delegate) { IOException("write failed") }
        val store = newStore(failing, storeScope, file, recovery)
        try {
            val error = runCatching {
                store.resetStoredField(SettingsStore.LOREBOOKS.name)
            }.exceptionOrNull()
            assertTrue("expected IOException, got $error", error is IOException)
            assertArrayEquals("failed reset must leave raw settings unchanged", before, file.readBytes())
            val orphanDirs = recovery.listFiles().orEmpty().filter { it.name.startsWith("pre-reset-") }
            assertTrue("failed reset must delete its new pre-reset backup: $orphanDirs", orphanDirs.isEmpty())
        } finally {
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }

    @Test
    fun `cancelled reset removes the newly created pre-reset backup`() = runBlocking {
        val root = temp.newFolder("reset-cancel")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        seedOversizedSettings(file, recovery, "Before")
        val before = file.readBytes()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val delegate = dataStore(file, dataStoreScope)
        val cancelling = FailingWriteDataStore(delegate) { CancellationException("cancelled") }
        val store = newStore(cancelling, storeScope, file, recovery)
        try {
            val error = runCatching {
                store.resetStoredField(SettingsStore.LOREBOOKS.name)
            }.exceptionOrNull()
            assertTrue("expected CancellationException, got $error", error is CancellationException)
            assertArrayEquals("cancelled reset must leave raw settings unchanged", before, file.readBytes())
            val orphanDirs = recovery.listFiles().orEmpty().filter { it.name.startsWith("pre-reset-") }
            assertTrue("cancelled reset must delete its new pre-reset backup: $orphanDirs", orphanDirs.isEmpty())
        } finally {
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }

    @Test
    fun `recovery backup retention keeps newest entries per category and ignores unrelated files`() {
        val root = temp.newFolder("retention")
        fun backup(prefix: String, timestamp: Long): File =
            File(root, "$prefix$timestamp-${timestamp.toString().takeLast(2)}").apply {
                mkdirs()
                File(this, "settings.preferences_pb").writeText("$prefix$timestamp")
            }

        val preReset = listOf(1000L, 2000L, 3000L, 4000L, 5000L).map { backup("pre-reset-", it) }
        val corrupted = listOf(1000L, 2000L, 3000L, 4000L).map { backup("corrupted-", it) }
        val unrelated = File(root, "keep-me").apply { mkdirs() }

        val keep = MAX_SETTINGS_RECOVERY_BACKUPS
        assertTrue("retention must keep 3-5 recent backups, got $keep", keep in 3..5)
        SettingsStore.pruneRecoveryBackups(root, maxPerPrefix = keep)
        preReset.forEachIndexed { index, dir ->
            assertEquals("pre-reset[$index] retention mismatch", index >= preReset.size - keep, dir.exists())
        }
        corrupted.forEachIndexed { index, dir ->
            assertEquals("corrupted[$index] retention mismatch", index >= corrupted.size - keep, dir.exists())
        }
        assertTrue("unrelated directories must be preserved", unrelated.isDirectory)
    }

    @Test
    fun `repeated resets prune old backups and keep the newest complete copy`() = runBlocking {
        val root = temp.newFolder("reset-retention")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
        var latestBytes: ByteArray? = null
        try {
            repeat(4) { index ->
                val big = Lorebook(name = "big$index", description = "x".repeat(200_000))
                store.update { it.copy(lorebooks = listOf(big), botName = "Before$index") }
                latestBytes = file.readBytes()
                Thread.sleep(5)
                store.resetStoredField(SettingsStore.LOREBOOKS.name)
            }
            val dirs = recovery.listFiles().orEmpty().filter { it.name.startsWith("pre-reset-") }
            assertEquals(
                "retention must keep only the newest backups",
                MAX_SETTINGS_RECOVERY_BACKUPS,
                dirs.size,
            )
            val newest = dirs.maxByOrNull { dir ->
                dir.name.removePrefix("pre-reset-").substringBefore('-').toLongOrNull() ?: 0L
            } ?: error("missing newest backup")
            assertArrayEquals(latestBytes!!, File(newest, file.name).readBytes())
        } finally {
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }

    @Test
    fun `resetStoredField restarts an inactive settings collector`() = runBlocking {
        val root = temp.newFolder("collector-restart")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
        try {
            val big = Lorebook(name = "big", description = "x".repeat(200_000))
            store.update { it.copy(lorebooks = listOf(big), botName = "Seed") }
            withTimeout(5_000L) { store.settingsFlow.first { !it.init && it.botName == "Seed" } }

            val field = SettingsStore::class.java.getDeclaredField("settingsCollectorJob")
            field.isAccessible = true
            (field.get(store) as? Job)?.cancelAndJoin()

            store.resetStoredField(SettingsStore.LOREBOOKS.name)
            store.update { it.copy(botName = "AfterRestart") }
            val after = withTimeout(5_000L) {
                store.settingsFlow.first { !it.init && it.botName == "AfterRestart" }
            }
            assertTrue(after.lorebooks.isEmpty())
        } finally {
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }

    @Test
    fun `resetStoredField cancelled at preserve return boundary removes new backup`() = runBlocking {
        val root = temp.newFolder("reset-cancel-boundary")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        seedOversizedSettings(file, recovery, "Before")
        val before = file.readBytes()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
        try {
            val jobDeferred = CompletableDeferred<Job>()
            store.beforeResetPreserveReturnHook = {
                jobDeferred.await().cancel()
            }
            val errorDeferred = CompletableDeferred<Throwable?>()
            val job = storeScope.launch {
                val error = runCatching {
                    store.resetStoredField(SettingsStore.LOREBOOKS.name)
                }.exceptionOrNull()
                errorDeferred.complete(error)
            }
            jobDeferred.complete(job)
            job.join()
            val error = errorDeferred.await()
            assertTrue("expected CancellationException, got $error", error is CancellationException)
            assertArrayEquals("cancelled reset must leave raw settings unchanged", before, file.readBytes())
            val orphanDirs = recovery.listFiles().orEmpty().filter { it.name.startsWith("pre-reset-") }
            assertTrue("cancelled reset must delete its new pre-reset backup: $orphanDirs", orphanDirs.isEmpty())
        } finally {
            store.beforeResetPreserveReturnHook = null
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }

    @Test
    fun `resetStoredField cancelled before preserve creates no backup`() = runBlocking {
        val root = temp.newFolder("reset-cancel-before")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        seedOversizedSettings(file, recovery, "Before")
        val before = file.readBytes()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        AppStartupGate.resetForTest()
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
            val errorDeferred = CompletableDeferred<Throwable?>()
            val job = storeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                val error = runCatching {
                    store.resetStoredField(SettingsStore.LOREBOOKS.name)
                }.exceptionOrNull()
                errorDeferred.complete(error)
            }
            // The coroutine is suspended on AppStartupGate.awaitReady() before preservation.
            job.cancel()
            job.join()
            val error = errorDeferred.await()
            assertTrue("expected CancellationException, got $error", error is CancellationException)
            assertArrayEquals("cancelled reset must leave raw settings unchanged", before, file.readBytes())
            val orphanDirs = recovery.listFiles().orEmpty().filter { it.name.startsWith("pre-reset-") }
            assertTrue("pre-cancelled reset must not create a backup: $orphanDirs", orphanDirs.isEmpty())
        } finally {
            runCatching { AppStartupGate.markReady() }
            AppStartupGate.resetForTest()
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }

    @Test
    fun `largeStoredFieldsFlow emits empty when startup gate fails`() = runBlocking {
        val root = temp.newFolder("gate-fail")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        AppStartupGate.resetForTest()
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
            AppStartupGate.failStartup(IOException("restore failed"))
            val fields = withTimeout(5_000L) { store.largeStoredFieldsFlow(minChars = 1).first() }
            assertTrue("gate failure must emit empty fields: $fields", fields.isEmpty())
        } finally {
            AppStartupGate.resetForTest()
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }

    @Test
    fun `largeStoredFieldsFlow cancellation propagates instead of emitting empty`() = runBlocking {
        val root = temp.newFolder("gate-cancel")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        AppStartupGate.resetForTest()
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
            val emissions = mutableListOf<List<Pair<String, Int>>>()
            val job = async(start = CoroutineStart.UNDISPATCHED) {
                store.largeStoredFieldsFlow(minChars = 1).collect { emissions += it }
            }
            assertFalse("flow must be suspended on the startup gate", job.isCompleted)
            job.cancel()
            val error = runCatching { job.await() }.exceptionOrNull()
            assertTrue("expected CancellationException, got $error", error is CancellationException)
            assertTrue("cancelled flow must not emit empty fallback: $emissions", emissions.isEmpty())
        } finally {
            withContext(NonCancellable) { runCatching { AppStartupGate.markReady() } }
            AppStartupGate.resetForTest()
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }

    @Test
    fun `largeStoredFieldsFlow propagates cancellation from datastore stream`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cancellingStore = newStore(
            object : DataStore<Preferences> {
                override val data: Flow<Preferences> = flow { throw CancellationException("stopped") }
                override suspend fun updateData(
                    transform: suspend (t: Preferences) -> Preferences,
                ): Preferences = throw IOException("unused")
            },
            scope,
        )
        try {
            val error = runCatching {
                withTimeout(5_000L) { cancellingStore.largeStoredFieldsFlow(minChars = 1).first() }
            }.exceptionOrNull()
            assertTrue("expected CancellationException, got $error", error is CancellationException)
        } finally {
            scope.cancelAndAwait()
        }
    }

    @Test
    fun `largeStoredFieldsFlow waits for startup gate before reading old settings`() = runBlocking {
        val root = temp.newFolder("gate-wait")
        val file = File(root, "settings.preferences_pb")
        val recovery = File(root, "recovery")
        seedOversizedSettings(file, recovery, "Before")
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = newStore(dataStore(file, dataStoreScope), storeScope, file, recovery)
        AppStartupGate.resetForTest()
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val fieldsDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                store.largeStoredFieldsFlow(minChars = 100_000).first()
            }
            assertFalse(
                "flow must wait for pending restore gate before emitting old fields",
                fieldsDeferred.isCompleted,
            )
            AppStartupGate.markReady()
            val fields = withTimeout(5_000L) { fieldsDeferred.await() }
            assertEquals(listOf(SettingsStore.LOREBOOKS.name), fields.map { it.first })
        } finally {
            runCatching { AppStartupGate.markReady() }
            AppStartupGate.resetForTest()
            dataStoreScope.cancelAndAwait()
            storeScope.cancelAndAwait()
        }
    }
}
