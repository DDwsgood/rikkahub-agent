package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * 工作区临时目录布局: FD 相对的创建 (拒绝客机放置的符号链接)、`clean_tmp` 的目标范围,
 * 以及启动清理不会破坏 rootfs 重装备份或被链接出去的目录。
 */
class WorkspaceTempDirsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `ensureGuestTempDir creates guest tmp with XDG dirs`() {
        val workspaceDir = tempFolder.newFolder("ws")

        val guest = WorkspaceTempDirs.ensureGuestTempDir(workspaceDir)

        assertEquals(File(File(workspaceDir, "tmp"), "guest"), guest)
        assertTrue(guest.isDirectory)
        assertTrue(File(guest, ".cache").isDirectory)
        assertTrue(File(guest, ".runtime").isDirectory)
        // 幂等: 再次调用不抛异常
        WorkspaceTempDirs.ensureGuestTempDir(workspaceDir)
    }

    @Test
    fun `ensureGuestTempDir refuses a symlinked tmp dir`() {
        val workspaceDir = tempFolder.newFolder("ws")
        val outside = tempFolder.newFolder("outside")
        Files.createSymbolicLink(File(workspaceDir, "tmp").toPath(), outside.toPath())

        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceTempDirs.ensureGuestTempDir(workspaceDir)
        }
        assertFalse(File(outside, "guest").exists())
    }

    @Test
    fun `clearGuestTempDir empties guest tmp but keeps proot scratch files and rootfs backups`() {
        val manager = WorkspaceManager(tempFolder.newFolder("workspaces"))
        val root = "ws1"
        manager.ensureWorkspace(root)
        val workspaceDir = manager.workspaceDir(root)

        val prootScratch = File(File(workspaceDir, "tmp"), "proot-loader").apply { writeText("proot") }
        val backup = File(workspaceDir, "rootfs-old-deadbeef").apply { mkdirs() }
        val backupFile = File(backup, "bin/sh").apply { parentFile.mkdirs(); writeText("") }
        val guest = WorkspaceTempDirs.ensureGuestTempDir(workspaceDir)
        val scratch = File(guest, "scratch.txt").apply { writeText("x") }

        assertTrue(manager.clearGuestTempDir(root))

        assertFalse(scratch.exists())
        // XDG 目录被重建, 运行中的 shell 仍可使用
        assertTrue(File(guest, ".cache").isDirectory)
        assertTrue(File(guest, ".runtime").isDirectory)
        assertTrue(prootScratch.exists())
        assertTrue(backupFile.exists())
    }

    @Test
    fun `rootfs tmp path resolves to the guest tmp dir, not the rootfs tmp`() {
        val manager = WorkspaceManager(tempFolder.newFolder("workspaces"))
        val root = "ws1"
        manager.ensureWorkspace(root)
        val workspaceDir = manager.workspaceDir(root)
        val guest = WorkspaceTempDirs.ensureGuestTempDir(workspaceDir)
        File(guest, "note.txt").writeText("guest")
        File(File(workspaceDir, "linux"), "tmp").apply { mkdirs() }
        File(File(File(workspaceDir, "linux"), "tmp"), "note.txt").writeText("rootfs")

        assertEquals(5L, manager.rootfsFileSize(root, "/tmp/note.txt"))
        val out = java.io.ByteArrayOutputStream()
        manager.exportRootfsFile(root, "/tmp/note.txt", out)
        assertEquals("guest", out.toString("UTF-8"))
    }

    @Test
    fun `cleanupAllTempDirs unlinks guest planted symlinks without touching their target`() {
        val manager = WorkspaceManager(tempFolder.newFolder("workspaces"))
        val root = "ws1"
        manager.ensureWorkspace(root)
        val workspaceDir = manager.workspaceDir(root)

        val outside = tempFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        val guest = WorkspaceTempDirs.ensureGuestTempDir(workspaceDir)
        File(guest, "link").let { Files.createSymbolicLink(it.toPath(), outside.toPath()) }

        manager.cleanupAllTempDirs()

        assertTrue(sentinel.exists())
        assertEquals("keep", sentinel.readText())
        assertFalse(Files.exists(File(guest, "link").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `cleanupAllTempDirs never clears through a symlinked tmp ancestor`() {
        val manager = WorkspaceManager(tempFolder.newFolder("workspaces"))
        val root = "ws1"
        manager.ensureWorkspace(root)
        val workspaceDir = manager.workspaceDir(root)

        val outside = tempFolder.newFolder("outside")
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        File(workspaceDir, "tmp").deleteRecursively()
        Files.createSymbolicLink(File(workspaceDir, "tmp").toPath(), outside.toPath())

        manager.cleanupAllTempDirs()

        assertTrue(sentinel.exists())
        assertEquals("keep", sentinel.readText())
    }
}
