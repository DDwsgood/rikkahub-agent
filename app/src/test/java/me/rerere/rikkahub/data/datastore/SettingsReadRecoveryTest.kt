package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class SettingsReadRecoveryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val garbage = ByteArray(64) { 0xFF.toByte() }

    @After
    fun tearDown() = scope.cancel()

    private fun dataStore(file: File) = PreferenceDataStoreFactory.create(scope = scope) { file }

    private fun settingsStore(dataStore: DataStore<Preferences>) =
        SettingsStore(dataStore, scope, settingsFlowRawOverride = null).apply { onSettingsEmitted = {} }

    @Test
    fun `the subscription recovers after transient read failures`() = runBlocking {
        val real = dataStore(File(tmp.newFolder(), "settings.preferences_pb"))
        settingsStore(real).update { it.copy(botName = "Saved") }
        val reads = AtomicInteger()
        val flaky = object : DataStore<Preferences> by real {
            override val data = flow {
                if (reads.getAndIncrement() < 2) throw IOException("disk busy")
                emitAll(real.data)
            }
        }
        val store = settingsStore(flaky)
        val loaded = withTimeout(15_000) { store.settingsFlow.first { !it.init } }
        assertEquals("Saved", loaded.botName)

        store.update { it.copy(botName = "Later") }
        withTimeout(5_000) { store.settingsFlow.first { it.botName == "Later" } }
        assertEquals(3, reads.get())
    }

    @Test
    fun `retry delay grows and stays bounded`() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L), (0L..2L).map(::settingsReadRetryDelayMs))
        assertEquals(30_000L, settingsReadRetryDelayMs(5))
        assertEquals(30_000L, settingsReadRetryDelayMs(Long.MAX_VALUE))
    }

    @Test
    fun `a restore replaces a corrupted settings file and keeps the original`() = runBlocking {
        val dir = tmp.newFolder("datastore")
        val file = File(dir, "settings.preferences_pb").apply { writeBytes(garbage) }
        val originals = File(tmp.root, "originals")
        val live = dataStore(file)
        assertTrue(runCatching { live.data.first() }.exceptionOrNull() is CorruptionException)

        SettingsStore.restoreInto(live, file, originals, Settings(botName = "Restored"))

        assertArrayEquals(garbage, File(originals, file.name).readBytes())
        assertEquals("only the settings file remains", listOf(file.name), dir.list()!!.toList())
        // The already open store must see the new file, and keep working for later writes.
        val store = settingsStore(live)
        val loaded = withTimeout(5_000) { store.settingsFlow.first { !it.init } }
        assertEquals("Restored", loaded.botName)
        store.update { it.copy(botName = "Edited") }
        withTimeout(5_000) { store.settingsFlow.first { it.botName == "Edited" } }
        Unit
    }

    @Test
    fun `a failed replacement leaves the corrupted file in place`() {
        val file = File(tmp.newFolder("datastore"), "settings.preferences_pb").apply { writeBytes(garbage) }
        val blocked = tmp.newFile("not-a-directory")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { SettingsStore.restoreInto(dataStore(file), file, blocked, Settings(botName = "Restored")) }
        }
        assertArrayEquals(garbage, file.readBytes())
    }

    @Test
    fun `a healthy file is restored in place without a copy`() = runBlocking {
        val file = File(tmp.newFolder("datastore"), "settings.preferences_pb")
        val live = dataStore(file)
        val store = settingsStore(live)
        store.update { it.copy(botName = "Old") }
        val originals = File(tmp.root, "originals")
        SettingsStore.restoreInto(live, file, originals, Settings(botName = "Restored"))
        withTimeout(5_000) { store.settingsFlow.first { it.botName == "Restored" } }
        assertFalse(originals.exists())
    }

    @Test
    fun `settings restore snapshot rolls back healthy datastore changes`() = runBlocking {
        val dir = tmp.newFolder("snapshot")
        val file = File(dir, "settings.preferences_pb")
        val live = dataStore(file)
        val store = settingsStore(live)
        store.update { it.copy(botName = "Old") }
        val snapshot = SettingsStore.captureRestoreSnapshot(live, file)
        assertTrue("healthy settings must capture preferences", snapshot.preferences != null)

        SettingsStore.restoreInto(live, file, File(tmp.root, "originals-healthy"), Settings(botName = "New"))
        withTimeout(5_000) { live.data.first()[SettingsStore.BOT_NAME] == "New" }

        SettingsStore.rollbackRestore(live, file, snapshot)
        assertEquals("Old", live.data.first()[SettingsStore.BOT_NAME])
        assertEquals("Old", settingsStore(live).settingsFlow.first { !it.init }.botName)
    }

    @Test
    fun `settings restore snapshot restores exact bytes for a corrupted original file`() = runBlocking {
        val dir = tmp.newFolder("snapshot-corrupt")
        val file = File(dir, "settings.preferences_pb").apply { writeBytes(garbage) }
        val origins = File(tmp.root, "originals-corrupt")
        val live = dataStore(file)
        assertTrue(runCatching { live.data.first() }.exceptionOrNull() is CorruptionException)
        val snapshot = SettingsStore.captureRestoreSnapshot(live, file)
        assertNull("corrupted settings cannot produce Preferences", snapshot.preferences)
        assertArrayEquals(garbage, snapshot.originalFileBytes)

        SettingsStore.restoreInto(live, file, origins, Settings(botName = "Restored"))
        assertFalse("restore must replace the corrupted file", file.readBytes().contentEquals(garbage))

        SettingsStore.rollbackRestore(live, file, snapshot)
        assertArrayEquals("rollback must restore the exact corrupted bytes", garbage, file.readBytes())
        assertTrue(runCatching { live.data.first() }.exceptionOrNull() is CorruptionException)
    }
}
