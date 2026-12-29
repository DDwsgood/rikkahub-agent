package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.files.WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY
import me.rerere.rikkahub.data.files.WebFileOwnershipCodec
import me.rerere.rikkahub.data.files.WebFileOwnershipStore
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

class WebFileOwnershipBackupTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class FailingReadDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw IOException("not used") }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            throw IOException("not used")
        }
    }

    private class FakeOwnershipStore(
        var owners: LinkedHashMap<String, Uuid> = linkedMapOf(),
        var restoreFailuresRemaining: Int = 0,
    ) : WebFileOwnershipStore {
        var restoreCalls = 0
        var onRestoreAttempt: (() -> Unit)? = null

        override suspend fun ownerOf(relativePath: String): Uuid? = owners[relativePath]

        override suspend fun claim(relativePath: String, assistantId: Uuid) {
            owners[relativePath] = assistantId
        }

        override suspend fun release(relativePath: String) {
            owners.remove(relativePath)
        }

        override suspend fun snapshot(): Map<String, Uuid> = owners.toMap()

        override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) {
            restoreCalls += 1
            onRestoreAttempt?.invoke()
            val merged = LinkedHashMap<String, Uuid>()
            for ((path, owner) in owners) {
                if (File(filesDir, path).isFile) merged[path] = owner
            }
            for ((path, owner) in entries) {
                if (File(filesDir, path).isFile) merged[path] = owner
            }
            owners = merged
            if (restoreFailuresRemaining > 0) {
                restoreFailuresRemaining -= 1
                throw IllegalStateException("simulated ownership restore failure")
            }
        }

        override suspend fun pruneMissing(filesDir: File) {
            owners.keys.removeAll { !File(filesDir, it).isFile }
        }
    }

    private fun fakeContext(root: File): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File =
            File(root, "databases/$name").also { it.parentFile?.mkdirs() }
    }

    private fun zip(name: String, vararg entries: Pair<String, ByteArray>): File {
        val archive = File(temp.root, name)
        ZipOutputStream(archive.outputStream()).use { zip ->
            entries.forEach { (entryName, content) ->
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return archive
    }

    private suspend fun <T> withManager(
        root: File,
        ownership: FakeOwnershipStore,
        block: suspend (BackupManager) -> T,
    ): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settingsStore = SettingsStore(
            dataStore = FailingReadDataStore(),
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
        try {
            val manager = BackupManager(
                context = fakeContext(root),
                database = null,
                settingsStore = settingsStore,
                json = JsonInstant,
                webFileOwnershipStore = ownership,
            )
            return block(manager)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `files-only backup carries ownership and restore merges it while pruning stale entries`() = runBlocking {
        val root = temp.newFolder("roundtrip")
        val context = fakeContext(root)
        val filesDir = context.filesDir
        val upload = File(filesDir, "upload").apply { mkdirs() }
        File(upload, "a.png").writeText("image")
        val owner = Uuid.random()
        val ownership = FakeOwnershipStore(linkedMapOf("upload/a.png" to owner, "upload/missing.png" to Uuid.random()))

        val archive = withManager(root, ownership) { manager ->
            manager.createBackup(
                includeDatabase = false,
                includeFiles = true,
                includeSettings = false,
            )
        }
        ZipFile(archive).use { zip ->
            assertTrue(zip.getEntry("upload/a.png") != null)
            val ownershipEntry = requireNotNull(zip.getEntry(WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY)) {
                "ownership backup entry must exist"
            }
            val decoded = WebFileOwnershipCodec.decode(
                JsonInstant,
                zip.getInputStream(ownershipEntry).use { it.readBytes().decodeToString() },
            )
            assertEquals(mapOf("upload/a.png" to owner), decoded)
        }

        File(upload, "a.png").delete()
        ownership.owners = linkedMapOf("upload/stale.png" to Uuid.random())
        withManager(root, ownership) { manager ->
            manager.stageRestore(
                archive = archive,
                includeDatabase = false,
                includeFiles = true,
                includeSettings = false,
            )
        }
        assertTrue(File(context.noBackupFilesDir, "backup-restore/pending/$WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY").isFile)
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant, ownership))
        assertEquals("image", File(upload, "a.png").readText())
        assertEquals(mapOf("upload/a.png" to owner), ownership.owners)
    }

    @Test
    fun `legacy backup without ownership file restores files and preserves live owners`() = runBlocking {
        val root = temp.newFolder("legacy")
        val context = fakeContext(root)
        val filesDir = context.filesDir
        val upload = File(filesDir, "upload").apply { mkdirs() }
        File(upload, "keep.png").writeText("keep")
        File(upload, "old.txt").writeText("previous Web upload")
        val keepOwner = Uuid.random()
        val ownership = FakeOwnershipStore(
            linkedMapOf(
                "upload/keep.png" to keepOwner,
                "upload/old.txt" to keepOwner,
                "upload/stale.png" to Uuid.random(),
            ),
        )
        val archive = zip("legacy.zip", "upload/old.txt" to "old".toByteArray())

        withManager(root, ownership) { manager ->
            manager.stageRestore(
                archive = archive,
                includeDatabase = false,
                includeFiles = true,
                includeSettings = false,
            )
        }
        assertFalse(File(context.noBackupFilesDir, "backup-restore/pending/$WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY").exists())
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant, ownership))
        assertEquals("old", File(upload, "old.txt").readText())
        assertEquals("keep", File(upload, "keep.png").readText())
        assertEquals(mapOf("upload/keep.png" to keepOwner), ownership.owners)
    }

    @Test
    fun `ownership metadata cannot grant access to an existing file without its payload`() = runBlocking {
        val root = temp.newFolder("metadata-only")
        val context = fakeContext(root)
        val upload = File(context.filesDir, "upload").apply { mkdirs() }
        File(upload, "private.txt").writeText("private")
        val ownership = FakeOwnershipStore()
        val archive = zip(
            "ownership.zip",
            WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY to WebFileOwnershipCodec.encode(
                JsonInstant, mapOf("upload/private.txt" to Uuid.random()),
            ).toByteArray(),
        )
        withManager(root, ownership) { manager ->
            manager.stageRestore(archive, includeDatabase = false, includeFiles = true, includeSettings = false)
        }
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant, ownership))
        assertTrue(ownership.owners.isEmpty())
        assertEquals("private", File(upload, "private.txt").readText())
    }

    @Test
    fun `invalid ownership archive is rejected at staging without publishing`() = runBlocking {
        val root = temp.newFolder("invalid")
        val context = fakeContext(root)
        val ownership = FakeOwnershipStore()
        val invalidOwnership = """{"version":1,"owners":{"upload/%2e%2e/x":"${Uuid.random()}"}}"""
        val archive = zip(
            "invalid.zip",
            "upload/a.txt" to "a".toByteArray(),
            WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY to invalidOwnership.toByteArray(),
        )

        withManager(root, ownership) { manager ->
            val error = runCatching {
                manager.stageRestore(
                    archive = archive,
                    includeDatabase = false,
                    includeFiles = true,
                    includeSettings = false,
                )
            }.exceptionOrNull()
            assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        }
        assertFalse(File(context.noBackupFilesDir, "backup-restore/pending").exists())
        assertTrue(ownership.owners.isEmpty())
    }

    @Test
    fun `settings files database and ownership roll back on failure and legacy backup without ownership restores`() = runBlocking {
        val root = temp.newFolder("restore-rollback")
        val context = fakeContext(root)
        val restore = PendingRestore(
            root = File(context.noBackupFilesDir, "backup-restore"),
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            filesDir = context.filesDir,
        )
        SettingsStore.restoreBeforeInitialization(context, Settings(botName = "Old Bot"))
        val oldSettings = SettingsStore.captureRestoreSnapshot(context)
        assertEquals("Old Bot", oldSettings.preferences?.get(SettingsStore.BOT_NAME))

        val upload = File(context.filesDir, "upload").apply { mkdirs() }
        File(upload, "photo.txt").writeText("old photo")
        val database = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME).apply {
            parentFile!!.mkdirs()
            writeText("old database")
        }
        val oldOwner = Uuid.random()
        val ownership = FakeOwnershipStore(linkedMapOf("upload/photo.txt" to oldOwner))
        ownership.restoreFailuresRemaining = 1
        var observedNewStateBeforeOwnershipFailure = false
        ownership.onRestoreAttempt = {
            if (!observedNewStateBeforeOwnershipFailure) {
                observedNewStateBeforeOwnershipFailure = true
                assertEquals("new database", database.readText())
                assertEquals("new photo", File(upload, "photo.txt").readText())
                assertTrue(File(upload, "new.txt").isFile)
            }
        }

        suspend fun assertOldState() {
            assertEquals("old database", database.readText())
            assertEquals("old photo", File(upload, "photo.txt").readText())
            assertFalse(File(upload, "new.txt").exists())
            val restored = SettingsStore.captureRestoreSnapshot(context)
            assertEquals(oldSettings.preferences?.asMap(), restored.preferences?.asMap())
            assertEquals(mapOf("upload/photo.txt" to oldOwner), ownership.owners)
            assertFalse("failed restore must isolate pending staging", restore.hasPending())
        }

        suspend fun stageNewArchive(name: String, botName: String, withOwnership: Boolean) {
            val entries = mutableListOf<Pair<String, ByteArray>>(
                "settings.json" to JsonInstant.encodeToString(Settings(botName = botName)).toByteArray(),
                DatabaseBackup.ARCHIVE_DATABASE to "new database".toByteArray(),
                "upload/photo.txt" to "new photo".toByteArray(),
                "upload/new.txt" to "new file".toByteArray(),
            )
            if (withOwnership) {
                entries += WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY to WebFileOwnershipCodec.encode(
                    JsonInstant,
                    mapOf(
                        "upload/photo.txt" to Uuid.random(),
                        "upload/new.txt" to Uuid.random(),
                    ),
                ).toByteArray()
            }
            BackupManager.stageBackupArchive(
                restore = restore,
                archive = zip(name, *entries.toTypedArray()),
                includeDatabase = true,
                includeFiles = true,
                includeSettings = true,
                databaseName = SQLiteConfiguration.DATABASE_NAME,
            )
        }

        // Ownership failure after files/db install rolls back files, database, ownership and
        // leaves settings untouched (ownership runs before settings).
        stageNewArchive("ownership-failure.zip", "New Bot", withOwnership = true)
        val ownershipFailure = runCatching {
            BackupManager.applyPendingRestore(context, JsonInstant, ownership)
        }.exceptionOrNull()
        assertTrue("expected RestoreFailedException, got $ownershipFailure", ownershipFailure is RestoreFailedException)
        assertTrue("files/db must be installed before ownership restore runs", observedNewStateBeforeOwnershipFailure)
        assertOldState()

        // beforeCommit (FTS marker) failure after settings/ownership install rolls back every
        // subsystem to its previous value.
        stageNewArchive("marker-failure.zip", "New Bot 2", withOwnership = true)
        var observedNewStateBeforeCommit = false
        val markerFailure = runCatching {
            BackupManager.applyPendingRestore(
                context,
                JsonInstant,
                ownership,
                beforeCommitHook = {
                    observedNewStateBeforeCommit = true
                    assertEquals("new database", database.readText())
                    assertEquals("new photo", File(upload, "photo.txt").readText())
                    assertTrue(File(upload, "new.txt").isFile)
                    assertTrue("new ownership must be installed before commit", "upload/new.txt" in ownership.owners)
                    throw IOException("simulated marker failure")
                },
            )
        }.exceptionOrNull()
        assertTrue("expected RestoreFailedException, got $markerFailure", markerFailure is RestoreFailedException)
        assertTrue(markerFailure?.cause is IOException)
        assertTrue("beforeCommit hook must have run after install", observedNewStateBeforeCommit)
        assertOldState()

        // Legacy archive without web_file_ownership.json still restores settings/files and
        // prunes stale ownership after commit.
        val legacyArchive = zip(
            "legacy-settings.zip",
            "settings.json" to JsonInstant.encodeToString(Settings(botName = "Legacy Bot")).toByteArray(),
            "upload/legacy.txt" to "legacy file".toByteArray(),
        )
        BackupManager.stageBackupArchive(
            restore = restore,
            archive = legacyArchive,
            includeDatabase = false,
            includeFiles = true,
            includeSettings = true,
            databaseName = SQLiteConfiguration.DATABASE_NAME,
        )
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant, ownership))
        assertEquals("legacy file", File(upload, "legacy.txt").readText())
        assertEquals("old photo", File(upload, "photo.txt").readText())
        assertFalse(File(upload, "new.txt").exists())
        assertEquals(
            "Legacy Bot",
            SettingsStore.captureRestoreSnapshot(context).preferences?.get(SettingsStore.BOT_NAME),
        )
        assertEquals(mapOf("upload/photo.txt" to oldOwner), ownership.owners)
        assertFalse(restore.hasPending())
    }

    @Test
    fun `ownership entry uses settings size limit instead of attachment limit`() = runBlocking {
        val root = temp.newFolder("limit")
        val context = fakeContext(root)
        val upload = File(context.filesDir, "upload").apply { mkdirs() }
        File(upload, "a.txt").writeText("a")
        val ownership = FakeOwnershipStore(linkedMapOf("upload/a.txt" to Uuid.random()))
        val archive = withManager(root, ownership) { manager ->
            manager.createBackup(
                includeDatabase = false,
                includeFiles = true,
                includeSettings = false,
                limits = BackupZipLimits(
                    maxEntries = 10,
                    maxEntryBytes = 1L,
                    maxTotalBytes = 1024L,
                    maxSettingsBytes = 1024L,
                ),
            )
        }
        withManager(root, ownership) { manager ->
            manager.stageRestore(
                archive = archive,
                includeDatabase = false,
                includeFiles = true,
                includeSettings = false,
                limits = BackupZipLimits(
                    maxEntries = 10,
                    maxEntryBytes = 16L,
                    maxTotalBytes = 1024L,
                    maxSettingsBytes = 1024L,
                ),
            )
        }
    }
}
