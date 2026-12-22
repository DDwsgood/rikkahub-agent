package me.rerere.rikkahub.data.ai.mcp.control

import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpApprovalRendererTest {
    @Test
    fun `approval renderer never displays auth secrets in URL userinfo query token or stdio argv`() {
        val args = Json.parseToJsonElement(
            """
            {
              "transport": "stdio",
              "name": "srv",
              "workspace_id": "ws",
              "command": "/usr/bin/tool",
              "args": ["--token", "TOPSECRET", "--password=TOPSECRET2", "--url", "https://x.test/a?api_key=TOPSECRET3"],
              "env": {"SECRET_ENV": "TOPSECRET4"},
              "headers": [{"name": "Authorization", "value": "Bearer TOPSECRET5"}]
            }
            """.trimIndent()
        ).let { it as kotlinx.serialization.json.JsonObject }
        val rendered = McpApprovalRenderer.render("mcp_add", args)
        assertNotNull(rendered)
        for (secret in listOf("TOPSECRET", "TOPSECRET2", "TOPSECRET3", "TOPSECRET4", "TOPSECRET5")) {
            assertFalse("secret leaked: $secret", rendered!!.contains(secret))
        }
        assertTrue(rendered!!.contains("--token"))
    }

    @Test
    fun `transport is trimmed before rendering stdio command args and env`() {
        val args = Json.parseToJsonElement(
            """
            {
              "transport": "  stdio \t",
              "name": "srv",
              "workspace_id": "ws",
              "command": "/usr/bin/tool",
              "args": ["--port", "8080", "--token", "SECRET_ARG"],
              "cwd": "/workspace",
              "env": {"GITHUB_TOKEN": "SECRET_ENV"},
              "url": "https://should-not-render.example/mcp"
            }
            """.trimIndent()
        ).let { it as kotlinx.serialization.json.JsonObject }
        for (toolName in listOf("mcp_add", "mcp_update")) {
            val rendered = McpApprovalRenderer.render(toolName, args)
            assertNotNull(rendered)
            assertTrue(rendered!!.contains("Transport: stdio\n"))
            assertTrue(rendered.contains("Workspace: ws"))
            assertTrue(rendered.contains("Command: /usr/bin/tool"))
            assertTrue(rendered.contains("--port"))
            assertTrue(rendered.contains("8080"))
            assertTrue(rendered.contains("GITHUB_TOKEN = ***"))
            assertFalse("stdio render must not fall back to URL branch: $rendered", rendered.contains("URL:"))
            assertFalse(rendered.contains("SECRET_ARG"))
            assertFalse(rendered.contains("SECRET_ENV"))
        }
    }
}
