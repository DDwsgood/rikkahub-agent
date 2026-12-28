package me.rerere.rikkahub.debug

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the fail-safe source cleanup/report decisions used by DebugConfigImporter.
 * Covers empty/oversized/invalid-JSON files, deleteSource=false, injected deletion failure and
 * sourceDeleted/sourceRetained warning semantics without Android/Koin or a device.
 */
class DebugSourceCleanupTest {
    private fun newTempDir(): File =
        Files.createTempDirectory("debug-source-cleanup-test").toFile()

    private fun deleteTree(dir: File) {
        dir.deleteRecursively()
    }

    private fun cleanupAfterFailure(
        fileName: String,
        content: ByteArray,
        deleteSource: Boolean = true,
        deleteFile: (File) -> Boolean = { it.delete() },
    ): Triple<File, DebugSourceCleanup, Boolean> {
        val dir = newTempDir()
        val file = File(dir, fileName)
        file.writeBytes(content)
        val cleanup = DebugSourceCleanup(deleteSource = deleteSource, deleteFile = deleteFile)
        cleanup.track(file)
        val deleted = cleanup.finalize()
        return Triple(file, cleanup, deleted)
    }

    @Test
    fun `empty file is deleted on failure cleanup`() {
        val (file, cleanup, deleted) = cleanupAfterFailure("empty.json", ByteArray(0))
        try {
            assertTrue(deleted)
            assertFalse(file.exists())
            assertTrue(cleanup.sourceDeleted)
            assertFalse(cleanup.sourceRetained())
            assertTrue(cleanup.sourceWarnings().isEmpty())
        } finally {
            deleteTree(file.parentFile!!)
        }
    }

    @Test
    fun `oversized file is deleted on failure cleanup`() {
        val oversized = ByteArray((512 * 1024) + 1) { 'a'.code.toByte() }
        val (file, cleanup, deleted) = cleanupAfterFailure("oversized.json", oversized)
        try {
            assertTrue(deleted)
            assertFalse(file.exists())
            assertTrue(cleanup.sourceDeleted)
            assertFalse(cleanup.sourceRetained())
            assertTrue(cleanup.sourceWarnings().isEmpty())
        } finally {
            deleteTree(file.parentFile!!)
        }
    }

    @Test
    fun `invalid json file is deleted on failure cleanup`() {
        val (file, cleanup, deleted) = cleanupAfterFailure(
            "invalid.json",
            "{not-valid-json".toByteArray(),
        )
        try {
            assertTrue(deleted)
            assertFalse(file.exists())
            assertTrue(cleanup.sourceDeleted)
            assertFalse(cleanup.sourceRetained())
            assertTrue(cleanup.sourceWarnings().isEmpty())
        } finally {
            deleteTree(file.parentFile!!)
        }
    }

    @Test
    fun `deleteSource false keeps source and reports retained`() {
        val (file, cleanup, deleted) = cleanupAfterFailure(
            "keep.json",
            "{}".toByteArray(),
            deleteSource = false,
        )
        try {
            assertFalse(deleted)
            assertTrue(file.exists())
            assertFalse(cleanup.sourceDeleted)
            assertTrue(cleanup.sourceRetained())
            assertTrue(cleanup.sourceWarnings().isEmpty())
        } finally {
            deleteTree(file.parentFile!!)
        }
    }

    @Test
    fun `delete failure keeps source reports retained and warning`() {
        val (file, cleanup, deleted) = cleanupAfterFailure(
            "fail-delete.json",
            "{}".toByteArray(),
            deleteFile = { false },
        )
        try {
            assertFalse(deleted)
            assertTrue(file.exists())
            assertFalse(cleanup.sourceDeleted)
            assertTrue(cleanup.sourceRetained())
            assertEquals(listOf("source_delete_failed"), cleanup.sourceWarnings())
            assertFalse(cleanup.sourceDeleted && cleanup.sourceRetained())
            assertTrue(cleanup.sourceDeleted || cleanup.sourceRetained())
        } finally {
            deleteTree(file.parentFile!!)
        }
    }

    @Test
    fun `untracked source reports neither deleted nor retained without warning`() {
        val cleanup = DebugSourceCleanup(deleteSource = true)
        assertFalse(cleanup.finalize())
        assertFalse(cleanup.sourceDeleted)
        assertFalse(cleanup.sourceRetained())
        assertTrue(cleanup.sourceWarnings().isEmpty())
    }

