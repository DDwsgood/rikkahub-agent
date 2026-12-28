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
import me.rerere.rikkahub.data.datastore.SettingsStore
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
    ) : WebFileOwnershipStore {
        override suspend fun ownerOf(relativePath: String): Uuid? = owners[relativePath]

        override suspend fun claim(relativePath: String, assistantId: Uuid) {
            owners[relativePath] = assistantId
        }

        override suspend fun release(relativePath: String) {
            owners.remove(relativePath)
        }

        override suspend fun snapshot(): Map<String, Uuid> = owners.toMap()

        override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) {
            val merged = LinkedHashMap<String, Uuid>()
            for ((path, owner) in owners) {
                if (File(filesDir, path).isFile) merged[path] = owner
            }
            for ((path, owner) in entries) {
                if (File(filesDir, path).isFile) merged[path] = owner
            }
            owners = merged
        }

        override suspend fun pruneMissing(filesDir: File) {
            owners.keys.removeAll { !File(filesDir, it).isFile }
        }
    }

    private fun fakeContext(root: File): Context = object : ContextWrapper(null) {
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
        val keepOwner = Uuid.random()
        val ownership = FakeOwnershipStore(
            linkedMapOf(
                "upload/keep.png" to keepOwner,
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
