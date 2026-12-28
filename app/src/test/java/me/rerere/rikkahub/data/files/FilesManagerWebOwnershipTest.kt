package me.rerere.rikkahub.data.files

import android.content.ContextWrapper
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.workspace.WorkspaceSafeFiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class FilesManagerWebOwnershipTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeDao : ManagedFileDAO {
        val rows = linkedMapOf<Long, ManagedFileEntity>()
        override suspend fun insert(file: ManagedFileEntity): Long {
            val id = (rows.keys.maxOrNull() ?: 0L) + 1
            rows[id] = file.copy(id = id)
            return id
        }
        override suspend fun update(file: ManagedFileEntity) { rows[file.id] = file }
        override suspend fun getById(id: Long) = rows[id]
        override suspend fun getByPath(relativePath: String) = rows.values.find { it.relativePath == relativePath }
        override fun listByFolder(folder: String): Flow<List<ManagedFileEntity>> =
            flowOf(rows.values.filter { it.folder == folder })
        override suspend fun deleteById(id: Long) = if (rows.remove(id) != null) 1 else 0
        override suspend fun deleteByPath(relativePath: String) =
            rows.values.removeAll { it.relativePath == relativePath }.let { if (it) 1 else 0 }
        override suspend fun deleteByFolder(folder: String) =
            rows.values.removeAll { it.folder == folder }.let { if (it) 1 else 0 }
    }

    private class TrackingOwnershipStore : WebFileOwnershipStore {
        val owners = linkedMapOf<String, Uuid>()
        val released = mutableListOf<String>()
        var pruneCalls = 0

        override suspend fun ownerOf(relativePath: String): Uuid? = owners[relativePath]

        override suspend fun claim(relativePath: String, assistantId: Uuid) {
            owners[relativePath] = assistantId
        }

        override suspend fun release(relativePath: String) {
            owners.remove(relativePath)
            released += relativePath
        }

        override suspend fun snapshot(): Map<String, Uuid> = owners.toMap()

        override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) {
            owners.clear()
            owners.putAll(entries)
        }

        override suspend fun pruneMissing(filesDir: File) {
            pruneCalls += 1
            val stale = owners.keys.filter { path ->
                !runCatching { WorkspaceSafeFiles.statEntryNoFollow(filesDir, path).isRegularFile }.getOrDefault(false)
            }
            stale.forEach { owners.remove(it) }
        }
    }

    private val dao = FakeDao()
    private val ownership = TrackingOwnershipStore()
    private val scope = AppScope()
    private val filesDir by lazy { tmp.newFolder("files") }
    private val upload by lazy { File(filesDir, "upload").apply { mkdirs() } }
    private val manager by lazy {
        FilesManager(
            context = object : ContextWrapper(null) {
                override fun getFilesDir(): File = this@FilesManagerWebOwnershipTest.filesDir
            },
            repository = FilesRepository(dao),
            appScope = scope,
            webFileOwnershipStore = ownership,
        )
    }

    @After
    fun tearDown() = scope.cancel()

    private suspend fun track(
        name: String,
        createdAt: Long = 1L,
        folder: String = "upload",
    ): Long = dao.insert(
        ManagedFileEntity(
            folder = folder,
            relativePath = "$folder/$name",
            displayName = name,
            mimeType = "text/plain",
            sizeBytes = 1,
            createdAt = createdAt,
            updatedAt = createdAt,
        )
    )

    private fun owned(name: String): Uuid =
        Uuid.random().also { ownership.owners["upload/$name"] = it }

    @Test
    fun `saveUploadFromBytes generates safe leaves and delete releases ownership`() = runBlocking {
        val entity = manager.saveUploadFromBytes(
            bytes = "hello".toByteArray(),
            displayName = "report.%2e",
            mimeType = "application/octet-stream",
        )
        assertFalse('%' in entity.relativePath)
        assertNotNull(normalizeUploadPathOrNull(entity.relativePath))
        ownership.claim(entity.relativePath, Uuid.random())
        assertTrue(entity.relativePath in ownership.owners)
        val file = manager.getFile(entity)
        assertTrue(file.isFile)
        assertTrue(manager.delete(entity.id, deleteFromDisk = true))
        assertFalse(file.exists())
        assertEquals(0, dao.rows.size)
        assertFalse(entity.relativePath in ownership.owners)
        assertTrue(entity.relativePath in ownership.released)
    }

    @Test
    fun `delete removes file row and ownership entry`() = runBlocking {
        val file = File(upload, "a.txt").apply { writeText("a") }
        val id = track("a.txt")
        owned("a.txt")

        assertTrue(manager.delete(id))
        assertFalse(file.exists())
        assertTrue(dao.rows.isEmpty())
        assertFalse("upload/a.txt" in ownership.owners)
        assertTrue("upload/a.txt" in ownership.released)
    }

    @Test
    fun `index-only delete releases ownership but keeps the file`() = runBlocking {
        val file = File(upload, "a.txt").apply { writeText("a") }
        val id = track("a.txt")
        owned("a.txt")

        assertTrue(manager.delete(id, deleteFromDisk = false))
        assertTrue(file.exists())
        assertTrue(dao.rows.isEmpty())
        assertFalse("upload/a.txt" in ownership.owners)
    }

    @Test
    fun `upload writes refuse a symlinked upload directory and leave outside target untouched`() = runBlocking {
        val outside = tmp.newFolder("outside-write")
        Files.createSymbolicLink(File(filesDir, "upload").toPath(), outside.toPath())

        val bytesError = runCatching {
            manager.saveUploadFromBytes("escape".toByteArray(), "evil.txt", "text/plain")
        }.exceptionOrNull()
        val textError = runCatching {
            manager.saveUploadText("escape text")
        }.exceptionOrNull()
        val chatTextError = runCatching { manager.createChatTextFile("escape chat") }.exceptionOrNull()

        assertTrue("expected symlink refusal, got $bytesError", bytesError != null)
        assertTrue("expected symlink refusal, got $textError", textError != null)
        assertTrue("expected symlink refusal, got $chatTextError", chatTextError != null)
        assertTrue(
            "symlink write must not create files outside: ${outside.listFiles()?.toList()}",
            outside.listFiles().orEmpty().isEmpty(),
        )
        assertTrue("failed writes must not create DB rows", dao.rows.isEmpty())
    }

    @Test
    fun `refused symlinked upload root keeps file row and ownership`() = runBlocking {
        val outside = tmp.newFolder("outside-ownership")
        val kept = File(outside, "a.txt").apply { writeText("keep") }
        val id = track("a.txt")
        owned("a.txt")
        Files.createSymbolicLink(File(filesDir, "upload").toPath(), outside.toPath())

        assertFalse(manager.delete(id))
        assertEquals("keep", kept.readText())
        assertEquals(setOf(id), dao.rows.keys)
        assertTrue("upload/a.txt" in ownership.owners)
        assertFalse(manager.deleteAll())
        assertTrue("upload/a.txt" in ownership.owners)
        assertTrue("upload/a.txt" !in ownership.released)
    }

    @Test
    fun `deleteAll clears upload files rows and prunes ownership`() = runBlocking {
        File(upload, "a.txt").apply { writeText("a") }
        File(upload, "b.txt").apply { writeText("b") }
        track("a.txt")
        track("b.txt")
        owned("a.txt")
        owned("b.txt")
        ownership.owners["upload/orphan.txt"] = Uuid.random()

        assertTrue(manager.deleteAll())
        assertFalse(File(upload, "a.txt").exists())
        assertFalse(File(upload, "b.txt").exists())
        assertTrue(dao.rows.isEmpty())
        assertTrue(ownership.owners.isEmpty())
        assertTrue(ownership.pruneCalls >= 1)
    }

    @Test
    fun `deleteOlderThan releases only deleted ownership entries`() = runBlocking {
        val oldFile = File(upload, "old.txt").apply { writeText("old") }
        val newFile = File(upload, "new.txt").apply { writeText("new") }
        track("old.txt", createdAt = 10)
        val newId = track("new.txt", createdAt = 100)
        owned("old.txt")
        owned("new.txt")

        assertTrue(manager.deleteOlderThan(cutoffMillis = 50))
        assertFalse(oldFile.exists())
        assertTrue(newFile.exists())
        assertEquals(setOf(newId), dao.rows.keys)
        assertFalse("old.txt" in ownership.owners.keys.map { it.removePrefix("upload/") })
        assertTrue("upload/new.txt" in ownership.owners)
        assertTrue("upload/old.txt" in ownership.released)
        assertFalse("upload/new.txt" in ownership.released)
    }

    @Test
    fun `syncFolder prunes missing rows and stale ownership without touching live files`() = runBlocking {
        val live = File(upload, "live.txt").apply { writeText("live") }
        track("live.txt")
        track("missing.txt")
        owned("live.txt")
        ownership.owners["upload/missing.txt"] = Uuid.random()
        ownership.owners["upload/gone.txt"] = Uuid.random()

        val result = manager.syncFolder()
        assertEquals(1, result.removed)
        assertEquals(setOf("upload/live.txt"), dao.rows.values.map { it.relativePath }.toSet())
        assertEquals(setOf("upload/live.txt"), ownership.owners.keys)
        assertTrue(live.exists())
    }
}
