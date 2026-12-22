package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant

class TransformerRegressionTest {
    private val now = Instant.parse("2026-08-20T00:00:00Z")

    @Test
    fun `think tags support multiple consecutive leading blocks and drop empty text`() {
        val message = UIMessage.assistant("<think>first</think><think>second</think>")
        val result = listOf(message).transformThinkTags(now, generationFinished = true).single()
        val reasoning = result.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("first\nsecond", reasoning.reasoning)
        assertTrue("stripped empty text part must be omitted", result.parts.filterIsInstance<UIMessagePart.Text>().isEmpty())
        assertEquals(now, reasoning.finishedAt)
    }

    @Test
    fun `leading think tag still parses when another native reasoning part exists`() {
        val native = UIMessagePart.Reasoning("native", finishedAt = now)
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(native, UIMessagePart.Text("<think>extra</think>answer")),
        )
        val result = listOf(message).transformThinkTags(now, generationFinished = true).single()
        assertEquals(2, result.parts.filterIsInstance<UIMessagePart.Reasoning>().size)
        assertTrue(result.parts.filterIsInstance<UIMessagePart.Text>().any { it.text == "answer" })
    }

    @Test
    fun `time reminder skips synthetic messages and keeps deterministic output`() {
        val t1 = kotlinx.datetime.LocalDateTime(2026, 2, 22, 10, 0, 0)
        val t2 = kotlinx.datetime.LocalDateTime(2026, 2, 22, 12, 0, 0)
        val synthetic = UIMessage.user("injected").copy(isSynthetic = true)
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("a")), createdAt = t1),
            synthetic,
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("b")), createdAt = t2),
        )
        val first = applyTimeReminder(messages)
        val second = applyTimeReminder(messages)
        assertEquals(first.map { it.toText() }, second.map { it.toText() })
        // synthetic message is passed through unchanged, and only 2 real reminders are added
        assertEquals(messages.size + 2, first.size)
        assertTrue(first.any { it.isSynthetic && it.toText() == "injected" })
        assertFalse(first.last().isSynthetic)
    }

    @Test
    fun `base64 image detection only matches data image parts`() {
        val withBase64 = UIMessage.assistant("x").let {
            it.copy(parts = listOf(UIMessagePart.Image("data:image/png;base64,AAAA")))
        }
        val local = UIMessage.assistant("x").let {
            it.copy(parts = listOf(UIMessagePart.Image("file:///a.png")))
        }
        assertTrue(Base64ImageToLocalFileTransformer.hasPendingBase64Image(withBase64))
        assertFalse(Base64ImageToLocalFileTransformer.hasPendingBase64Image(local))
    }

    @Test
    fun `lorebook regex trigger uses bounded safe matcher and skips empty keywords`() {
        val entry = me.rerere.rikkahub.data.model.PromptInjection.RegexInjection(
            keywords = listOf("mag.*spell"),
            useRegex = true,
        )
        assertTrue(entry.isTriggeredSafely("magic spell"))
        val blankKeyword = entry.copy(keywords = listOf(""))
        assertFalse(blankKeyword.isTriggeredSafely("anything"))
    }
}
