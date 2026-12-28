package me.rerere.rikkahub.data.repository

import android.util.Log
import kotlinx.serialization.SerializationException
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates
import java.time.Instant
import kotlin.uuid.Uuid

private const val SNAPSHOT_TAG = "ConversationSnapshot"

/**
 * Reads the full message nodes for [conversationId] using the same JSON repair / unreadable-row
 * degradation rules as the repository's normal conversation loading. Callers that need a
 * consistent snapshot with an index write must call this inside their Room transaction.
 */
internal suspend fun loadMessageNodesLocked(
    conversationId: String,
    messageNodeDAO: MessageNodeDAO,
    favoriteDAO: FavoriteDAO,
): List<MessageNode> {
    val favoriteNodeIds = favoriteDAO
        .getFavoriteNodeIdsOfConversation(conversationId)
        .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
        .toSet()

    val nodes = mutableListOf<MessageNode>()

    fun toMessageNodeOrNull(entity: MessageNodeEntity): MessageNode? {
        val messages = try {
            JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
        } catch (e: SerializationException) {
            val repaired = entity.messages.splitSqliteMergedSurrogates()
            if (repaired === entity.messages) {
                Log.e(SNAPSHOT_TAG, "loadMessageNodes: dropping corrupt node JSON (conversationId=$conversationId, nodeId=${entity.id})", e)
                return null
            }
            try {
                JsonInstant.decodeFromString<List<UIMessage>>(repaired)
            } catch (repairedErr: SerializationException) {
                Log.e(SNAPSHOT_TAG, "loadMessageNodes: dropping unrecoverable node JSON (conversationId=$conversationId, nodeId=${entity.id})", repairedErr)
                return null
            }
        }
        val nodeId = Uuid.parse(entity.id)
        return MessageNode(
            id = nodeId,
            messages = messages,
            selectIndex = entity.selectIndex,
            isFavorite = favoriteNodeIds.contains(nodeId)
        )
    }

    // Fallback for when a whole pageSize-row page fails to decode (a corrupt blob or bad
    // cursor state somewhere in the window): retry one row at a time so only the row(s) that
    // actually can't be read are dropped, instead of silently discarding the entire page.
    // Returns the number of node_index positions consumed, always pageSize unless the
    // conversation's data ends inside the window, which the caller MUST use to advance its
    // OFFSET-based pagination.
    suspend fun recoverPageRowByRow(offset: Int, pageSize: Int): Int {
        for (i in 0 until pageSize) {
            val rowOffset = offset + i
            val row = readMessageNodePageOrNull(
                readPage = { messageNodeDAO.getNodesOfConversationPaged(conversationId, 1, rowOffset) },
                onUnreadable = {
                    Log.e(SNAPSHOT_TAG, "loadMessageNodes: dropping unreadable node (conversationId=$conversationId, position=$rowOffset)", it)
                },
            ) ?: continue
            if (row.isEmpty()) return i
            toMessageNodeOrNull(row.single())?.let { nodes.add(it) }
        }
        return pageSize
    }

    var offset = 0
    val pageSize = 64
    while (true) {
        val page = readMessageNodePageOrNull(
            readPage = { messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset) },
            onUnreadable = {
                Log.e(SNAPSHOT_TAG, "loadMessageNodes: page failed to decode (conversationId=$conversationId, offset=$offset, pageSize=$pageSize); retrying row-by-row", it)
            },
        )
        if (page == null) {
            val consumed = recoverPageRowByRow(offset, pageSize)
            offset += consumed
            if (consumed < pageSize) break else continue
        }
        if (page.isEmpty()) break
        page.forEach { entity -> toMessageNodeOrNull(entity)?.let { nodes.add(it) } }
        offset += page.size
    }
    return nodes
}

internal fun conversationEntityToConversationModel(
    conversationEntity: ConversationEntity,
    messageNodes: List<MessageNode>,
): Conversation {
    return Conversation(
        id = Uuid.parse(conversationEntity.id),
        title = conversationEntity.title,
        messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
        createAt = Instant.ofEpochMilli(conversationEntity.createAt),
        updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
        assistantId = Uuid.parse(conversationEntity.assistantId),
        chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
        isPinned = conversationEntity.isPinned,
        customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
        modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
        lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
        workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
        folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        chatModelId = decodeChatModelId(conversationEntity.chatModelId),
    )
}
