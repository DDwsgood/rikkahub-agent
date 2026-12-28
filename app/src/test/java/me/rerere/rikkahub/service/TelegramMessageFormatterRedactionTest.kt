package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-02 / P2-06: Telegram display formatters must never leak secrets from tool args or
 * outputs, and malformed/non-primitive tool JSON must never throw out of the render path.
 */
class TelegramMessageFormatterRedactionTest {

    private val telegramToken = "123456789:AAH_test_secret_token_abcdefghijklmnopqrstuv"

    private fun toolMessage(
        input: String,
        output: String,
        toolName: String = "telegram_set_token",
        toolCallId: String = "call_1",
    ): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = toolCallId,
                toolName = toolName,
                input = input,
                output = listOf(UIMessagePart.Text(output)),
            ),
        ),
    )

    @Test
    fun `formatArgsForDisplay redacts telegram_set_token while keeping key name`() {
        val input = """{"token":"$telegramToken"}"""
        val result = formatArgsForDisplay(input)
        assertTrue("field name should stay readable: $result", result.contains("token"))
        assertTrue("redaction marker expected: $result", result.contains("[REDACTED]"))
        assertFalse("telegram token must not leak", result.contains(telegramToken))
        assertFalse(result.contains("AAH_test_secret"))
    }

    @Test
    fun `formatArgsForDisplay redacts ssh password but preserves non-sensitive structure`() {
        val input = """{"host":"ssh.example.com","user":"root","password":"hunter2-ssh"}"""
        val result = formatArgsForDisplay(input)
        assertTrue(result.contains("host"))
        assertTrue(result.contains("ssh.example.com"))
        assertTrue(result.contains("user"))
        assertTrue(result.contains("password"))
        assertFalse("ssh password must not leak", result.contains("hunter2-ssh"))
    }

    @Test
    fun `formatArgsForDisplay redacts bearer and authorization headers`() {
        val input = """{"headers":[{"name":"Authorization","value":"Bearer tok_abcdef1234567890"}]}"""
        val result = formatArgsForDisplay(input)
        assertTrue(result.contains("Authorization"))
        assertFalse("bearer token must not leak", result.contains("tok_abcdef1234567890"))
        assertTrue(result.contains("[REDACTED]"))

        val raw = "curl -H 'Authorization: Bearer abcdef1234567890secret' https://example.com"
        val rawResult = formatArgsForDisplay(raw)
        assertFalse("raw bearer token must not leak: $rawResult", rawResult.contains("abcdef1234567890secret"))
    }

    @Test
    fun `formatArgsForDisplay redacts url userinfo and query secrets`() {
        val input = """{"url":"https://alice:s3cr3tPass@example.com/api?token=query-secret-123"}"""
        val result = formatArgsForDisplay(input)
        assertFalse("url password must not leak", result.contains("s3cr3tPass"))
        assertFalse("url username must not leak", result.contains("alice"))
        assertFalse("query secret must not leak", result.contains("query-secret-123"))
        assertTrue(result.contains("example.com"))
        assertTrue(result.contains("[REDACTED]"))
    }

    @Test
    fun `formatArgsForDisplay redacts PEM private keys`() {
        val pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEAsecretkeymaterial\n-----END RSA PRIVATE KEY-----"
        val jsonResult = formatArgsForDisplay("""{"private_key":"${pem.replace("\n", "\\n")}"}""")
        assertFalse(jsonResult.contains("MIIEowIBAAKCAQEAsecretkeymaterial"))
        assertTrue(jsonResult.contains("private_key"))

        val rawResult = formatArgsForDisplay(pem)
        assertFalse(rawResult.contains("MIIEowIBAAKCAQEAsecretkeymaterial"))
        assertTrue(rawResult.contains("[REDACTED_PRIVATE_KEY]"))
    }

    @Test
    fun `formatArgsForDisplay redacts embedded telegram token in command text`() {
        val input = """{"command":"some tool $telegramToken"}"""
        val result = formatArgsForDisplay(input)
        assertFalse(result.contains(telegramToken))
        assertTrue(result.contains("[REDACTED")) 
    }

    @Test
    fun `formatOutputForDisplay redacts before truncation`() {
        val output = """{"token":"$telegramToken","note":"safe"}"""
        val result = formatOutputForDisplay(output, executed = true)
        assertTrue(result.contains("token"))
        assertTrue(result.contains("safe"))
        assertFalse(result.contains("AAH_test_secret"))
    }

    @Test
    fun `assistantToolSummary redacts args and output secrets`() {
        val secret = "output-secret-token-1234567890"
        val message = toolMessage(
            input = """{"token":"$telegramToken"}""",
            output = """{"success":true,"stdout":"Authorization: Bearer $secret","password":"hunter2"}""",
        )
        val summary = assistantToolSummary(message)
        assertTrue(summary.contains("Tools used"))
        assertTrue(summary.contains("telegram_set_token"))
        assertFalse("args token leaked into summary", summary.contains(telegramToken))
        assertFalse("output bearer token leaked into summary", summary.contains(secret))
        assertFalse("output password leaked into summary", summary.contains("hunter2"))
        assertTrue(summary.contains("[REDACTED]"))
    }

    @Test
    fun `classifyToolOutput redacts secrets in error and stdout hints`() {
        val (errorIcon, errorHint) = classifyToolOutput(
            executed = true,
            raw = """{"error":"failed with Bearer $telegramToken"}""",
        )
        assertEquals("❌", errorIcon)
        assertFalse(errorHint.contains(telegramToken))
        assertFalse(errorHint.contains("AAH_test_secret"))

        val (_, stdoutHint) = classifyToolOutput(
            executed = true,
            raw = """{"stdout":"Authorization: Bearer secret-token-1234567890\nsecond"}""",
        )
        assertFalse(stdoutHint.contains("secret-token-1234567890"))
    }

    @Test
    fun `classifyToolOutput handles non primitive json values without throwing`() {
        val table = listOf(
            """{"error":{"code":"x","detail":"boom"}}""" to "❌",
            """{"error":["a","b"]}""" to "❌",
            """{"error":true}""" to "❌",
            """{"error":null,"result":"ok"}""" to "✅",
            """{"success":{"nested":true},"stdout":{"line":"x"}}""" to "✅",
            """{"exit_code":{"code":2},"stderr":"oops"}""" to "✅",
            """{"exit_code":2,"stderr":{"msg":"bad"}}""" to "⚠️",
            """{"count":3}""" to "✅",
            """{"success":false,"reason":{"why":"x"}}""" to "❌",
            """{"stdout":12345}""" to "✅",
            """{"file_path":["a","b"]}""" to "✅",
            """{"jobs":[1,2,3]}""" to "✅",
            """not json at all""" to "✅",
            """["array","root"]""" to "✅",
            """null""" to "✅",
            """true""" to "✅",
            """123""" to "✅",
        )
        for ((raw, expectedIcon) in table) {
            val result = runCatching { classifyToolOutput(executed = true, raw) }.getOrThrow()
            assertEquals("icon for $raw", expectedIcon, result.first)
        }
    }

    @Test
    fun `assistantToolSummary still builds for non primitive error output`() {
        val message = toolMessage(
            input = """{"error":{"code":"x"}}""",
            output = """{"error":{"token":"$telegramToken","code":"x"}}""",
            toolName = "mcp_custom",
        )
        val summary = assistantToolSummary(message)
        assertTrue(summary.contains("mcp_custom"))
        assertFalse(summary.contains(telegramToken))
        assertFalse(summary.contains("AAH_test_secret"))
    }

    @Test
    fun `plain fallback summary keeps tool names and never throws`() {
        val message = toolMessage(
            input = """{"token":"$telegramToken"}""",
            output = "done",
            toolName = "workspace_shell",
        )
        val fallback = plainAssistantToolSummary(message)
        assertTrue(fallback.contains("workspace_shell"))
        assertFalse(fallback.contains(telegramToken))
    }

    @Test
    fun `redactTelegramDisplay keeps invalid json readable and redacts assignments`() {
        val raw = """{not-json password=supersecret}"""
        val result = redactTelegramDisplay(raw)
        assertFalse(result.contains("supersecret"))
        assertTrue(result.contains("password"))
    }

    @Test
    fun `classifyToolOutput redacts full text before 80 char truncation`() {
        val bearerSecret = "Bearer SUPERSECRETBEARER_1234567890"
        val bearerRaw = "x".repeat(70) + " " + bearerSecret + " tail"
        val (_, bearerHint) = classifyToolOutput(executed = true, raw = bearerRaw)
        assertFalse("bearer token crossing the elide boundary leaked: $bearerHint", bearerHint.contains("SUPERSECRET"))
        // elideTelegramDisplay appends an ellipsis after the 80-char body.
        assertTrue("hint should stay bounded: ${bearerHint.length}", bearerHint.length <= 81)

        val token = "123456789:" + "A".repeat(25)
        val tokenRaw = "x".repeat(55) + " " + token
        val (_, tokenHint) = classifyToolOutput(executed = true, raw = tokenRaw)
        assertFalse("token crossing the elide boundary leaked: $tokenHint", tokenHint.contains("123456789:"))
        assertFalse(tokenHint.contains("A".repeat(15)))

        val assignmentRaw = "x".repeat(70) + " auth=boundary-secret-123"
        val (_, assignmentHint) = classifyToolOutput(executed = true, raw = assignmentRaw)
        assertFalse(assignmentHint.contains("boundary-secret-123"))
    }

    @Test
    fun `redactTelegramDisplay covers auth sig signature bearer keys and empty username userinfo`() {
        val json = """{"auth":"auth-secret","sig":"sig-secret","signature":"signature-secret","bearer":"bearer-secret","secretary":"keep-me"}"""
        val result = formatArgsForDisplay(json)
        assertFalse(result.contains("auth-secret"))
        assertFalse(result.contains("sig-secret"))
        assertFalse(result.contains("signature-secret"))
        assertFalse(result.contains("bearer-secret"))
        assertTrue("ordinary key secretary should not be redacted: $result", result.contains("keep-me"))

        val url = formatArgsForDisplay("https://:urlpass-secret@example.com/api")
        assertFalse("empty-username userinfo password must be redacted: $url", url.contains("urlpass-secret"))
        assertTrue(url.contains("example.com"))
    }
}
