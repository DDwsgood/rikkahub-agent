package me.rerere.rikkahub.data.files

import me.rerere.rikkahub.cleanupTempFilesDir
import me.rerere.rikkahub.cleanupToolOutputsDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

/**
 * Regression coverage for P1-3: /tool_outputs and /upload are writable proot bind mounts, so
 * host startup/settings cleanup must unlink directory symlinks instead of recursing into their
 * targets (which could delete app-private databases/settings).
 */
class NoFollowCleanupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun outsideDatabase(filesDir: File): Pair<File, File> {
        val databases = File(filesDir, "databases").apply { mkdirs() }
        val sentinel = File(databases, "rikkahub.db").apply { writeText("private-data") }
        return databases to sentinel
    }

    @Test
    fun `cleanupToolOutputsDir unlinks symlink to external directory and keeps target files`() {
        val filesDir = tempFolder.newFolder("files")
        val toolOutputs = File(filesDir, "tool_outputs").apply { mkdirs() }
        File(toolOutputs, "normal.txt").writeText("stale output")
        val (databases, sentinel) = outsideDatabase(filesDir)
        val link = File(toolOutputs, "x")
        Files.createSymbolicLink(link.toPath(), Paths.get("../databases"))

        assertTrue(cleanupToolOutputsDir(filesDir))

        assertTrue("the bind mount source must remain", toolOutputs.isDirectory)
        assertEquals(emptyList<File>(), toolOutputs.listFiles()!!.toList())
        assertFalse(
            "link entry must be unlinked",
            Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS),
        )
        assertTrue("outside databases directory must remain", databases.isDirectory)
        assertEquals("private-data", sentinel.readText())
    }

    @Test
    fun `cleanupToolOutputsDir unlinks symlinked root without touching its target`() {
        val filesDir = tempFolder.newFolder("files_root_link")
        val outside = tempFolder.newFolder("outside_root_link")
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        val toolOutputs = File(filesDir, "tool_outputs")
        Files.createSymbolicLink(toolOutputs.toPath(), outside.toPath())

        assertTrue(cleanupToolOutputsDir(filesDir))

        assertTrue(
            "the link must be replaced by a real directory",
            Files.isDirectory(toolOutputs.toPath(), LinkOption.NOFOLLOW_LINKS),
        )
        assertEquals("keep", sentinel.readText())
    }

    @Test
    fun `cleanupToolOutputsDir keeps the mounted directory and creates a missing one`() {
        val filesDir = tempFolder.newFolder("files_mount")
        val toolOutputs = File(filesDir, "tool_outputs")
        assertTrue("cleanup may run before the workspace is initialised", cleanupToolOutputsDir(filesDir))
        assertTrue(toolOutputs.isDirectory)

        File(toolOutputs, "old.txt").writeText("old")
        val mounted = Files.readAttributes(toolOutputs.toPath(), "unix:ino")
        assertTrue(cleanupToolOutputsDir(filesDir))
        assertEquals(
            "an open terminal stays bound to this inode",
            mounted, Files.readAttributes(toolOutputs.toPath(), "unix:ino"),
        )
    }

    @Test
    fun `cleanupTempFilesDir unlinks symlink to external directory and keeps target files`() {
        val cacheDir = tempFolder.newFolder("cache")
        val tempDir = File(cacheDir, "temp").apply { mkdirs() }
        File(tempDir, "stale.tmp").writeText("temp")
        val outside = File(cacheDir, "outside").apply { mkdirs() }
        val sentinel = File(outside, "secret.txt").apply { writeText("secret") }
        val link = File(tempDir, "escape")
        Files.createSymbolicLink(link.toPath(), Paths.get("../outside"))

        assertTrue(cleanupTempFilesDir(tempDir))

        assertFalse("temp root should be removed", tempDir.exists())
        assertFalse(
            "link entry must be unlinked",
            Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS),
        )
        assertTrue("outside directory must remain", outside.isDirectory)
        assertEquals("secret", sentinel.readText())
    }

    @Test
    fun `deleteHostEntriesNoFollow removes upload entries but preserves symlink target`() {
        val filesDir = tempFolder.newFolder("files_upload")
        val upload = File(filesDir, "upload").apply { mkdirs() }
        val (databases, sentinel) = outsideDatabase(filesDir)
        val link = File(upload, "escape")
        Files.createSymbolicLink(link.toPath(), Paths.get("../databases"))
        val file = File(upload, "note.txt").apply { writeText("note") }
        val nested = File(upload, "dir").apply { mkdirs() }
        File(nested, "nested.txt").writeText("nested")

        assertTrue(deleteHostEntriesNoFollow(listOf(link, file, nested)))

        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse(file.exists())
        assertFalse(nested.exists())
        assertTrue("upload folder itself is retained by deleteAll semantics", upload.isDirectory)
        assertTrue(databases.isDirectory)
        assertEquals("private-data", sentinel.readText())
    }

    @Test
    fun `deleteHostEntryNoFollow treats missing entry as deleted`() {
        val missing = File(tempFolder.root, "missing")
        assertTrue(deleteHostEntryNoFollow(missing))
    }

    @Test
    fun `managed upload folder cleanup refuses symlinked root and preserves target`() {
        val filesDir = tempFolder.newFolder("files_managed_root")
        val outside = tempFolder.newFolder("outside_upload")
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        val upload = File(filesDir, "upload")
        Files.createSymbolicLink(upload.toPath(), outside.toPath())

        assertFalse(deleteManagedFolderContentsNoFollow(upload))
        assertFalse(deleteManagedFileNoFollow(upload, File(upload, "keep.txt")))

        assertEquals("keep", sentinel.readText())
        assertTrue(Files.exists(upload.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `managed upload entry cleanup unlinks symlink without deleting target file`() {
        val filesDir = tempFolder.newFolder("files_managed_entry")
        val upload = File(filesDir, "upload").apply { mkdirs() }
        val (databases, sentinel) = outsideDatabase(filesDir)
        val link = File(upload, "escape")
        Files.createSymbolicLink(link.toPath(), Paths.get("../databases"))

        assertTrue(deleteManagedFileNoFollow(upload, link))
        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(databases.isDirectory)
        assertEquals("private-data", sentinel.readText())
    }

    @Test
    fun `managed folder cleanup clears real contents while retaining the folder`() {
        val filesDir = tempFolder.newFolder("files_managed_clear")
        val upload = File(filesDir, "upload").apply { mkdirs() }
        val file = File(upload, "note.txt").apply { writeText("note") }
        val nested = File(upload, "dir").apply { mkdirs() }
        File(nested, "nested.txt").writeText("nested")

        assertTrue(deleteManagedFolderContentsNoFollow(upload))

        assertTrue("upload folder itself is retained by deleteAll semantics", upload.isDirectory)
        assertFalse(file.exists())
        assertFalse(nested.exists())
        assertTrue(upload.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `managed file cleanup refuses symlinked ancestor inside folder`() {
        val filesDir = tempFolder.newFolder("files_managed_ancestor")
        val upload = File(filesDir, "upload").apply { mkdirs() }
        val outside = tempFolder.newFolder("outside_ancestor")
        val sentinel = File(outside, "victim.txt").apply { writeText("keep") }
        Files.createSymbolicLink(File(upload, "linked-dir").toPath(), outside.toPath())

        val victim = File(File(upload, "linked-dir"), "victim.txt")
        assertFalse(deleteManagedFileNoFollow(upload, victim))
        assertEquals("keep", sentinel.readText())
        assertTrue(Files.exists(File(upload, "linked-dir").toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `managed file cleanup treats missing file as removed but refuses outside paths`() {
        val filesDir = tempFolder.newFolder("files_managed_missing")
        val upload = File(filesDir, "upload").apply { mkdirs() }
        assertTrue(deleteManagedFileNoFollow(upload, File(upload, "missing.txt")))

        val outside = tempFolder.newFile("outside-managed.txt").apply { writeText("outside") }
        assertFalse(deleteManagedFileNoFollow(upload, outside))
        assertTrue(outside.exists())
        assertEquals("outside", outside.readText())
    }
}
