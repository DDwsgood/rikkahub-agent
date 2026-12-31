package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** Only old messages need a text heuristic. A user can paste an event without becoming one. */
internal fun UIMessage.isBackgroundEvent(): Boolean {
    if (role != MessageRole.USER) return false
    turnOrigin?.let { return it == "TASK" || it == "CRON" }
    val text = parts.filterIsInstance<UIMessagePart.Text>().firstOrNull { it.text.isNotBlank() }
        ?.text?.trimStart() ?: return false
    return isLegacyBackgroundEvent(text)
}

internal fun isLegacyBackgroundEvent(text: String): Boolean =
    text.startsWith("[Task Completed]\ntask_id:") ||
        text.startsWith("[系统事件 ·") && text.contains("]\n任务：") ||
        text.startsWith("[系统事件]") || text.startsWith("[定时任务简报]") ||
        text.startsWith("[定时任务失败]") || text.startsWith("[定时任务]")

internal fun UIMessagePart.Tool.userAnswerText(): String? =
    ((approvalState as? ToolApprovalState.Answered)?.answer
        ?: takeIf { toolName == "ask_user" }?.output?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString("\n") { it.text })?.takeIf { it.isNotBlank() }

internal fun UIMessage.confirmedAnswers(): String = getTools().mapNotNull { tool ->
    tool.userAnswerText()?.let { "[User answer] $it" }
}.joinToString("\n")

internal fun UIMessage.attachmentLabels(): String = parts.mapNotNull {
    when (it) {
        is UIMessagePart.Document -> "[document: ${it.fileName.take(200)}]"
        is UIMessagePart.Image -> "[image]"
        is UIMessagePart.Audio -> "[audio]"
        is UIMessagePart.Video -> "[video]"
        else -> null
    }
}.joinToString("\n")

internal fun UIMessage.dialogueText(): String {
    if (isSynthetic || isBackgroundEvent()) return ""
    val text = when (role) {
        MessageRole.USER -> parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        MessageRole.ASSISTANT -> listOf(confirmedAnswers(), ContextArchiver.finalText(this).orEmpty())
            .filter(String::isNotBlank).joinToString("\n")
        else -> return ""
    }
    return listOf(text.trim(), attachmentLabels()).filter(String::isNotBlank).joinToString("\n")
}
