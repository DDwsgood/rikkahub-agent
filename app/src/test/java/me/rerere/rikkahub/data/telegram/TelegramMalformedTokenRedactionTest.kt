package me.rerere.rikkahub.data.telegram

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class TelegramMalformedTokenRedactionTest {

    private fun newClient(
        tokenProvider: () -> String,
        proxyConfigProvider: () -> TelegramBotConfig = { TelegramBotConfig() },
    ): TelegramBotClient = TelegramBotClient(
        tokenProvider = tokenProvider,
        proxyConfigProvider = proxyConfigProvider,
        clientFactory = { TelegramHttpClients(OkHttpClient(), OkHttpClient()) },
        registerClient = {},
        unregisterClient = {},
    )

    @Test
    fun `valid token format accepts BotFather shape`() {
        assertTrue(isValidTelegramBotToken("1234567890:ABCdefGHIjklMNOpqrSTUvwxYZ_abc-def"))
        assertTrue(isValidTelegramBotToken("1:a_B-9"))
    }

    @Test
    fun `malformed tokens including whitespace newline control and non-ascii are rejected`() {
        val malformed = listOf(
            "",
            " ",
            "123456:abc def",
            "123456:abc\n",
            "\n123456:abc",
            "123456:abc\tdef",
            "123456:abc\u0000def",
            "123456:abc/def",
            "abc:def",
            "123456",
            "123456:",
            ":abcdef",
            "123456:abc:d",
            "１２３:abc",
            "123456:abc\u00e9",
        )
        malformed.forEach { token ->
            assertFalse("expected invalid: ${token.take(20)}", isValidTelegramBotToken(token))
        }
    }

    @Test
    fun `malformed provider token fails before URL construction and exception never contains token`() = runBlocking {
        val malformed = "1234567890:bad token\nwith secret"
        val requestedUrls = mutableListOf<String>()
        val intercepted = OkHttpClient.Builder().addInterceptor { chain ->
            requestedUrls += chain.request().url.toString()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"ok":true,"result":{}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val client = TelegramBotClient(
            tokenProvider = { malformed },
            proxyConfigProvider = { TelegramBotConfig() },
            clientFactory = { TelegramHttpClients(intercepted, intercepted) },
            registerClient = {},
            unregisterClient = {},
        )
        try {
            val error = runCatching { client.getMe() }.exceptionOrNull()
            assertTrue("expected format exception, got $error", error is TelegramTokenFormatException)
            val err = error!!
            assertFalse(err.message.orEmpty().contains("bad token"))
            assertFalse(err.message.orEmpty().contains(malformed))
            assertFalse(err.toString().contains(malformed))
            assertTrue("malformed token must never reach OkHttp", requestedUrls.isEmpty())
        } finally {
            intercepted.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `valid token and explicit override build normal request URLs`() = runBlocking {
        val providerToken = "111111111:VALID_PROVIDER_TOKEN_123456"
        val overrideToken = "222222222:VALID_OVERRIDE_TOKEN_123456"
        val requestedUrls = mutableListOf<String>()
        val intercepted = OkHttpClient.Builder().addInterceptor { chain ->
            requestedUrls += chain.request().url.toString()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"ok":true,"result":{"id":222,"username":"test_bot"}}"""
                    .toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val client = TelegramBotClient(
            tokenProvider = { providerToken },
            proxyConfigProvider = { TelegramBotConfig() },
            clientFactory = { TelegramHttpClients(intercepted, intercepted) },
            registerClient = {},
            unregisterClient = {},
        )
        try {
            val plain = client.getMe()
            assertEquals("test_bot", plain["username"]?.jsonPrimitive?.content)
            val verified = client.getMe(tokenOverride = overrideToken)
            assertEquals("test_bot", verified["username"]?.jsonPrimitive?.content)
            assertEquals(
                listOf(
                    "https://api.telegram.org/bot$providerToken/getMe",
                    "https://api.telegram.org/bot$overrideToken/getMe",
                ),
                requestedUrls,
            )
        } finally {
            intercepted.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun `malformed explicit override token fails and never leaks either token`() = runBlocking {
        val validProviderToken = "111111111:VALID_PROVIDER_SECRET_1234567890"
        val malformedOverride = "222222222:broken override token"
        val client = newClient(tokenProvider = { validProviderToken })

        val error = runCatching { client.getMe(tokenOverride = malformedOverride) }.exceptionOrNull()
        assertTrue(error is TelegramTokenFormatException)
        val err = error!!
        assertFalse(err.message.orEmpty().contains(malformedOverride))
        assertFalse(err.message.orEmpty().contains(validProviderToken))
    }

    @Test
    fun `malformed token rejected for downloadFile before URL construction`() = runBlocking {
        val malformed = "1234567890:bad\ntoken"
        val client = newClient(tokenProvider = { malformed })
        val dir = java.nio.file.Files.createTempDirectory("telegram-download-test").toFile()
        try {
            val error = runCatching {
                client.downloadFile("documents/file.bin", File(dir, "out.bin"))
            }.exceptionOrNull()
            assertTrue("expected format exception, got $error", error is TelegramTokenFormatException)
            val err = error!!
            assertFalse(err.message.orEmpty().contains("bad"))
            assertFalse(err.message.orEmpty().contains(malformed))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `redactTelegramThrowable scrubs message and recursive cause chain preserving api code`() {
        val token = "1234567890:SUPERSECRETTOKEN_abcdef"
        val root = IllegalStateException("root cause at https://api.telegram.org/bot$token/getMe")
        val io = IOException("inner io error for $token", root)
        val original = TelegramApiException(
            errorCode = 500,
            description = "server said $token",
            retryAfterSec = 3,
            cause = io,
        )

        val safe = redactTelegramThrowable(original, listOf(token))
        assertTrue(safe is TelegramApiException)
        val apiSafe = safe as TelegramApiException
        assertEquals(500, apiSafe.errorCode)
        assertEquals(3, apiSafe.retryAfterSec ?: -1)
        assertFalse(apiSafe.description.contains(token))
        assertFalse(apiSafe.message.orEmpty().contains(token))
        assertFalse(apiSafe.message.orEmpty().contains("SUPERSECRET"))
        assertFalse(apiSafe.cause?.message.orEmpty().contains(token))
        assertFalse(apiSafe.cause?.cause?.message.orEmpty().contains(token))
        assertFalse(apiSafe.cause?.message.orEmpty().contains("SUPERSECRET"))
        assertFalse(apiSafe.cause?.cause?.message.orEmpty().contains("SUPERSECRET"))
    }

    @Test
    fun `redactTelegramThrowable recurses through suppressed exceptions preserving types and cause`() {
        val token = "1234567890:SUPPRESSED_SECRET_TOKEN_abcdef"
        val cause = IllegalArgumentException("cause $token")
        val suppressedIo = IOException("suppressed io $token")
        val suppressedRoot = IllegalStateException("suppressed root $token")
        suppressedIo.addSuppressed(suppressedRoot)
        val original = IOException("outer $token", cause)
        original.addSuppressed(suppressedIo)

        val safe = redactTelegramThrowable(original, listOf(token))
        assertTrue(safe is IOException)
        assertFalse(safe.message.orEmpty().contains("SUPPRESSED_SECRET"))
        assertTrue(safe.cause is IllegalArgumentException)
        assertTrue("suppressed exception must be copied", safe.suppressed.isNotEmpty())
        val safeSuppressed = safe.suppressed.single()
        assertTrue("suppressed IOException type preserved", safeSuppressed is IOException)
        assertFalse(safeSuppressed.message.orEmpty().contains("SUPPRESSED_SECRET"))
        assertTrue("nested suppressed cause preserved", safeSuppressed.suppressed.single() is IllegalStateException)
        assertFalse(safeSuppressed.suppressed.single().message.orEmpty().contains("SUPPRESSED_SECRET"))
        assertTrue(safe.suppressed.none { it === suppressedIo })
    }

    @Test
    fun `redactTelegramSecrets scrubs malformed urls with spaces slashes and unicode tails`() {
        val spaced = redactTelegramSecrets(
            "unexpected url: https://api.telegram.org/bot123:abc defSECRET/getMe",
            emptyList(),
        ) ?: ""
        assertFalse(spaced.contains("123:abc"))
        assertFalse(spaced.contains("defSECRET"))
        assertTrue(spaced.contains("https://api.telegram.org/bot***REDACTED***/getMe"))

        val slashed = redactTelegramSecrets(
            "https://api.telegram.org/bot123:abc/defSECRET/getMe",
            emptyList(),
        ) ?: ""
        assertFalse(slashed.contains("abc/defSECRET"))
        assertFalse(slashed.contains("defSECRET"))
        assertTrue(slashed.contains("/getMe"))

        val unicode = redactTelegramSecrets(
            "https://api.telegram.org/bot123:abc\u00e9SECRET/sendMessage",
            emptyList(),
        ) ?: ""
        assertFalse(unicode.contains("abc\u00e9SECRET"))
        assertFalse(unicode.contains("SECRET"))
        assertTrue(unicode.contains("/sendMessage"))

        val noMethod = redactTelegramSecrets(
            "https://api.telegram.org/bot123:abc defSECRET",
            emptyList(),
        ) ?: ""
        assertFalse(noMethod.contains("defSECRET"))
        assertFalse(noMethod.contains("123:abc"))

        val fileSlash = redactTelegramSecrets(
            "https://api.telegram.org/file/bot123:abc/defSECRET/file.jpg",
            emptyList(),
        ) ?: ""
        assertFalse(fileSlash.contains("defSECRET"))
        assertFalse(fileSlash.contains("123:abc"))
        assertTrue(fileSlash.contains("***REDACTED***"))

        val fileSpace = redactTelegramSecrets(
            "https://api.telegram.org/file/bot123:abc defSECRET/file.jpg",
            emptyList(),
        ) ?: ""
        assertFalse(fileSpace.contains("defSECRET"))
        assertFalse(fileSpace.contains("123:abc"))

        val cleanFile = redactTelegramSecrets(
            "https://api.telegram.org/file/bot123456:VALID_TOKEN_SECRET_ABCDEF/documents/file.bin",
            emptyList(),
        ) ?: ""
        assertFalse(cleanFile.contains("VALID_TOKEN_SECRET"))
        assertTrue(cleanFile.contains("/documents/file.bin"))

        val methodSuffix = redactTelegramSecrets(
            "https://api.telegram.org/bot123456:VALID_TOKEN_SECRET_ABCDEF/getMe/defSECRET?x=hidden",
            emptyList(),
        ) ?: ""
        assertFalse("method suffix must be dropped: $methodSuffix", methodSuffix.contains("defSECRET"))
        assertFalse(methodSuffix.contains("hidden"))
        assertFalse(methodSuffix.contains("VALID_TOKEN_SECRET"))
        assertTrue(methodSuffix.contains("/getMe"))
        assertTrue(methodSuffix.contains("***REDACTED***"))

        val fileArbitraryName = redactTelegramSecrets(
            "https://api.telegram.org/file/bot123456:VALID_TOKEN_SECRET_ABCDEF/documents/defSECRET.jpg",
            emptyList(),
        ) ?: ""
        assertFalse("arbitrary file name must not survive: $fileArbitraryName", fileArbitraryName.contains("defSECRET"))
        assertFalse(fileArbitraryName.contains("VALID_TOKEN_SECRET"))

        val fileNestedPath = redactTelegramSecrets(
            "https://api.telegram.org/file/bot123456:VALID_TOKEN_SECRET_ABCDEF/documents/extra/file_1.pdf",
            emptyList(),
        ) ?: ""
        assertFalse("extra path segment must not survive: $fileNestedPath", fileNestedPath.contains("file_1.pdf"))

        val fileQuery = redactTelegramSecrets(
            "https://api.telegram.org/file/bot123456:VALID_TOKEN_SECRET_ABCDEF/documents/file_1.pdf?secret=abc",
            emptyList(),
        ) ?: ""
        assertFalse("file query must not survive: $fileQuery", fileQuery.contains("secret=abc"))

        val fileDocumentedShape = redactTelegramSecrets(
            "https://api.telegram.org/file/bot123456:VALID_TOKEN_SECRET_ABCDEF/documents/file_42.pdf",
            emptyList(),
        ) ?: ""
        assertTrue(fileDocumentedShape.contains("/documents/file_42.pdf"))
        assertFalse(fileDocumentedShape.contains("VALID_TOKEN_SECRET"))
    }

    @Test
    fun `redactTelegramThrowable preserves IOException type and scrubs known token`() {
        val token = "1234567890:SECRET_TOKEN_1234567890"
        val original = IOException("failed $token", IllegalArgumentException("arg $token"))

        val safe = redactTelegramThrowable(original, listOf(token))
        assertTrue(safe is IOException)
        assertFalse(safe.message.orEmpty().contains(token))
        assertTrue(safe.cause is IllegalArgumentException)
        assertFalse(safe.cause?.message.orEmpty().contains(token))
    }

    @Test
    fun `client sanitized error text masks tokens in api exception and generic messages`() {
        val token = "1234567890:SECRET_TOKEN_1234567890"
        val client = newClient(tokenProvider = { token })

        val apiError = client.sanitizedErrorMessage(TelegramApiException(400, "bad request to bot$token"))
        assertFalse(apiError.contains(token))
        val generic = client.sanitizedErrorMessage(IOException("boom $token"))
        assertFalse(generic.contains(token))
        val text = client.sanitizedText("url /bot$token/getMe") ?: ""
        assertFalse(text.contains(token))
    }

    @Test
    fun `redactTelegramSecrets does not clobber ordinary api error prose`() {
        val msg = "Telegram API 401: Unauthorized"
        assertEquals(msg, redactTelegramSecrets(msg, emptyList()))
    }

    @Test
    fun `redactTelegramSecrets scrubs malformed bot url paths without known secret list`() {
        val msg = "unexpected url: https://api.telegram.org/bot123:abc def/getMe"
        val redacted = redactTelegramSecrets(msg, emptyList()) ?: ""
        assertFalse(redacted.contains("123:abc"))
        assertFalse(redacted.contains("abc def"))
        assertTrue(redacted.contains("***REDACTED***"))
    }
}
