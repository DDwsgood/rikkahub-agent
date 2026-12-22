package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class FileManagerContentOpsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FailingInputStream(private val prefix: ByteArray) : InputStream() {
        private var index = 0
        override fun read(): Int {
            if (index >= prefix.size) throw IOException("simulated read failure")
            return prefix[index++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (index >= prefix.size) throw IOException("simulated read failure")
            val n = minOf(len, prefix.size - index)
            System.arraycopy(prefix, index, b, off, n)
            index += n
            return n
        }
    }

    private class MemoryContentTarget(
        var content: ByteArray?,
        override val isDirectory: Boolean = false,
    ) : ContentWriteTarget {
        override val existedBefore: Boolean = content != null
        var failNextWriteAfter: Int? = null
        var failOpenOutput: Exception? = null
        var openOutputCalls = 0
        var deleteCalls = 0

        override fun openInput(): InputStream? = content?.let { ByteArrayInputStream(it) }

        override fun openOutput(): OutputStream {
            failOpenOutput?.let { error ->
                failOpenOutput = null
                throw error
            }
            openOutputCalls++
            val failAfter = failNextWriteAfter
            failNextWriteAfter = null
            return object : ByteArrayOutputStream() {
                override fun close() {
                    // Mirror truncating content streams: close commits whatever was written.
                    content = toByteArray()
                    super.close()
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (failAfter != null) {
                        val already = count
                        if (already >= failAfter) throw IOException("simulated disk full")
                        val allowed = minOf(len, failAfter - already)
                        super.write(b, off, allowed)
                        if (allowed < len) throw IOException("simulated disk full")
                    } else {
                        super.write(b, off, len)
                    }
                }

                override fun write(b: Int) {
                    if (failAfter != null && count >= failAfter) throw IOException("simulated disk full")
                    super.write(b)
                }
            }
        }

        override fun delete(): Boolean {
            deleteCalls++
            content = null
            return true
        }
    }

    @Test
    fun `content uri comparison normalizes authority case and percent encoding`() {
        assertTrue(
            isSameContentTarget(
                "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/primary%3ADownload%2Fnote.txt",
                "content://COM.ANDROID.EXTERNALSTORAGE.DOCUMENTS/tree/primary:Download/document/primary:Download/note.txt",
            )
        )
        assertFalse(
            isSameContentTarget(
                "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/a.txt",
                "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/b.txt",
            )
        )
        assertFalse(isSameContentTarget("content://auth/tree/a", "/sdcard/a"))
        assertNull(normalizeContentUriForComparison("/sdcard/a"))
    }

    @Test
    fun `persisted grant containment requires a path boundary`() {
        val held = "content://com.android.externalstorage.documents/tree/primary%3ADownload"
        assertTrue(
            isContentUriWithinGrant(
                "$held/document/primary%3ADownload%2Fnote.txt",
                held,
            )
        )
        assertTrue(isContentUriWithinGrant(held, held))
        assertFalse(
            isContentUriWithinGrant(
                "content://com.android.externalstorage.documents/tree/primary%3ADownload2/document/x",
                held,
            )
        )
        assertFalse(isContentUriWithinGrant("content://auth/tree/a", ""))
    }

    @Test
    fun `file replacement overwrites target and leaves no temp backup`() {
        val target = File(tmp.root, "target.txt").apply { writeText("old") }
        val outcome = copyStreamToFileReplacing(
            ByteArrayInputStream("new-content".toByteArray()),
            target,
            overwrite = true,
        )
        assertTrue(outcome is CopyWriteOutcome.Success)
        assertEquals(11L, (outcome as CopyWriteOutcome.Success).bytesCopied)
        assertEquals("new-content", target.readText())
        assertFalse(tmp.root.listFiles().orEmpty().any { it.name.contains(".rkcp-") })
    }

    @Test
    fun `file replacement failure leaves previous target intact and cleans temp file`() {
        val target = File(tmp.root, "target.txt").apply { writeText("original") }
        val outcome = copyStreamToFileReplacing(
            FailingInputStream("partial".toByteArray()),
            target,
            overwrite = true,
        )
        assertTrue(outcome is CopyWriteOutcome.Failure)
        assertEquals("io_error", (outcome as CopyWriteOutcome.Failure).code)
        assertEquals("original", target.readText())
        assertFalse(tmp.root.listFiles().orEmpty().any { it.name.contains(".rkcp-") })
    }

    @Test
    fun `file replacement respects overwrite false without touching target`() {
        val target = File(tmp.root, "target.txt").apply { writeText("original") }
        val outcome = copyStreamToFileReplacing(
            ByteArrayInputStream("new".toByteArray()),
            target,
            overwrite = false,
        )
        assertEquals("destination_exists", (outcome as CopyWriteOutcome.Failure).code)
        assertEquals("original", target.readText())
    }

    @Test
    fun `content target overwrite failure restores original content`() {
        val target = MemoryContentTarget("original".toByteArray())
        target.failNextWriteAfter = 2
        val tempDir = tmp.newFolder("content-temp")
        val outcome = writeStreamToContentTarget(
            ByteArrayInputStream("new-content-that-fails".toByteArray()),
            target,
            overwrite = true,
            tempDir = tempDir,
        )
        assertTrue(outcome is CopyWriteOutcome.Failure)
        assertTrue((outcome as CopyWriteOutcome.Failure).detail.contains("restored"))
        assertEquals("original", target.content?.toString(Charsets.UTF_8))
        assertEquals("write followed by restore openOutput", 2, target.openOutputCalls)
        assertEquals(0, tempDir.listFiles().orEmpty().size)
    }

    @Test
    fun `content target overwrite success replaces content and cleans temp files`() {
        val target = MemoryContentTarget("old".toByteArray())
        val tempDir = tmp.newFolder("content-success-temp")
        val outcome = writeStreamToContentTarget(
            ByteArrayInputStream("brand-new".toByteArray()),
            target,
            overwrite = true,
            tempDir = tempDir,
        )
        assertEquals(9L, (outcome as CopyWriteOutcome.Success).bytesCopied)
        assertEquals("brand-new", target.content?.toString(Charsets.UTF_8))
        assertEquals(0, tempDir.listFiles().orEmpty().size)
    }

    @Test
    fun `content target read failure never truncates existing content`() {
        val target = MemoryContentTarget("original".toByteArray())
        val tempDir = tmp.newFolder("content-read-fail-temp")
        val outcome = writeStreamToContentTarget(
            FailingInputStream("partial".toByteArray()),
            target,
            overwrite = true,
            tempDir = tempDir,
        )
        assertTrue(outcome is CopyWriteOutcome.Failure)
        assertEquals("original", target.content?.toString(Charsets.UTF_8))
        assertEquals(0, target.openOutputCalls)
        assertEquals(0, tempDir.listFiles().orEmpty().size)
    }

    @Test
    fun `content write respects overwrite false without truncating existing document`() {
        val target = MemoryContentTarget("original".toByteArray())
        val tempDir = tmp.newFolder("content-overwrite-false")
        val outcome = writeBytesToContentTarget(
            target = target,
            bytes = "replacement".toByteArray(),
            overwrite = false,
            tempDir = tempDir,
        )
        assertTrue(outcome is CopyWriteOutcome.Failure)
        assertEquals("destination_exists", (outcome as CopyWriteOutcome.Failure).code)
        assertEquals("original", target.content?.toString(Charsets.UTF_8))
        assertEquals(0, target.openOutputCalls)
        assertEquals(0, target.deleteCalls)
        assertEquals(0, tempDir.listFiles().orEmpty().size)
    }

    @Test
    fun `content write failure envelope maps existing target to file_exists and ungranted to not granted`() {
        val existing = contentWriteFailureEnvelope(
            "content://auth/document/1",
            CopyWriteOutcome.Failure("destination_exists", "Destination exists. Pass overwrite=true."),
        ).single() as me.rerere.ai.ui.UIMessagePart.Text
        val existingJson = kotlinx.serialization.json.Json.parseToJsonElement(existing.text)
            .let { it as kotlinx.serialization.json.JsonObject }
        assertEquals("file_exists", existingJson["error"]?.let {
            (it as kotlinx.serialization.json.JsonPrimitive).content
        })

        val ungranted = contentWriteFailureEnvelope(
            "content://auth/document/1",
            CopyWriteOutcome.Failure("directory_not_granted", "no grant"),
        ).single() as me.rerere.ai.ui.UIMessagePart.Text
        val ungrantedJson = kotlinx.serialization.json.Json.parseToJsonElement(ungranted.text)
            .let { it as kotlinx.serialization.json.JsonObject }
        assertEquals("directory_not_granted", ungrantedJson["error"]?.let {
            (it as kotlinx.serialization.json.JsonPrimitive).content
        })
    }

    @Test
    fun `content write creates new document when absent and overwrite false`() {
        val target = MemoryContentTarget(null)
        val tempDir = tmp.newFolder("content-new-ok")
        val outcome = writeBytesToContentTarget(
            target = target,
            bytes = "fresh".toByteArray(),
            overwrite = false,
            tempDir = tempDir,
        )
        assertTrue(outcome is CopyWriteOutcome.Success)
        assertEquals("fresh", target.content?.toString(Charsets.UTF_8))
        assertEquals(0, tempDir.listFiles().orEmpty().size)
    }

    @Test
    fun `content write overwrite true replaces existing document`() {
        val target = MemoryContentTarget("old".toByteArray())
        val tempDir = tmp.newFolder("content-overwrite-true")
        val outcome = writeBytesToContentTarget(
            target = target,
            bytes = "new".toByteArray(),
            overwrite = true,
            tempDir = tempDir,
        )
        assertTrue(outcome is CopyWriteOutcome.Success)
        assertEquals("new", target.content?.toString(Charsets.UTF_8))
        assertEquals(0, tempDir.listFiles().orEmpty().size)
    }

    @Test
    fun `content write refuses directory target`() {
        val target = MemoryContentTarget(null, isDirectory = true)
        val tempDir = tmp.newFolder("content-dir-target")
        val outcome = writeBytesToContentTarget(
            target = target,
            bytes = "new".toByteArray(),
            overwrite = true,
            tempDir = tempDir,
        )
        assertTrue(outcome is CopyWriteOutcome.Failure)
        assertEquals("is_directory", (outcome as CopyWriteOutcome.Failure).code)
        assertEquals(0, target.openOutputCalls)
    }

    @Test
    fun `content target new destination failure deletes partial destination`() {
        val target = MemoryContentTarget(null)
        target.failNextWriteAfter = 1
        val tempDir = tmp.newFolder("content-new-fail-temp")
        val outcome = writeStreamToContentTarget(
            ByteArrayInputStream("new".toByteArray()),
            target,
            overwrite = true,
            tempDir = tempDir,
        )
        assertTrue(outcome is CopyWriteOutcome.Failure)
        assertNull(target.content)
        assertEquals(1, target.deleteCalls)
        assertEquals(0, tempDir.listFiles().orEmpty().size)
    }
}
