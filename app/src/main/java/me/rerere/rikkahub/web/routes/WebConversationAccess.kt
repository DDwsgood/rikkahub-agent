package me.rerere.rikkahub.web.routes

import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.web.NotFoundException
import kotlin.uuid.Uuid

/**
 * Storage boundary behind [WebConversationAccess]. Kept as a small interface so the Web
 * authorization gate can be unit-tested on the JVM without Room/Android dependencies.
 *
 * Implementations MUST evaluate the ownership (`assistantId`) and non-private visibility
 * predicates in the data query itself; the facade relies on them never returning a row that
 * fails either predicate.
 */
internal interface WebConversationStore {
    suspend fun findVisibleConversation(id: Uuid, assistantId: Uuid): Conversation?
    suspend fun existsVisibleConversation(id: Uuid, assistantId: Uuid): Boolean
    suspend fun searchVisibleMessages(keyword: String, assistantId: Uuid): List<MessageSearchResult>
}

internal fun ConversationRepository.asWebConversationStore(): WebConversationStore =
    object : WebConversationStore {
        override suspend fun findVisibleConversation(id: Uuid, assistantId: Uuid): Conversation? =
            getVisibleConversationForAssistant(id, assistantId)

        override suspend fun existsVisibleConversation(id: Uuid, assistantId: Uuid): Boolean =
            existsVisibleConversationForAssistant(id, assistantId)

        override suspend fun searchVisibleMessages(
            keyword: String,
            assistantId: Uuid,
        ): List<MessageSearchResult> = searchVisibleMessagesForAssistant(keyword, assistantId)
    }

/**
 * Single authorization gate for Web conversation resources.
 *
 * Web serves exactly one logical principal: conversations owned by the pinned Main Bot
 * ([WEB_MAIN_BOT_ASSISTANT_ID]) that are not private Task/Scratchpad sessions. Every `{id}`
 * route (read, write, delete, message operations, tool approval, SSE) must resolve its target
 * through [requireVisibleId] or [requireVisibleConversation], and full-text search must go
 * through [searchVisibleMessages]. Missing, legacy-assistant, Task/Scratchpad and unknown-kind
 * conversations all resolve to the same `404 Conversation not found`, so callers cannot probe
 * which IDs exist or belong to another assistant.
 *
 * `move` follows the same strict contract: the Web API never adopts a conversation from a
 * deprecated legacy assistant (local History keeps owning that data). A Main Bot conversation
 * moving to the Main Bot is a no-op.
 */
internal class WebConversationAccess(
    private val store: WebConversationStore,
) {
    suspend fun requireVisibleId(rawId: String?): Uuid {
        val id = rawId.toUuid("conversation id")
        if (!store.existsVisibleConversation(id, WEB_MAIN_BOT_ASSISTANT_ID)) {
            throw NotFoundException("Conversation not found")
        }
        return id
    }

    suspend fun requireVisibleConversation(rawId: String?): Conversation {
        val id = rawId.toUuid("conversation id")
        return store.findVisibleConversation(id, WEB_MAIN_BOT_ASSISTANT_ID)
            ?: throw NotFoundException("Conversation not found")
    }

    suspend fun searchVisibleMessages(keyword: String): List<MessageSearchResult> =
        store.searchVisibleMessages(keyword, WEB_MAIN_BOT_ASSISTANT_ID)
}
