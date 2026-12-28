package me.rerere.rikkahub.data.ai.tools.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.data.telegram.TelegramHttpClients
import me.rerere.rikkahub.data.telegram.isTelegramOutboundChatAllowed
import me.rerere.rikkahub.data.telegram.telegramOutboundMediaRoots
import me.rerere.rikkahub.service.resolveLocalArtifactFile
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/**
 * P1-11 outbound boundary tests:
 *  - Telegram send tools reject destinations outside whitelist/default chat
 *  - send_photo/send_document only read files inside controlled artifact/workspace/upload/cache
 *    roots (canonical path resolution rejects traversal and symlink escapes)
 *  - existing 10 MB / 50 MB preflight envelopes are preserved for allowed destinations/paths
 */
class TelegramOutboundGuardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val token = "123456789:TEST_TOKEN_SECRET_abcdef"

    private fun withPrefs(block: suspend (TelegramBotPreferences) -> Unit) = runBlocking {
        val prefsDir = tempFolder.newFolder("prefs")
        val store = PreferenceDataStoreFactory.create(
            produceFile = { File(prefsDir, "telegram_outbound_test.preferences_pb") },
        )
        block(TelegramBotPreferences(store))
    }

    private fun dummyClient(): TelegramBotClient = TelegramBotClient(
        tokenProvider = { token },
        proxyConfigProvider = { TelegramBotConfig() },
        clientFactory = { _ ->
            TelegramHttpClients(
                shortClient = OkHttpClient.Builder().build(),
                pollClient = OkHttpClient.Builder().build(),
            )
        },
        registerClient = {},
        unregisterClient = {},
    )

    private fun envelope(result: String) = Json.parseToJsonElement(result).jsonObject

    @Test
    fun `outbound chat guard allows whitelist or default chat and rejects everything else`() {
        val cfg = TelegramBotConfig(
            token = token,
            enabled = true,
            whitelist = setOf(42L, -100123L),
            defaultChatId = 7L,
        )
        assertTrue(isTelegramOutboundChatAllowed(cfg, 42L))
        assertTrue(isTelegramOutboundChatAllowed(cfg, -100123L))
        assertTrue("configured default chat is allowed even if absent from whitelist", isTelegramOutboundChatAllowed(cfg, 7L))
        assertFalse(isTelegramOutboundChatAllowed(cfg, 999L))
        assertFalse(isTelegramOutboundChatAllowed(cfg.copy(whitelist = emptySet(), defaultChatId = null), 42L))
        assertFalse(isTelegramOutboundChatAllowed(cfg.copy(defaultChatId = null), 7L))
        assertFalse(isTelegramOutboundChatAllowed(cfg.copy(whitelist = emptySet()), 42L))
        assertTrue("default-only config still allows default", isTelegramOutboundChatAllowed(cfg.copy(whitelist = emptySet()), 7L))
    }

    @Test
    fun `outbound media roots allow only controlled canonical paths`() {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val roots = telegramOutboundMediaRoots(filesDir, cacheDir)

        val allowedFiles = listOf(
            File(filesDir, "task_artifacts/a.png"),
            File(filesDir, "chat_files/b.png"),
            File(filesDir, "upload/c.png"),
            File(filesDir, "workspace/d.png"),
            File(filesDir, "workspaces/root/files/e.png"),
            File(cacheDir, "photos/f.png"),
        )
        for (file in allowedFiles) {
            file.parentFile?.mkdirs()
            file.writeText("content")
            assertEquals(
                "allowed root should accept ${file.path}",
                file.canonicalPath,
                resolveLocalArtifactFile(file.absolutePath, roots)?.canonicalPath,
            )
        }

        val outside = tempFolder.newFile("outside-secret.png").apply { writeText("secret") }
        assertNull(resolveLocalArtifactFile(outside.absolutePath, roots))
        val traversalPath = File(File(filesDir, "task_artifacts"), "../../outside-secret.png").absolutePath
        assertNull(resolveLocalArtifactFile(traversalPath, roots))
        assertNull(resolveLocalArtifactFile(cacheDir.absolutePath, roots))
        assertNull(resolveLocalArtifactFile("https://example.com/image.png", roots))
        assertNull(resolveLocalArtifactFile("content://media/external/images/1", roots))
        assertNull(resolveLocalArtifactFile("", roots))

        val link = File(filesDir, "workspace/link-escape.png")
        val symlinkCreated = runCatching { Files.createSymbolicLink(link.toPath(), outside.toPath()) }.isSuccess
        if (symlinkCreated) {
            assertNull(
                "symlink escaping an allowed root must be rejected by canonical resolution",
                resolveLocalArtifactFile(link.absolutePath, roots),
            )
        }
    }

    @Test
    fun `send_message rejects non-whitelisted chat with structured error and no info leak`() = withPrefs { prefs ->
        prefs.update {
            it.copy(token = token, enabled = true, whitelist = setOf(42L), defaultChatId = 7L)
        }
        val tool = telegramSendMessageTool(prefs, dummyClient())
        val result = envelope(execTool(tool, """{"text":"hello","chat_id":999}"""))
        assertEquals("chat_not_allowed", result["error"]?.jsonPrimitive?.content)
        assertFalse("must not leak whitelist ids", result.toString().contains("42"))
        assertFalse("must not leak default chat id", result.toString().contains("default chat: 7"))
    }

    @Test
    fun `send_photo and send_document enforce chat and path guards`() = withPrefs { prefs ->
        prefs.update {
            it.copy(token = token, enabled = true, whitelist = setOf(42L), defaultChatId = 7L)
        }
        val client = dummyClient()
        val allowedDir = tempFolder.newFolder("allowed-upload")
        val insideFile = File(allowedDir, "photo.png").apply { writeText("image-bytes") }
        val outsideFile = tempFolder.newFile("private-secret.txt").apply { writeText("secret") }
        val photoTool = telegramSendPhotoToolWithRoots(prefs, client) { listOf(allowedDir) }
        val docTool = telegramSendDocumentToolWithRoots(prefs, client) { listOf(allowedDir) }

        // Disallowed chat is rejected before touching the path.
        val badChatPhoto = envelope(execTool(photoTool, """{"path":"${insideFile.absolutePath}","chat_id":999}"""))
        assertEquals("chat_not_allowed", badChatPhoto["error"]?.jsonPrimitive?.content)

        val outsidePhoto = envelope(execTool(photoTool, """{"path":"${outsideFile.absolutePath}","chat_id":42}"""))
        assertEquals("path_not_allowed", outsidePhoto["error"]?.jsonPrimitive?.content)
        assertFalse("must not leak arbitrary local path", outsidePhoto.toString().contains("private-secret"))

        val outsideDoc = envelope(execTool(docTool, """{"path":"${outsideFile.absolutePath}","chat_id":42}"""))
        assertEquals("path_not_allowed", outsideDoc["error"]?.jsonPrimitive?.content)

        val directoryPath = envelope(execTool(docTool, """{"path":"${allowedDir.absolutePath}","chat_id":42}"""))
        assertEquals("path_not_allowed", directoryPath["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `send_photo and send_document preserve 10MB and 50MB preflight caps`() = withPrefs { prefs ->
        prefs.update {
            it.copy(token = token, enabled = true, whitelist = setOf(42L), defaultChatId = 7L)
        }
        val client = dummyClient()
        val allowedDir = tempFolder.newFolder("allowed-media")
        val largePhoto = File(allowedDir, "large.png").apply {
            RandomAccessFile(this, "rw").use { it.setLength(10L * 1024L * 1024L + 1L) }
        }
        val hugeDoc = File(allowedDir, "huge.bin").apply {
            RandomAccessFile(this, "rw").use { it.setLength(50L * 1024L * 1024L + 1L) }
        }
        val photoTool = telegramSendPhotoToolWithRoots(prefs, client) { listOf(allowedDir) }
        val docTool = telegramSendDocumentToolWithRoots(prefs, client) { listOf(allowedDir) }

        val photoResult = envelope(execTool(photoTool, """{"path":"${largePhoto.absolutePath}","chat_id":42,"caption":"cap"}"""))
        assertEquals("file_too_large_for_telegram_bot", photoResult["error"]?.jsonPrimitive?.content)
        assertEquals("photo", photoResult["kind"]?.jsonPrimitive?.content)
        assertEquals((10L * 1024L * 1024L).toString(), photoResult["cap_bytes"]?.jsonPrimitive?.content)

        val docResult = envelope(execTool(docTool, """{"path":"${hugeDoc.absolutePath}","chat_id":42,"caption":"cap"}"""))
        assertEquals("file_too_large_for_telegram_bot", docResult["error"]?.jsonPrimitive?.content)
        assertEquals("document", docResult["kind"]?.jsonPrimitive?.content)
        assertEquals((50L * 1024L * 1024L).toString(), docResult["cap_bytes"]?.jsonPrimitive?.content)
    }
}
