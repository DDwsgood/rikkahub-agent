package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope

/**
 * Applies non-visual assistant regexes to the newly generated assistant message once, when
 * generation finishes. Visual-only regexes are intentionally NOT persisted here: the UI
 * applies them at render time via `replaceRegexes(..., visual = true)`, so "Visual Only
 * (affects display only, not actual message)" stays true.
 *
 * The previous implementation re-ran every non-visual regex over the entire assistant history
 * on every streaming tick, which both broke idempotence for growing text and burned CPU; doing
 * the work once on the final message (with cached, time-bounded regex evaluation) fixes both.
 */
object RegexOutputTransformer : OutputMessageTransformer {

    override suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> = transformFinalAssistant(messages, ctx.assistant)

    internal fun transformFinalAssistant(
        messages: List<UIMessage>,
        assistant: Assistant,
    ): List<UIMessage> {
        if (assistant.regexes.isEmpty()) return messages
        val lastAssistantIndex = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
        if (lastAssistantIndex < 0) return messages

        val message = messages[lastAssistantIndex]
        val transformed = applyNonVisualRegexes(message, assistant)
        if (transformed == message) return messages
        return messages.toMutableList().apply { set(lastAssistantIndex, transformed) }
    }

    internal fun applyNonVisualRegexes(message: UIMessage, assistant: Assistant): UIMessage {
        val scope = AssistantAffectScope.ASSISTANT
        if (assistant.regexes.none { regex ->
                regex.enabled && !regex.visualOnly && regex.affectingScope.contains(scope)
            }
        ) {
            return message
        }
        return message.copy(
            parts = message.parts.map { part ->
                when (part) {
                    is UIMessagePart.Text -> part.copy(
                        text = replaceRegexesSafely(part.text, assistant, scope, visual = false)
                    )

                    is UIMessagePart.Reasoning -> part.copy(
                        reasoning = replaceRegexesSafely(part.reasoning, assistant, scope, visual = false)
                    )

                    else -> part
                }
            }
        )
    }

    internal fun replaceRegexesSafely(
        text: String,
        assistant: Assistant,
        scope: AssistantAffectScope,
        visual: Boolean,
    ): String {
        var result = text
        for (regex in assistant.regexes) {
            if (!regex.enabled || regex.visualOnly != visual || !regex.affectingScope.contains(scope)) {
                continue
            }
            if (regex.findRegex.isEmpty()) continue
            // SafeRegex.replace returns null on invalid pattern / timeout / bad replacement;
            // keep the previous accumulation in that case.
            result = SafeRegex.replace(regex.findRegex, regex.replaceString, result) ?: result
        }
        return result
    }
}
