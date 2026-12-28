package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.telegram.telegramOutboundMediaRoots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * P2-6 empty-final-reply image rescue must use the same canonical outbound media allowlist as
 * telegram_send_photo/document: allowed app roots work, external /sdcard-like paths, traversal,
 * directories, and symlink escapes are rejected before sendPhoto.
 */
class TelegramRescueImageGuardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun rootsFor(filesDir: File, cacheDir: File): List<File> =
        telegramOutboundMediaRoots(filesDir, cacheDir)

    private fun toolPart(
        toolName: String,
        output: String,
        imageUrl: String? = null,
    ): UIMessagePart.Tool = UIMessagePart.Tool(
        toolCallId = "call-1",
        toolName = toolName,
        input = "{}",
        output = buildList<UIMessagePart> {
            if (imageUrl != null) add(UIMessagePart.Image(url = imageUrl))
            add(UIMessagePart.Text(output))
        },
    )

    @Test
    fun `allowed cache image is rescued and sent`() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val cacheFile = File(cacheDir, "photos/shot.png").apply {
            parentFile?.mkdirs()
            writeText("png-bytes")
        }
        val sent = mutableListOf<Pair<File, String>>()
        val tools = listOf(
            toolPart("show_image", """{"success":true,"path":"${cacheFile.absolutePath}"}"""),
        )

        val rescued = rescueTelegramImageFromTools(
            tools = tools,
            allowedRoots = rootsFor(filesDir, cacheDir),
            authorize = { true },
            sendPhoto = { file, caption -> sent += file to caption },
        )

        assertTrue(rescued)
        assertEquals(listOf(cacheFile.canonicalFile), sent.map { it.first.canonicalFile })
        assertTrue(sent.single().second.contains("rescued"))
    }

    @Test
    fun `outside root image and empty final reply do not call sendPhoto`() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val outside = tempFolder.newFile("sdcard-secret.png").apply { writeText("secret") }
        val sent = mutableListOf<File>()
        val tools = listOf(
            toolPart(
                toolName = "show_image",
                output = """{"success":true,"path":"${outside.absolutePath}"}""",
                imageUrl = "file://${outside.absolutePath}",
            ),
        )

        val rescued = rescueTelegramImageFromTools(
            tools = tools,
            allowedRoots = rootsFor(filesDir, cacheDir),
            authorize = { true },
            sendPhoto = { file, _ -> sent += file },
        )

        assertFalse(rescued)
        assertTrue("outside-root image must never be sent", sent.isEmpty())
    }

    @Test
    fun `traversal directory and symlink escapes are rejected`() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val allowedRoots = rootsFor(filesDir, cacheDir)
        val artifactsDir = File(filesDir, "task_artifacts").apply { mkdirs() }
        val outside = File(filesDir, "secret.png").apply { writeText("secret") }
        val traversal = File(artifactsDir, "../secret.png").absolutePath
        val sent = mutableListOf<File>()

        val traversalTools = listOf(
            toolPart("show_image", """{"success":true,"path":"$traversal"}"""),
        )
        assertFalse(
            rescueTelegramImageFromTools(
                tools = traversalTools,
                allowedRoots = allowedRoots,
                authorize = { true },
                sendPhoto = { file, _ -> sent += file },
            )
        )
        assertTrue(sent.isEmpty())

        val directoryTools = listOf(
            toolPart("show_image", """{"success":true,"path":"${artifactsDir.absolutePath}"}"""),
        )
        assertFalse(
            rescueTelegramImageFromTools(
                tools = directoryTools,
                allowedRoots = allowedRoots,
                authorize = { true },
                sendPhoto = { file, _ -> sent += file },
            )
        )
        assertTrue(sent.isEmpty())

        val symlink = File(artifactsDir, "escape.png")
        val symlinkCreated = runCatching { Files.createSymbolicLink(symlink.toPath(), outside.toPath()) }.isSuccess
        if (symlinkCreated) {
            val linkTools = listOf(
                toolPart("show_image", """{"success":true,"path":"${symlink.absolutePath}"}"""),
            )
            assertFalse(
                "symlink escaping an allowed root must be rejected",
                rescueTelegramImageFromTools(
                    tools = linkTools,
                    allowedRoots = allowedRoots,
                    authorize = { true },
                    sendPhoto = { file, _ -> sent += file },
                ),
            )
            assertTrue(sent.isEmpty())
        }
    }

    @Test
    fun `take_photo falls back from external gallery path to safe cache image part`() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val outsideGallery = tempFolder.newFile("gallery-photo.jpg").apply { writeText("external") }
        val cachePhoto = File(cacheDir, "photos/photo.jpg").apply {
            parentFile?.mkdirs()
            writeText("cache-photo")
        }
        val sent = mutableListOf<File>()
        val tools = listOf(
            toolPart(
                toolName = "take_photo",
                output = """{"success":true,"gallery_path":"${outsideGallery.absolutePath}"}""",
                imageUrl = "file://${cachePhoto.absolutePath}",
            ),
        )

        val rescued = rescueTelegramImageFromTools(
            tools = tools,
            allowedRoots = rootsFor(filesDir, cacheDir),
            authorize = { true },
            sendPhoto = { file, _ -> sent += file },
        )

        assertTrue(rescued)
        assertEquals(listOf(cachePhoto.canonicalFile), sent.map { it.canonicalFile })
    }

    @Test
    fun `non-primitive JSON fields do not throw and non-image files are rejected`() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val imageFile = File(cacheDir, "photos/shot.png").apply {
            parentFile?.mkdirs()
            writeText("png")
        }
        val textFile = File(cacheDir, "notes.txt").apply { writeText("not an image") }
        val sent = mutableListOf<File>()
        val roots = rootsFor(filesDir, cacheDir)

        val objects = listOf(
            toolPart(
                "show_image",
                """{"success":{"value":true},"path":"${imageFile.absolutePath}"}""",
            ),
            toolPart(
                "take_photo",
                """{"success":true,"path":{"x":1},"gallery_path":["x"]}""",
            ),
            toolPart(
                "show_image",
                """{"success":true,"path":["${imageFile.absolutePath}"]}""",
            ),
            toolPart(
                "show_image",
                """{"success":true,"path":"${textFile.absolutePath}"}""",
            ),
        )
        for (tool in objects) {
            val rescued = runCatching {
                rescueTelegramImageFromTools(
                    tools = listOf(tool),
                    allowedRoots = roots,
                    authorize = { true },
                    sendPhoto = { file, _ -> sent += file },
                )
            }.getOrThrow()
            assertFalse("must not rescue $tool", rescued)
        }
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `unsuccessful tool output and missing tools are not rescued`() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val cacheFile = File(cacheDir, "shot.png").apply { writeText("png") }
        val sent = mutableListOf<File>()

        val failure = rescueTelegramImageFromTools(
            tools = listOf(toolPart("show_image", """{"success":false,"path":"${cacheFile.absolutePath}"}""")),
            allowedRoots = rootsFor(filesDir, cacheDir),
            authorize = { true },
            sendPhoto = { file, _ -> sent += file },
        )
        assertFalse(failure)
        assertTrue(sent.isEmpty())

        val empty = rescueTelegramImageFromTools(
            tools = emptyList(),
            allowedRoots = rootsFor(filesDir, cacheDir),
            authorize = { true },
            sendPhoto = { file, _ -> sent += file },
        )
        assertFalse(empty)
        assertTrue(sent.isEmpty())
    }
}
