package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.localFileUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Regression coverage for the auxiliary-task / Web-snapshot race:
 * title/suggestion jobs and metadata routes must never overwrite newer turn messages, and
 * attachment cleanup must only consider files unreferenced by the latest live state or DB.
 */
class ConversationWriteGuardTest {
    private val oldAttachment = "file:///upload/old.png"
    private val newAttachment = "file:///upload/new.png"

    private fun conversation(
        id: Uuid = Uuid.random(),
        revision: Long = 0L,
        title: String = "",
        nodes: List<MessageNode> = emptyList(),
        suggestions: List<String> = emptyList(),
        pinned: Boolean = false,
        modeInjectionIds: Set<Uuid> = emptySet(),
    ) = Conversation(
        id = id,
        assistantId = Uuid.random(),
        title = title,
        messageNodes = nodes,
        chatSuggestions = suggestions,
        isPinned = pinned,
        modeInjectionIds = modeInjectionIds,
        revision = revision,
    )

    private fun imageNode(url: String): MessageNode = MessageNode.of(
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image(url)))
    )

    private fun attachmentUrls(conversation: Conversation): Set<String> =
        conversation.messageNodes
            .flatMap { node -> node.messages.flatMap { it.parts } }
            .localFileUrls()

    @Test
    fun `stale aux snapshot cannot overwrite a newer turn or its attachment`() {
        val id = Uuid.random()
        val previousTurn = conversation(
            id = id,
            revision = 3L,
            title = "Old title",
            nodes = listOf(imageNode(oldAttachment)),
        )
        val liveNewTurn = previousTurn.copy(
            revision = 5L,
            title = "",
            messageNodes = listOf(imageNode(oldAttachment), imageNode(newAttachment)),
            chatSuggestions = listOf("fresh"),
        )
        val staleSuggestionSnapshot = previousTurn.copy(
            title = "Generated title",
            chatSuggestions = listOf("stale suggestion"),
        )

        val merge = mergeConversationSnapshotForPersistence(liveNewTurn, staleSuggestionSnapshot)

        assertTrue(merge.rejectedStaleSnapshot)
        assertSame(liveNewTurn, merge.conversation)
        assertTrue(newAttachment in attachmentUrls(merge.conversation))
        assertTrue(oldAttachment in attachmentUrls(merge.conversation))
        assertTrue(removedAttachmentUrls(liveNewTurn, merge.conversation).isEmpty())
    }

    @Test
    fun `aux field updates preserve newer messages and bump revision`() {
        val live = conversation(
            revision = 7L,
            title = "",
            nodes = listOf(imageNode(oldAttachment), imageNode(newAttachment)),
        )

        val titleUpdated = withNextConversationRevision(live, live.copy(title = "Fresh title"))
        val suggestionUpdated = withNextConversationRevision(
            live,
            live.copy(chatSuggestions = listOf("next")),
        )

        assertEquals("Fresh title", titleUpdated.title)
        assertEquals(live.messageNodes, titleUpdated.messageNodes)
        assertTrue(titleUpdated.revision > live.revision)
        assertEquals(live.messageNodes, suggestionUpdated.messageNodes)
        assertTrue(newAttachment in attachmentUrls(suggestionUpdated))
        assertTrue(suggestionUpdated.revision > live.revision)
    }

    @Test
    fun `same revision snapshot mutation is accepted then invalidates older snapshots`() {
        val id = Uuid.random()
        val live = conversation(id = id, revision = 2L, nodes = listOf(imageNode(oldAttachment)))
        val intentional = live.copy(
            messageNodes = live.messageNodes + imageNode(newAttachment),
        )

        val accepted = mergeConversationSnapshotForPersistence(live, intentional)
        assertFalse(accepted.rejectedStaleSnapshot)
        assertTrue(accepted.conversation.revision > live.revision)
        assertTrue(newAttachment in attachmentUrls(accepted.conversation))

        val laterStale = live.copy(title = "Stale title")
        val rejected = mergeConversationSnapshotForPersistence(accepted.conversation, laterStale)
        assertTrue(rejected.rejectedStaleSnapshot)
        assertSame(accepted.conversation, rejected.conversation)
        assertTrue(newAttachment in attachmentUrls(rejected.conversation))
    }

    @Test
    fun `web db snapshot metadata update cannot revert streaming messages or configurations`() {
        val id = Uuid.random()
        val dbSnapshot = conversation(
            id = id,
            revision = 0L,
            title = "DB title",
            nodes = listOf(imageNode(oldAttachment)),
        )
        val streamingLive = dbSnapshot.copy(
            revision = 9L,
            title = "Live title",
            messageNodes = listOf(imageNode(oldAttachment), imageNode(newAttachment)),
            modeInjectionIds = setOf(Uuid.random()),
        )

        // A Web route that read the DB snapshot and then whole-saved it would lose the new turn.
        val staleWebSave = mergeConversationSnapshotForPersistence(
            streamingLive,
            dbSnapshot.copy(isPinned = true),
        )
        assertTrue(staleWebSave.rejectedStaleSnapshot)
        assertSame(streamingLive, staleWebSave.conversation)
        assertTrue(newAttachment in attachmentUrls(staleWebSave.conversation))

        // The fixed field-level route updates only its column/field on top of the latest state.
        val pinnedFieldUpdate = withNextConversationRevision(
            streamingLive,
            streamingLive.copy(isPinned = true),
        )
        val injectionFieldUpdate = withNextConversationRevision(
            pinnedFieldUpdate,
            pinnedFieldUpdate.copy(modeInjectionIds = setOf(Uuid.random())),
        )
        assertEquals(streamingLive.messageNodes, injectionFieldUpdate.messageNodes)
        assertTrue(injectionFieldUpdate.isPinned)
        assertTrue(newAttachment in attachmentUrls(injectionFieldUpdate))
        assertTrue(injectionFieldUpdate.revision > streamingLive.revision)
    }

    @Test
    fun `removed attachment urls only include files removed from the authoritative diff`() {
        val before = conversation(
            nodes = listOf(
                imageNode(oldAttachment),
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "tool-1",
                                toolName = "read",
                                input = "{}",
                                output = listOf(UIMessagePart.Image(newAttachment)),
                            )
                        ),
                    )
                ),
            )
        )

        assertTrue(removedAttachmentUrls(before, before.copy(title = "metadata only")).isEmpty())
        assertTrue(removedAttachmentUrls(before, before.copy(messageNodes = before.messageNodes)).isEmpty())
        // Nested tool attachments count as references too.
        val withoutOld = before.copy(
            messageNodes = listOf(
                before.messageNodes[1],
            )
        )
        assertEquals(setOf(oldAttachment), removedAttachmentUrls(before, withoutOld))
    }

    @Test
    fun `attachment cleanup retains streaming task queue and persisted references`() {
        val streamingUrl = "file:///upload/streaming.png"
        val otherConversationUrl = "file:///upload/task-or-other.png"
        val unselectedBranchUrl = "file:///upload/unselected-branch.png"
        val queuedUrl = "file:///upload/queued.png"
        val submittingUrl = "file:///upload/submitting.png"
        val persistedUrl = "file:///upload/persisted.png"
        val orphanUrl = "file:///upload/orphan.png"

        val liveConversation = conversation(
            nodes = listOf(
                imageNode(streamingUrl),
                MessageNode(
                    messages = listOf(
                        UIMessage.user("selected"),
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Image(unselectedBranchUrl)),
                        ),
                    ),
                    selectIndex = 0,
                ),
            )
        )
        val taskOrOtherLiveConversation = conversation(nodes = listOf(imageNode(otherConversationUrl)))
        val pending = listOf(
            QueuedMessage(parts = listOf(UIMessagePart.Image(queuedUrl))),
            QueuedMessage(parts = listOf(UIMessagePart.Document(submittingUrl, "submitting.pdf"))),
        )

        val unreferenced = unreferencedConversationAttachmentUrls(
            candidates = setOf(
                streamingUrl,
                otherConversationUrl,
                unselectedBranchUrl,
                queuedUrl,
                submittingUrl,
                persistedUrl,
                orphanUrl,
            ),
            conversations = listOf(liveConversation, taskOrOtherLiveConversation),
            pendingMessages = pending,
            persistedReferencedUrls = setOf(persistedUrl),
        )

        assertEquals(setOf(orphanUrl), unreferenced)
    }

    @Test
    fun `unchanged state keeps identity and mismatched id is ignored`() {
        val live = conversation(revision = 4L, nodes = listOf(imageNode(oldAttachment)))
        assertSame(live, withNextConversationRevision(live, live.copy()))
        val mismatched = conversation(id = Uuid.random(), revision = 4L)
        assertSame(live, withNextConversationRevision(live, mismatched))
        assertTrue(mergeConversationSnapshotForPersistence(live, mismatched).rejectedStaleSnapshot)
    }
}
