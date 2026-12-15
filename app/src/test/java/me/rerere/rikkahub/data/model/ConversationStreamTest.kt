package me.rerere.rikkahub.data.model

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationStreamTest {
    @Test
    fun `stream update shares history and preserves other reply variants`() {
        val user = UIMessage.user("question")
        val answer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("a")))
        val other = answer.copy(id = Uuid.random())
        val original = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(user.toMessageNode(), MessageNode(messages = listOf(other, answer), selectIndex = 1)),
        )
        val updated = answer.copy(parts = listOf(UIMessagePart.Text("ab")))
        val result = original.updateCurrentMessages(listOf(user, updated))
        assertSame(original.messageNodes.first(), result.messageNodes.first())
        assertEquals(listOf(other, updated), result.messageNodes.last().messages)
        assertEquals(updated, result.currentMessages.last())
    }

    @Test
    fun `nested tool attachments are retained once and remote files ignored`() {
        val photo = UIMessagePart.Image("file:///photo.png")
        val tool = UIMessagePart.Tool("1", "read", "{}", output = listOf(photo, UIMessagePart.Audio("file:///a.wav")))
        val parts = listOf(photo, UIMessagePart.Tool("2", "batch", "{}", output = listOf(tool)),
            UIMessagePart.Image("https://example.org/image.png"))
        assertEquals(setOf("file:///photo.png", "file:///a.wav"), parts.localFileUrls())
    }
}
