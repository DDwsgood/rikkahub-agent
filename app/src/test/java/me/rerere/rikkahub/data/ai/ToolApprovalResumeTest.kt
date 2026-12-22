package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.applyPendingToolApproval
import me.rerere.rikkahub.service.cancelPendingToolsByUser
import me.rerere.rikkahub.web.dto.ToolApprovalRequest
import me.rerere.rikkahub.web.routes.dispatchWebToolApproval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Exercise the handoff from Web input through the selected conversation branch to resume selection. */
class ToolApprovalResumeTest {
    private fun pending(id: String, name: String = "workspace_shell") =
        UIMessagePart.Tool(id, name, "{}", approvalState = ToolApprovalState.Pending)

    private fun message(vararg calls: UIMessagePart.Tool) =
        UIMessage(role = MessageRole.ASSISTANT, parts = calls.toList())

    private fun conversation(vararg nodes: MessageNode) =
        Conversation.ofId(Uuid.random(), messages = nodes.toList())

    private fun Conversation.tools() = currentMessages.last().parts.filterIsInstance<UIMessagePart.Tool>()

    @Test
    fun `web approval resumes the selected call and untouched automatic sibling only once`() {
        val auto = UIMessagePart.Tool("auto", "get_time_info", "{}")
        val original = conversation(MessageNode.of(message(auto, pending("call"))))
        var current = original
        var callbacks = 0
        dispatchWebToolApproval(
            original.id,
            ToolApprovalRequest(toolCallId = " call ", approved = true, toolName = " workspace_shell "),
        ) { id, callId, approved, reason, answer, _, name ->
            assertEquals(original.id, id)
            callbacks++
            current = requireNotNull(
                applyPendingToolApproval(current, callId, approved, reason, answer, name)
            ).updatedConversation
        }
        assertEquals(1, callbacks)
        assertTrue(original.tools().last().isPending)
        assertNull(applyPendingToolApproval(current, "call", approved = true))
        assertEquals(listOf(auto, pending("call").copy(approvalState = ToolApprovalState.Approved)),
            resumableToolsIncludingUnexecutedAuto(current.tools()))
    }

    @Test
    fun `approval cannot also authorize an unselected alternative with the same call id`() {
        val alternative = message(pending("same", "send_sms"))
        val selected = message(pending("same"))
        val original = conversation(MessageNode(messages = listOf(alternative, selected), selectIndex = 1))
        val update = requireNotNull(applyPendingToolApproval(original, "same", true, requestedToolName = "workspace_shell"))
        assertEquals(ToolApprovalState.Approved, update.updatedConversation.tools().single().approvalState)
        assertEquals(alternative, update.updatedConversation.messageNodes.single().messages.first())
    }

    @Test
    fun `reused id does not rewrite a completed call in the history`() {
        val completed = message(pending("same").copy(
            approvalState = ToolApprovalState.Denied("blocked"),
            output = listOf(UIMessagePart.Text("not executed")),
        ))
        val original = conversation(MessageNode.of(completed), MessageNode.of(message(pending("same"))))
        val update = requireNotNull(applyPendingToolApproval(original, "same", true))
        assertEquals(completed, update.updatedConversation.currentMessages.first())
        assertEquals(ToolApprovalState.Approved, update.updatedConversation.tools().single().approvalState)
    }

    @Test
    fun `ambiguous pending call ids cannot be approved together`() {
        val original = conversation(MessageNode.of(message(pending("dup"), pending("dup", "send_sms"))))
        assertNull(applyPendingToolApproval(original, "dup", true))
    }

    @Test
    fun `unselected pending call cannot be approved through a stale card`() {
        val node = MessageNode(messages = listOf(message(pending("old")), message(pending("current"))), selectIndex = 1)
        assertNull(applyPendingToolApproval(conversation(node), "old", true))
    }

    @Test
    fun `denying one call leaves the other pending and preserves the reason on resume`() {
        val original = conversation(MessageNode.of(message(pending("one"), pending("two"))))
        val denied = requireNotNull(applyPendingToolApproval(original, "one", false, reason = "no")).updatedConversation
        assertEquals(pending("two"), denied.tools().last())
        val ready = requireNotNull(applyPendingToolApproval(denied, "two", true)).updatedConversation
        val resumed = resumableToolsIncludingUnexecutedAuto(ready.tools())
        assertEquals(listOf("one", "two"), resumed.map { it.toolCallId })
        assertEquals(listOf(ToolApprovalState.Denied("no"), ToolApprovalState.Approved), resumed.map { it.approvalState })
    }

    @Test
    fun `stopping while waiting prevents a late answer from resuming the tool`() {
        val original = conversation(MessageNode.of(message(pending("ask", "ask_user"))))
        val stopped = cancelPendingToolsByUser(original)
        assertNull(applyPendingToolApproval(stopped, "ask", true, answer = "yes"))
        assertTrue(resumableToolsIncludingUnexecutedAuto(stopped.tools()).isEmpty())
    }
}
