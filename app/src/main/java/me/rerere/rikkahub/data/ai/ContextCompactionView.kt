package me.rerere.rikkahub.data.ai

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import kotlin.time.toKotlinInstant
import kotlin.uuid.Uuid

data class CompactedMessageView(
    val messages: List<UIMessage>,
    val compaction: ConversationCompaction?,
    val rawTailStartIndex: Int,
    /** Present only for the request that created a new automatic compaction. */
    val newlyCreatedAutoCompaction: ConversationCompaction? = null,
    /**
     * IDs of historical messages modified only inside the request view by [MicroCompact]
     * (pruned tool payloads). [ContextCompactionView.mergeGeneratedMessages]
     * strictly refuses to overwrite any message in this set so authoritative Room history stays intact.
     */
    val microCompactedMessageIds: Set<Uuid> = emptySet(),
    /** True only for [ContextCompactionView.buildForRange] explicit historical-node regeneration. */
    val isRangeRegeneration: Boolean = false,
) {
    /** True only when [compaction] carries a promoted non-blank summary prepended to [messages]. */
    val hasActiveSummary: Boolean
        get() = compaction?.hasActiveSummary == true
}

object ContextCompactionView {
    /**
     * Builds the synthetic summary message with an identity stable across every request built
     * from the same [compaction], instead of the fresh random id / wall-clock createdAt that
     * `UIMessage.user()` defaults to. `TimeReminderTransformer` injects a time reminder before
     * the first user message of a request; with a per-request identity here, that first message
     * - and so the whole request prefix - would change on every request, defeating provider
     * prompt caching after compaction (RC3).
     */
    internal fun summaryMessage(compaction: ConversationCompaction): UIMessage {
        val body = buildString {
            append(compaction.summary.trimEnd())
            append("\n\n[CompactedHistory compacted_through_node=\"")
            append(compaction.sourceEndNodeId)
            append("\" | Call conversation_history(mode=\"compacted\", before_node_id=\"")
            append(compaction.sourceEndNodeId)
            append("\") to inspect original messages before this summary]")
        }
        return UIMessage.user(body).copy(
            createdAt = compaction.createdAt.toKotlinInstant()
                .toLocalDateTime(TimeZone.currentSystemDefault()),
            // sourceEndNodeId is a MessageNode id, never a message id, so reusing it as this
            // synthetic message's id cannot collide with a real message's id.
            id = compaction.sourceEndNodeId,
        )
    }

    fun build(
        conversation: Conversation,
        compaction: ConversationCompaction?,
    ): CompactedMessageView {
        if (compaction == null) return rawView(conversation)
        // A pending-only shadow checkpoint (`summary.isBlank()`) has NOT been promoted yet.
        // Keep the full raw message list visible and preserve `compaction` metadata so
        // ShadowCompactor.tryAtomicSwap can evaluate thresholds against real raw tokens.
        if (!compaction.hasActiveSummary) {
            return rawView(conversation).copy(compaction = compaction)
        }

        val sourceEndIndex = conversation.messageNodes.indexOfFirst {
            it.id == compaction.sourceEndNodeId
        }
        val resolvedTailStartIndex = compaction.tailStartNodeId?.let { tailStartNodeId ->
            conversation.messageNodes.indexOfFirst { it.id == tailStartNodeId }
        }
        // A non-null tailStartNodeId that no longer resolves (its node was deleted) falls back
        // to sourceEndIndex + 1, same as a null tailStartNodeId: the next node simply becomes
        // the tail start rather than invalidating the whole compaction.
        val tailStartIndex = resolvedTailStartIndex?.takeIf { it >= 0 } ?: (sourceEndIndex + 1)
        if (
            sourceEndIndex < 0 ||
            tailStartIndex != sourceEndIndex + 1 ||
            tailStartIndex !in 0..conversation.messageNodes.size
        ) {
            return rawView(conversation)
        }

        return CompactedMessageView(
            messages = ContextCompactionPresentation.stripDisplayTools(
                listOf(summaryMessage(compaction)) +
                    conversation.currentMessages.drop(tailStartIndex),
            ),
            compaction = compaction,
            rawTailStartIndex = tailStartIndex,
        )
    }

