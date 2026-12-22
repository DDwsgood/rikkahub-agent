package me.rerere.locallm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ModelInstallSafetyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun gguf(payload: Int) =
        byteArrayOf(0x47, 0x47, 0x55, 0x46) + ByteArray(payload) { (it % 251).toByte() }

    private fun client(
        code: Int = 200,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        responseBody: ResponseBody? = null,
        onRequest: (okhttp3.Request) -> Unit = {},
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            onRequest(chain.request())
            val builder = Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(responseBody ?: body.toResponseBody("application/octet-stream".toMediaType()))
            headers.forEach { (k, v) -> builder.header(k, v) }
            builder.build()
        })
        .build()

    @Test
    fun `extractFileNameFromUrl rejects traversal, encodings, and control characters`() {
        assertEquals("", ModelInstall.extractFileNameFromUrl("https://example.com/models/%2e%2e"))
        assertEquals("", ModelInstall.extractFileNameFromUrl("https://example.com/models/%2e%2e%2fevil.gguf"))
        assertEquals("", ModelInstall.extractFileNameFromUrl("https://example.com/models/..%5cevil.gguf"))
        assertEquals("", ModelInstall.extractFileNameFromUrl("https://example.com/models/bad%00name.gguf"))
        assertEquals("", ModelInstall.extractFileNameFromUrl("https://example.com/models/.."))
        assertEquals("modèle.gguf", ModelInstall.extractFileNameFromUrl("https://example.com/models/mod%C3%A8le.gguf"))
    }

    @Test
    fun `targetFile rejects unsafe names and keeps paths inside the runtime directory`() {
        val base = File(tempFolder.root, "local-models")
        assertTrue(runCatching { ModelInstall.targetFile(base, LocalRuntime.LlamaCpp, "../evil.gguf") }.isFailure)
        assertTrue(runCatching { ModelInstall.targetFile(base, LocalRuntime.LlamaCpp, "") }.isFailure)
        assertTrue(runCatching { ModelInstall.targetFile(base, LocalRuntime.LlamaCpp, "a/b.gguf") }.isFailure)
        val ok = ModelInstall.targetFile(base, LocalRuntime.LlamaCpp, "ok.gguf")
        assertEquals(File(base, "llamacpp/ok.gguf").absolutePath, ok.absolutePath)
    }

    @Test
    fun `parseContentRange validates start, end and total`() {
        val range = requireNotNull(ModelInstall.parseContentRange("bytes 10-19/100"))
        assertEquals(10L, range.start)
        assertEquals(19L, range.end)
        assertEquals(100L, range.total)
        assertEquals(null, ModelInstall.parseContentRange("bytes 20-10/100"))
        assertEquals(null, ModelInstall.parseContentRange("bytes 10-20/20"))
        assertEquals(null, ModelInstall.parseContentRange("bytes */100"))
        assertEquals(ModelInstall.ContentRange(0, 9, null), ModelInstall.parseContentRange("bytes 0-9/*"))
    }

    @Test
    fun `malformed and overflowing ranges are not accepted as valid byte ranges`() {
        for (value in listOf("junk bytes 0-9/10", "bytes 0-9/10 trailing", "bytes 0-9/9223372036854775808")) {
            assertEquals(value, null, ModelInstall.parseContentRange(value))
        }
    }

    @Test
    fun `download rejects a zero byte 200 response`() = runBlocking {
        val target = File(tempFolder.root, "empty.gguf")
        val events = ModelInstall.download(
            client(body = ByteArray(0), headers = mapOf("Content-Length" to "0")),
            "https://example.com/empty.gguf",
            target,
        ).toList()
        assertTrue(events.last() is ModelInstall.Progress.Failed)
        assertFalse(target.exists())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test
    fun `download rejects a resumed 206 whose Content-Range start does not match`() = runBlocking {
        val target = File(tempFolder.root, "mismatch.gguf")
        val partial = File(target.absolutePath + ".partial")
        partial.writeBytes(gguf(10))
        val requestRef = AtomicReference<okhttp3.Request>()
        val events = ModelInstall.download(
            client(
                code = 206,
                headers = mapOf("Content-Range" to "bytes 5-20/21", "Content-Length" to "16"),
                body = ByteArray(16),
                onRequest = { requestRef.set(it) },
            ),
            "https://example.com/mismatch.gguf",
            target,
        ).toList()
        assertEquals("bytes=14-", requestRef.get().header("Range"))
        assertTrue(events.last() is ModelInstall.Progress.Failed)
        assertFalse(target.exists())
        assertFalse(partial.exists())
    }

    @Test
    fun `download resume sends If-Range and appends a validated 206 range`() = runBlocking {
        val target = File(tempFolder.root, "resume.gguf")
        val full = gguf(100)
        val head = full.copyOfRange(0, 20)
        val tail = full.copyOfRange(20, full.size)
        val partial = File(target.absolutePath + ".partial")
        partial.writeBytes(head)
        File(partial.absolutePath + ".meta").writeText(
            "url=https://example.com/resume.gguf\netag=\"v1\"\n"
        )
        val requestRef = AtomicReference<okhttp3.Request>()
        val events = ModelInstall.download(
            client(
                code = 206,
                headers = mapOf(
                    "Content-Range" to "bytes 20-${full.size - 1}/${full.size}",
                    "Content-Length" to "${tail.size}",
                    "ETag" to "\"v1\"",
                ),
                body = tail,
                onRequest = { requestRef.set(it) },
            ),
            "https://example.com/resume.gguf",
            target,
        ).toList()
        assertEquals("bytes=20-", requestRef.get().header("Range"))
        assertEquals("\"v1\"", requestRef.get().header("If-Range"))
        assertTrue("expected Done got ${events.last()}", events.last() is ModelInstall.Progress.Done)
        assertArrayEquals(full, target.readBytes())
        assertFalse(partial.exists())
        assertFalse(File(partial.absolutePath + ".meta").exists())
    }

    @Test
    fun `cancelling an in-flight download removes partial data and metadata`() {
        cancelWhileReading(installed = null)
    }

    @Test
    fun `cancelling an in-flight replacement preserves the installed model byte for byte`() {
        cancelWhileReading(installed = gguf(30))
    }

    private fun cancelWhileReading(installed: ByteArray?) = runBlocking {
        val target = File(tempFolder.root, "cancel.gguf")
        if (installed != null) target.writeBytes(installed)
        val partial = File(target.absolutePath + ".partial")
        val meta = File(partial.absolutePath + ".meta")
        val data = gguf(200)
        // Progress travels through flowOn's buffer. Hold back the rest of the bytes so
        // cancellation cannot race a fully published file, even on a slow collector.
        val release = CountDownLatch(1)
        val stream = object : ByteArrayInputStream(data) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos == 0) return super.read(b, off, minOf(len, 32))
                check(release.await(10, TimeUnit.SECONDS)) { "Timed out waiting for cancellation" }
                return super.read(b, off, len)
            }
        }
        val http = client(
            headers = mapOf("Content-Length" to "${data.size}", "ETag" to "\"e\""),
            responseBody = stream.source().buffer().asResponseBody(contentLength = data.size.toLong()),
        )
        val tick = CompletableDeferred<ModelInstall.Progress.Tick>()
        val job = launch {
            ModelInstall.download(http, "https://example.com/cancel.gguf", target).collect {
                when (it) {
                    is ModelInstall.Progress.Tick -> tick.complete(it)
                    is ModelInstall.Progress.Started -> Unit
                    else -> error("Unexpected terminal event before cancellation: $it")
                }
            }
        }
        try {
            assertEquals(ModelInstall.Progress.Tick(32, data.size.toLong()), withTimeout(5_000) { tick.await() })
            assertArrayEquals(data.copyOf(32), partial.readBytes())
            assertTrue("expected validator metadata before cancellation", meta.length() > 0)
        } finally {
            job.cancel()
            release.countDown()
            withTimeout(5_000) { job.join() }
        }
        assertTrue(job.isCancelled)
        if (installed == null) assertFalse("published an incomplete model", target.exists())
        else assertArrayEquals(installed, target.readBytes())
        assertFalse("partial survived cancellation", partial.exists())
        assertFalse("metadata survived cancellation", meta.exists())
    }

    @Test
    fun `stopping collection at Done keeps the published model`() = runBlocking {
        val target = File(tempFolder.root, "done.gguf")
        val data = gguf(200)
        val terminal = ModelInstall.download(client(body = data), "https://example.com/done.gguf", target)
            .first { it is ModelInstall.Progress.Done || it is ModelInstall.Progress.Failed }
        assertEquals(ModelInstall.Progress.Done(target), terminal)
        assertArrayEquals(data, target.readBytes())
        assertFalse(File(target.absolutePath + ".partial").exists())
        assertFalse(File(target.absolutePath + ".partial.meta").exists())
    }

    @Test
    fun `resume rejects a body extending past the declared range even when total size matches`() = runBlocking {
        val target = File(tempFolder.root, "range.gguf")
        val installed = gguf(5)
        target.writeBytes(installed)
        val partial = File(target.absolutePath + ".partial")
        partial.writeBytes(gguf(10))
        // 14 bytes on disk + 7 bytes in the body would reach 21, but 14..18 only authorizes 5.
        val events = ModelInstall.download(
            client(code = 206, headers = mapOf("Content-Range" to "bytes 14-18/21"), body = ByteArray(7)),
            "https://example.com/range.gguf",
            target,
        ).toList()
        assertTrue("unexpected result $events", events.last() is ModelInstall.Progress.Failed)
        assertFalse(events.any { it is ModelInstall.Progress.Done })
        assertArrayEquals(installed, target.readBytes())
        assertFalse("invalid range must not be resumed", partial.exists())
        assertFalse(File(partial.absolutePath + ".meta").exists())
    }

    @Test
    fun `resume rejects a changed strong validator instead of mixing two model versions`() = runBlocking {
        val target = File(tempFolder.root, "changed.gguf")
        val url = "https://example.com/changed.gguf"
        val partial = File(target.absolutePath + ".partial")
        val meta = File(partial.absolutePath + ".meta")
        partial.writeBytes(gguf(10))
        meta.writeText("url=$url\netag=\"v1\"\n")
        val events = ModelInstall.download(
            client(
                code = 206,
                headers = mapOf("Content-Range" to "bytes 14-20/21", "ETag" to "\"v2\""),
                body = ByteArray(7),
                onRequest = { assertEquals("\"v1\"", it.header("If-Range")) },
            ),
            url,
            target,
        ).toList()
        assertTrue("unexpected result $events", events.last() is ModelInstall.Progress.Failed)
        assertFalse(events.any { it is ModelInstall.Progress.Done })
        assertFalse(target.exists())
        assertFalse(partial.exists())
        assertFalse(meta.exists())
    }

    @Test
    fun `deletePartialDownloadFiles removes partial and meta but keeps the installed model`() {
        val target = File(tempFolder.root, "installed.gguf")
        target.writeBytes(gguf(8))
        val partial = File(target.absolutePath + ".partial")
        val meta = File(partial.absolutePath + ".meta")
        partial.writeBytes(gguf(3))
        meta.writeText("url=https://example.com/installed.gguf\netag=\"v1\"\n")

        ModelInstall.deletePartialDownloadFiles(target)

        assertTrue("installed model must be preserved", target.exists())
        assertFalse(partial.exists())
        assertFalse(meta.exists())
    }

    @Test
    fun `416 range not satisfiable deletes stale partial and meta and emits Failed`() = runBlocking {
        val target = File(tempFolder.root, "stale.gguf")
        val partial = File(target.absolutePath + ".partial")
        val meta = File(partial.absolutePath + ".meta")
        partial.writeBytes(gguf(10))
        meta.writeText("url=https://example.com/stale.gguf\n")
        val requestRef = AtomicReference<okhttp3.Request>()

        val events = ModelInstall.download(
            client(
                code = 416,
                onRequest = { requestRef.set(it) },
            ),
            "https://example.com/stale.gguf",
            target,
        ).toList()

        assertEquals("bytes=14-", requestRef.get().header("Range"))
        assertTrue(events.last() is ModelInstall.Progress.Failed)
        assertFalse(partial.exists())
        assertFalse(meta.exists())
        assertFalse(target.exists())
    }

    @Test
    fun `Weak ETag is not sent as If-Range on resume`() = runBlocking {
        val target = File(tempFolder.root, "weak.gguf")
        val full = gguf(40)
        val partial = File(target.absolutePath + ".partial")
        partial.writeBytes(full.copyOfRange(0, 10))
        File(partial.absolutePath + ".meta").writeText(
            "url=https://example.com/weak.gguf\netag=W/\"weak\"\n"
        )
        val requestRef = AtomicReference<okhttp3.Request>()

        val events = ModelInstall.download(
            client(
                headers = mapOf("Content-Length" to "${full.size}"),
                body = full,
                onRequest = { requestRef.set(it) },
            ),
            "https://example.com/weak.gguf",
            target,
        ).toList()

        assertEquals("bytes=10-", requestRef.get().header("Range"))
        assertEquals(null, requestRef.get().header("If-Range"))
        assertTrue("expected Done got ${events.last()}", events.last() is ModelInstall.Progress.Done)
        assertArrayEquals(full, target.readBytes())
        assertFalse(partial.exists())
        assertFalse(File(partial.absolutePath + ".meta").exists())
    }

    @Test
    fun `non-2xx response emits Failed without writing the target`() = runBlocking {
        val target = File(tempFolder.root, "missing.gguf")
        val events = ModelInstall.download(
            client(code = 404),
            "https://example.com/missing.gguf",
            target,
        ).toList()

        assertTrue(events.last() is ModelInstall.Progress.Failed)
        assertFalse(target.exists())
    }
}
