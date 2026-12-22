package me.rerere.rikkahub.ui.pages.chat

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

// 消息节点数量警告阈值
const val MESSAGE_NODE_WARNING_THRESHOLD = 768
const val LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD = 300_000

data class ConversationSizeInfo(
    val nodeCount: Int,
    val lastAssistantInputTokens: Int,
    val exceedNodeCountThreshold: Boolean,
    val exceedInputTokenThreshold: Boolean,
    val showWarning: Boolean
)

internal enum class ConversationSizeWarningKind {
    None,
    MessageCount,
    InputTokens,
    Both,
}

internal fun ConversationSizeInfo.warningKind(): ConversationSizeWarningKind = when {
    exceedNodeCountThreshold && exceedInputTokenThreshold -> ConversationSizeWarningKind.Both
    exceedInputTokenThreshold -> ConversationSizeWarningKind.InputTokens
    exceedNodeCountThreshold -> ConversationSizeWarningKind.MessageCount
    else -> ConversationSizeWarningKind.None
}

internal fun ConversationSizeInfo.dialogMessageRes(): Int = when (warningKind()) {
    ConversationSizeWarningKind.Both -> R.string.chat_size_dialog_content_both
    ConversationSizeWarningKind.InputTokens -> R.string.chat_size_dialog_content_input_tokens
    ConversationSizeWarningKind.MessageCount,
    ConversationSizeWarningKind.None -> R.string.chat_size_dialog_content
}

internal data class ConversationSizeInfoKey(
    val nodeCount: Int,
    val lastNodeId: Uuid?,
    val lastAssistantInputTokens: Int,
)

internal fun Conversation.lastAssistantInputTokens(): Int = messageNodes.asReversed()
    .map { it.currentMessage }
    .firstOrNull { it.role == MessageRole.ASSISTANT }
    ?.usage
    ?.promptTokens
    ?: 0

internal fun conversationSizeInfoKey(conversation: Conversation): ConversationSizeInfoKey =
    ConversationSizeInfoKey(
        nodeCount = conversation.messageNodes.size,
        lastNodeId = conversation.messageNodes.lastOrNull()?.id,
        lastAssistantInputTokens = conversation.lastAssistantInputTokens(),
    )

internal fun resolveConversationSizeInfo(
    nodeCount: Int,
    lastAssistantInputTokens: Int,
): ConversationSizeInfo {
    val exceedNodeCountThreshold = nodeCount > MESSAGE_NODE_WARNING_THRESHOLD
    val exceedInputTokenThreshold = lastAssistantInputTokens > LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD
    return ConversationSizeInfo(
        nodeCount = nodeCount,
        lastAssistantInputTokens = lastAssistantInputTokens,
        exceedNodeCountThreshold = exceedNodeCountThreshold,
        exceedInputTokenThreshold = exceedInputTokenThreshold,
        showWarning = exceedNodeCountThreshold || exceedInputTokenThreshold
    )
}

internal fun resolveConversationSizeInfo(conversation: Conversation): ConversationSizeInfo =
    resolveConversationSizeInfo(
        nodeCount = conversation.messageNodes.size,
        lastAssistantInputTokens = conversation.lastAssistantInputTokens(),
    )

@Composable
fun rememberConversationSizeInfo(conversation: Conversation): ConversationSizeInfo {
    // Streaming updates replace the current message in-place while preserving the node id, so
    // the token count must be part of the key or the warning stays stale until a new node arrives.
    val key = conversationSizeInfoKey(conversation)
    return remember(key) {
        resolveConversationSizeInfo(key.nodeCount, key.lastAssistantInputTokens)
    }
}

@Composable
fun ConversationSizeWarningDialog(
    sizeInfo: ConversationSizeInfo,
    onDismiss: () -> Unit
) {
    val messageRes = sizeInfo.dialogMessageRes()
    val messageText = when (sizeInfo.warningKind()) {
        ConversationSizeWarningKind.Both -> stringResource(
            messageRes,
            sizeInfo.nodeCount,
            sizeInfo.lastAssistantInputTokens,
        )
        ConversationSizeWarningKind.InputTokens -> stringResource(
            messageRes,
            sizeInfo.lastAssistantInputTokens,
        )
        ConversationSizeWarningKind.MessageCount,
        ConversationSizeWarningKind.None -> stringResource(
            messageRes,
            sizeInfo.nodeCount,
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = HugeIcons.Alert01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary
            )
        },
        title = {
            Text(text = stringResource(R.string.chat_size_dialog_title))
        },
        text = {
            Text(text = messageText)
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.confirm))
            }
        }
    )
}
