package me.rerere.rikkahub.web.routes

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSource
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ForbiddenException
import me.rerere.rikkahub.web.NotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * Web conversation resources are gated by one predicate: exists AND owned by the pinned Main
 * Bot AND not private (Task/Scratchpad/unknown session kind). Legacy-assistant and private
 * conversations must be indistinguishable from missing ones, for reads and `move` alike.
 */
class WebConversationAccessTest {

    private data class FakeRow(
        val conversation: Conversation,
        val assistantId: Uuid,
        val visible: Boolean,
    )

    private class FakeWebConversationStore(
        rows: List<FakeRow>,
    ) : WebConversationStore {
        private val rowsById = rows.associateBy { it.conversation.id }
        val requestedAssistantIds = mutableListOf<Uuid>()
        val searchedKeywords = mutableListOf<String>()

        override suspend fun findVisibleConversation(id: Uuid, assistantId: Uuid): Conversation? {
            requestedAssistantIds += assistantId
            val row = rowsById[id] ?: return null
            return row.conversation.takeIf { row.visible && row.assistantId == assistantId }
        }

        override suspend fun existsVisibleConversation(id: Uuid, assistantId: Uuid): Boolean {
            requestedAssistantIds += assistantId
            val row = rowsById[id] ?: return false
            return row.visible && row.assistantId == assistantId
        }

        override suspend fun searchVisibleMessages(
            keyword: String,
            assistantId: Uuid,
        ): List<MessageSearchResult> {
            requestedAssistantIds += assistantId
            searchedKeywords += keyword
            return listOf(
                MessageSearchResult(
                    nodeId = "node-1",
                    messageId = "message-1",
                    conversationId = "conversation-1",
                    title = "Main",
                    updateAt = Instant.ofEpochMilli(1),
                    snippet = "[$keyword]",
                    source = MessageSearchSource.MESSAGE,
                )
            )
        }
    }

    private fun fixture(): Triple<Uuid, List<FakeRow>, WebConversationAccess> {
        val mainId = Uuid.random()
        val legacyId = Uuid.random()
        val infoId = Uuid.random()
        val privateId = Uuid.random()
        val rows = listOf(
            FakeRow(Conversation.ofId(mainId, assistantId = DEFAULT_ASSISTANT_ID), DEFAULT_ASSISTANT_ID, visible = true),
            FakeRow(Conversation.ofId(legacyId, assistantId = legacyId), legacyId, visible = true),
            FakeRow(Conversation.ofId(infoId, assistantId = infoId), infoId, visible = true),
            FakeRow(Conversation.ofId(privateId, assistantId = DEFAULT_ASSISTANT_ID), DEFAULT_ASSISTANT_ID, visible = false),
        )
        return Triple(mainId, rows, WebConversationAccess(FakeWebConversationStore(rows)))
    }

    private suspend fun failureOf(block: suspend () -> Unit): Throwable? = runCatching { block() }.exceptionOrNull()

    @Test
    fun `main bot conversation resolves by id and through full conversation lookup`() = runBlocking {
        val (mainId, rows, access) = fixture()
        val expected = rows.first().conversation

        assertEquals(mainId, access.requireVisibleId(mainId.toString()))
        assertSame(expected, access.requireVisibleConversation(mainId.toString()))
    }

    @Test
    fun `legacy info and private conversations resolve to the same not found error as missing`() = runBlocking {
        val (_, rows, access) = fixture()
        val missingId = Uuid.random()
        val hiddenIds = listOf(
            rows[1].conversation.id, // legacy assistant
            rows[2].conversation.id, // second built-in/info-style assistant
            rows[3].conversation.id, // task/scratchpad row (visible=false)
            missingId,
        )

        for (id in hiddenIds) {
            val idError = failureOf { access.requireVisibleId(id.toString()) }
            val conversationError = failureOf { access.requireVisibleConversation(id.toString()) }
            assertTrue("id check must reject $id with NotFound", idError is NotFoundException)
            assertTrue("read check must reject $id with NotFound", conversationError is NotFoundException)
            assertEquals("Conversation not found", idError?.message)
            assertEquals("Conversation not found", conversationError?.message)
        }
    }

    @Test
    fun `move pre-gate rejects legacy private and missing conversations before target work or mutation`() = runBlocking {
        val (mainId, rows, access) = fixture()
        val hiddenIds = listOf(
            rows[1].conversation.id, // legacy assistant
            rows[2].conversation.id, // second assistant
            rows[3].conversation.id, // private session
            Uuid.random(), // missing
        )
        for (id in hiddenIds) {
            val error = failureOf { requireWebMoveConversationId(access, id.toString()) }
            assertTrue(error is NotFoundException)
            assertEquals("Conversation not found", error?.message)
        }

        // The reserved Main Bot conversation itself is never movable.
        val mainBotRow = FakeRow(
            Conversation.ofId(MAIN_BOT_CONVERSATION_ID, assistantId = DEFAULT_ASSISTANT_ID),
            DEFAULT_ASSISTANT_ID,
            visible = true,
        )
        val mainBotAccess = WebConversationAccess(FakeWebConversationStore(listOf(mainBotRow)))
        val mainBotError = failureOf {
            requireWebMoveConversationId(mainBotAccess, MAIN_BOT_CONVERSATION_ID.toString())
        }
        assertTrue(mainBotError is ForbiddenException)
        assertEquals("Cannot move the main bot", mainBotError?.message)

        // A visible Main Bot conversation passes the pre-gate and target validation only
        // accepts the pinned Main Bot assistant.
        assertEquals(mainId, requireWebMoveConversationId(access, mainId.toString()))
        val settings = Settings(
            assistants = listOf(Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")),
        )
        val targetError = runCatching {
            requireWebMoveTarget(Uuid.random().toString(), settings)
        }.exceptionOrNull()
        assertTrue(targetError is BadRequestException)
        assertEquals("Conversations can only belong to the main bot", targetError?.message)
        assertEquals(DEFAULT_ASSISTANT_ID, requireWebMoveTarget(DEFAULT_ASSISTANT_ID.toString(), settings))
    }

    @Test
    fun `malformed and missing ids keep bad request semantics`() = runBlocking {
        val (_, _, access) = fixture()
        val malformed = failureOf { access.requireVisibleId("not-a-uuid") }
        assertTrue(malformed is BadRequestException)
        assertEquals("Invalid conversation id", malformed?.message)

        val missing = failureOf { access.requireVisibleConversation(null) }
        assertTrue(missing is BadRequestException)
        assertEquals("Missing conversation id", missing?.message)
    }

    @Test
    fun `search always passes the pinned main bot assistant and forwards the keyword`() = runBlocking {
        val store = FakeWebConversationStore(emptyList())
        val access = WebConversationAccess(store)

        val results = access.searchVisibleMessages("needle")

        assertEquals(listOf(WEB_MAIN_BOT_ASSISTANT_ID), store.requestedAssistantIds)
        assertEquals(listOf("needle"), store.searchedKeywords)
        assertEquals(1, results.size)
        assertEquals("message-1", results.single().messageId)
    }
}
