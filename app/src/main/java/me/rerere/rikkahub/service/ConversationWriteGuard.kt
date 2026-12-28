package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls

/**
 * Result of merging a full Conversation snapshot into the current live state.
 *
 * [rejectedStaleSnapshot] is true when the incoming snapshot was based on an older revision
 * than the live state. In that case [conversation] is the live state unchanged, so callers
 * must not apply the stale snapshot's messages/metadata.
 */
internal data class ConversationSnapshotMergeResult(
    val conversation: Conversation,
    val rejectedStaleSnapshot: Boolean,
)

/**
 * Merge protection for whole-object saves. A snapshot taken at an older [Conversation.revision]
 * can never overwrite the live state: a title/suggestion task or a Web/UI request that read the
 * DB before a new streaming turn must not revert newer messages or delete their attachments.
 *
 * Snapshots at the current revision are intentional mutations of that state and are accepted
 * with the next revision so any other already-captured snapshots become stale.
 */
internal fun mergeConversationSnapshotForPersistence(
    current: Conversation,
    incoming: Conversation,
): ConversationSnapshotMergeResult {
    if (current.id != incoming.id) {
        return ConversationSnapshotMergeResult(current, rejectedStaleSnapshot = true)
    }
    val normalizedIncoming = incoming.copy(revision = current.revision)
    if (normalizedIncoming == current) {
        return ConversationSnapshotMergeResult(current, rejectedStaleSnapshot = false)
    }
    if (incoming.revision < current.revision) {
        return ConversationSnapshotMergeResult(current, rejectedStaleSnapshot = true)
    }
    val nextRevision = maxOf(current.revision, incoming.revision) + 1
    return ConversationSnapshotMergeResult(
        conversation = incoming.copy(revision = nextRevision),
        rejectedStaleSnapshot = false,
    )
}

/**
 * Returns [current] unchanged when [candidate] has no effective change, otherwise returns
 * [candidate] with a monotonically newer revision than [current].
 */
internal fun withNextConversationRevision(
    current: Conversation,
    candidate: Conversation,
): Conversation {
    if (candidate.id != current.id) return current
    if (candidate === current) return current
    if (candidate.copy(revision = current.revision) == current) return current
    return candidate.copy(revision = current.revision + 1)
}

/**
 * Local `file://` URLs that were present in [before]'s messages and are no longer present in
 * [after]'s newest message nodes. Only the authoritative current→next state transition should
 * feed this helper; a stale snapshot would report newer attachments as "removed".
 */
internal fun removedAttachmentUrls(before: Conversation, after: Conversation): Set<String> {
    if (before.messageNodes === after.messageNodes) return emptySet()
    val afterUrls = after.detachedFileUrls()
    return before.detachedFileUrls().filterTo(LinkedHashSet()) { it !in afterUrls }
}

/**
 * Computes which candidate attachments are still referenced by the latest live conversation
 * states (including unselected branches and nested tool results), pending queue/submitting
 * messages, or persisted DB references. Conservative: anything referenced anywhere is retained.
 */
internal fun unreferencedConversationAttachmentUrls(
    candidates: Collection<String>,
    conversations: Collection<Conversation>,
    pendingMessages: Collection<QueuedMessage> = emptyList(),
    persistedReferencedUrls: Set<String> = emptySet(),
): Set<String> {
    if (candidates.isEmpty()) return emptySet()
    val retained = buildSet {
        conversations.forEach { conversation -> addAll(conversation.detachedFileUrls()) }
        addAll(pendingMessages.flatMap { it.parts }.localFileUrls())
        addAll(persistedReferencedUrls)
    }
    return candidates.filterTo(LinkedHashSet()) { it !in retained }
}

private fun Conversation.detachedFileUrls(): Set<String> =
    messageNodes.flatMap { node -> node.messages.flatMap { message -> message.parts } }.localFileUrls()
