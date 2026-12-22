package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Unit tests for input validation in the `transcribe_audio_file` tool.
 *
 * The tests exercise both the shared PathSafetyGuard contract and the real tool body.
 * Pre-flight checks (argument presence, path safety, file existence/type/size, Termux state)
 * all run before any shell execution, so they can be executed on the JVM with a fake package
 * context whose embedded Termux bootstrap does not exist.
 *
 * Manual integration test plan (run on-device after `adb install`):
 *   1. In Termux: `pkg install whisper.cpp`
 *   2. Download a model:
 *      `mkdir -p ~/.cache/whisper-models && cd ~/.cache/whisper-models && \
 *       wget https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin`
 *   3. Drop a test voice note at `/sdcard/Download/test_voice.ogg` (export one from Telegram,
 *      or record one with: `termux_run_command "arecord -d 5 /sdcard/Download/test_voice.wav"`).
 *   4. Enable the Termux toggle in Assistant → Local tools.
 *   5. Ask the assistant: "Transcribe /sdcard/Download/test_voice.ogg"
 *   6. Approve the tool-call prompt. Expect:
 *      `{"success":true,"text":"...actual words...","language":"en","transcription_time_sec":...}`
 *   7. If you get `whisper_model_missing`, the model download in step 2 didn't complete;
 *      re-run it. If you get `whisper_not_installed`, step 1 failed; retry pkg install.
 */
class TranscribeAudioToolValidationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakePackageContext(
        private val packageName: String = "me.rerere.rikkahub.unittest",
    ) : ContextWrapper(null) {
        override fun getPackageName(): String = packageName
    }

    private suspend fun executeTool(
        tool: Tool,
        args: kotlinx.serialization.json.JsonObject,
    ): kotlinx.serialization.json.JsonObject {
        val parts = tool.execute(args)
        val text = (parts.single() as UIMessagePart.Text).text
        return Json.parseToJsonElement(text).jsonObject
    }

    private suspend fun executeWithPath(
        tool: Tool,
        path: String?,
    ) = executeTool(
        tool,
        buildJsonObject {
            if (path != null) put("path", path)
        },
    )

    // ---------------------------------------------------------------------------
    // PathSafetyGuard — path argument validation (shared guard contract)
    // ---------------------------------------------------------------------------

    @Test fun `null path is blocked`() {
        val v = PathSafetyGuard.check(null)
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `empty path is blocked`() {
        val v = PathSafetyGuard.check("")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `system path is blocked`() {
        val v = PathSafetyGuard.check("/system/lib/libc.so")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `proc path is blocked`() {
        val v = PathSafetyGuard.check("/proc/1/cmdline")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `dev path is blocked`() {
        val v = PathSafetyGuard.check("/dev/urandom")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `other app sandbox is blocked`() {
        val v = PathSafetyGuard.check("/data/data/com.evil.app/private.db")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `traversal sequence is blocked`() {
        val v = PathSafetyGuard.check("/sdcard/Download/../../../system/etc/passwd")
        assertNotNull(v)
        assertEquals("path_blocked", v!!.code)
    }

    @Test fun `sdcard audio path is allowed`() {
        // This should NOT be blocked by PathSafetyGuard — it's a normal user-data path.
        // (The tool will then check file existence, which will fail in tests since the
        // file doesn't exist on the JVM host — but the path guard itself returns null.)
        val v = PathSafetyGuard.check("/sdcard/Download/telegram_inbox/12345/voice.ogg")
        assertNull("sdcard Download path should not be path_blocked", v)
    }

    @Test fun `storage emulated path is allowed`() {
        val v = PathSafetyGuard.check("/storage/emulated/0/Download/voice.ogg")
        assertNull("storage/emulated path should not be path_blocked", v)
    }

    // ---------------------------------------------------------------------------
    // Real tool body — individual file validation errors
    // ---------------------------------------------------------------------------

    @Test fun `empty file is rejected with empty_file`() = runBlocking {
        val tool = transcribeAudioFileTool(NULL_CONTEXT)
        val empty = tmp.newFile("empty-validation.ogg")
        val result = executeWithPath(tool, empty.absolutePath)
        assertEquals("empty_file", result["error"]?.jsonPrimitive?.content)
        assertNotNull(result["detail"]?.jsonPrimitive?.content)
    }

    @Test fun `directory is rejected with is_directory`() = runBlocking {
        val tool = transcribeAudioFileTool(NULL_CONTEXT)
        val dir = tmp.newFolder("audiodir-validation")
        val result = executeWithPath(tool, dir.absolutePath)
        assertEquals("is_directory", result["error"]?.jsonPrimitive?.content)
        assertNotNull(result["detail"]?.jsonPrimitive?.content)
    }

    @Test fun `non-existent file is rejected with not_found`() = runBlocking {
        val tool = transcribeAudioFileTool(NULL_CONTEXT)
        val missing = File(tmp.root, "no_such_validation_file.ogg")
        val result = executeWithPath(tool, missing.absolutePath)
        assertEquals("not_found", result["error"]?.jsonPrimitive?.content)
        assertNotNull(result["detail"]?.jsonPrimitive?.content)
    }

    // ---------------------------------------------------------------------------
    // Real tool body — argument / path / file validation executes before Termux
    // ---------------------------------------------------------------------------

    @Test
    fun `tool body rejects missing and blank path arguments`() = runBlocking {
        val tool = transcribeAudioFileTool(NULL_CONTEXT)

        val missing = executeTool(tool, buildJsonObject { })
        assertEquals("missing_path", missing["error"]?.jsonPrimitive?.content)
        assertNotNull(missing["detail"]?.jsonPrimitive?.content)

        val blank = executeWithPath(tool, "   ")
        assertEquals("missing_path", blank["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `tool body rejects unsafe paths with structured path_blocked envelopes`() = runBlocking {
        val tool = transcribeAudioFileTool(NULL_CONTEXT)
        val blockedPaths = listOf(
            "/system/lib/libc.so",
            "/proc/1/cmdline",
            "/dev/urandom",
            "/data/data/com.evil.app/private.db",
            "/sdcard/Download/../../../system/etc/passwd",
            "/tmp/audio\u0000.ogg",
        )
        for (path in blockedPaths) {
            val result = executeWithPath(tool, path)
            assertEquals("path must be blocked: $path", "path_blocked", result["error"]?.jsonPrimitive?.content)
            assertNotNull(result["detail"]?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `tool body rejects missing empty and directory files before touching Termux`() = runBlocking {
        val tool = transcribeAudioFileTool(NULL_CONTEXT)

        val missing = executeWithPath(tool, File(tmp.root, "no_such_file.ogg").absolutePath)
        assertEquals("not_found", missing["error"]?.jsonPrimitive?.content)

        val empty = executeWithPath(tool, tmp.newFile("empty-real.ogg").absolutePath)
        assertEquals("empty_file", empty["error"]?.jsonPrimitive?.content)

        val directory = executeWithPath(tool, tmp.newFolder("audiodir-real").absolutePath)
        assertEquals("is_directory", directory["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `tool body reaches Termux availability check for a valid non-empty audio file`() = runBlocking {
        val audio = tmp.newFile("voice-real.ogg").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val tool = transcribeAudioFileTool(FakePackageContext())
        val result = executeWithPath(tool, audio.absolutePath)
        assertEquals("termux_not_installed", result["error"]?.jsonPrimitive?.content)
        assertTrue(
            result["detail"]?.jsonPrimitive?.content.orEmpty().contains("Embedded Termux"),
        )
    }
}
