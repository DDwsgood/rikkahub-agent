package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

class BackupSettingsValidationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun fakeContext(root: File): Context = object : ContextWrapper(null) {
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File =
            File(root, "databases/$name").also { it.parentFile?.mkdirs() }
    }

    private class FailingReadDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw IOException("simulated DataStore read failure") }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            throw IOException("simulated DataStore write failure")
        }
    }

    @Test
    fun `createBackup refuses dummy settings emitted after DataStore failure and leaves no archive`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = temp.newFolder("failed-backup")
        val store = SettingsStore(
            dataStore = FailingReadDataStore(),
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val manager = BackupManager(fakeContext(root), database = null, settingsStore = store, json = JsonInstant)
            val error = runCatching {
                manager.createBackup(includeDatabase = false, includeFiles = false, includeSettings = true)
            }.exceptionOrNull()
            assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
            assertTrue(
                "error must explain settings unavailable: ${error?.message}",
                error?.message?.contains("Settings are unavailable") == true,
            )
            assertTrue(
                "failed backup must not leave temp archives/staging: ${cacheDir.listFiles()?.toList()}",
                cacheDir.listFiles().orEmpty().isEmpty(),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `createBackup and normalize preserve real settings fields and autoEnabledDefaultSkills`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = temp.newFolder("roundtrip")
        val dsFile = File(root, "datastore/settings.preferences_pb").apply { parentFile!!.mkdirs() }
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        val store = SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
        try {
            val expectedSkills = setOf("openclaw-converter", "custom-skill")
            store.update { latest ->
                latest.copy(
                    botName = "Keep My Bot",
                    autoEnabledDefaultSkills = expectedSkills,
                    displaySetting = DisplaySetting(userNickname = "Alice", userAvatar = Avatar.Emoji("🙂")),
                )
            }
            val context = fakeContext(root)
            val manager = BackupManager(context, database = null, settingsStore = store, json = JsonInstant)
            val archive = manager.createBackup(
                includeDatabase = false,
                includeFiles = false,
                includeSettings = true,
            )
            val settingsJson = ZipFile(archive).use { zip ->
                zip.getInputStream(zip.getEntry("settings.json")).use { it.readBytes().decodeToString() }
            }
            val exported = JsonInstant.decodeFromString<Settings>(settingsJson)
            assertEquals("Keep My Bot", exported.botName)
            assertEquals("Alice", exported.displaySetting.userNickname)
            assertEquals(Avatar.Emoji("🙂"), exported.displaySetting.userAvatar)
            assertEquals(expectedSkills, exported.autoEnabledDefaultSkills)
            assertFalse("real backup must carry init=false", exported.init)
            val rootObject = JsonInstant.parseToJsonElement(settingsJson).jsonObject
            assertEquals("false", rootObject["init"]?.jsonPrimitive?.content)

            manager.stageRestore(
                archive = archive,
                includeDatabase = false,
                includeFiles = false,
                includeSettings = true,
            )
            val normalizedFile = File(root, "no-backup/backup-restore/pending/settings.json")
            assertTrue("staged normalized settings must exist", normalizedFile.isFile)
            val normalized = JsonInstant.decodeFromString<Settings>(normalizedFile.readText())
            assertEquals("Keep My Bot", normalized.botName)
            assertEquals("Alice", normalized.displaySetting.userNickname)
            assertEquals(expectedSkills, normalized.autoEnabledDefaultSkills)
            assertFalse(normalized.init)
            assertEquals(
                "false",
                JsonInstant.parseToJsonElement(normalizedFile.readText()).jsonObject["init"]?.jsonPrimitive?.content,
            )
            assertTrue("temporary archive should delete cleanly", archive.delete())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `normalizeStagedSettings rejects empty uninitialized and incomplete JSON`() = runBlocking {
        val limits = BackupZipLimits.DEFAULT
        suspend fun normalize(text: String): Throwable? {
            val file = File(temp.newFolder(), "settings.json").apply { writeText(text) }
            return runCatching {
                BackupManager.normalizeStagedSettings(file, JsonInstant, limits)
            }.exceptionOrNull()
        }

        val badCases = listOf(
            "{}" to "uninitialized settings",
            "{\"init\":true}" to "uninitialized settings",
            "{\"init\":false}" to "uninitialized settings",
            JsonInstant.encodeToString(Settings.dummy()) to "uninitialized settings",
        )
        for ((bad, expectedMessage) in badCases) {
            val error = normalize(bad)
            assertTrue(
                "expected rejection for '$bad', got $error",
                error is IllegalArgumentException && error.message?.contains(expectedMessage) == true,
            )
        }

        val nonObject = runCatching {
            SettingsStore.parseValidatedRestoreSettings(JsonInstant, "[]")
        }.exceptionOrNull()
        assertTrue(
            "non-object settings JSON must be rejected, got $nonObject",
            nonObject is IllegalArgumentException && nonObject.message?.contains("valid settings object") == true,
        )
    }

    @Test
    fun `normalizeStagedSettings accepts legacy backup without init marker and retains fields`() = runBlocking {
        val legacy = JsonInstant.encodeToString(
            Settings(
                botName = "Legacy Bot",
                autoEnabledDefaultSkills = setOf("legacy-skill"),
                displaySetting = DisplaySetting(userNickname = "Old User"),
            ),
        )
        val rootObject = JsonInstant.parseToJsonElement(legacy).jsonObject
        val withoutInit = kotlinx.serialization.json.JsonObject(
            rootObject.filterKeys { it != "init" && it != "autoEnabledDefaultSkills" },
        )
        val file = File(temp.newFolder(), "settings.json").apply { writeText(withoutInit.toString()) }

        BackupManager.normalizeStagedSettings(file, JsonInstant, BackupZipLimits.DEFAULT)

        val normalizedText = file.readText()
        val normalizedRoot = JsonInstant.parseToJsonElement(normalizedText).jsonObject
        assertEquals("false", normalizedRoot["init"]?.jsonPrimitive?.content)
        val decoded = JsonInstant.decodeFromString<Settings>(normalizedText)
        assertEquals("Legacy Bot", decoded.botName)
        assertEquals("Old User", decoded.displaySetting.userNickname)
        assertEquals(emptySet<String>(), decoded.autoEnabledDefaultSkills)
    }

    @Test
    fun `stageRestore rejects empty settings JSON and publishes nothing`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = temp.newFolder("stage-invalid")
        val archive = File(root, "empty-settings.zip")
        java.util.zip.ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("settings.json"))
            zip.write("{}".toByteArray())
            zip.closeEntry()
        }
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            File(root, "datastore/settings.preferences_pb").apply { parentFile!!.mkdirs() }
        }
        val store = SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
        try {
            val context = fakeContext(root)
            val manager = BackupManager(context, database = null, settingsStore = store, json = JsonInstant)
            val error = runCatching {
                manager.stageRestore(
                    archive = archive,
                    includeDatabase = false,
                    includeFiles = false,
                    includeSettings = true,
                )
            }.exceptionOrNull()
            assertTrue(
                "expected uninitialized settings rejection, got $error",
                error is IllegalArgumentException && error.message?.contains("uninitialized settings") == true,
            )
            assertFalse(
                "rejected restore must not publish pending state",
                File(root, "no-backup/backup-restore/pending").exists(),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `normalizeStagedSettings does not rely on transient init for explicit marker`() = runBlocking {
        val dummy = Settings.dummy()
        assertTrue(dummy.init)
        val encoded = JsonInstant.encodeToString(dummy)
        val decoded = JsonInstant.decodeFromString<Settings>(encoded)
        assertTrue("serialized init marker must survive decoding", decoded.init)

        val error = runCatching {
            BackupManager.normalizeStagedSettings(
                File(temp.newFolder(), "settings.json").apply { writeText(encoded) },
                json = JsonInstant,
                limits = BackupZipLimits.DEFAULT,
            )
        }.exceptionOrNull()
        assertTrue(
            "dummy JSON must be rejected at normalize, got $error",
            error is IllegalArgumentException && error.message?.contains("uninitialized settings") == true,
        )
    }
}
