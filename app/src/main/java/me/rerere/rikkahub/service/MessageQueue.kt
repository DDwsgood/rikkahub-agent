package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import kotlin.uuid.Uuid

data class QueuedMessage(
    val id: Uuid = Uuid.random(),
    val parts: List<UIMessagePart>,
    val answer: Boolean = true,
    val isEditing: Boolean = false,
    // Optional in-memory observer; null result means the queued message was withdrawn.
    val reply: CompletableDeferred<String?>? = null,
    // Routing & channel metadata preserved across queuing so background task briefings keep
    // their exact delivery target (or stay phone-local when telegramChatId == null).
    val origin: ChatService.TurnOrigin = ChatService.TurnOrigin.APP,
    val telegramChatId: Long? = null,
    val replyToMessageId: Long? = null,
    val sourceTaskId: Uuid? = null,
    val deliveredArtifactIds: Set<String> = emptySet(),
    val systemAddendum: String? = null,
)

data class MessageQueueState(
    val messages: List<QueuedMessage> = emptyList(),
    val paused: Boolean = false,
)

internal fun unreferencedQueuedAttachmentUrls(
    previous: QueuedMessage,
    conversations: List<Conversation>,
    pendingMessages: List<QueuedMessage>,
): Set<String> {
    val retainedParts = conversations.flatMap { conversation ->
        conversation.messageNodes.flatMap { node -> node.messages.flatMap { it.parts } }
    } + pendingMessages.flatMap { it.parts }
    return previous.parts.localFileUrls() - retainedParts.localFileUrls()
}

/** Pending input is kept outside conversation history until dispatched. */
class MessageQueuePausedException : IllegalStateException()

/** Raised on reply waiters whose queue item was rejected or evicted at the capacity bound. */
class MessageQueueFullException(
    message: String = "Message queue is full",
) : IllegalStateException(message)

const val DEFAULT_MESSAGE_QUEUE_CAPACITY = 200

/**
 * Task completion/escalation events and automated cron briefings are prioritized over
 * ordinary user input when the queue is at capacity and are also dispatched even while the
 * queue is paused, so a paused voice queue can never permanently strand them.
 */
internal fun QueuedMessage.isCriticalQueueEvent(): Boolean =
    sourceTaskId != null ||
        origin == ChatService.TurnOrigin.TASK ||
        origin == ChatService.TurnOrigin.CRON

class MessageQueue(
    private val maxCapacity: Int = DEFAULT_MESSAGE_QUEUE_CAPACITY,
) {
    init {
        require(maxCapacity > 0) { "maxCapacity must be positive" }
    }

    private val mutableState = MutableStateFlow(MessageQueueState())
    val state = mutableState.asStateFlow()

    @Synchronized
    fun enqueue(
        parts: List<UIMessagePart>,
        answer: Boolean = true,
        reply: CompletableDeferred<String?>? = null,
        origin: ChatService.TurnOrigin = ChatService.TurnOrigin.APP,
        telegramChatId: Long? = null,
        replyToMessageId: Long? = null,
        sourceTaskId: Uuid? = null,
        deliveredArtifactIds: Set<String> = emptySet(),
        systemAddendum: String? = null,
    ) {
        if (parts.isEmptyInputMessage()) {
            reply?.complete(null)
            return
        }
        val incoming = QueuedMessage(
            parts = parts.toList(),
            answer = answer,
            reply = reply,
            origin = origin,
            telegramChatId = telegramChatId,
            replyToMessageId = replyToMessageId,
            sourceTaskId = sourceTaskId,
            deliveredArtifactIds = deliveredArtifactIds,
            systemAddendum = systemAddendum,
        )
        val current = state.value
        if (current.messages.size >= maxCapacity) {
            val full = MessageQueueFullException("Message queue is full (capacity=$maxCapacity)")
            if (!incoming.isCriticalQueueEvent()) {
                // Backpressure ordinary input instead of letting a paused queue grow forever.
                reply?.completeExceptionally(full)
                return
            }
            // Critical task events must survive: evict the oldest non-critical, non-editing entry.
            val evictIndex = current.messages.indexOfFirst {
                !it.isCriticalQueueEvent() && !it.isEditing
            }.takeIf { it >= 0 } ?: current.messages.indexOfFirst { !it.isEditing }
            if (evictIndex < 0) {
                reply?.completeExceptionally(full)
                return
            }
            val evicted = current.messages[evictIndex]
            evicted.reply?.completeExceptionally(full)
            val nextMessages = current.messages.toMutableList().apply {
                removeAt(evictIndex)
                add(incoming)
            }
            mutableState.value = current.copy(messages = nextMessages)
            return
        }
        mutableState.value = current.copy(messages = current.messages + incoming)
    }

    @Synchronized
    fun takeNext(): QueuedMessage? {
        val current = state.value
        val nextIndex = if (current.paused) {
            // Pausing only holds back ordinary queued input for manual resume. Critical
            // task/cron events must still be delivered (bypassing ordinary entries/edits).
            current.messages.indexOfFirst { it.isCriticalQueueEvent() && !it.isEditing }
        } else {
            val head = current.messages.firstOrNull() ?: return null
            if (head.isEditing) return null
            0
        }
        if (nextIndex < 0) return null
        val next = current.messages[nextIndex]
        val remaining = current.messages.toMutableList().apply { removeAt(nextIndex) }
        mutableState.value = current.copy(messages = remaining)
        return next
    }

    @Synchronized
    fun remove(id: Uuid): QueuedMessage? {
        val removed = state.value.messages.find { it.id == id } ?: return null
        mutableState.value =
            state.value.copy(messages = state.value.messages.filterNot { it.id == id })
        removed.reply?.complete(null)
        return removed
    }

    @Synchronized
    fun beginEdit(id: Uuid): QueuedMessage? {
        val message = state.value.messages.find { it.id == id && !it.isEditing } ?: return null
        mutableState.value = state.value.copy(
            messages = state.value.messages.map { if (it.id == id) it.copy(isEditing = true) else it },
        )
        return message
    }

    @Synchronized
    fun finishEdit(id: Uuid, parts: List<UIMessagePart>? = null): QueuedMessage? {
        if (parts != null && parts.isEmptyInputMessage()) return null
        val previous = state.value.messages.find { it.id == id } ?: return null
        mutableState.value = state.value.copy(
            messages = state.value.messages.map {
                if (it.id == id) it.copy(
                    parts = parts?.toList() ?: it.parts,
                    isEditing = false
                ) else it
            },
        )
        // 取消编辑只释放占位，不能清理原附件。
        return previous.takeIf { parts != null }
    }

    @Synchronized
    fun pause() {
        mutableState.value = state.value.copy(paused = true)
        state.value.messages.forEach { it.reply?.completeExceptionally(MessageQueuePausedException()) }
    }

    @Synchronized
    fun failReplyWaiters(message: String) {
        state.value.messages.forEach {
            it.reply?.completeExceptionally(IllegalStateException(message))
        }
    }

    @Synchronized
    fun resume() {
        mutableState.value = state.value.copy(paused = false)
    }
}
