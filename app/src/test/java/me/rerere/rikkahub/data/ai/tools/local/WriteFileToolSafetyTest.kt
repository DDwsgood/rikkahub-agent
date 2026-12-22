package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class WriteFileToolSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `fallback replace restores original when placing new file fails`() {
        val target = tmp.newFile("target.txt").apply { writeText("original") }
        val temp = tmp.newFile("target.txt.rkwr-test").apply { writeText("new") }
        val backup = File(tmp.root, "target.txt.rkbak-test")

        val outcome = replaceFileWithBackup(
            tmp = temp,
            target = target,
            directReplace = { _, _ -> false },
            moveNoReplace = { src: Path, dst: Path ->
                when {
                    src == temp.toPath() && dst == target.toPath() -> false
                    else -> {
                        Files.move(src, dst)
                        true
                    }
                }
            },
            backupPathProvider = { backup },
        )

        assertFalse(outcome.success)
        assertTrue("original content must be restored in place", target.exists())
        assertEquals("original", target.readText())
        assertFalse("temp file must be cleaned up", temp.exists())
        assertFalse("backup must be consumed by restore", backup.exists())
    }

    @Test
    fun `fallback replace succeeds after backup when direct replace unsupported`() {
        val target = tmp.newFile("fallback-ok.txt").apply { writeText("old") }
        val temp = tmp.newFile("fallback-ok.txt.rkwr-test").apply { writeText("new") }
        val backup = File(tmp.root, "fallback-ok.txt.rkbak-test")
        var backupSeen = false

        val outcome = replaceFileWithBackup(
            tmp = temp,
            target = target,
            directReplace = { _, _ -> false },
            moveNoReplace = { src: Path, dst: Path ->
                if (dst == backup.toPath()) backupSeen = true
                Files.move(src, dst)
                true
            },
            backupPathProvider = { backup },
        )

        assertTrue(outcome.success)
        assertTrue(backupSeen)
        assertEquals("new", target.readText())
        assertFalse(temp.exists())
        assertFalse("backup must be removed after successful placement", backup.exists())
    }

    @Test
    fun `failed backup step leaves original untouched and cleans temp`() {
        val target = tmp.newFile("no-backup.txt").apply { writeText("original") }
        val temp = tmp.newFile("no-backup.txt.rkwr-test").apply { writeText("new") }
        val backup = File(tmp.root, "no-backup.txt.rkbak-test")

        val outcome = replaceFileWithBackup(
            tmp = temp,
            target = target,
            directReplace = { _, _ -> false },
            moveNoReplace = { _, _ -> false },
            backupPathProvider = { backup },
        )

        assertFalse(outcome.success)
        assertTrue(target.exists())
        assertEquals("original", target.readText())
        assertFalse(temp.exists())
        assertFalse(backup.exists())
    }

    @Test
    fun `restore failure preserves original backup instead of losing data`() {
        val target = tmp.newFile("restore-fail.txt").apply { writeText("original") }
        val temp = tmp.newFile("restore-fail.txt.rkwr-test").apply { writeText("new") }
        val backup = File(tmp.root, "restore-fail.txt.rkbak-test")

        val outcome = replaceFileWithBackup(
            tmp = temp,
            target = target,
            directReplace = { _, _ -> false },
            moveNoReplace = { src: Path, dst: Path ->
                when {
                    src == target.toPath() && dst == backup.toPath() -> {
                        Files.move(src, dst)
                        true
                    }
                    else -> false // placing temp and restoring backup both fail
                }
            },
            backupPathProvider = { backup },
        )

        assertFalse(outcome.success)
        assertTrue("original must remain stored in backup", backup.exists())
        assertEquals("original", backup.readText())
        assertTrue(outcome.detail.orEmpty().contains(backup.path))
        assertFalse("temp file must be cleaned up", temp.exists())
        assertFalse(target.exists())
    }

    @Test
    fun `direct replace success never touches backup fallback`() {
        val target = tmp.newFile("direct.txt").apply { writeText("old") }
        val temp = tmp.newFile("direct.txt.rkwr-test").apply { writeText("new") }
        var fallbackCalled = false

        val outcome = replaceFileWithBackup(
            tmp = temp,
            target = target,
            directReplace = { src: Path, dst: Path ->
                Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                true
            },
            moveNoReplace = { _, _ ->
                fallbackCalled = true
                false
            },
        )

        assertTrue(outcome.success)
        assertFalse("fallback must not run when direct replace succeeds", fallbackCalled)
        assertEquals("new", target.readText())
        assertFalse(temp.exists())
    }

    @Test
    fun `tool overwrite succeeds without leftover temp or backup files`() {
        val target = tmp.newFile("tool-overwrite.txt").apply { writeText("original") }
        val result = invokeWriteTool(
            """{"path":"${target.absolutePath}","content":"updated","overwrite":true}""",
        )
        assertEquals("true", result["success"])
        assertEquals("updated", target.readText())
        assertFalse(tmp.root.listFiles().orEmpty().any { it.name.contains(".rkwr-") || it.name.contains(".rkbak-") })
    }

    private fun invokeWriteTool(argsJson: String): Map<String, String> {
        val parts = runBlocking {
            writeTextFileTool(NULL_CONTEXT).execute(Json.parseToJsonElement(argsJson))
        }
        val text = (parts.single() as UIMessagePart.Text).text
        return (Json.parseToJsonElement(text) as JsonObject)
            .mapValues { it.value.jsonPrimitive.content }
    }
}
