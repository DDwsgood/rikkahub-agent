package me.rerere.rikkahub.ui.pages.setting.locallm

import me.rerere.locallm.LocalRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Regression tests for review A Finding 2: manual download URLs could pass
 * `isValidDownloadUrl` while `extractFileNameFromUrl` returned "" (e.g. a bare
 * `https://example.com/`), making `ModelInstall.targetFile` throw outside the view
 * model's try/catch and leaving `downloadProgress` stuck non-null. Target resolution is
 * now a pure pre-flight step, and picked-file names are validated before launch.
 */
class SettingLocalLlmDownloadTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `bare domain URL with trailing slash is rejected before progress is touched`() {
        val result = resolveLocalModelDownloadTarget(
            baseDir = tempFolder.root,
            runtime = LocalRuntime.LiteRT,
            url = "https://example.com/",
        )
        assertEquals(LocalModelDownloadTarget.Rejected.InvalidFileName, result)
    }

    @Test
    fun `URL with query string resolves safe filename and runtime target`() {
        val result = resolveLocalModelDownloadTarget(
            baseDir = tempFolder.root,
            runtime = LocalRuntime.LlamaCpp,
            url = "https://example.com/models/model.gguf?download=1",
        )
        assertTrue("expected Ready got $result", result is LocalModelDownloadTarget.Ready)
        val ready = result as LocalModelDownloadTarget.Ready
        assertEquals("model.gguf", ready.fileName)
        assertEquals(
            File(tempFolder.root, "llamacpp/model.gguf").absolutePath,
            ready.target.absolutePath,
        )
    }

    @Test
    fun `percent encoded traversal and slash names are rejected`() {
        val invalid = listOf(
            "https://example.com/models/%2e%2e",
            "https://example.com/models/%2e%2e%2fevil.gguf",
            "https://example.com/models/..%5cevil.gguf",
            "https://example.com/models/bad%00name.gguf",
        )
        for (url in invalid) {
            assertEquals(
                "expected rejected for $url",
                LocalModelDownloadTarget.Rejected.InvalidFileName,
                resolveLocalModelDownloadTarget(tempFolder.root, LocalRuntime.LlamaCpp, url),
            )
        }
    }

    @Test
    fun `URL whose file extension belongs to another runtime is rejected`() {
        assertEquals(
            LocalModelDownloadTarget.Rejected.UnsupportedFileType,
            resolveLocalModelDownloadTarget(
                tempFolder.root,
                LocalRuntime.LiteRT,
                "https://example.com/model.gguf",
            ),
        )
        assertEquals(
            LocalModelDownloadTarget.Rejected.UnsupportedFileType,
            resolveLocalModelDownloadTarget(
                tempFolder.root,
                LocalRuntime.LlamaCpp,
                "https://example.com/model.litertlm",
            ),
        )
    }

    @Test
    fun `non https and malformed URLs are rejected as invalid URL`() {
        assertEquals(
            LocalModelDownloadTarget.Rejected.InvalidUrl,
            resolveLocalModelDownloadTarget(
                tempFolder.root,
                LocalRuntime.LlamaCpp,
                "http://example.com/model.gguf",
            ),
        )
        assertEquals(
            LocalModelDownloadTarget.Rejected.InvalidUrl,
            resolveLocalModelDownloadTarget(
                tempFolder.root,
                LocalRuntime.LlamaCpp,
                "not a url",
            ),
        )
    }

    @Test
    fun `huggingface blob URL is normalized to resolve before producing target`() {
        val result = resolveLocalModelDownloadTarget(
            tempFolder.root,
            LocalRuntime.LiteRT,
            "https://huggingface.co/org/repo/blob/main/model.litertlm",
        )
        assertTrue(result is LocalModelDownloadTarget.Ready)
        val ready = result as LocalModelDownloadTarget.Ready
        assertEquals(
            "https://huggingface.co/org/repo/resolve/main/model.litertlm",
            ready.normalizedUrl,
        )
    }

    @Test
    fun `picked file names with separators, control chars, dot segments or overlong length are rejected`() {
        assertEquals("model.gguf", safePickedFileName("model.gguf"))
        assertEquals("model.gguf", safePickedFileName("folder/model.gguf"))

        assertNull(safePickedFileName(""))
        assertNull(safePickedFileName("."))
        assertNull(safePickedFileName(".."))
        assertNull(safePickedFileName("bad\u0000name.gguf"))
        assertNull(safePickedFileName("bad\nname.gguf"))
        assertNull(safePickedFileName("a\\b.gguf"))
        assertNull(safePickedFileName("x".repeat(201)))
        assertFalse("control-character name must not pass", safePickedFileName("tab\tname.gguf") != null)
    }
}
