package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer
import me.rerere.rikkahub.data.ai.mcp.control.serverViewEnvelope
import me.rerere.rikkahub.data.ai.approval.redactReviewText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpRedactionTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `mcp config toString masks headers oauth env and URL query secrets`() {
        val config = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(
                name = "demo",
                headers = listOf("Authorization" to "Bearer SECRET_HEADER", "X-Goog-Api-Key" to "SECRET_GOOG_KEY"),
                oauth = McpOAuthState(
                    enabled = true,
                    clientSecret = "SECRET_CLIENT",
                    accessToken = "SECRET_ACCESS",
                    refreshToken = "SECRET_REFRESH",
                ),
            ),
            url = "https://user:SECRET_URL_PW@example.com/mcp?token=SECRET_QUERY&ok=1",
        )
        val rendered = config.toString()
        assertFalse(rendered.contains("SECRET_HEADER"))
        assertFalse(rendered.contains("SECRET_GOOG_KEY"))
        assertFalse(rendered.contains("SECRET_CLIENT"))
        assertFalse(rendered.contains("SECRET_ACCESS"))
        assertFalse(rendered.contains("SECRET_REFRESH"))
        assertFalse(rendered.contains("SECRET_URL_PW"))
        assertFalse(rendered.contains("SECRET_QUERY"))

        val stdio = McpServerConfig.StdioTransportServer(
            workspaceId = "ws",
            command = "/bin/server --token CMD_SECRET --password=CMD_SECRET_EQ",
            args = listOf("--port", "8080", "--token", "ARG_SECRET", "--api-key=ARG_SECRET_EQ"),
            env = mapOf("GITHUB_TOKEN" to "SECRET_ENV_VALUE"),
            commonOptions = McpCommonOptions(name = "stdio"),
        )
        val stdioRendered = stdio.toString()
        for (secret in listOf("SECRET_ENV_VALUE", "CMD_SECRET", "CMD_SECRET_EQ", "ARG_SECRET", "ARG_SECRET_EQ")) {
            assertFalse("stdio toString leaked $secret: $stdioRendered", stdioRendered.contains(secret))
        }
        assertTrue(stdioRendered.contains("GITHUB_TOKEN=***"))
        assertTrue("debug readability keeps non-sensitive args", stdioRendered.contains("--port"))
        assertTrue(stdioRendered.contains("8080"))

        val serverView = serverViewEnvelope(stdio, null).toString()
        for (secret in listOf("CMD_SECRET", "CMD_SECRET_EQ", "ARG_SECRET", "ARG_SECRET_EQ")) {
            assertFalse("serverViewEnvelope leaked $secret: $serverView", serverView.contains(secret))
        }
        assertTrue(serverView.contains("--port"))
        assertTrue(serverView.contains("8080"))

        val remote = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = "remote"),
            url = "https://user:SECRET_USERINFO@example.com/mcp?token=SECRET_URL_TOKEN&key=SECRET_URL_KEY&ok=1",
        )
        val remoteView = serverViewEnvelope(remote, null).toString()
        for (secret in listOf("SECRET_USERINFO", "SECRET_URL_TOKEN", "SECRET_URL_KEY")) {
            assertFalse("serverViewEnvelope leaked $secret: $remoteView", remoteView.contains(secret))
        }
        assertTrue(remoteView.contains("ok=1"))
    }

    @Test
    fun `mcp URL query redaction covers standalone key parameter`() {
        val config = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = "vertex"),
            url = "https://example.com/mcp?key=SECRET_QUERY_KEY&ok=1",
        )
        val rendered = config.toString()
        assertFalse(rendered.contains("SECRET_QUERY_KEY"))
        assertTrue(rendered.contains("key=***"))
        assertTrue(rendered.contains("ok=1"))
    }

    @Test
    fun `approval renderer redacts URLs stdio args and env values`() {
        val rendered = McpApprovalRenderer.render(
            "mcp_add",
            obj(
                """
                {
                  "name": "remote",
                  "transport": "streamable_http",
                  "url": "https://user:SECRET_USERINFO@example.com/mcp?token=SECRET_TOKEN&ok=1",
                  "headers": [{"name":"Authorization","value":"Bearer SECRET_HEADER"}]
                }
                """.trimIndent()
            )
        )
        assertNotNull(rendered)
        assertFalse(rendered!!.contains("SECRET_USERINFO"))
        assertFalse(rendered.contains("SECRET_TOKEN"))
        assertFalse(rendered.contains("SECRET_HEADER"))
        assertTrue(rendered.contains("***@example.com"))
        assertTrue(rendered.contains("ok=1"))

        val stdioRendered = McpApprovalRenderer.render(
            "mcp_add",
            obj(
                """
                {
                  "name": "local",
                  "transport": "stdio",
                  "workspace_id": "ws",
                  "command": "/usr/bin/server --password SECRET_CMD",
                  "args": ["--port", "8080", "--token", "SECRET_ARG", "--api-key=SECRET_KEY_EQ"],
                  "cwd": "/workspace",
                  "env": {"GITHUB_TOKEN": "SECRET_ENV"}
                }
                """.trimIndent()
            )
        )
        assertNotNull(stdioRendered)
        assertFalse(stdioRendered!!.contains("SECRET_CMD"))
        assertFalse(stdioRendered.contains("SECRET_ARG"))
        assertFalse(stdioRendered.contains("SECRET_KEY_EQ"))
        assertFalse(stdioRendered.contains("SECRET_ENV"))
        assertTrue(stdioRendered.contains("--password"))
        assertTrue(stdioRendered.contains("--port"))
        assertTrue(stdioRendered.contains("8080"))
    }

    @Test
    fun `server view error and approval message redact all urls and tokens`() {
        val config = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = "errsrv"),
            url = "https://ok.example.com/mcp",
        )
        val message = "connect https://u1:SECRET_A@a.example.com/p?token=SECRET_B failed; " +
            "retry https://u2:SECRET_C@b.example.com/q?api_key=SECRET_D Bearer SECRET_E"
        val secrets = listOf("SECRET_A", "SECRET_B", "SECRET_C", "SECRET_D", "SECRET_E")
        val view = serverViewEnvelope(config, McpStatus.Error(message)).toString()
        for (secret in secrets) {
            assertFalse("serverViewEnvelope leaked $secret: $view", view.contains(secret))
        }
        val rendered = McpApprovalRenderer.redactMessage(message)
        for (secret in secrets) {
            assertFalse("redactMessage leaked $secret: $rendered", rendered.contains(secret))
        }
        assertTrue(rendered.contains("a.example.com"))
        assertTrue(rendered.contains("b.example.com"))
    }

    @Test
    fun `decision model redaction masks JSON colon keys and sensitive header lines`() {
        val text = """
            {"apiKey":"sk-secret","key":"secret-key-json","note":"keep"}
            Cookie: session=secret-cookie
            X-API-Key: secret-header-key
            Authorization: Bearer secret-bearer
            https://vertex.example/v1/models?key=secret-vertex-key&alt=sse
        """.trimIndent()
        val redacted = redactReviewText(text)
        assertFalse(redacted.contains("sk-secret"))
        assertFalse(redacted.contains("secret-key-json"))
        assertFalse(redacted.contains("session=secret-cookie"))
        assertFalse(redacted.contains("secret-header-key"))
        assertFalse(redacted.contains("secret-bearer"))
        assertFalse(redacted.contains("secret-vertex-key"))
        assertTrue(redacted.contains("\"note\":\"keep\""))
        assertTrue(redacted.contains("X-API-Key: [REDACTED]"))
        assertTrue(redacted.contains("alt=sse"))
    }
}
