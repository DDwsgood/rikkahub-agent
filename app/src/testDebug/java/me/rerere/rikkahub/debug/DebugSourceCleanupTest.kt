package me.rerere.rikkahub.debug

import java.io.File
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
}
