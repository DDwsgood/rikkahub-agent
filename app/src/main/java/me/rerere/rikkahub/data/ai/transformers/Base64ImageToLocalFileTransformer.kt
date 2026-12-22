package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FilesManager
import org.koin.java.KoinJavaComponent.getKoin

/**
 * Converts base64 images in the just-generated assistant message to local files on
 * generation finish. Only the last message is considered (and only when it actually holds a
 * base64 image), avoiding the old O(history) full scan / I/O on every finish + cancel.
 */
object Base64ImageToLocalFileTransformer : OutputMessageTransformer {
    override suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val lastIndex = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
        if (lastIndex < 0) return messages
        val message = messages[lastIndex]
        if (!hasPendingBase64Image(message)) return messages
        val filesManager = getKoin().get<FilesManager>()
        val converted = filesManager.convertBase64ImagePartToLocalFile(message)
        if (converted == message) return messages
        return messages.toMutableList().apply { set(lastIndex, converted) }
    }

    internal fun hasPendingBase64Image(message: UIMessage): Boolean =
        message.parts.any { part -> part is UIMessagePart.Image && part.url.startsWith("data:image") }
}
