package me.rerere.rikkahub.data.repository

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.fts.FtsIntegrityState
import me.rerere.rikkahub.data.db.fts.FtsRecoveryMarker
import me.rerere.rikkahub.data.db.fts.FtsRecoveryPhase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchScope
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.db.fts.classifyOnlyFtsCorruption
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun rebuildBindings() {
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
    fun resetIfOnlyIndexCorruptDoesNotWriteWhenIntegrityCheckIsOk() = runBlocking {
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

    @Test
    fun mixedFtsAndOrdinaryIndexCorruptionIsFailClosedWithoutWrites() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("mixedcorruptiontoken"))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages("mixedcorruptiontoken", assistantId = conversation.assistantId).size)

        val db = database.openHelper.writableDatabase
        val pageSize = db.query("PRAGMA page_size").use { c -> assertTrue(c.moveToFirst()); c.getInt(0) }
        db.execSQL("CREATE TABLE corruption_probe (id INTEGER PRIMARY KEY, value TEXT)")
        db.execSQL("CREATE INDEX idx_probe_value ON corruption_probe(value)")
        db.execSQL("INSERT INTO corruption_probe(id, value) VALUES (1, 'probe_value_aaaa')")
        val probeRootPage = db.query(
            "SELECT rootpage FROM sqlite_master WHERE type='index' AND name='idx_probe_value'"
        ).use { c -> assertTrue(c.moveToFirst()); c.getInt(0) }
        db.execSQL("DELETE FROM message_fts_data WHERE id > 10")
        db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { assertTrue(it.moveToFirst()) }

        // Corrupt one key inside the probe index leaf page while keeping the table row intact.
        // quick_check skips index/table cross-checking; integrity_check reports both errors.
        database.close()
        File(databaseFile.path + "-wal").delete()
        File(databaseFile.path + "-shm").delete()
        val bytes = databaseFile.readBytes()
        val pageStart = (probeRootPage - 1) * pageSize
        val pageEnd = minOf(bytes.size, pageStart + pageSize)
        val needle = "probe_value_aaaa"
        val pageText = String(bytes, pageStart, pageEnd - pageStart, Charsets.ISO_8859_1)
        val inPage = pageText.indexOf(needle)
        assertTrue("probe index key must be in its leaf page", inPage >= 0)
        bytes[pageStart + inPage + needle.length - 1] = 'b'.code.toByte()
        databaseFile.writeBytes(bytes)

        database = AppDatabaseFactory.create(context, databaseFile.path)
        rebuildBindings()

        val openDb = database.openHelper.writableDatabase
        val quickProblems = openDb.query("PRAGMA quick_check").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        assertNotNull(
            "quick_check only reports FTS corruption and misses the ordinary index mismatch",
            classifyOnlyFtsCorruption(quickProblems),
        )
        val state = fts.checkIntegrity()
        assertTrue("expected unsafe integrity state, got $state", state is FtsIntegrityState.Unsafe)
        val problems = (state as FtsIntegrityState.Unsafe).problems
        assertTrue(problems.any { it.contains("malformed inverted index for FTS5 table main.message_fts") })
        assertTrue(problems.any { it.contains("missing from index idx_probe_value") })

        var caught: Throwable? = null
        try {
            maintenance.withIndexRecovery(emptyList()) {
                fts.search("mixedcorruptiontoken")
            }
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue("mixed corruption must rethrow, got $caught", caught is SQLiteDatabaseCorruptException)
        assertFalse("must not set pending marker for main-database corruption", maintenance.hasPendingRebuild())
        // No DROP/CREATE was attempted: the FTS corruption is still visible.
        val stillCorrupt = openDb.query("PRAGMA integrity_check(1000)").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        assertTrue(stillCorrupt.any { it.contains("malformed inverted index for FTS5 table main.message_fts") })
        assertTrue(databaseFile.exists())
    }

    @Test
    fun startupResumeResetPhaseRepairsCorruptIndexBeforeRebuild() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("resumerepairtoken"))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages("resumerepairtoken", assistantId = conversation.assistantId).size)

        // Simulate process death after durable marker was committed but before the reset
        // transaction committed.
        database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")
        FtsRecoveryMarker.write(context, FtsRecoveryPhase.RESET_AND_REBUILD)

        maintenance.resumePendingRebuildIfNeeded()
        withTimeout(10_000) {
            while (
                maintenance.hasPendingRebuild() ||
                repository.searchMessages("resumerepairtoken", assistantId = conversation.assistantId).isEmpty()
            ) {
                delay(50)
            }
        }
        assertEquals(1, repository.searchMessages("resumerepairtoken", assistantId = conversation.assistantId).size)
        assertTrue("resume must clear the malformed inverted index", fts.checkIntegrity() == FtsIntegrityState.Healthy)
        assertFalse(maintenance.hasPendingRebuild())
        assertTrue(databaseFile.exists())
    }

    @Test
    fun startupResumeRebuildPhaseAlsoRecreatesCorruptTables() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("resumerebuildcorrupttoken"))),
        )
        repository.insertConversation(conversation)
        database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")
        // Legacy/interrupted marker only knows a rebuild is pending; startup must still clear
        // malformed index pages and only clear the marker after the healthy rebuild completes.
        FtsRecoveryMarker.write(context, FtsRecoveryPhase.REBUILD)

        maintenance.resumePendingRebuildIfNeeded()
        withTimeout(10_000) {
            while (
                maintenance.hasPendingRebuild() ||
                repository.searchMessages("resumerebuildcorrupttoken", assistantId = conversation.assistantId).isEmpty()
            ) {
                delay(50)
            }
        }
        assertEquals(
            1,
            repository.searchMessages("resumerebuildcorrupttoken", assistantId = conversation.assistantId).size,
        )
        assertTrue("rebuild must recreate healthy FTS tables", fts.checkIntegrity() == FtsIntegrityState.Healthy)
        assertFalse(maintenance.hasPendingRebuild())
    }

    @Test
    fun startupResumeRebuildPhaseReindexesEmptyTables() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("resumerebuildtoken"))),
        )
        repository.insertConversation(conversation)
        // Simulate process death after reset committed (empty fresh tables) and before rebuild.
        fts.dropAndRecreate()
        FtsRecoveryMarker.write(context, FtsRecoveryPhase.REBUILD)

        maintenance.resumePendingRebuildIfNeeded()
        withTimeout(10_000) {
            while (
                maintenance.hasPendingRebuild() ||
                repository.searchMessages("resumerebuildtoken", assistantId = conversation.assistantId).isEmpty()
            ) {
                delay(50)
            }
        }
        assertEquals(1, repository.searchMessages("resumerebuildtoken", assistantId = conversation.assistantId).size)
        assertFalse(maintenance.hasPendingRebuild())
    }

    @Test
    fun manualRebuildFixesLatentCorruptionAndPublishesDurableMarker() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("manualrebuildtoken"))),
        )
        repository.insertConversation(conversation)
        // Corrupt the derived index without triggering a search first (latent corruption).
        database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")
        assertTrue(
            "latent corruption must be visible to integrity_check",
            fts.checkIntegrity() is FtsIntegrityState.OnlyFtsCorrupt,
        )

        var pendingDuringRebuild = false
        maintenance.rebuildAllIndexes { current, _ ->
            if (current >= 1) pendingDuringRebuild = maintenance.hasPendingRebuild()
        }
        assertTrue("rebuild marker must exist during rebuild", pendingDuringRebuild)
        assertFalse(maintenance.hasPendingRebuild())
        assertTrue("manual rebuild must recreate healthy FTS tables", fts.checkIntegrity() == FtsIntegrityState.Healthy)
        assertEquals(1, repository.searchMessages("manualrebuildtoken", assistantId = conversation.assistantId).size)
        assertTrue(databaseFile.exists())
    }

    @Test
    fun manualRebuildCompletesWhenCallerIsCancelled() = runBlocking {
        val first = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("cancelalphatoken"))),
        )
        val second = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("cancelbetatoken"))),
        )
        repository.insertConversation(first)
        repository.insertConversation(second)

        var job: Job? = null
        job = launch(start = CoroutineStart.LAZY) {
            maintenance.rebuildAllIndexes { current, _ ->
                if (current == 1) job?.cancel()
            }
        }
        job.start()
        job.join()

        assertFalse(maintenance.hasPendingRebuild())
        assertEquals(1, repository.searchMessages("cancelalphatoken", assistantId = first.assistantId).size)
        assertEquals(1, repository.searchMessages("cancelbetatoken", assistantId = second.assistantId).size)
        assertTrue(fts.checkIntegrity() == FtsIntegrityState.Healthy)
    }

    @Test
    fun staleCorruptionHandlerAfterManualRepairReturnsFallback() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("staleepochtoken"))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages("staleepochtoken", assistantId = conversation.assistantId).size)

        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val stale = async(start = CoroutineStart.UNDISPATCHED) {
            maintenance.withIndexRecovery(emptyList<MessageSearchResult>()) {
                entered.complete(Unit)
                proceed.await()
                throw SQLiteDatabaseCorruptException("stale corruption from before repair")
            }
        }
        entered.await()
        maintenance.repairAndRebuildIndexes()
        proceed.complete(Unit)

        val result = stale.await()
        assertTrue("stale handler must observe epoch change and return fallback", result.isEmpty())
        assertFalse("stale handler must not leave a pending marker", maintenance.hasPendingRebuild())
        assertEquals(1, repository.searchMessages("staleepochtoken", assistantId = conversation.assistantId).size)
    }
}