    /**
     * Request view for regenerating at [endExclusive] (an index into [Conversation.messageNodes],
     * exclusive). Returns null when the stored compaction does not apply to that range, in which
     * case the caller keeps its raw behaviour.
     */
    fun buildForRange(
        conversation: Conversation,
        compaction: ConversationCompaction?,
        endExclusive: Int,
    ): CompactedMessageView? {
        val view = build(conversation, compaction)
        if (!view.hasActiveSummary) return null
        val activeCompaction = view.compaction ?: return null
        // rawTailStartIndex > endExclusive means the regenerated node sits inside the compacted
        // prefix; clearCompactionIfPrefixChanged already clears the compaction in that case, so
        // this check is only a defensive fallback.
        if (endExclusive !in view.rawTailStartIndex..conversation.messageNodes.size) return null

        return view.copy(
            messages = ContextCompactionPresentation.stripDisplayTools(
                listOf(summaryMessage(activeCompaction)) +
                    conversation.currentMessages.subList(view.rawTailStartIndex, endExclusive),
            ),
            isRangeRegeneration = true,
        )
    }

    /**
     * Merges a generation result produced from a request view (compacted, micro-compacted, or raw)
     * back into the authoritative [conversation]. The synthetic summary and any request-only
     * [MicroCompact] mutations ([CompactedMessageView.microCompactedMessageIds]) are NEVER
     * written back over stored Room messages.
     */
    fun mergeGeneratedMessages(
        conversation: Conversation,
        view: CompactedMessageView,
        generatedMessages: List<UIMessage>,
    ): Conversation {
        val summaryOffset = if (view.hasActiveSummary) 1 else 0
        val inputSize = view.messages.size
        val nodes = conversation.messageNodes.toMutableList()
        val locationByMessageId = HashMap<Uuid, Pair<Int, Int>>()
        nodes.forEachIndexed { nodeIndex, node ->
            node.messages.forEachIndexed { messageIndex, storedMessage ->
                locationByMessageId.putIfAbsent(storedMessage.id, nodeIndex to messageIndex)
            }
        }
        generatedMessages.forEachIndexed { index, message ->
            if (index < summaryOffset) return@forEachIndexed
            // Authoritative history guard: never overwrite historical messages that were only
            // pruned/stripped inside the request view by MicroCompact.
            if (message.id in view.microCompactedMessageIds) return@forEachIndexed

            val location = locationByMessageId[message.id]
            if (location != null) {
                val (nodeIndex, messageIndex) = location
                val node = nodes[nodeIndex]
                val replacement = ContextCompactionPresentation.preserveDisplayTools(
                    previous = node.messages[messageIndex],
                    replacement = message,
                )
                if (node.messages[messageIndex] != replacement) {
                    nodes[nodeIndex] = node.copy(
                        messages = node.messages.toMutableList().apply {
                            this[messageIndex] = replacement
                        },
                    )
                }
            } else if (index >= inputSize) {
                val boundaryNodeIndex = view.rawTailStartIndex + index - summaryOffset
                // For explicit historical regeneration (`isRangeRegeneration`), attach as a new
                // variant on the targeted boundary node. For normal tail generation, never merge
                // an ASSISTANT message as an alternate variant inside a concurrent USER steer node.
                val canAttachVariant = boundaryNodeIndex <= nodes.lastIndex &&
                    (view.isRangeRegeneration ||
                        nodes[boundaryNodeIndex].messages.firstOrNull()?.role == message.role)
                if (canAttachVariant) {
                    val node = nodes[boundaryNodeIndex]
                    val newMessages = node.messages + message
                    nodes[boundaryNodeIndex] = node.copy(
                        messages = newMessages,
                        selectIndex = newMessages.lastIndex,
                    )
                    locationByMessageId.putIfAbsent(message.id, boundaryNodeIndex to newMessages.lastIndex)
                } else {
                    nodes += message.toMessageNode()
                    locationByMessageId.putIfAbsent(message.id, nodes.lastIndex to 0)
                }
            }
        }

        return conversation.copy(messageNodes = nodes)
    }

