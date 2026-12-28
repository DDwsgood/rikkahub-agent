package me.rerere.rikkahub.data.repository

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchScope
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/** FTS index corruption must keep the database file and only rebuild the derived index. */
@RunWith(AndroidJUnit4::class)
class MessageIndexCorruptionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File
    private lateinit var databaseFile: File
    private lateinit var database: AppDatabase
    private lateinit var appScope: AppScope
    private lateinit var fts: MessageFtsManager
    private lateinit var maintenance: SearchIndexMaintenance
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        context.getSharedPreferences("fts_index_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "fts-corruption-test-").toFile()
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
        repository = ConversationRepository(
            conversationDAO = database.conversationDao(),
            conversationCompactionDAO = database.conversationCompactionDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(context, FilesRepository(database.managedFileDao()), appScope),
            messageFtsManager = fts,
            searchIndexMaintenance = maintenance,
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
    fun corruptMessageIndexKeepsDatabaseAndAutoRebuilds() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("hello corruption"))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages("hello", assistantId = conversation.assistantId).size)

        // Delete FTS5 index segments (shadow table structure rows are <= 10); queries then hit
        // SQLITE_CORRUPT_VTAB.
        database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")

        assertTrue(repository.searchMessages("hello", assistantId = conversation.assistantId).isEmpty())
        assertTrue("database file must not be deleted", databaseFile.exists())
        assertNotNull(repository.getConversationById(conversation.id))

        // No manual rebuild: recovery schedules a background full rebuild automatically.
        withTimeout(10_000) {
            while (repository.searchMessages("hello", assistantId = conversation.assistantId).size != 1) {
                delay(50)
            }
        }
        withTimeout(10_000) {
            while (maintenance.hasPendingRebuild()) delay(50)
        }

        repository.updateConversation(
            conversation.copy(messageNodes = listOf(MessageNode.of(UIMessage.user("goodbye corruption"))))
        )
        assertEquals(1, repository.searchMessages("goodbye", assistantId = conversation.assistantId).size)
        assertTrue(repository.searchMessages("hello", assistantId = conversation.assistantId).isEmpty())
        assertTrue(databaseFile.exists())
    }

    @Test
    fun corruptMemoryIndexKeepsDatabaseAndRebuildsBothIndexes() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("keepchatmessage"))),
        )
        repository.insertConversation(conversation)
        val memoryId = database.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = MemoryRepository.GLOBAL_MEMORY_ID,
                content = "memorynotetoken",
                updatedAtMs = 7L,
            )
        ).toInt()
        fts.indexMemory(memoryId)

        assertEquals(
            1,
            repository.searchMessagesScoped("memorynotetoken", scope = MessageSearchScope.MEMORIES).size,
        )
        assertEquals(1, repository.searchMessages("keepchatmessage", assistantId = conversation.assistantId).size)

        database.openHelper.writableDatabase.execSQL("DELETE FROM memory_fts_data WHERE id > 10")

        assertTrue(
            repository.searchMessagesScoped("memorynotetoken", scope = MessageSearchScope.MEMORIES).isEmpty()
        )
        assertTrue("database file must not be deleted", databaseFile.exists())
        assertNotNull(database.memoryDao().getMemoryById(memoryId))
        assertNotNull(repository.getConversationById(conversation.id))

        withTimeout(10_000) {
            while (
                repository.searchMessagesScoped("memorynotetoken", scope = MessageSearchScope.MEMORIES).size != 1
            ) {
                delay(50)
            }
        }
        withTimeout(10_000) {
            while (maintenance.hasPendingRebuild()) delay(50)
        }
        // A memory_fts-only reset drops/recreates both tables, so message_fts must be rebuilt too.
        assertEquals(1, repository.searchMessages("keepchatmessage", assistantId = conversation.assistantId).size)
        assertTrue(databaseFile.exists())
    }

    @Test
    fun resetIfOnlyIndexCorruptDoesNotWriteWhenQuickCheckIsOk() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("healthy corruption check"))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages("healthy", assistantId = conversation.assistantId).size)

        assertNull(fts.resetIfOnlyIndexCorrupt())
        assertEquals(1, repository.searchMessages("healthy", assistantId = conversation.assistantId).size)
        assertTrue(databaseFile.exists())
    }
}
