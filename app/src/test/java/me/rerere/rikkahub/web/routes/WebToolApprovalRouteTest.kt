package me.rerere.rikkahub.web.routes

import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.dto.ToolApprovalRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WebToolApprovalRouteTest {

    @Test
    fun `missing scope keeps backwards-compatible once approval`() {
        val command = parseWebToolApprovalRequest(
            ToolApprovalRequest(toolCallId = " call-1 ", approved = true, reason = "ok"),
        )
        assertEquals("call-1", command.toolCallId)
        assertEquals(ChatService.ApprovalScope.Once, command.scope)
        assertNull(command.toolName)
        assertTrue(command.approved)
    }

    @Test
    fun `broader scopes require matching explicit tool name and trim inputs`() {
        val chat = parseWebToolApprovalRequest(
            ToolApprovalRequest(
                toolCallId = "call-1",
                approved = true,
                scope = " Chat ",
                toolName = " workspace_shell ",
            ),
        )
        assertEquals(ChatService.ApprovalScope.ChatScope, chat.scope)
        assertEquals("workspace_shell", chat.toolName)

        val always = parseWebToolApprovalRequest(
            ToolApprovalRequest(
                toolCallId = "call-1",
                approved = true,
                scope = "ALWAYS",
                toolName = "workspace_shell",
            ),
        )
        assertEquals(ChatService.ApprovalScope.Always, always.scope)
    }

    @Test
    fun `invalid route payloads are rejected instead of silently degrading`() {
        assertThrows(BadRequestException::class.java) {
            parseWebToolApprovalRequest(ToolApprovalRequest(toolCallId = "   ", approved = true))
        }
        assertThrows(BadRequestException::class.java) {
            parseWebToolApprovalRequest(
                ToolApprovalRequest(toolCallId = "call-1", approved = true, scope = "forever", toolName = "workspace_shell"),
            )
        }
        assertThrows(BadRequestException::class.java) {
            parseWebToolApprovalRequest(
                ToolApprovalRequest(toolCallId = "call-1", approved = true, scope = "always"),
            )
        }
        assertThrows(BadRequestException::class.java) {
            parseWebToolApprovalRequest(
                ToolApprovalRequest(toolCallId = "call-1", approved = true, scope = "chat", toolName = " "),
            )
        }
        assertThrows(BadRequestException::class.java) {
            parseWebToolApprovalRequest(
                ToolApprovalRequest(
                    toolCallId = "call-1",
                    approved = false,
                    scope = "always",
                    toolName = "workspace_shell",
                ),
            )
        }
        assertThrows(BadRequestException::class.java) {
            parseWebToolApprovalRequest(
                ToolApprovalRequest(toolCallId = "call-1", approved = false, toolName = ""),
            )
        }
    }

    @Test
    fun `route dispatch passes parsed command values to the approval service callback`() {
        val conversationId = Uuid.random()
        var capturedConversationId: Uuid? = null
        var capturedToolCallId: String? = null
        var capturedApproved: Boolean? = null
        var capturedReason: String? = null
        var capturedAnswer: String? = null
        var capturedScope: ChatService.ApprovalScope? = null
        var capturedToolName: String? = null

        dispatchWebToolApproval(
            conversationId = conversationId,
            request = ToolApprovalRequest(
                toolCallId = " call-7 ",
                approved = true,
                reason = "because",
                answer = "yes",
                scope = "chat",
                toolName = " workspace_shell ",
            ),
        ) { convId, toolCallId, approved, reason, answer, scope, toolName ->
            capturedConversationId = convId
            capturedToolCallId = toolCallId
            capturedApproved = approved
            capturedReason = reason
            capturedAnswer = answer
            capturedScope = scope
            capturedToolName = toolName
        }

        assertEquals(conversationId, capturedConversationId)
        assertEquals("call-7", capturedToolCallId)
        assertEquals(true, capturedApproved)
        assertEquals("because", capturedReason)
        assertEquals("yes", capturedAnswer)
        assertEquals(ChatService.ApprovalScope.ChatScope, capturedScope)
        assertEquals("workspace_shell", capturedToolName)
    }

    @Test
    fun `invalid route payload is rejected before the approval callback runs`() {
        var invoked = false
        val error = runCatching {
            dispatchWebToolApproval(
                conversationId = Uuid.random(),
                request = ToolApprovalRequest(
                    toolCallId = "call-1",
                    approved = false,
                    scope = "always",
                    toolName = "workspace_shell",
                ),
            ) { _, _, _, _, _, _, _ ->
                invoked = true
            }
        }.exceptionOrNull()
        assertTrue("invalid payload must throw BadRequestException", error is BadRequestException)
        assertFalse("approval service callback must not run for invalid payload", invoked)
    }
}