    /**
     * Removes failed-attempt messages identified by [messageIds] from [conversation] before a
     * generation retry. Drops any node that becomes empty while leaving all other messages
     * (including concurrent user steer messages appended during the failed attempt) untouched.
     */
    fun rollbackMessageIds(
        conversation: Conversation,
        messageIds: Set<Uuid>,
    ): Conversation {
        if (messageIds.isEmpty()) return conversation
        val cleanedNodes = conversation.messageNodes.mapNotNull { node ->
            val kept = node.messages.filterNot { it.id in messageIds }
            if (kept.isEmpty()) {
                null
            } else if (kept.size == node.messages.size) {
                node
            } else {
                node.copy(
                    messages = kept,
                    selectIndex = node.selectIndex.coerceIn(0, kept.lastIndex),
                )
            }
        }
        return conversation.copy(messageNodes = cleanedNodes)
    }

    private fun rawView(conversation: Conversation) = CompactedMessageView(
        messages = ContextCompactionPresentation.stripDisplayTools(conversation.currentMessages),
        compaction = null,
        rawTailStartIndex = 0,
    )

    /** (node id, selected message id) for every node up to and including [endNodeId], or null if absent. */
    fun prefixSignatureUpTo(
        nodes: List<MessageNode>,
        endNodeId: Uuid,
    ): List<Pair<Uuid, Uuid>>? {
        val end = nodes.indexOfFirst { it.id == endNodeId }
        if (end < 0) return null
        return nodes.take(end + 1).map { it.id to it.currentMessage.id }
    }

    /** (node id, selected message id) for every node up to and including the compaction's source-end node, or null if that node is absent. */
    fun compactedPrefixSignature(
        nodes: List<MessageNode>,
        compaction: ConversationCompaction,
    ): List<Pair<Uuid, Uuid>>? = prefixSignatureUpTo(nodes, compaction.sourceEndNodeId)

    /** True when the active summary's covered prefix in [after] matches [before]. */
    fun activePrefixUnchanged(
        compaction: ConversationCompaction,
        before: List<MessageNode>,
        after: List<MessageNode>,
    ): Boolean {
        if (!compaction.hasActiveSummary) return true
        val expected = prefixSignatureUpTo(before, compaction.sourceEndNodeId) ?: return false
        return prefixSignatureUpTo(after, compaction.sourceEndNodeId) == expected
    }

    /** True when any staged pending shadow summary's covered prefix in [after] matches [before]. */
    fun pendingPrefixUnchanged(
        compaction: ConversationCompaction,
        before: List<MessageNode>,
        after: List<MessageNode>,
    ): Boolean {
        val pendingEnd = compaction.pendingSourceEndNodeId
        if (!compaction.hasPendingSummary || pendingEnd == null) return true
        val expected = prefixSignatureUpTo(before, pendingEnd) ?: return false
        return prefixSignatureUpTo(after, pendingEnd) == expected
    }

    /**
     * P1-06: True ONLY when BOTH the active compacted prefix AND any staged pending shadow
     * candidate prefix in [after] still match [before] verbatim. Deleting/editing a node inside
     * the pending candidate's range invalidates the candidate immediately.
     */
    fun compactedPrefixUnchanged(
        compaction: ConversationCompaction,
        before: List<MessageNode>,
        after: List<MessageNode>,
    ): Boolean = activePrefixUnchanged(compaction, before, after) &&
        pendingPrefixUnchanged(compaction, before, after)
}
