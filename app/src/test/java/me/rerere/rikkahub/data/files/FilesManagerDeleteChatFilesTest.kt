package me.rerere.rikkahub.data.files

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.localFileUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Regression coverage for deleteChatFiles ownership: message/tool `file://` references may
 * point at user photos or workspace files, which must never be deleted just because a
 * conversation or message stopped referencing them. Only app-managed chat attachment folders
 * (upload/images) are actually unlinked.
 */
class FilesManagerDeleteChatFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `external temp file is preserved and not tracked as managed`() {
        val filesDir = tmp.newFolder("files")
        val external = tmp.newFile("external-photo.jpg").apply { writeText("user-photo") }

        val tracked = deleteChatFilePaths(filesDir, listOf(external.absolutePath))

        assertTrue("external file must survive conversation deletion", external.exists())
        assertEquals("user-photo", external.readText())
        assertTrue("external file is not under filesDir so has no DB reference", tracked.isEmpty())
    }

    @Test
    fun `workspace file is preserved while managed upload and images attachments are deleted`() {
        val filesDir = tmp.newFolder("files_owned")
        val workspaceDir = File(filesDir, "workspace").apply { mkdirs() }
        val workspaceFile = File(workspaceDir, "report.png").apply { writeText("workspace") }
        val uploadDir = File(filesDir, "upload").apply { mkdirs() }
        val uploadFile = File(uploadDir, "photo.jpg").apply { writeText("upload") }
        val imagesDir = File(filesDir, "images").apply { mkdirs() }
        val imageFile = File(imagesDir, "generated.png").apply { writeText("image") }

        val tracked = deleteChatFilePaths(
            filesDir,
            listOf(workspaceFile.absolutePath, uploadFile.absolutePath, imageFile.absolutePath),
        )

        assertTrue("workspace source must not be deleted", workspaceFile.exists())
        assertEquals("workspace", workspaceFile.readText())
        assertFalse("managed upload attachment should be deleted", uploadFile.exists())
        assertFalse("managed images attachment should be deleted", imageFile.exists())
        assertEquals(
            setOf("workspace/report.png", "upload/photo.jpg", "images/generated.png"),
            tracked,
        )
    }

    @Test
    fun `traversal outside managed folders is preserved`() {
        val filesDir = tmp.newFolder("files_traversal")
        val uploadDir = File(filesDir, "upload").apply { mkdirs() }
        val databasesDir = File(filesDir, "databases").apply { mkdirs() }
        val db = File(databasesDir, "rikka_hub.db").apply { writeText("private") }
        val escape = File(uploadDir, "../databases/rikka_hub.db").path

        val tracked = deleteChatFilePaths(filesDir, listOf(escape))

        assertTrue("path traversal must not delete outside target", db.exists())
        assertEquals("private", db.readText())
        assertEquals(setOf("databases/rikka_hub.db"), tracked)
    }

    @Test
    fun `symlink inside upload is unlinked without deleting its external target`() {
        val filesDir = tmp.newFolder("files_symlink")
        val uploadDir = File(filesDir, "upload").apply { mkdirs() }
        val external = tmp.newFile("external-target.jpg").apply { writeText("keep") }
        val link = File(uploadDir, "link.jpg")
        Files.createSymbolicLink(link.toPath(), external.toPath())

        val tracked = deleteChatFilePaths(filesDir, listOf(link.absolutePath))

        assertFalse(
            "managed-folder symlink entry itself should be unlinked",
            Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS),
        )
        assertTrue("external symlink target must survive", external.exists())
        assertEquals("keep", external.readText())
        assertEquals(setOf("upload/link.jpg"), tracked)
    }

    @Test
    fun `managed folder symlinked root refuses deletion of target contents`() {
        val filesDir = tmp.newFolder("files_root_symlink")
        val outside = tmp.newFolder("outside_chat_files")
        val sentinel = File(outside, "important.jpg").apply { writeText("keep") }
        val upload = File(filesDir, "upload")
        Files.createSymbolicLink(upload.toPath(), outside.toPath())

        val tracked = deleteChatFilePaths(
            filesDir,
            listOf(File(upload.path, "important.jpg").path),
        )

        assertTrue("symlinked upload root must not be traversed", sentinel.exists())
        assertEquals("keep", sentinel.readText())
        assertEquals("lexical managed path is still tracked for DB cleanup", setOf("upload/important.jpg"), tracked)
    }

    @Test
    fun `unrelated folder under filesDir is only reference tracked`() {
        val filesDir = tmp.newFolder("files_other")
        val skillsDir = File(filesDir, "skills").apply { mkdirs() }
        val skill = File(skillsDir, "SKILL.md").apply { writeText("skill") }

        val tracked = deleteChatFilePaths(filesDir, listOf(skill.absolutePath))

        assertTrue(skill.exists())
        assertEquals("skill", skill.readText())
        assertEquals(setOf("skills/SKILL.md"), tracked)
    }

    @Test
    fun `conversation nested tool output references preserve external and workspace files`() {
        val filesDir = tmp.newFolder("files_conversation")
        val external = tmp.newFile("sdcard-photo.jpg").apply { writeText("user-photo") }
        val workspaceDir = File(filesDir, "workspace").apply { mkdirs() }
        val workspaceFile = File(workspaceDir, "report.png").apply { writeText("workspace") }
        val uploadDir = File(filesDir, "upload").apply { mkdirs() }
        val uploadFile = File(uploadDir, "photo.jpg").apply { writeText("owned") }
        val parts = listOf(
            UIMessagePart.Image("file://${external.absolutePath}"),
            UIMessagePart.Tool(
                "tool-1",
                "show_image",
                "{}",
                output = listOf(UIMessagePart.Image("file://${workspaceFile.absolutePath}")),
            ),
            UIMessagePart.Image("file://${uploadFile.absolutePath}"),
        )

        val paths = parts.localFileUrls().map { it.removePrefix("file://") }
        val tracked = deleteChatFilePaths(filesDir, paths)

        assertTrue(external.exists())
        assertTrue(workspaceFile.exists())
        assertFalse(uploadFile.exists())
        assertEquals(setOf("workspace/report.png", "upload/photo.jpg"), tracked)
    }
}
