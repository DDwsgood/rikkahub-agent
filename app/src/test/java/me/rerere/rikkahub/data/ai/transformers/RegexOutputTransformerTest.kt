package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AssistantRegex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class RegexOutputTransformerTest {

    private fun assistant(vararg regexes: AssistantRegex) = Assistant(regexes = regexes.toList())

    private fun regex(
        find: String,
        replace: String,
        visualOnly: Boolean = false,
        scope: Set<AssistantAffectScope> = setOf(AssistantAffectScope.ASSISTANT),
    ) = AssistantRegex(
        id = Uuid.random(),
        findRegex = find,
        replaceString = replace,
        visualOnly = visualOnly,
        affectingScope = scope,
    )

    @Test
    fun `non-visual regexes rewrite assistant text and reasoning`() {
        val assistant = assistant(
            regex("cat", "dog"),
            regex("secret", "[redacted]"),
        )
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("cat says secret"),
                UIMessagePart.Reasoning("cat logic"),
            ),
        )
        val result = RegexOutputTransformer.applyNonVisualRegexes(message, assistant)
        assertEquals("dog says [redacted]", (result.parts[0] as UIMessagePart.Text).text)
        assertEquals("dog logic", (result.parts[1] as UIMessagePart.Reasoning).reasoning)
    }

    @Test
    fun `visual-only regexes are not persisted by the transformer`() {
        val assistant = assistant(regex("cat", "dog", visualOnly = true))
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("cat")),
        )
        val result = RegexOutputTransformer.applyNonVisualRegexes(message, assistant)
        assertEquals("cat", (result.parts[0] as UIMessagePart.Text).text)
    }

    @Test
    fun `final transform touches only the last assistant message and applies each regex once`() {
        val assistant = assistant(regex("a", "aa"))
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("a"))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("history a"))),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("next"))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("new a"))),
        )
        val result = RegexOutputTransformer.transformFinalAssistant(messages, assistant)
        // Only the last assistant message is transformed, and only once (not "aaaa").
        assertEquals("new aa", result[3].toText())
        assertEquals("history a", result[1].toText())
        assertEquals("a", result[0].toText())
        assertTrue(result[2].toText() == "next")
    }

    @Test
    fun `history is untouched by regexes during streaming-style final transform`() {
        val assistant = assistant(regex("a", "aa"))
        val messages = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("a"))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("a"))),
        )
        val result = RegexOutputTransformer.transformFinalAssistant(messages, assistant)
        assertEquals("a", result[0].toText())
        assertEquals("aa", result[1].toText())
        assertFalse(result.first().toText().contains("aa"))
    }

    @Test
    fun `scope mismatch leaves parts untouched`() {
        val assistant = assistant(regex("cat", "dog", scope = setOf(AssistantAffectScope.USER)))
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("cat")))
        assertEquals("cat", RegexOutputTransformer.applyNonVisualRegexes(message, assistant).toText())
    }
}
