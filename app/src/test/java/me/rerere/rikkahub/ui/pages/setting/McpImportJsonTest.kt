package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpOAuthState
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpImportJsonTest {

    @Test
    fun `failed entry does not reserve its name for a later valid entry`() {
        val json = """
            {"mcpServers": {
              "shared": {"type": "sse", "url": "ftp://invalid.example/mcp"},
              "SHARED": {"url": "https://example.com/mcp"}
            }}
        """.trimIndent()
        val result = McpJsonImporter().parse(json)

        assertEquals(1, result.configs.size)
        assertEquals("SHARED", result.configs.single().commonOptions.name)
        assertTrue(result.issues.any { it is McpImportIssue.InvalidUrl })
        assertFalse(
            "a rejected entry must not cause a false DuplicateName issue",
            result.issues.any { it is McpImportIssue.DuplicateName },
        )
    }

    @Test
    fun `failed entry with thrown validation error does not reserve its name`() {
        val json = """
            {"mcpServers": {
              "svc": {"url": "https://example.com/ok", "headers": "not-an-object"},
              "SVC": {"url": "https://example.com/valid"}
            }}
        """.trimIndent()
        val result = McpJsonImporter().parse(json)

        assertEquals(1, result.configs.size)
        assertEquals("SVC", result.configs.single().commonOptions.name)
        assertEquals("https://example.com/valid", (result.configs.single() as McpServerConfig.StreamableHTTPServer).url)
        assertTrue(result.issues.any { it is McpImportIssue.InvalidFields })
        assertFalse(result.issues.any { it is McpImportIssue.DuplicateName })
    }

    @Test
    fun `successfully parsed duplicate names are still rejected case-insensitively`() {
        val json = """
            {"mcpServers": {
              "dup": {"url": "https://example.com/first"},
              "DUP": {"url": "https://example.com/second"}
            }}
        """.trimIndent()
        val result = McpJsonImporter().parse(json)

        assertEquals(1, result.configs.size)
        val config = result.configs.single() as McpServerConfig.StreamableHTTPServer
        assertEquals("dup", config.commonOptions.name)
        assertEquals("https://example.com/first", config.url)
        assertEquals(1, result.issues.count { it is McpImportIssue.DuplicateName })
    }

    @Test
    fun `existing configured names still block imports before parsing`() {
        val json = """
            {"mcpServers": {
              "TAKEN": {"url": "not a url"}
            }}
        """.trimIndent()
        val result = McpJsonImporter(existingNames = setOf("taken")).parse(json)

        assertTrue(result.configs.isEmpty())
        assertEquals(1, result.issues.count { it is McpImportIssue.DuplicateName })
        assertFalse(result.issues.any { it is McpImportIssue.InvalidUrl })
    }

    @Test
    fun `export round trip preserves disabled server and tool configuration`() {
        val workspaceId = "33333333-3333-4333-8333-333333333333"
        val tools = listOf(
            McpTool(enable = false, name = "search", description = "server cached", needsApproval = true),
            McpTool(enable = true, name = "fetch", description = null, needsApproval = false),
            McpTool(enable = false, name = "write", needsApproval = true),
        )
        val configs = listOf(
            McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(
                    enable = false,
                    name = "remote",
                    headers = listOf("Authorization" to "Bearer token"),
                    tools = tools,
                    oauth = McpOAuthState(
                        enabled = true,
                        clientId = "client",
                        clientSecret = "top-secret-client",
                        accessToken = "top-secret-token",
                        refreshToken = "top-secret-refresh",
                    ),
                ),
                url = "https://example.com/mcp",
            ),
            McpServerConfig.SseTransportServer(
                commonOptions = McpCommonOptions(enable = true, name = "events"),
                url = "https://example.com/sse",
            ),
            McpServerConfig.StdioTransportServer(
                commonOptions = McpCommonOptions(
                    enable = true,
                    name = "local",
                    tools = listOf(McpTool(enable = false, name = "tool1", needsApproval = true)),
                ),
                workspaceId = workspaceId,
                command = "node",
                args = listOf("server.js", "--flag"),
                cwd = "subdir",
                env = mapOf("TOKEN" to "env-value"),
            ),
        )

        val importer = McpJsonImporter(
            defaultWorkspaceId = workspaceId,
            validWorkspaceIds = setOf(workspaceId),
        )
        val exported = importer.export(configs)
        assertFalse("OAuth client secret must not be exported", exported.contains("top-secret-client"))
        assertFalse("OAuth access token must not be exported", exported.contains("top-secret-token"))
        assertFalse("OAuth refresh token must not be exported", exported.contains("top-secret-refresh"))

        val parsed = importer.parse(exported)
        assertTrue("unexpected issues: ${parsed.issues}", parsed.issues.isEmpty())
        assertEquals(3, parsed.configs.size)

        val remote = parsed.configs.filterIsInstance<McpServerConfig.StreamableHTTPServer>().single()
        assertFalse("disabled server must stay disabled", remote.commonOptions.enable)
        assertEquals("remote", remote.commonOptions.name)
        assertEquals("https://example.com/mcp", remote.url)
        assertEquals(listOf("Authorization" to "Bearer token"), remote.commonOptions.headers)
        assertNull("OAuth state is not portable and must not be re-imported", remote.commonOptions.oauth)
        assertEquals(3, remote.commonOptions.tools.size)
        assertEquals(listOf("search", "fetch", "write"), remote.commonOptions.tools.map { it.name })
        assertEquals(listOf(false, true, false), remote.commonOptions.tools.map { it.enable })
        assertEquals(listOf(true, false, true), remote.commonOptions.tools.map { it.needsApproval })

        val events = parsed.configs.filterIsInstance<McpServerConfig.SseTransportServer>().single()
        assertTrue(events.commonOptions.enable)
        assertEquals("events", events.commonOptions.name)
        assertTrue(events.commonOptions.tools.isEmpty())

        val local = parsed.configs.filterIsInstance<McpServerConfig.StdioTransportServer>().single()
        assertTrue(local.commonOptions.enable)
        assertEquals(workspaceId, local.workspaceId)
        assertEquals("node", local.command)
        assertEquals(listOf("server.js", "--flag"), local.args)
        assertEquals("subdir", local.cwd)
        assertEquals(mapOf("TOKEN" to "env-value"), local.env)
        assertEquals(listOf(McpTool(enable = false, name = "tool1", needsApproval = true)), local.commonOptions.tools)
    }

    @Test
    fun `parse imports server enabled and tool flags from exported schema`() {
        val json = """
            {"mcpServers": {
              "disabled": {
                "enabled": false,
                "type": "streamable_http",
                "url": "https://example.com/mcp",
                "tools": [
                  {"name": "alpha", "enabled": false, "needs_approval": true},
                  {"name": "beta", "enable": true, "needsApproval": true}
                ]
              }
            }}
        """.trimIndent()
        val result = McpJsonImporter().parse(json)

        assertTrue("unexpected issues: ${result.issues}", result.issues.isEmpty())
        val config = result.configs.single()
        assertFalse(config.commonOptions.enable)
        assertEquals(
            listOf(
                McpTool(enable = false, name = "alpha", needsApproval = true),
                McpTool(enable = true, name = "beta", needsApproval = true),
            ),
            config.commonOptions.tools,
        )
    }

    @Test
    fun `parse rejects malformed tool configuration with an issue instead of dropping it silently`() {
        val json = """
            {"mcpServers": {
              "badToolsType": {"url": "https://example.com/mcp", "tools": "nope"},
              "badToolEntry": {"url": "https://example.com/mcp", "tools": ["nope"]},
              "missingName": {"url": "https://example.com/mcp", "tools": [{"enabled": false}]},
              "duplicateName": {
                "url": "https://example.com/mcp",
                "tools": [{"name": "a"}, {"name": "a"}]
              },
              "valid": {"url": "https://example.com/valid"}
            }}
        """.trimIndent()
        val result = McpJsonImporter().parse(json)

        assertEquals(1, result.configs.size)
        assertEquals("valid", result.configs.single().commonOptions.name)
        assertEquals(4, result.issues.count { it is McpImportIssue.InvalidFields })
    }
}
