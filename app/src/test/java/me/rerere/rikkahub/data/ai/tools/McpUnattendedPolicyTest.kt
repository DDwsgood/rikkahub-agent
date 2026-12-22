package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class McpUnattendedPolicyTest {

    @Test
    fun `browser-headless telegram turn is interactive enough for loopback stdio mcp`() {
        val conv = Uuid.random()
        try {
            HeadlessConversations.acquireBrowserHeadless(conv, "telegram:test")
            val ctx = ToolInvocationContext(
                callerConversationId = conv.toString(),
                isHeadless = true,
            )
            assertFalse(isMcpControlUnattended(ctx))
        } finally {
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `browser-headless background task session is not treated as unattended`() {
        val conv = Uuid.random()
        try {
            HeadlessConversations.acquireBrowserHeadless(conv, "task:test")
            val ctx = ToolInvocationContext(
                callerConversationId = conv.toString(),
                isHeadless = true,
                isTaskSession = true,
            )
            assertFalse(isMcpControlUnattended(ctx))
        } finally {
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `conversations without an approval channel stay unattended`() {
        val conv = Uuid.random()
        try {
            HeadlessConversations.mark(conv)
            assertTrue(
                isMcpControlUnattended(
                    ToolInvocationContext(
                        callerConversationId = conv.toString(),
                        isHeadless = true,
                    )
                )
            )
        } finally {
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `explicit unattended context and workflow automation context are unattended`() {
        assertTrue(
            isMcpControlUnattended(
                ToolInvocationContext(isHeadless = true, isUnattended = true)
            )
        )
        assertFalse(
            isMcpControlUnattended(
                ToolInvocationContext(isHeadless = true)
            )
        )
        assertFalse(
            isMcpControlUnattended(ToolInvocationContext.EMPTY)
        )
    }
}
