package me.rerere.rikkahub.data.sync.s3

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class S3ClientSafetyTest {
    @Test
    fun `S3 object reads are bounded`() {
        val payload = ByteArray(64) { it.toByte() }
        assertArrayEquals(payload, readS3ObjectBytes(ByteArrayInputStream(payload), maxBytes = 64))
        assertThrows(IllegalStateException::class.java) {
            readS3ObjectBytes(ByteArrayInputStream(payload), maxBytes = 63)
        }
    }

    @Test
    fun `bounded S3 response text rejects oversized bodies with a clear label`() {
        val payload = ByteArray(64) { it.toByte() }
        assertEquals(64, readBoundedS3Bytes(ByteArrayInputStream(payload), maxBytes = 64, label = "XML").size)
        val error = assertThrows(IllegalStateException::class.java) {
            readBoundedS3Bytes(ByteArrayInputStream(payload), maxBytes = 63, label = "S3 list XML")
        }
        assertTrue(error.message.orEmpty().contains("S3 list XML"))
        assertTrue(error.message.orEmpty().contains("63"))
    }

    @Test
    fun `S3 download helper enforces byte cap and cleans temp file on failure`() {
        val dir = Files.createTempDirectory("s3-download-test").toFile()
        try {
            val target = File(dir, "target.zip")
            target.writeBytes(byteArrayOf(1, 2, 3))
            assertThrows(IllegalStateException::class.java) {
                writeS3DownloadToFile(
                    input = ByteArrayInputStream(ByteArray(128)),
                    targetFile = target,
                    maxBytes = 64,
                )
            }
            assertArrayEquals(
                "failed download must leave the existing target untouched",
                byteArrayOf(1, 2, 3),
                target.readBytes(),
            )
            assertEquals(
                "failed download must clean its temporary file",
                listOf("target.zip"),
                dir.list()!!.sorted(),
            )

            val payload = ByteArray(64) { it.toByte() }
            assertEquals(64L, writeS3DownloadToFile(ByteArrayInputStream(payload), target, maxBytes = 64))
            assertArrayEquals(payload, target.readBytes())
            assertEquals(listOf("target.zip"), dir.list()!!.sorted())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `S3 config splits host and basePath from endpoint URL for signing`() {
        val config = S3Config(
            endpoint = "https://minio.example.com:9000/prefix",
            accessKeyId = "ak",
            secretAccessKey = "sk",
            bucket = "bucket",
        )
        assertEquals("minio.example.com:9000", config.host)
        assertEquals("/prefix", config.basePath)
        assertEquals("https", config.scheme)
        assertNull(config.validateEndpoint())
    }

    @Test
    fun `S3 endpoint validation requires https for non-local hosts unless explicitly opted in`() {
        assertNull(validateS3Endpoint("https://minio.example.com:9000/prefix", allowInsecureHttp = false))
        assertNull(validateS3Endpoint("HTTPS://minio.example.com:9000/prefix", allowInsecureHttp = false))
        assertNull(validateS3Endpoint("http://localhost:9000", allowInsecureHttp = false))
        assertNull(validateS3Endpoint("http://127.0.0.1:9000", allowInsecureHttp = false))
        assertNull(validateS3Endpoint("http://[::1]:9000", allowInsecureHttp = false))
        assertNull(validateS3Endpoint("http://minio.example.com:9000", allowInsecureHttp = true))

        assertEquals(
            S3EndpointError.HTTPS_REQUIRED,
            validateS3Endpoint("http://minio.example.com:9000", allowInsecureHttp = false),
        )
        assertEquals(S3EndpointError.EMPTY, validateS3Endpoint("   ", allowInsecureHttp = false))
        assertEquals(S3EndpointError.INVALID_URL, validateS3Endpoint("ftp://example.com", allowInsecureHttp = false))
        assertEquals(S3EndpointError.INVALID_URL, validateS3Endpoint("not-a-url", allowInsecureHttp = false))
        assertEquals(
            S3EndpointError.INVALID_URL,
            validateS3Endpoint("https://user:pass@example.com", allowInsecureHttp = false),
        )
        assertEquals(
            S3EndpointError.INVALID_URL,
            validateS3Endpoint("https://example.com?x=1", allowInsecureHttp = false),
        )
    }

    @Test
    fun `S3 endpoint guard rejects insecure non-local endpoint before making a request`() {
        val config = S3Config(
            endpoint = "http://s3.example.com",
            accessKeyId = "ak",
            secretAccessKey = "sk",
            bucket = "bucket",
        )
        val failure = runCatching { config.requireValidEndpoint() }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("https"))
    }

    @Test
    fun `AWS signature refuses insecure endpoint unless loopback or opted in`() {
        val base = S3Config(
            endpoint = "https://minio.example.com:9000",
            accessKeyId = "ak",
            secretAccessKey = "sk",
            bucket = "bucket",
        )
        assertThrows(IllegalArgumentException::class.java) {
            AwsSignatureV4.sign(
                config = base.copy(endpoint = "http://s3.example.com"),
                method = "GET",
                path = "/",
            )
        }
        val loopback = AwsSignatureV4.sign(
            config = base.copy(endpoint = "http://127.0.0.1:9000"),
            method = "GET",
            path = "/",
        )
        assertTrue(loopback.url.startsWith("http://127.0.0.1:9000/bucket/"))
        val optedIn = AwsSignatureV4.sign(
            config = base.copy(endpoint = "http://s3.example.com", allowInsecureHttp = true),
            method = "GET",
            path = "/",
        )
        assertTrue(optedIn.url.startsWith("http://s3.example.com/bucket/"))
    }
}