    @Test
    fun `deleted source does not also report retained`() {
        val dir = newTempDir()
        val file = File(dir, "ok.json").apply { writeText("{}") }
        try {
            val cleanup = DebugSourceCleanup(deleteSource = true)
            cleanup.track(file)
            assertTrue(cleanup.finalize())
            assertTrue(cleanup.sourceDeleted)
            assertFalse(cleanup.sourceRetained())
            assertFalse(cleanup.sourceDeleted && cleanup.sourceRetained())
        } finally {
            deleteTree(dir)
        }
    }

    private fun fakeContext(root: File): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getExternalFilesDir(type: String?): File =
            File(root, "external").apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
    }

    private fun errorCode(block: () -> Any?): String {
        val error = runCatching(block).exceptionOrNull()
        assertTrue("expected DebugBridgeException, got $error", error is DebugBridgeException)
        return (error as DebugBridgeException).code
    }

    @Test
    fun `loadConfigSource resolves allowed roots and rejects traversal not found and symlink escapes without deleting`() {
        val root = newTempDir()
        val context = fakeContext(root)
        val external = context.getExternalFilesDir(null)!!
        try {
            val allowed = File(external, "allowed.json").apply { writeText("{\"providers\":[]}") }
            val relative = File(external, "relative.json").apply { writeText("{\"providers\":[]}") }
            val outside = File(root, "outside.json").apply { writeText("{\"providers\":[]}") }

            val keepCleanup = DebugSourceCleanup(deleteSource = false)
            val loaded = DebugConfigImporter.loadConfigSource(context, allowed.path, keepCleanup)
            assertEquals(allowed.canonicalPath, loaded.file.canonicalPath)
            assertTrue(loaded.root.containsKey("providers"))
            assertTrue("deleteSource=false must retain source", allowed.exists())
            assertFalse(keepCleanup.sourceDeleted)
            assertTrue(keepCleanup.sourceRetained())

            val loadedRelative = DebugConfigImporter.loadConfigSource(
                context,
                "relative.json",
                DebugSourceCleanup(deleteSource = false),
            )
            assertEquals(relative.canonicalPath, loadedRelative.file.canonicalPath)

            val allowedDelete = DebugSourceCleanup(deleteSource = true)
            val allowedFile = File(external, "allowed-delete.json").apply { writeText("{\"providers\":[]}") }
            DebugConfigImporter.loadConfigSource(context, allowedFile.path, allowedDelete)
            assertFalse("allowed source is deleted after tracking/handling", allowedFile.exists())
            assertTrue(allowedDelete.sourceDeleted)
            assertFalse(allowedDelete.sourceRetained())

            val traversalCleanup = DebugSourceCleanup(deleteSource = true)
            assertEquals(
                "config_path_not_allowed",
                errorCode {
                    DebugConfigImporter.loadConfigSource(context, "../outside.json", traversalCleanup)
                },
            )
            assertTrue("rejected traversal source must remain", outside.exists())
            assertFalse(traversalCleanup.sourceDeleted)
            assertFalse(traversalCleanup.sourceRetained())

            val missingCleanup = DebugSourceCleanup(deleteSource = true)
            assertEquals(
                "config_file_not_found",
                errorCode {
                    DebugConfigImporter.loadConfigSource(context, "missing.json", missingCleanup)
                },
            )
            assertFalse(missingCleanup.sourceDeleted)
            assertFalse(File(external, "missing.json").exists())

            val link = File(external, "link.json")
            try {
                Files.createSymbolicLink(link.toPath(), outside.toPath())
            } catch (_: Exception) {
                // Filesystem without symlink support: other path checks still covered.
            }
            if (Files.isSymbolicLink(link.toPath())) {
                val linkCleanup = DebugSourceCleanup(deleteSource = true)
                assertEquals(
                    "config_path_not_allowed",
                    errorCode {
                        DebugConfigImporter.loadConfigSource(context, "link.json", linkCleanup)
                    },
                )
                assertTrue("symlink target must remain", outside.exists())
                assertFalse(linkCleanup.sourceDeleted)
                assertFalse(linkCleanup.sourceRetained())
            }
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `loadConfigSource deletes tracked source on empty oversized read and JSON failures`() {
        val root = newTempDir()
        val context = fakeContext(root)
        val external = context.getExternalFilesDir(null)!!
        try {
            fun assertFailureDeletes(
                name: String,
                content: ByteArray,
                expectedCode: String,
                read: ((File, Int) -> ByteArray)? = null,
            ) {
                val file = File(external, name).apply { writeBytes(content) }
                val cleanup = DebugSourceCleanup(deleteSource = true)
                val block = {
                    if (read == null) {
                        DebugConfigImporter.loadConfigSource(context, file.path, cleanup)
                    } else {
                        DebugConfigImporter.loadConfigSource(
                            context,
                            file.path,
                            cleanup,
                            read = read,
                        )
                    }
                }
                assertEquals(expectedCode, errorCode(block))
                assertFalse("$name must be deleted after failure", file.exists())
                assertTrue(cleanup.sourceDeleted)
                assertFalse(cleanup.sourceRetained())
                assertTrue(cleanup.sourceWarnings().isEmpty())
            }

            assertFailureDeletes("empty.json", ByteArray(0), "config_file_empty")
            assertFailureDeletes(
                "oversized.json",
                ByteArray((512 * 1024) + 1) { 'a'.code.toByte() },
                "config_file_too_large",
            )
            assertFailureDeletes(
                "read-failure.json",
                "{\"providers\":[]}".toByteArray(),
                "config_read_failed",
                read = { _, _ -> throw IOException("read failed") },
            )
            assertFailureDeletes("invalid.json", "{not-json".toByteArray(), "invalid_config_json")
            assertFailureDeletes("non-object.json", "[]".toByteArray(), "invalid_config")
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun `deleteWithRetry retries twice for false and thrown delete failures`() {
        val dir = newTempDir()
        val file = File(dir, "source.json").apply { writeText("{}") }
        try {
            var falseAttempts = 0
            val alwaysFalse = DebugSourceCleanup(
                deleteSource = true,
                attempts = 2,
                deleteFile = { falseAttempts++; false },
            )
            alwaysFalse.track(file)
            assertFalse(alwaysFalse.finalize())
            assertEquals(2, falseAttempts)
            assertEquals(listOf("source_delete_failed"), alwaysFalse.sourceWarnings())
            assertTrue(alwaysFalse.sourceRetained())
            assertTrue(file.exists())

            var throwAttempts = 0
            val alwaysThrows = DebugSourceCleanup(
                deleteSource = true,
                attempts = 2,
                deleteFile = { throwAttempts++; throw IOException("delete failed") },
            )
            alwaysThrows.track(file)
            assertFalse(alwaysThrows.finalize())
            assertEquals(2, throwAttempts)
            assertEquals(listOf("source_delete_failed"), alwaysThrows.sourceWarnings())
            assertTrue(file.exists())

            var mixedAttempts = 0
            val mixed = DebugSourceCleanup(
                deleteSource = true,
                attempts = 2,
                deleteFile = { target ->
                    mixedAttempts++
                    if (mixedAttempts == 1) false else target.delete()
                },
            )
            mixed.track(file)
            assertTrue(mixed.finalize())
            assertEquals(2, mixedAttempts)
            assertTrue(mixed.sourceDeleted)
            assertFalse(file.exists())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun `finalizePending cleans up cancellation path and respects deleteSource false`() {
        val dir = newTempDir()
        try {
            val file = File(dir, "cancel.json").apply { writeText("{}") }
            val cleanup = DebugSourceCleanup(deleteSource = true)
            cleanup.track(file)
            assertFalse(cleanup.deleteAttempted)
            cleanup.finalizePending()
            assertTrue(cleanup.sourceDeleted)
            assertTrue(cleanup.deleteAttempted)
            assertFalse(file.exists())
            assertFalse(cleanup.sourceRetained())
            assertTrue(cleanup.finalize())

            val keep = File(dir, "keep.json").apply { writeText("{}") }
            val keepCleanup = DebugSourceCleanup(deleteSource = false)
            keepCleanup.track(keep)
            keepCleanup.finalizePending()
            assertTrue(keep.exists())
            assertTrue(keepCleanup.sourceRetained())
            assertTrue(keepCleanup.sourceWarnings().isEmpty())

            val failingFile = File(dir, "pending-fail.json").apply { writeText("{}") }
            var attempts = 0
            val failing = DebugSourceCleanup(
                deleteSource = true,
                attempts = 2,
                deleteFile = { attempts++; throw IOException("no") },
            )
            failing.track(failingFile)
            failing.finalizePending()
            assertEquals(2, attempts)
            assertFalse(failing.sourceDeleted)
            assertTrue(failing.sourceRetained())
            assertEquals(listOf("source_delete_failed"), failing.sourceWarnings())
            assertTrue(failingFile.exists())
        } finally {
            deleteTree(dir)
        }
    }
}
