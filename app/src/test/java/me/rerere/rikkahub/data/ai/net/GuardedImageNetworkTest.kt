package me.rerere.rikkahub.data.ai.net

import java.io.File
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardedImageNetworkTest {
    private val png = byteArrayOf(
        0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0,
    )

    @Test
    fun `untrusted image client isolates pool proxy and dns guard`() {
        val proxySelector = object : ProxySelector() {
            override fun select(uri: java.net.URI?): List<Proxy> =
                listOf(Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 8080)))
            override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: IOException?) = Unit
        }
        val base = OkHttpClient.Builder()
            .proxySelector(proxySelector)
            .build()
        val guarded = GuardedImageNetwork.buildClient(base, manualRedirects = false)
        assertTrue(guarded.dns is GuardedDns)
        assertNotSame(base.connectionPool, guarded.connectionPool)
        assertEquals(Proxy.NO_PROXY, guarded.proxy)
        assertTrue(guarded.proxySelector.select(java.net.URI("https://example.com")).all { it == Proxy.NO_PROXY })
        assertNotSame(base.dns, guarded.dns)
    }

    @Test
    fun `redirect target rejects private hosts and https downgrade but allows upgrade`() {
        val https = "https://example.com/start".toHttpUrl()
        val http = "http://example.com/start".toHttpUrl()
        assertEquals(
            "https://example.org/next",
            GuardedImageNetwork.redirectTarget(https, "https://example.org/next").toString(),
        )
        assertEquals(
            "https://example.org/next",
            GuardedImageNetwork.redirectTarget(http, "https://example.org/next").toString(),
        )
        assertRedirectRejected(https, "http://example.org/downgrade", "blocked_protocol_downgrade: example.org")
        assertRedirectRejected(https, "https://127.0.0.1/internal.png", "blocked_image_redirect")
        assertRedirectRejected(http, "http://127.0.0.1/internal.png", "blocked_image_redirect")
        assertRedirectRejected(http, "http://localhost/internal.png", "blocked_image_redirect")
        assertRedirectRejected(http, "https://user:pass@example.org/x.png", "blocked_image_redirect")
    }

    private fun assertRedirectRejected(from: okhttp3.HttpUrl, location: String, expectedMessage: String) {
        val error = try {
            GuardedImageNetwork.redirectTarget(from, location)
            throw AssertionError("expected redirect rejection for $location")
        } catch (e: IOException) {
            e
        }
        assertEquals(expectedMessage, error.message)
    }

    @Test
    fun `download writes validated svg octet-stream and rejects failures`() = runBlocking {
        val dir = Files.createTempDirectory("guarded-image-test").toFile()
        try {
            val svg = " <svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".toByteArray()
            val svgClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(svg.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }.build()
            val svgFile = File(dir, "svg.img")
            GuardedImageNetwork.downloadToFile(
                "https://example.com/a.svg", svgFile, maxBytes = 1024, client = svgClient,
            )
            assertTrue(svgFile.readBytes().contentEquals(svg))
            assertNoTempFiles(dir)

            val pngClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(png.toResponseBody("image/png".toMediaType()))
                    .build()
            }.build()
            val pngFile = File(dir, "png.img")
            GuardedImageNetwork.downloadToFile(
                "https://example.com/a.png", pngFile, maxBytes = 1024, client = pngClient,
            )
            assertTrue(pngFile.readBytes().contentEquals(png))
            assertNoTempFiles(dir)

            // Redirect from a public HTTP source to a private literal must fail before writing.
            // (Use HTTP->HTTP here so this exercises the private-target check, not the
            // HTTPS->HTTP downgrade check below.)
            val redirectPrivate = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://127.0.0.1:8080/secret.png")
                    .body("".toResponseBody())
                    .build()
            }.build()
            assertDownloadRejected(
                "http://example.com/a.png",
                File(dir, "redirect.img"),
                redirectPrivate,
                expectedMessage = "blocked_image_redirect",
            )

            // HTTPS -> HTTP redirect downgrade is rejected before writing.
            val redirectDowngrade = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://example.com/downgrade.png")
                    .body("".toResponseBody())
                    .build()
            }.build()
            assertDownloadRejected(
                "https://example.com/a.png",
                File(dir, "downgrade.img"),
                redirectDowngrade,
                expectedMessage = "blocked_protocol_downgrade: example.com",
            )

            // HTTP failure must throw instead of silently succeeding.
            val notFound = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("".toResponseBody())
                    .build()
            }.build()
            assertDownloadRejected(
                "https://example.com/a.png",
                File(dir, "missing.img"),
                notFound,
                expectedMessage = "HTTP 404",
            )

            // HTML response is rejected. OkHttp's String.toResponseBody adds the UTF-8 charset
            // parameter to the media type, so the exact production message includes it.
            val html = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("<html>nope</html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }.build()
            assertDownloadRejected(
                "https://example.com/a.png",
                File(dir, "html.img"),
                html,
                expectedMessage = "unexpected_content_type: text/html; charset=utf-8",
            )

            // Oversized response is rejected.
            assertDownloadRejected(
                "https://example.com/a.png",
                File(dir, "big.img"),
                pngClient,
                expectedMessage = "image_too_large",
                maxBytes = 4,
            )

            // Private literal source itself is rejected before any call.
            assertDownloadRejected(
                "http://127.0.0.1/a.png",
                File(dir, "private.img"),
                pngClient,
                expectedMessage = "blocked_image_url",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `download rejects unknown or negative content length streaming overflow and cleans temp file`() = runBlocking {
        val dir = Files.createTempDirectory("guarded-image-unknown-length").toFile()
        try {
            for ((index, declaredLength) in listOf(-1L, -42L).withIndex()) {
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            unknownLengthBody(
                                bytes = png,
                                mediaType = "application/octet-stream".toMediaType(),
                                declaredContentLength = declaredLength,
                            ),
                        )
                        .build()
                }.build()
                assertDownloadRejected(
                    "https://example.com/a.png",
                    File(dir, "overflow-$index.img"),
                    client,
                    expectedMessage = "image_too_large",
                    maxBytes = 8,
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `download rejects octet-stream with invalid image format and cleans temp file`() = runBlocking {
        val dir = Files.createTempDirectory("guarded-image-invalid-format").toFile()
        try {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("not an image".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }.build()
            assertDownloadRejected(
                "https://example.com/a.bin",
                File(dir, "invalid-format.img"),
                client,
                expectedMessage = "unsupported_image_format",
                maxBytes = 1024,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `download failure preserves existing target and success replaces it atomically`() = runBlocking {
        val dir = Files.createTempDirectory("guarded-image-existing-target").toFile()
        try {
            val target = File(dir, "existing.img")
            val original = "existing image bytes".toByteArray()
            target.writeBytes(original)

            val invalidFormatClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("not an image".toByteArray().toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }.build()
            val invalidError = rejectionError(
                "https://example.com/a.bin",
                target,
                invalidFormatClient,
                maxBytes = 1024,
            )
            assertEquals("unsupported_image_format", invalidError.message)
            assertTrue("failed download must preserve existing target", target.readBytes().contentEquals(original))
            assertNoTempFiles(dir)

            val overflowClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        unknownLengthBody(
                            bytes = png,
                            mediaType = "application/octet-stream".toMediaType(),
                        ),
                    )
                    .build()
            }.build()
            val overflowError = rejectionError(
                "https://example.com/a.png",
                target,
                overflowClient,
                maxBytes = 8,
            )
            assertEquals("image_too_large", overflowError.message)
            assertTrue("streaming failure must preserve existing target", target.readBytes().contentEquals(original))
            assertNoTempFiles(dir)

            val successClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(png.toResponseBody("image/png".toMediaType()))
                    .build()
            }.build()
            val result = GuardedImageNetwork.downloadToFile(
                "https://example.com/a.png",
                target,
                maxBytes = 1024,
                client = successClient,
            )
            assertEquals(target, result)
            assertTrue("successful download must replace existing target", target.readBytes().contentEquals(png))
            assertNoTempFiles(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun rejectionError(
        url: String,
        target: File,
        client: OkHttpClient,
        maxBytes: Long = GuardedImageNetwork.MAX_SAVE_BYTES,
    ): IOException = try {
        GuardedImageNetwork.downloadToFile(url, target, maxBytes = maxBytes, client = client)
        throw AssertionError("expected download rejection for ${target.name}")
    } catch (e: IOException) {
        e
    }

    private suspend fun assertDownloadRejected(
        url: String,
        target: File,
        client: OkHttpClient,
        expectedMessage: String,
        maxBytes: Long = GuardedImageNetwork.MAX_SAVE_BYTES,
    ) {
        val error = rejectionError(url, target, client, maxBytes)
        assertEquals(expectedMessage, error.message)
        assertFalse("rejected download must not create ${target.name}", target.exists())
        assertNoTempFiles(target.absoluteFile.parentFile ?: File("."))
    }

    private fun assertNoTempFiles(directory: File) {
        val leftovers = directory.listFiles().orEmpty().filter { it.name.contains(".part-") }
        assertTrue(
            "temporary download files must be cleaned up: ${leftovers.map { it.name }}",
            leftovers.isEmpty(),
        )
    }

    private fun unknownLengthBody(
        bytes: ByteArray,
        mediaType: MediaType,
        declaredContentLength: Long = -1L,
    ): ResponseBody = object : ResponseBody() {
        override fun contentType(): MediaType? = mediaType
        override fun contentLength(): Long = declaredContentLength
        override fun source(): BufferedSource = Buffer().write(bytes)
    }
}
