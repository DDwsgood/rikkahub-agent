package me.rerere.rikkahub.data.repository

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchScope
import me.rerere.rikkahub.data.db.fts.MessageSearchSource
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/** Doctor/manual repair must rebuild both FTS tables including task/artifact/orphan/memory rows. */
@RunWith(AndroidJUnit4::class)
class SearchIndexRebuildCoverageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File
    private lateinit var databaseFile: File
    private lateinit var database: AppDatabase
    private lateinit var appScope: AppScope
    private lateinit var fts: MessageFtsManager
    private lateinit var maintenance: SearchIndexMaintenance

    @Before
    fun setUp() {
        context.getSharedPreferences("fts_index_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "fts-rebuild-test-").toFile()
        databaseFile = File(directory, "db")
        database = AppDatabaseFactory.create(context, databaseFile.path)
        appScope = AppScope()
        fts = MessageFtsManager(database)
        maintenance = SearchIndexMaintenance(
            context = context,
            database = database,
            messageFtsManager = fts,
            conversationDAO = database.conversationDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            appScope = appScope,
        )
    }

    @After
    fun tearDown() {
        appScope.cancel()
        database.close()
        directory.deleteRecursively()
        context.getSharedPreferences("fts_index_recovery", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun repairRebuildsSelectedBranchTaskArtifactOrphanAndMemoryButNotScratchpad() = runBlocking {
        // Allow seeding legacy direct-mode orphan task sessions/artifacts without parent rows.
        database.openHelper.writableDatabase.execSQL("PRAGMA foreign_keys=OFF")

        val assistantId = DEFAULT_ASSISTANT_ID.toString()
        val visibleId = Uuid.random().toString()
        val nodeId = Uuid.random().toString()
        val stale = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("stalebranchtoken")))
        val selected = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("selectedbranchtoken")))
        // Malformed optional metadata must not skip the selected message or force a retry.
        insertConversation(visibleId, assistantId, "Visible", chatSuggestions = "invalid-json")
        database.messageNodeDao().insert(
            MessageNodeEntity(
                id = nodeId,
                conversationId = visibleId,
                nodeIndex = 0,
                messages = JsonInstant.encodeToString(listOf(stale, selected)),
                selectIndex = 1,
            )
        )

        val taskId = Uuid.random().toString()
        insertConversation(taskId, assistantId, "Task conversation")
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = taskId,
                sessionKind = "task",
                title = "tasksessiontoken",
                summary = "tasksummarytoken",
                createdAtMs = 1,
                updatedAtMs = 2,
            )
        )
        database.taskArtifactDao().upsert(
            TaskArtifactEntity(
                id = "artifact-1",
                taskConversationId = taskId,
                type = "text",
                title = "artifacttitletoken",
                description = "artifactdescriptiontoken",
                content = "artifactbodytoken",
                createdAtMs = 3,
            )
        )

        val orphanTaskId = Uuid.random().toString()
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = orphanTaskId,
                sessionKind = "task",
                title = "orphantasktoken",
                summary = "orphansummarytoken",
                createdAtMs = 1,
                updatedAtMs = 2,
            )
        )
        database.taskArtifactDao().upsert(
            TaskArtifactEntity(
                id = "artifact-orphan",
                taskConversationId = orphanTaskId,
                type = "text",
                title = "orphanartifacttoken",
                description = "orphanartifactdescriptiontoken",
                content = "orphanartifactbodytoken",
                createdAtMs = 3,
            )
        )

        val scratchId = Uuid.random().toString()
        insertConversation(scratchId, assistantId, "scratchsecrettitle")
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = scratchId,
                sessionKind = "scratchpad",
                title = "scratchsecrettitle",
                createdAtMs = 1,
                updatedAtMs = 2,
            )
        )
        database.messageNodeDao().insert(
            MessageNodeEntity(
                id = Uuid.random().toString(),
                conversationId = scratchId,
                nodeIndex = 0,
                messages = JsonInstant.encodeToString(
                    listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("scratchsecrettoken"))))
                ),
                selectIndex = 0,
            )
        )

        database.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = MemoryRepository.GLOBAL_MEMORY_ID,
                content = "memorynotetoken",
                updatedAtMs = 7L,
            )
        )

        assertEquals(3, maintenance.repairAndRebuildIndexes())

        val selectedHit = fts.search("selectedbranchtoken").single()
        assertEquals(nodeId, selectedHit.nodeId)
        assertEquals(MessageSearchSource.MESSAGE, selectedHit.source)
        assertTrue("stale branch must not be indexed", fts.search("stalebranchtoken").isEmpty())

        // Orphan task sessions/artifacts have no ConversationEntity, so only the scoped
        // (LEFT JOIN) query path can return them.
        assertEquals(
            MessageSearchSource.TASK,
            fts.searchScoped("tasksummarytoken", scope = MessageSearchScope.TASKS).single().source,
        )
        assertEquals(
            MessageSearchSource.ARTIFACT,
            fts.searchScoped("artifactbodytoken", scope = MessageSearchScope.ARTIFACTS).single().source,
        )
        assertEquals(
            MessageSearchSource.TASK,
            fts.searchScoped("orphansummarytoken", scope = MessageSearchScope.TASKS).single().source,
        )
        assertEquals(
            MessageSearchSource.ARTIFACT,
            fts.searchScoped("orphanartifactbodytoken", scope = MessageSearchScope.ARTIFACTS).single().source,
        )
        assertTrue("scratchpad message must not be indexed", fts.search("scratchsecrettoken").isEmpty())
        assertTrue("scratchpad metadata must not be indexed", fts.search("scratchsecrettitle").isEmpty())
        assertTrue(
            "scratchpad message must not be indexed",
            fts.searchScoped("scratchsecrettoken", scope = MessageSearchScope.ALL).isEmpty(),
        )

        val memoryHit = fts.searchScoped("memorynotetoken", scope = MessageSearchScope.MEMORIES).single()
        assertEquals(MessageSearchSource.MEMORY, memoryHit.source)
        assertTrue(databaseFile.exists())
    }

    private suspend fun insertConversation(id: String, assistantId: String, title: String, chatSuggestions: String = "[]") {
        database.conversationDao().insert(
            ConversationEntity(
                id = id,
                assistantId = assistantId,
                title = title,
                nodes = "[]",
                createAt = 1,
                updateAt = 2,
                chatSuggestions = chatSuggestions,
                isPinned = false,
            )
        )
    }
}
