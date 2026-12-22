package me.rerere.rikkahub.data.ai.mcp.control

import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpControlValidationSafetyTest {
    @Test
    fun `mcp validation rejects NUL and control characters in headers and env-like values`() {
        for (value in listOf("ok\u0000bad", "ok\r\nbad", "ok\u0007bad", "ok\u007fbad")) {
            val result = McpControlValidation.validateHeaders(listOf("X-Test" to value))
            assertTrue(result is McpControlValidation.Result.Reject)
        }
        assertTrue(McpControlValidation.validateHeaders(listOf("X-Test" to "ok\tvalue")) is McpControlValidation.Result.Ok)
    }

    @Test
    fun `mcp config toString masks secrets in common options and stdio env`() {
        val common = McpCommonOptions(
            name = "srv",
            headers = listOf("Authorization" to "Bearer abc-def"),
            oauth = null,
        )
        assertFalse(common.toString().contains("abc-def"))
        val stdio = McpServerConfig.StdioTransportServer(
            commonOptions = common,
            workspaceId = "w",
            command = "node",
            env = mapOf("TOKEN" to "env-secret"),
        )
        assertFalse(stdio.toString().contains("env-secret"))
    }
}
