package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatSizeCheckerTest {

    private fun conversationWith(nodes: List<MessageNode>) = Conversation(
        id = Uuid.random(),
        assistantId = Uuid.random(),
        messageNodes = nodes,
    )

    @Test
    fun `same-node usage update flips token warning even though node count and id stay unchanged`() {
        val assistant = UIMessage.assistant("ok").copy(usage = TokenUsage(promptTokens = 100))
        val conversation = conversationWith(listOf(MessageNode.of(assistant)))
        val nodeId = conversation.messageNodes.single().id

        val before = resolveConversationSizeInfo(conversation)
        val beforeKey = conversationSizeInfoKey(conversation)
        assertFalse(before.showWarning)
        assertFalse(before.exceedInputTokenThreshold)
        assertEquals(ConversationSizeWarningKind.None, before.warningKind())

        val updatedMessage = assistant.copy(
            usage = TokenUsage(promptTokens = LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD + 1)
        )
        val updatedConversation = conversation.updateCurrentMessages(listOf(updatedMessage))

        assertEquals("streaming update must reuse the same node id", nodeId, updatedConversation.messageNodes.single().id)
        val afterKey = conversationSizeInfoKey(updatedConversation)
        assertEquals(beforeKey.nodeCount, afterKey.nodeCount)
        assertEquals(beforeKey.lastNodeId, afterKey.lastNodeId)
        assertNotEquals(
            "usage changes on the same node must change the remember key",
            beforeKey,
            afterKey,
        )
        val after = resolveConversationSizeInfo(updatedConversation)
        assertEquals(1, after.nodeCount)
        assertEquals(LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD + 1, after.lastAssistantInputTokens)
        assertFalse(after.exceedNodeCountThreshold)
        assertTrue(after.exceedInputTokenThreshold)
        assertTrue(after.showWarning)
        assertEquals(ConversationSizeWarningKind.InputTokens, after.warningKind())
        assertEquals(R.string.chat_size_dialog_content_input_tokens, after.dialogMessageRes())
    }

    @Test
    fun `warning kind reports message count both and none with matching values`() {
        val messageOnly = resolveConversationSizeInfo(
            nodeCount = MESSAGE_NODE_WARNING_THRESHOLD + 1,
            lastAssistantInputTokens = 123,
        )
        assertTrue(messageOnly.showWarning)
        assertTrue(messageOnly.exceedNodeCountThreshold)
        assertFalse(messageOnly.exceedInputTokenThreshold)
        assertEquals(ConversationSizeWarningKind.MessageCount, messageOnly.warningKind())
        assertEquals(R.string.chat_size_dialog_content, messageOnly.dialogMessageRes())
        assertEquals(MESSAGE_NODE_WARNING_THRESHOLD + 1, messageOnly.nodeCount)
        assertEquals(123, messageOnly.lastAssistantInputTokens)

        val tokenOnly = resolveConversationSizeInfo(
            nodeCount = 1,
            lastAssistantInputTokens = LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD + 1,
        )
        assertEquals(ConversationSizeWarningKind.InputTokens, tokenOnly.warningKind())
        assertEquals(R.string.chat_size_dialog_content_input_tokens, tokenOnly.dialogMessageRes())

        val both = resolveConversationSizeInfo(
            nodeCount = MESSAGE_NODE_WARNING_THRESHOLD + 1,
            lastAssistantInputTokens = LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD + 50,
        )
        assertTrue(both.showWarning)
        assertTrue(both.exceedNodeCountThreshold)
        assertTrue(both.exceedInputTokenThreshold)
        assertEquals(ConversationSizeWarningKind.Both, both.warningKind())
        assertEquals(R.string.chat_size_dialog_content_both, both.dialogMessageRes())
        assertEquals(LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD + 50, both.lastAssistantInputTokens)

        val none = resolveConversationSizeInfo(nodeCount = 1, lastAssistantInputTokens = 0)
        assertFalse(none.showWarning)
        assertEquals(ConversationSizeWarningKind.None, none.warningKind())
        assertEquals(R.string.chat_size_dialog_content, none.dialogMessageRes())
    }

    @Test
    fun `last assistant usage ignores trailing user node`() {
        val assistant = UIMessage.assistant("ok").copy(
            usage = TokenUsage(promptTokens = LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD + 1)
        )
        val conversation = conversationWith(
            listOf(
                MessageNode.of(assistant),
                MessageNode.of(UIMessage.user("next question")),
            )
        )

        val info = resolveConversationSizeInfo(conversation)
        assertTrue(info.showWarning)
        assertEquals(ConversationSizeWarningKind.InputTokens, info.warningKind())
        assertEquals(R.string.chat_size_dialog_content_input_tokens, info.dialogMessageRes())
        assertEquals(LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD + 1, info.lastAssistantInputTokens)
    }
}
