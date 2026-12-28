package me.rerere.rikkahub.data.db

import androidx.paging.PagingSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSource
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * End-to-end data-layer coverage for Web conversation isolation: legacy/info assistants,
 * Task/Scratchpad/unknown session kinds and folder paging must not leak through ownership
 * queries or Main-Bot-scoped FTS search, while local all-assistant search stays unchanged.
 */
@OptIn(ExperimentalUuidApi::class)
@RunWith(AndroidJUnit4::class)
class WebConversationIsolationInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testDbName = "web-conversation-isolation-test"
    private lateinit var database: AppDatabase
    private lateinit var conversationDao: ConversationDAO
    private lateinit var fts: MessageFtsManager

    private val mainBotId = DEFAULT_ASSISTANT_ID.toString()
    private val infoAssistantId = Uuid.random().toString()
    private val legacyAssistantId = Uuid.random().toString()

    @Before
    fun setUp() {
        context.deleteDatabase(testDbName)
        database = AppDatabaseFactory.create(context, testDbName)
        conversationDao = database.conversationDao()
        fts = MessageFtsManager(database)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(testDbName)
    }

    private suspend fun insertConversation(
        id: Uuid,
        assistantId: String,
        title: String,
        folderId: String = "",
    ) {
        conversationDao.insert(
            ConversationEntity(
                id = id.toString(),
                assistantId = assistantId,
                title = title,
                nodes = "[]",
                createAt = 1,
                updateAt = 2,
                chatSuggestions = "[]",
                isPinned = false,
                folderId = folderId,
            )
        )
    }

    private suspend fun insertSession(id: Uuid, kind: String, title: String = "") {
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = id.toString(),
                sessionKind = kind,
                title = title,
                createdAtMs = 1,
                updatedAtMs = 2,
            )
        )
    }

    private suspend fun seedIndexedConversation(
        id: Uuid,
        assistantId: String,
        title: String,
        messageText: String,
    ): Conversation {
        insertConversation(id, assistantId, title)
        val node = MessageNode(
            id = Uuid.random(),
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(messageText)),
                )
            ),
            selectIndex = 0,
        )
        database.messageNodeDao().insert(
            MessageNodeEntity(
                id = node.id.toString(),
                conversationId = id.toString(),
                nodeIndex = 0,
                messages = JsonInstant.encodeToString(node.messages),
                selectIndex = 0,
            )
        )
        return Conversation.ofId(id, Uuid.parse(assistantId)).copy(
            title = title,
            messageNodes = listOf(node),
        )
    }

    @Test
    fun visibleConversationLookupRequiresMainBotOwnershipAndNonPrivateSession() = runBlocking {
        val mainVisible = Uuid.random()
        val mainBotRow = Uuid.random()
        val legacy = Uuid.random()
        val info = Uuid.random()
        val task = Uuid.random()
        val scratchpad = Uuid.random()
        val unknownKind = Uuid.random()

        insertConversation(mainVisible, mainBotId, "Main visible")
        insertConversation(mainBotRow, mainBotId, "Main row")
        insertSession(mainBotRow, SessionKind.MAIN_BOT.wire, "Main row")
        insertConversation(legacy, legacyAssistantId, "Legacy")
        insertConversation(info, infoAssistantId, "Info")
        insertConversation(task, mainBotId, "Task")
        insertSession(task, SessionKind.TASK.wire, "Task")
        insertConversation(scratchpad, mainBotId, "Scratchpad")
        insertSession(scratchpad, SessionKind.SCRATCHPAD.wire, "Scratchpad")
        insertConversation(unknownKind, mainBotId, "Unknown")
        insertSession(unknownKind, "future_unknown_kind", "Unknown")

        val visibleIds = listOf(mainVisible, mainBotRow)
        val hiddenIds = listOf(legacy, info, task, scratchpad, unknownKind, Uuid.random())

        for (id in visibleIds) {
            assertNotNull(
                "Main Bot conversation $id must be visible",
                conversationDao.getVisibleConversationOfAssistant(id.toString(), mainBotId),
            )
            assertTrue(conversationDao.existsVisibleConversationOfAssistant(id.toString(), mainBotId))
        }
        for (id in hiddenIds) {
            assertNull(
                "Hidden conversation $id must not resolve for the Main Bot",
                conversationDao.getVisibleConversationOfAssistant(id.toString(), mainBotId),
            )
            assertFalse(conversationDao.existsVisibleConversationOfAssistant(id.toString(), mainBotId))
        }

        // The predicate is owner-parameterised, so legacy assistants still resolve their own
        // rows through the same query when explicitly requested.
        assertEquals(
            legacy.toString(),
            conversationDao.getVisibleConversationOfAssistant(legacy.toString(), legacyAssistantId)?.id,
        )
        assertEquals(
            info.toString(),
            conversationDao.getVisibleConversationOfAssistant(info.toString(), infoAssistantId)?.id,
        )

        assertEquals(
            setOf(mainVisible.toString(), mainBotRow.toString()),
            conversationDao.getConversationsOfAssistant(mainBotId).first().map { it.id }.toSet(),
        )
    }

    @Test
    fun folderPagingFiltersByAssistantOwnershipAndPrivateSessions() = runBlocking {
        val folderId = Uuid.random().toString()
        val mainVisible = Uuid.random()
        val mainBotRow = Uuid.random()
        val legacy = Uuid.random()
        val task = Uuid.random()

        insertConversation(mainVisible, mainBotId, "Main visible", folderId)
        insertConversation(mainBotRow, mainBotId, "Main row", folderId)
        insertSession(mainBotRow, SessionKind.MAIN_BOT.wire, "Main row")
        insertConversation(legacy, legacyAssistantId, "Legacy", folderId)
        insertConversation(task, mainBotId, "Task", folderId)
        insertSession(task, SessionKind.TASK.wire, "Task")

        val mainPage = conversationDao
            .getConversationsOfFolderPaging(folderId, mainBotId)
            .load(PagingSource.LoadParams.Refresh<Int>(key = null, loadSize = 20, placeholdersEnabled = false))
        assertTrue(mainPage is PagingSource.LoadResult.Page)
        assertEquals(
            setOf(mainVisible.toString(), mainBotRow.toString()),
            (mainPage as PagingSource.LoadResult.Page).data.map { it.id }.toSet(),
        )

        val legacyPage = conversationDao
            .getConversationsOfFolderPaging(folderId, legacyAssistantId)
            .load(PagingSource.LoadParams.Refresh<Int>(key = null, loadSize = 20, placeholdersEnabled = false))
        assertTrue(legacyPage is PagingSource.LoadResult.Page)
        assertEquals(
            setOf(legacy.toString()),
            (legacyPage as PagingSource.LoadResult.Page).data.map { it.id }.toSet(),
        )
    }

    @Test
    fun mainBotVisibleSearchExcludesLegacyTaskAndForeignOwnedMemoryRowsBeforeLimit() = runBlocking {
        val mainId = Uuid.random()
        val legacyId = Uuid.random()
        val taskId = Uuid.random()

        val main = seedIndexedConversation(mainId, mainBotId, "Main", "isolationtoken main visible")
        val legacy = seedIndexedConversation(legacyId, legacyAssistantId, "Legacy", "isolationtoken legacy secret")
        val task = seedIndexedConversation(taskId, mainBotId, "Task", "isolationtoken task secret")
        insertSession(taskId, SessionKind.TASK.wire, "Task metadata")

        database.memoryDao().insertMemory(
            MemoryEntity(assistantId = "__global__", content = "isolationtoken global note", updatedAtMs = 10)
        )
        database.memoryDao().insertMemory(
            MemoryEntity(assistantId = legacyAssistantId, content = "isolationtoken legacy note", updatedAtMs = 11)
        )

        fts.indexConversation(main)
        fts.indexConversation(legacy)
        fts.indexConversation(task)
        fts.syncAllMemories()

        val visible = fts.search(
            keyword = "isolationtoken",
            assistantId = mainBotId,
            visibleMainBotOnly = true,
        )
        assertEquals(2, visible.size)
        assertEquals(
            setOf(
                mainId.toString() to MessageSearchSource.MESSAGE,
                MAIN_BOT_CONVERSATION_ID.toString() to MessageSearchSource.MEMORY,
            ),
            visible.map { it.conversationId to it.source }.toSet(),
        )

        // Existing assistant-scoped API (tool search) keeps Task hits but still excludes legacy
        // assistant rows; all-assistant search (local phone UI) keeps legacy and task hits.
        val assistantScoped = fts.search("isolationtoken", assistantId = mainBotId)
        assertTrue(assistantScoped.any { it.conversationId == mainId.toString() })
        assertTrue(assistantScoped.any { it.conversationId == taskId.toString() })
        assertFalse(assistantScoped.any { it.conversationId == legacyId.toString() })

        val allAssistants = fts.search("isolationtoken")
        assertTrue(allAssistants.any { it.conversationId == legacyId.toString() })
        assertTrue(allAssistants.any { it.conversationId == taskId.toString() })
        assertEquals(2, allAssistants.count { it.source == MessageSearchSource.MEMORY })
    }
}
