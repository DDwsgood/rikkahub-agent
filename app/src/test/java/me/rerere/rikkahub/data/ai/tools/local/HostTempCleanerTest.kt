package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * 宿主侧临时目录清理: 只清内容、只删普通文件, 绝不跟随符号链接 (沙箱进程可以向 `~/tmp`
 * 写入符号链接)。
 */
class HostTempCleanerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `clearContents removes children but keeps the directory`() {
        val dir = tempFolder.newFolder("tmp")
        File(dir, "a.txt").writeText("a")
        val nested = File(dir, "nested").apply { mkdirs() }
        File(nested, "b.txt").writeText("b")

        assertEquals(2, HostTempCleaner.clearContents(dir))

        assertTrue(dir.isDirectory)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `clearContents unlinks a symlink without deleting its target`() {
        val dir = tempFolder.newFolder("tmp")
        val outside = tempFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        val link = File(dir, "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        HostTempCleaner.clearContents(dir)

        assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(sentinel.exists())
        assertEquals("keep", sentinel.readText())
    }

    @Test
    fun `clearContents ignores a symlinked or missing directory`() {
        val outside = tempFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        val link = File(tempFolder.root, "tmp-link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        assertEquals(0, HostTempCleaner.clearContents(link))
        assertEquals(0, HostTempCleaner.clearContents(File(tempFolder.root, "missing")))
        assertTrue(sentinel.exists())
        assertEquals("keep", sentinel.readText())
    }

    @Test
    fun `pruneFilesOlderThan ignores symlinked root and non-directory paths`() {
        val outside = tempFolder.newFolder("outside-prune")
        val old = File(outside, "old.txt").apply {
            writeText("keep")
            setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(40))
        }
        val link = File(tempFolder.root, "prune-link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        val regularFile = tempFolder.newFile("not-a-dir")
        val now = System.currentTimeMillis()

        assertEquals(0, HostTempCleaner.pruneFilesOlderThan(link, TimeUnit.DAYS.toMillis(30), now))
        assertEquals(0, HostTempCleaner.pruneFilesOlderThan(regularFile, TimeUnit.DAYS.toMillis(30), now))
        assertEquals(0, HostTempCleaner.pruneFilesOlderThan(File(tempFolder.root, "missing-prune"), TimeUnit.DAYS.toMillis(30), now))
        assertTrue(old.exists())
        assertEquals("keep", old.readText())
    }

    @Test
    fun `pruneFilesOlderThan deletes only stale regular files`() {
        val dir = tempFolder.newFolder("task-reports")
        val now = System.currentTimeMillis()
        val old = File(dir, "old.txt").apply { writeText("old") }
        val fresh = File(dir, "fresh.txt").apply { writeText("fresh") }
        val nested = File(dir, "nested").apply { mkdirs() }
        assertTrue(old.setLastModified(now - TimeUnit.DAYS.toMillis(40)))
        assertTrue(fresh.setLastModified(now - TimeUnit.DAYS.toMillis(1)))

        val outside = tempFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply {
            writeText("keep")
            setLastModified(now - TimeUnit.DAYS.toMillis(40))
        }
        val link = File(dir, "link.txt")
        Files.createSymbolicLink(link.toPath(), sentinel.toPath())

        assertEquals(1, HostTempCleaner.pruneFilesOlderThan(dir, TimeUnit.DAYS.toMillis(30), now))

        assertFalse(old.exists())
        assertTrue(fresh.exists())
        assertTrue(nested.isDirectory)
        assertTrue(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(sentinel.exists())
    }
}
