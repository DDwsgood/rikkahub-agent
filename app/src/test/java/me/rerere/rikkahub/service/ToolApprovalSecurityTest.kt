package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.uuid.Uuid

/**
 * Round 4 P1 (S2): approval grants must only be persisted after a real Pending tool was
 * validated, and the pending tool (not the caller-supplied name) is the source of truth.
 */
class ToolApprovalSecurityTest {

    private fun conversationWith(vararg tools: UIMessagePart.Tool): Conversation {
        val base = Conversation.ofId(Uuid.random())
        return base.copy(
            messageNodes = listOf(
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = tools.toList(),
                    )
                )
            )
        )
    }

    private fun pendingTool(
        id: String = "call-1",
        name: String = "workspace_shell",
        state: ToolApprovalState = ToolApprovalState.Pending,
        output: List<UIMessagePart> = emptyList(),
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = "{}",
        output = output,
        approvalState = state,
    )

    @Test
    fun `pending tool is resolved from conversation and rejects forged names`() {
        val conversation = conversationWith(pendingTool(name = "workspace_shell"))

        val resolved = resolvePendingToolForApproval(conversation, "call-1")
        assertNotNull(resolved)
        assertEquals("workspace_shell", resolved?.toolName)

        assertNotNull(resolvePendingToolForApproval(conversation, "call-1", "workspace_shell"))
        assertNull(
            "Caller-supplied toolName must match the actual pending tool",
            resolvePendingToolForApproval(conversation, "call-1", "launch_activity"),
        )
        assertNull(resolvePendingToolForApproval(conversation, "call-1", ""))
        assertNull(resolvePendingToolForApproval(conversation, " ", null))
    }

    @Test
    fun `stale executed denied or answered approvals resolve to nothing`() {
        val conversation = conversationWith(
            pendingTool(id = "executed", state = ToolApprovalState.Pending, output = listOf(UIMessagePart.Text("done"))),
            pendingTool(id = "approved", state = ToolApprovalState.Approved),
            pendingTool(id = "denied", state = ToolApprovalState.Denied("no")),
            pendingTool(id = "answered", state = ToolApprovalState.Answered("yes")),
            pendingTool(id = "auto", state = ToolApprovalState.Auto),
        )

        for (id in listOf("executed", "approved", "denied", "answered", "auto", "missing")) {
            assertNull("Unexpected approval target for $id", resolvePendingToolForApproval(conversation, id))
            assertNull(
                "Stale approval must not mutate state for $id",
                applyPendingToolApproval(conversation, id, approved = true, requestedToolName = "workspace_shell"),
            )
        }
    }

    @Test
    fun `validated approval uses pending tool name and forged or stale requests return null`() {
        val conversation = conversationWith(pendingTool(name = "workspace_shell"))

        val valid = applyPendingToolApproval(
            conversation = conversation,
            toolCallId = "call-1",
            approved = true,
            requestedToolName = "workspace_shell",
        )
        assertNotNull(valid)
        assertEquals("workspace_shell", valid?.toolName)
        val updatedTool = valid!!.updatedConversation.currentMessages.single()
            .parts.filterIsInstance<UIMessagePart.Tool>()
            .single()
        assertEquals(ToolApprovalState.Approved, updatedTool.approvalState)

        assertNull(
            applyPendingToolApproval(
                conversation = conversation,
                toolCallId = "call-1",
                approved = true,
                requestedToolName = "launch_activity",
            )
        )

        val noPending = Conversation.ofId(Uuid.random())
        assertNull(
            applyPendingToolApproval(
                conversation = noPending,
                toolCallId = "call-1",
                approved = true,
                requestedToolName = "launch_activity",
            )
        )
    }

    @Test
    fun `stop cancellation makes pending tools unresumable by stale approval cards`() {
        val conversation = conversationWith(
            pendingTool(id = "pending", state = ToolApprovalState.Pending),
            pendingTool(id = "denied", state = ToolApprovalState.Denied("hardline")),
        )

        val cancelled = cancelPendingToolsByUser(conversation)
        val tools = cancelled.currentMessages.single().parts.filterIsInstance<UIMessagePart.Tool>()
        val pending = tools.single { it.toolCallId == "pending" }
        val denied = tools.single { it.toolCallId == "denied" }

        assertTrue(pending.isExecuted)
        assertFalse(pending.isPending)
        assertTrue(pending.output.filterIsInstance<UIMessagePart.Text>().single().text.contains("\"status\":\"cancelled\""))
        assertNull(
            "Cancelled pending tool must not accept a late approval",
            applyPendingToolApproval(cancelled, "pending", approved = true, requestedToolName = "workspace_shell"),
        )
        // A hardline-denied tool keeps its terminal reason untouched.
        assertEquals(ToolApprovalState.Denied("hardline"), denied.approvalState)
        assertFalse(denied.isExecuted)
    }

    @Test
    fun `handleToolApproval validates pending tool and saves before launching any scope grant`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText()
        val fnStart = source.indexOf("fun handleToolApproval(")
        val fnEnd = source.indexOf("sealed class RerunToolResult", fnStart)
        assertTrue("could not locate handleToolApproval region", fnStart >= 0 && fnEnd > fnStart)
        val body = source.substring(fnStart, fnEnd)

        val validateIndex = body.indexOf("applyPendingToolApproval(")
        val nullCheckIndex = body.indexOf("if (approvalUpdate == null)")
        val saveIndex = body.indexOf("saveConversation(conversationId, approvalUpdate.updatedConversation)")
        val grantIndex = body.indexOf("launchApprovalScopeGrant(")
        val joinIndex = body.indexOf("approvalGrantJob?.join()")
        val resumeIndex = body.indexOf("handleMessageComplete(conversationId)")
        assertTrue("must validate pending tool", validateIndex >= 0)
        assertTrue("must reject invalid approvals", nullCheckIndex > validateIndex)
        assertTrue("must persist state before grant", saveIndex > nullCheckIndex)
        assertTrue("grant must be launched only after validation and save", grantIndex > saveIndex)
        assertTrue("grant job must be joined before resuming", joinIndex > grantIndex)
        assertTrue("resume must happen after joining the grant", resumeIndex > joinIndex)
        assertEquals(
            "handleToolApproval must have exactly one broader-scope grant call",
            1,
            Regex("launchApprovalScopeGrant\\(").findAll(body).count(),
        )
        assertTrue(
            "grant must use the resolved pending tool name",
            body.contains("toolName = approvalUpdate.toolName"),
        )
        assertFalse(
            "grant must not trust the raw caller-supplied toolName",
            Regex("""launchApprovalScopeGrant\([\s\S]*?toolName\s*=\s*toolName,""").containsMatchIn(body),
        )
    }

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }
}
