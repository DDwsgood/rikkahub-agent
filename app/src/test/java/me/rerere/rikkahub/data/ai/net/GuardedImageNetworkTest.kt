package me.rerere.rikkahub.data.ai.net

import java.io.File
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
        for ((from, location) in listOf(
            https to "http://example.org/downgrade",
            https to "https://127.0.0.1/internal.png",
            http to "http://127.0.0.1/internal.png",
            http to "http://localhost/internal.png",
            http to "https://user:pass@example.org/x.png",
        )) {
            try {
                GuardedImageNetwork.redirectTarget(from, location)
                fail("expected redirect rejection for $location")
            } catch (_: IOException) {
                // expected
            }
        }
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

            // Redirect to a private literal must fail before writing.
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
            try {
                GuardedImageNetwork.downloadToFile(
                    "https://example.com/a.png", File(dir, "redirect.img"), client = redirectPrivate,
                )
                fail("expected redirect rejection")
            } catch (_: IOException) {
                // expected
            }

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
            try {
                GuardedImageNetwork.downloadToFile(
                    "https://example.com/a.png", File(dir, "missing.img"), client = notFound,
                )
                fail("expected HTTP failure")
            } catch (_: IOException) {
                // expected
            }

            // HTML response is rejected.
            val html = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("<html>nope</html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }.build()
            try {
                GuardedImageNetwork.downloadToFile(
                    "https://example.com/a.png", File(dir, "html.img"), client = html,
                )
                fail("expected content-type rejection")
            } catch (_: IOException) {
                // expected
            }

            // Oversized response is rejected.
            try {
                GuardedImageNetwork.downloadToFile(
                    "https://example.com/a.png", File(dir, "big.img"), maxBytes = 4, client = pngClient,
                )
                fail("expected size rejection")
            } catch (_: IOException) {
                // expected
            }

            // Private literal source itself is rejected before any call.
            try {
                GuardedImageNetwork.downloadToFile(
                    "http://127.0.0.1/a.png", File(dir, "private.img"), client = pngClient,
                )
                fail("expected private source rejection")
            } catch (_: IOException) {
                // expected
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
