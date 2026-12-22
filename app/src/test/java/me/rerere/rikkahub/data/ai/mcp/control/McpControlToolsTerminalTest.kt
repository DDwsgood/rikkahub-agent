package me.rerere.rikkahub.data.ai.mcp.control

import me.rerere.rikkahub.data.ai.mcp.McpStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpControlToolsTerminalTest {
    @Test
    fun `mcp terminal statuses include workspace waiting and authorization required`() {
        assertTrue(isMcpTerminalStatus(McpStatus.Connected))
        assertTrue(isMcpTerminalStatus(McpStatus.NeedsAuthorization))
        assertTrue(isMcpTerminalStatus(McpStatus.WaitingForWorkspace))
        assertTrue(isMcpTerminalStatus(McpStatus.Error("boom")))
        assertFalse(isMcpTerminalStatus(null))
        assertFalse(isMcpTerminalStatus(McpStatus.Idle))
        assertFalse(isMcpTerminalStatus(McpStatus.Connecting))
        assertFalse(isMcpTerminalStatus(McpStatus.Authorizing))
        assertFalse(isMcpTerminalStatus(McpStatus.Reconnecting(1, 5)))
    }
}
