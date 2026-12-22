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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FilesManagerDeleteTest {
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
        override suspend fun deleteByFolder(folder: String) = rows.size.also { rows.clear() }
    }

    private val dao = FakeDao()
    private val scope = AppScope()
    private val filesDir by lazy { tmp.newFolder("files") }
    private val upload by lazy { File(filesDir, "upload").apply { mkdirs() } }
    private val manager by lazy {
        FilesManager(
            object : ContextWrapper(null) { override fun getFilesDir(): File = this@FilesManagerDeleteTest.filesDir },
            FilesRepository(dao),
            scope,
        )
    }

    @After
    fun tearDown() = scope.cancel()

    private suspend fun track(name: String): Long = dao.insert(
        ManagedFileEntity(
            folder = "upload", relativePath = "upload/$name", displayName = name,
            mimeType = "text/plain", sizeBytes = 1, createdAt = 1, updatedAt = 1,
        )
    )

    @Test
    fun `deleted and already missing files drop their row`() = runBlocking {
        val file = File(upload, "a.txt").apply { writeText("a") }
        assertTrue(manager.delete(track("a.txt")))
        assertFalse(file.exists())
        assertTrue(manager.delete(track("missing.txt")))
        assertEquals(0, dao.rows.size)
    }

    @Test
    fun `a file that could not be deleted keeps its row and is not listed twice`() = runBlocking {
        val file = File(upload, "a.txt").apply { writeText("a") }
        val id = track("a.txt")
        assertTrue(upload.setWritable(false))
        try {
            assumeFalse("running with rights that ignore permissions", Files.isWritable(upload.toPath()))
            assertFalse(manager.delete(id))
        } finally {
            upload.setWritable(true)
        }
        assertTrue(file.exists())
        assertEquals(setOf(id), dao.rows.keys)
        assertEquals(0, manager.syncFolder().inserted)
        assertEquals(setOf(id), dao.rows.keys)
    }

    @Test
    fun `a refused path keeps its row and its target`() = runBlocking {
        val outside = tmp.newFolder("outside")
        val kept = File(outside, "a.txt").apply { writeText("keep") }
        Files.createSymbolicLink(File(filesDir, "upload").toPath(), outside.toPath())
        val id = track("a.txt")
        assertFalse(manager.delete(id))
        assertEquals("keep", kept.readText())
        assertEquals(setOf(id), dao.rows.keys)
    }

    @Test
    fun `index-only deletion leaves the file`() = runBlocking {
        val file = File(upload, "a.txt").apply { writeText("a") }
        assertTrue(manager.delete(track("a.txt"), deleteFromDisk = false))
        assertTrue(file.exists())
        assertEquals(0, dao.rows.size)
    }
}
