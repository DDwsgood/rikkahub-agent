package me.rerere.rikkahub.data.db.dao

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageNodeStatsTest {
    private lateinit var database: AppDatabase
    private lateinit var dao: MessageNodeDAO
    private var nodeIndex = 0

    @Before
    fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
        dao = database.messageNodeDao()
        insertConversation("stats-test")
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun realUsageIsIndependentOfSavedMessagesAndClearIsScoped() = runBlocking {
        insertMessages("""[{"role":"user","createdAt":"2026-08-12T09:00:00"}]""")
        val usage = database.usageRecordDao()
        val row = UsageRecordEntity(createdAt = 1000, source = "WORKER", channel = "APP",
            modelId = "1", modelName = "alias", taskId = "task", runId = "1",
            promptTokens = 700, completionTokens = 30, cachedTokens = 50)
        usage.insert(row)
        usage.insert(row.copy(promptTokens = null, completionTokens = null, cachedTokens = null))
        val bucket = usage.observeUsage(0).first().single()
        assertEquals(2L, bucket.requests)
        assertEquals(1L, bucket.reported)
        assertEquals(700L, bucket.input)
        assertEquals(730L, usage.observeTaskTokens("task").first())
        assertEquals(bucket, usage.observeUsage(0).first().single())
        usage.clear()
        assertTrue(usage.observeUsage(0).first().isEmpty())
        assertEquals(1, dao.getTokenStats().totalMessages)
    }

    @Test
    fun heatmapSkipsBackgroundEventsButCountsExplicitUserPastes() = runBlocking {
        listOf("TASK", "CRON", "APP", null).forEach { origin ->
            val field = origin?.let { "\"turnOrigin\":\"$it\"," }.orEmpty()
            insertMessages("""[{$field"role":"user","createdAt":"2026-08-12T09:00:00","parts":[{"text":"[Task Completed]\ntask_id: x"}]}]""")
        }
        assertEquals(1, dao.getMessageCountPerDay("2026-08-12").single().count)
    }

    @Test
    fun malformedRowsAreSkippedWhileSelectedValidMessagesAreAggregated() = runBlocking {
        insertMessages("""[{"role":"user"""")
        insertMessages(
            """[
                {"role":"user","createdAt":"2026-08-12T09:00:00"},
                {"role":"assistant","createdAt":"2026-08-12T09:01:00",
                 "usage":{"promptTokens":100,"completionTokens":40,"cachedTokens":20}},
                {"role":"user","createdAt":"2026-08-12T10:00:00"},
                {"role":"user","createdAt":"2026-08-13T09:00:00"},
                {"role":"user","createdAt":"2026-08-01T09:00:00"}
            ]""".trimIndent()
        )
        insertMessages("not json")
        insertMessages(
            """[{"role":"assistant","createdAt":"2026-08-13T09:01:00",
                 "usage":{"promptTokens":50,"completionTokens":10,"cachedTokens":5}}]"""
        )
        insertMessages("[]")

        // Only select_index=0 of each valid node is part of the conversation: the user message
        // from node-1 and the assistant message from node-3. The other edited variants are not.
        assertEquals(MessageTokenStats(2, 50, 10, 5), dao.getTokenStats())
        assertEquals(
            mapOf("2026-08-12" to 1),
            dao.getMessageCountPerDay("2026-08-12").associate { it.day to it.count },
        )
        assertEquals(5, dao.getNodesOfConversation("stats-test").size)
    }

    @Test
    fun earlierRequestsOfOneMessageAreCounted() = runBlocking {
        insertMessages(
            """[{"role":"assistant","createdAt":"2026-08-13T09:01:00",
                 "usage":{"promptTokens":150,"completionTokens":20,"cachedTokens":5,
                          "priorPromptTokens":100,"priorCompletionTokens":10}}]"""
        )
        insertMessages(
            """[{"role":"assistant","createdAt":"2026-08-13T09:02:00",
                 "usage":{"promptTokens":1,"completionTokens":2,"cachedTokens":3}}]"""
        )
        assertEquals(MessageTokenStats(2, 251, 32, 8), dao.getTokenStats())
    }

    @Test
    fun onlyMalformedOrEmptyRowsProduceEmptyStats() = runBlocking {
        insertMessages("")
        insertMessages("[")
        insertMessages("not json")
        insertMessages("[]")

        assertEquals(MessageTokenStats(), dao.getTokenStats())
        assertEquals(emptyList<MessageDayCount>(), dao.getMessageCountPerDay("2026-08-12"))
    }

    @Test
    fun emptyDatabaseProducesEmptyStats() = runBlocking {
        assertEquals(MessageTokenStats(), dao.getTokenStats())
        assertEquals(emptyList<MessageDayCount>(), dao.getMessageCountPerDay("2026-08-12"))
    }

    @Test
    fun selectIndexChoosesEditedVariantAndOutOfRangeFallsBackToFirstMessage() = runBlocking {
        // select_index=1 selects the second (assistant) variant and ignores the first's usage.
        insertMessages(
            messages = """[
                {"role":"assistant","createdAt":"2026-08-12T08:00:00",
                 "usage":{"promptTokens":999,"completionTokens":999,"cachedTokens":999}},
                {"role":"assistant","createdAt":"2026-08-13T08:00:00",
                 "usage":{"promptTokens":100,"completionTokens":40,"cachedTokens":20}}
            ]""".trimIndent(),
            selectIndex = 1,
        )
        // Out-of-range select_index falls back to index 0.
        insertMessages(
            messages = """[
                {"role":"user","createdAt":"2026-08-12T09:00:00"},
                {"role":"user","createdAt":"2026-08-13T09:00:00"}
            ]""".trimIndent(),
            selectIndex = 5,
        )
        // Negative select_index also falls back to index 0.
        insertMessages(
            messages = """[
                {"role":"user","createdAt":"2026-08-14T09:00:00"},
                {"role":"user","createdAt":"2026-08-15T09:00:00"}
            ]""".trimIndent(),
            selectIndex = -1,
        )

        assertEquals(MessageTokenStats(3, 100, 40, 20), dao.getTokenStats())
        assertEquals(
            mapOf("2026-08-12" to 1, "2026-08-14" to 1),
            dao.getMessageCountPerDay("2026-08-12").associate { it.day to it.count },
        )
    }

    @Test
    fun taskAndScratchpadSessionsAreExcludedWhileRegularAndMainBotAreIncluded() = runBlocking {
        val taskConv = "task-conv"
        val scratchConv = "scratch-conv"
        val mainBotConv = "main-bot-conv"
        val regularConv = "regular-conv"
        insertConversation(taskConv)
        insertConversation(scratchConv)
        insertConversation(mainBotConv)
        insertConversation(regularConv)
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = taskConv,
                sessionKind = SessionKind.TASK.wire,
                createdAtMs = 1,
                updatedAtMs = 1,
            )
        )
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = scratchConv,
                sessionKind = SessionKind.SCRATCHPAD.wire,
                createdAtMs = 1,
                updatedAtMs = 1,
            )
        )
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = mainBotConv,
                sessionKind = SessionKind.MAIN_BOT.wire,
                createdAtMs = 1,
                updatedAtMs = 1,
            )
        )

        insertMessages(
            conversationId = regularConv,
            messages = """[{"role":"user","createdAt":"2026-08-20T09:00:00"}]""",
        )
        insertMessages(
            conversationId = mainBotConv,
            messages = """[{"role":"assistant","createdAt":"2026-08-20T09:01:00",
                "usage":{"promptTokens":10,"completionTokens":2,"cachedTokens":1}}]""",
        )
        insertMessages(
            conversationId = taskConv,
            messages = """[{"role":"user","createdAt":"2026-08-20T09:02:00",
                "usage":{"promptTokens":100,"completionTokens":50,"cachedTokens":25}}]""",
        )
        insertMessages(
            conversationId = scratchConv,
            messages = """[{"role":"user","createdAt":"2026-08-20T09:03:00",
                "usage":{"promptTokens":200,"completionTokens":60,"cachedTokens":30}}]""",
        )

        assertEquals(MessageTokenStats(2, 10, 2, 1), dao.getTokenStats())
        assertEquals(
            mapOf("2026-08-20" to 1),
            dao.getMessageCountPerDay("2026-08-20").associate { it.day to it.count },
        )
        // Nodes remain stored; only the statistics queries exclude private sessions.
        assertEquals(1, dao.getNodesOfConversation(taskConv).size)
        assertEquals(1, dao.getNodesOfConversation(scratchConv).size)
    }

    @Test
    fun deletingConversationCascadesMessageNodesAndClearsTheirStats() = runBlocking {
        val keepConv = "keep-conv"
        insertConversation(keepConv)
        insertMessages(
            messages = """[{"role":"user","createdAt":"2026-08-21T09:00:00",
                "usage":{"promptTokens":30,"completionTokens":3,"cachedTokens":1}}]""",
        )
        insertMessages(
            conversationId = keepConv,
            messages = """[{"role":"user","createdAt":"2026-08-22T09:00:00",
                "usage":{"promptTokens":20,"completionTokens":2,"cachedTokens":1}}]""",
        )
        assertEquals(MessageTokenStats(2, 50, 5, 2), dao.getTokenStats())

        database.openHelper.writableDatabase.execSQL("PRAGMA foreign_keys=ON")
        val orphanFailure = runCatching {
            dao.insert(
                MessageNodeEntity(
                    id = "orphan-node",
                    conversationId = "missing-conversation",
                    nodeIndex = 0,
                    messages = "[]",
                    selectIndex = 0,
                )
            )
        }.exceptionOrNull()
        assertNotNull("foreign key must reject orphan message nodes", orphanFailure)

        database.conversationDao().deleteById("stats-test")
        assertTrue("conversation delete must cascade message nodes", dao.getNodesOfConversation("stats-test").isEmpty())
        assertEquals(1, dao.getNodesOfConversation(keepConv).size)
        assertEquals(MessageTokenStats(1, 20, 2, 1), dao.getTokenStats())
        assertEquals(
            mapOf("2026-08-22" to 1),
            dao.getMessageCountPerDay("2026-08-21").associate { it.day to it.count },
        )
    }

    private suspend fun insertConversation(id: String) {
        database.conversationDao().insert(
            ConversationEntity(
                id = id,
                assistantId = "assistant",
                title = "Stats test $id",
                nodes = "[]",
                createAt = 0,
                updateAt = 0,
                chatSuggestions = "[]",
                isPinned = false,
            )
        )
    }

    private suspend fun insertMessages(
        messages: String,
        conversationId: String = "stats-test",
        selectIndex: Int = 0,
    ) {
        val index = nodeIndex++
        dao.insert(
            MessageNodeEntity(
                id = "node-$index",
                conversationId = conversationId,
                nodeIndex = index,
                messages = messages,
                selectIndex = selectIndex,
            )
        )
    }
}
