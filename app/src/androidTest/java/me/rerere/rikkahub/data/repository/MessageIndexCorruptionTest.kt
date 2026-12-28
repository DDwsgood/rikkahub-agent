package me.rerere.rikkahub.data.repository

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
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
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.db.fts.FTS_RECOVERY_PREFS
import me.rerere.rikkahub.data.db.fts.FtsIntegrityState
import me.rerere.rikkahub.data.db.fts.FtsRecoveryMarker
import me.rerere.rikkahub.data.db.fts.FtsRecoveryPhase
import me.rerere.rikkahub.data.db.fts.KEY_RECOVERY_PHASE
import me.rerere.rikkahub.data.db.fts.LEGACY_KEY_REBUILD_PENDING
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchScope
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.db.fts.classifyOnlyFtsCorruption
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.pages.search.SearchVM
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    private fun createMaintenance(
        maintenanceContext: Context = context,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): SearchIndexMaintenance = SearchIndexMaintenance(
        context = maintenanceContext,
        database = database,
        messageFtsManager = fts,
        conversationDAO = database.conversationDao(),
        messageNodeDAO = database.messageNodeDao(),
        favoriteDAO = database.favoriteDao(),
        appScope = appScope,
        backgroundDispatcher = dispatcher,
    )

    private fun createRepository(ownerMaintenance: SearchIndexMaintenance): ConversationRepository =
        ConversationRepository(
            conversationDAO = database.conversationDao(),
            conversationCompactionDAO = database.conversationCompactionDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(context, FilesRepository(database.managedFileDao()), appScope),
            messageFtsManager = fts,
            searchIndexMaintenance = ownerMaintenance,
        )

    private fun rebuildBindings() {
        fts = MessageFtsManager(database)
        maintenance = createMaintenance()
        repository = createRepository(maintenance)
    }

    private suspend fun awaitBackgroundIdle(target: SearchIndexMaintenance) {
        withTimeout(10_000) {
            while (target.hasScheduledRebuild()) delay(20)
        }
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

    private suspend fun seedMixedCorruption(token: String): Conversation {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user(token))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages(token, assistantId = conversation.assistantId).size)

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
        return conversation
    }

    @Test
    fun mixedFtsAndOrdinaryIndexCorruptionIsFailClosedWithoutWrites() = runBlocking {
        val conversation = seedMixedCorruption("mixedcorruptiontoken")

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

    @Test
    fun epochChangeDoesNotSwallowIntegrityCheckFailure() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("epochprobealpha"))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages("epochprobealpha", assistantId = conversation.assistantId).size)

        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val stale = async(start = CoroutineStart.UNDISPATCHED) {
            maintenance.withIndexRecovery(emptyList<MessageSearchResult>()) {
                entered.complete(Unit)
                proceed.await()
                throw SQLiteDatabaseCorruptException("corruption after concurrent repair")
            }
        }
        entered.await()
        maintenance.repairAndRebuildIndexes()

        // Non-whitelisted FTS corruption is an Unsafe integrity result while the DB stays open.
        val db = database.openHelper.writableDatabase
        db.execSQL("CREATE VIRTUAL TABLE corruption_probe_fts USING fts5(text)")
        db.execSQL("INSERT INTO corruption_probe_fts(text) VALUES ('probe')")
        db.execSQL("DELETE FROM corruption_probe_fts_data WHERE id > 10")

        proceed.complete(Unit)
        val failure = runCatching { stale.await() }.exceptionOrNull()
        assertTrue(
            "epoch change must re-check integrity and rethrow when unsafe, got $failure",
            failure is SQLiteDatabaseCorruptException,
        )
        assertFalse("unsafe epoch re-check must not create a pending marker", maintenance.hasPendingRebuild())
        val state = fts.checkIntegrity()
        assertTrue("probe corruption must remain visible: $state", state is FtsIntegrityState.Unsafe)
    }

    @Test
    fun manualRebuildRefusesMixedCorruptionWithoutWrites() = runBlocking {
        seedMixedCorruption("manualmixedtoken")

        val rebuildFailure = runCatching { maintenance.rebuildAllIndexes() }.exceptionOrNull()
        val repairFailure = runCatching { maintenance.repairAndRebuildIndexes() }.exceptionOrNull()
        assertTrue("manual rebuild must fail closed, got $rebuildFailure", rebuildFailure is IllegalStateException)
        assertTrue("repair must fail closed, got $repairFailure", repairFailure is IllegalStateException)
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.read(context))
        assertFalse(maintenance.hasPendingRebuild())
        val state = fts.checkIntegrity()
        assertTrue("mixed corruption must still be present: $state", state is FtsIntegrityState.Unsafe)
        val problems = (state as FtsIntegrityState.Unsafe).problems
        assertTrue(problems.any { it.contains("malformed inverted index for FTS5 table main.message_fts") })
        assertTrue(problems.any { it.contains("missing from index idx_probe_value") })
        assertTrue(databaseFile.exists())
    }

    @Test
    fun resumePendingMarkerPreservesMarkerOnMixedCorruption() = runBlocking {
        seedMixedCorruption("resumemixedtoken")
        for (phase in listOf(FtsRecoveryPhase.RESET_AND_REBUILD, FtsRecoveryPhase.REBUILD)) {
            assertTrue(FtsRecoveryMarker.write(context, phase))
            maintenance.resumePendingRebuildIfNeeded()
            awaitBackgroundIdle(maintenance)
            assertEquals("unsafe resume must keep the $phase marker", phase, FtsRecoveryMarker.read(context))
            val state = fts.checkIntegrity()
            assertTrue("mixed corruption must remain: $state", state is FtsIntegrityState.Unsafe)
            val problems = (state as FtsIntegrityState.Unsafe).problems
            assertTrue(problems.any { it.contains("malformed inverted index for FTS5 table main.message_fts") })
        }
        assertTrue(databaseFile.exists())
    }

    @Test
    fun staleQueuedBackgroundRebuildSkipsAfterManualRebuildClearsMarker() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("staleracealpha"))),
        )
        repository.insertConversation(conversation)
        assertEquals(1, repository.searchMessages("staleracealpha", assistantId = conversation.assistantId).size)

        val queuedDispatcher = QueuedDispatcher()
        val queuedMaintenance = createMaintenance(dispatcher = queuedDispatcher.dispatcher)
        val queuedRepository = createRepository(queuedMaintenance)
        try {
            database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")
            assertTrue(
                queuedRepository.searchMessages("staleracealpha", assistantId = conversation.assistantId).isEmpty()
            )
            assertTrue(queuedMaintenance.hasPendingRebuild())
            assertTrue(queuedMaintenance.hasScheduledRebuild())

            // Manual rebuild completes while the scheduled background job is still queued.
            queuedMaintenance.rebuildAllIndexes()
            assertFalse(queuedMaintenance.hasPendingRebuild())
            assertEquals(
                1,
                queuedRepository.searchMessages("staleracealpha", assistantId = conversation.assistantId).size,
            )

            // If the stale queued job ran destructively it would drop/recreate and skip this
            // now-unreadable row, leaving the search index empty. It must instead see marker
            // NONE under the mutex and leave the completed manual index untouched.
            database.openHelper.writableDatabase.execSQL(
                "UPDATE ConversationEntity SET suggestions = 'not-json' WHERE id = ?",
                arrayOf(conversation.id.toString()),
            )
            queuedDispatcher.release()
            awaitBackgroundIdle(queuedMaintenance)
            assertEquals(
                1,
                queuedRepository.searchMessages("staleracealpha", assistantId = conversation.assistantId).size,
            )
            assertFalse(queuedMaintenance.hasPendingRebuild())
            assertTrue(fts.checkIntegrity() == FtsIntegrityState.Healthy)
        } finally {
            queuedDispatcher.close()
        }
    }

    @Test
    fun backgroundRebuildFailureRetainsDurableMarker() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("backgroundfailtoken"))),
        )
        repository.insertConversation(conversation)
        fts.dropAndRecreate()
        assertTrue(FtsRecoveryMarker.write(context, FtsRecoveryPhase.REBUILD))

        val queuedDispatcher = QueuedDispatcher()
        val queuedMaintenance = createMaintenance(dispatcher = queuedDispatcher.dispatcher)
        try {
            queuedMaintenance.resumePendingRebuildIfNeeded()
            assertTrue(queuedMaintenance.hasScheduledRebuild())
            // Force a SQLite failure during the rebuild after the background worker starts.
            database.openHelper.writableDatabase.execSQL("DROP TABLE task_artifacts")
            queuedDispatcher.release()
            awaitBackgroundIdle(queuedMaintenance)

            assertTrue("failed background rebuild must keep pending marker", queuedMaintenance.hasPendingRebuild())
            assertEquals(FtsRecoveryPhase.REBUILD, FtsRecoveryMarker.read(context))
            assertTrue(fts.checkIntegrity() == FtsIntegrityState.Healthy)
        } finally {
            queuedDispatcher.close()
        }
    }

    @Test
    fun unknownMarkerPhaseFailsClosedAndResumes() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("unknownphasetoken"))),
        )
        repository.insertConversation(conversation)
        val prefs = context.getSharedPreferences(FTS_RECOVERY_PREFS, Context.MODE_PRIVATE)
        assertTrue(
            prefs.edit()
                .clear()
                .putString(KEY_RECOVERY_PHASE, "future_unknown_phase")
                .commit()
        )
        assertEquals(FtsRecoveryPhase.RESET_AND_REBUILD, FtsRecoveryMarker.read(context))
        assertTrue(maintenance.hasPendingRebuild())

        maintenance.resumePendingRebuildIfNeeded()
        withTimeout(10_000) {
            while (maintenance.hasPendingRebuild() || maintenance.hasScheduledRebuild()) delay(20)
        }
        assertEquals(1, repository.searchMessages("unknownphasetoken", assistantId = conversation.assistantId).size)
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.read(context))
    }

    @Test
    fun legacyBooleanMarkerMigratesAndClears() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("legacymarkerToken"))),
        )
        repository.insertConversation(conversation)
        val prefs = context.getSharedPreferences(FTS_RECOVERY_PREFS, Context.MODE_PRIVATE)
        assertTrue(
            prefs.edit()
                .clear()
                .putBoolean(LEGACY_KEY_REBUILD_PENDING, true)
                .commit()
        )
        assertFalse(prefs.contains(KEY_RECOVERY_PHASE))
        assertEquals(FtsRecoveryPhase.REBUILD, FtsRecoveryMarker.read(context))
        assertTrue(maintenance.hasPendingRebuild())

        maintenance.resumePendingRebuildIfNeeded()
        withTimeout(10_000) {
            while (maintenance.hasPendingRebuild() || maintenance.hasScheduledRebuild()) delay(20)
        }
        assertEquals(1, repository.searchMessages("legacymarkerToken", assistantId = conversation.assistantId).size)
        assertFalse(maintenance.hasPendingRebuild())
        assertFalse("legacy marker must be removed on write", prefs.contains(LEGACY_KEY_REBUILD_PENDING))
    }

    @Test
    fun markerCommitFailureRefusesDestructiveRecoveryAndRebuild() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("markercommitmanualtoken"))),
        )
        repository.insertConversation(conversation)
        val markerContext = ScriptedMarkerContext(context).apply { rejectAllCommits = true }
        val failingMaintenance = createMaintenance(maintenanceContext = markerContext)

        val manualFailure = runCatching { failingMaintenance.rebuildAllIndexes() }.exceptionOrNull()
        assertTrue("manual rebuild must fail when marker cannot be committed, got $manualFailure", manualFailure is IllegalStateException)
        assertEquals(
            "failed commit must restore the previous phase instead of leaving a phantom REBUILD",
            FtsRecoveryPhase.NONE,
            FtsRecoveryMarker.read(markerContext),
        )
        assertEquals(
            1,
            repository.searchMessages("markercommitmanualtoken", assistantId = conversation.assistantId).size,
        )

        database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")
        var caught: Throwable? = null
        try {
            failingMaintenance.withIndexRecovery(emptyList<MessageSearchResult>()) {
                fts.search("markercommitmanualtoken", assistantId = conversation.assistantId.toString())
            }
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue(
            "automatic recovery must rethrow original corruption when marker cannot commit, got $caught",
            caught is SQLiteDatabaseCorruptException,
        )
        assertEquals(
            "failed RESET commit must restore the previous phase instead of leaving a phantom marker",
            FtsRecoveryPhase.NONE,
            FtsRecoveryMarker.read(markerContext),
        )
        val state = fts.checkIntegrity()
        assertTrue(
            "FTS tables must not be dropped/recreated when marker commit fails: $state",
            state is FtsIntegrityState.OnlyFtsCorrupt,
        )
        assertTrue(databaseFile.exists())
    }

    @Test
    fun markerFailedCommitRetryMustDurablyWriteBeforeDestructiveRebuild() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("markerphantomtoken"))),
        )
        repository.insertConversation(conversation)
        database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")

        val markerContext = ScriptedMarkerContext(context).apply { rejectAllCommits = true }
        val failingMaintenance = createMaintenance(maintenanceContext = markerContext)

        val firstFailure = runCatching { failingMaintenance.rebuildAllIndexes() }.exceptionOrNull()
        assertTrue("first rebuild must fail closed, got $firstFailure", firstFailure is IllegalStateException)
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.read(markerContext))
        assertTrue(
            "failed marker commit must not perform DROP/CREATE",
            fts.checkIntegrity() is FtsIntegrityState.OnlyFtsCorrupt,
        )

        // Retry while commits still fail: an in-memory phantom REBUILD must not bypass the
        // durable-marker requirement and drop/recreate the tables.
        val retryFailure = runCatching { failingMaintenance.rebuildAllIndexes() }.exceptionOrNull()
        assertTrue("retry must still fail closed, got $retryFailure", retryFailure is IllegalStateException)
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.read(markerContext))
        assertTrue(
            "retry with failing marker commit must not drop tables",
            fts.checkIntegrity() is FtsIntegrityState.OnlyFtsCorrupt,
        )

        markerContext.rejectAllCommits = false
        failingMaintenance.rebuildAllIndexes()
        assertFalse(failingMaintenance.hasPendingRebuild())
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.read(markerContext))
        assertTrue(fts.checkIntegrity() == FtsIntegrityState.Healthy)
        assertEquals(1, repository.searchMessages("markerphantomtoken", assistantId = conversation.assistantId).size)
    }

    @Test
    fun markerNoneCommitFailureRestoresPendingPhaseAndResumes() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("markernonefailedtoken"))),
        )
        repository.insertConversation(conversation)
        val markerContext = ScriptedMarkerContext(context).apply {
            rejectPhase = FtsRecoveryPhase.NONE.wire
        }
        val failingMaintenance = createMaintenance(maintenanceContext = markerContext)

        failingMaintenance.rebuildAllIndexes()

        assertEquals(
            "failed NONE commit must restore the previous durable REBUILD marker",
            FtsRecoveryPhase.REBUILD,
            FtsRecoveryMarker.read(markerContext),
        )
        assertTrue("pending marker must remain observable for retry", failingMaintenance.hasPendingRebuild())

        markerContext.rejectPhase = null
        failingMaintenance.resumePendingRebuildIfNeeded()
        withTimeout(10_000) {
            while (failingMaintenance.hasPendingRebuild() || failingMaintenance.hasScheduledRebuild()) delay(20)
        }
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.read(markerContext))
        assertEquals(1, repository.searchMessages("markernonefailedtoken", assistantId = conversation.assistantId).size)
    }

    @Test
    fun backgroundWorkerCommitFailureRefusesDestructiveWorkAndKeepsDurablePhase() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("backgroundmarkerfailtoken"))),
        )
        repository.insertConversation(conversation)
        database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts_data WHERE id > 10")

        val markerContext = ScriptedMarkerContext(context)
        assertTrue(FtsRecoveryMarker.write(markerContext, FtsRecoveryPhase.RESET_AND_REBUILD))
        markerContext.rejectAllCommits = true
        val queuedDispatcher = QueuedDispatcher()
        val queuedMaintenance = createMaintenance(
            maintenanceContext = markerContext,
            dispatcher = queuedDispatcher.dispatcher,
        )
        try {
            queuedMaintenance.resumePendingRebuildIfNeeded()
            assertTrue(queuedMaintenance.hasScheduledRebuild())
            queuedDispatcher.release()
            awaitBackgroundIdle(queuedMaintenance)

            assertEquals(
                "failed background REBUILD commit must keep the durable RESET phase",
                FtsRecoveryPhase.RESET_AND_REBUILD,
                FtsRecoveryMarker.read(markerContext),
            )
            assertTrue("pending marker must remain", queuedMaintenance.hasPendingRebuild())
            assertTrue(
                "background worker must not drop tables when REBUILD commit fails",
                fts.checkIntegrity() is FtsIntegrityState.OnlyFtsCorrupt,
            )
        } finally {
            queuedDispatcher.close()
        }
    }

    @Test
    fun unreadableConversationRowDoesNotPoisonRebuild() = runBlocking {
        val good = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("goodrebuildtoken"))),
        )
        val bad = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("badrebuildtoken"))),
        )
        repository.insertConversation(good)
        repository.insertConversation(bad)
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = bad.id.toString(),
                sessionKind = "task",
                title = "badtasktitle",
                summary = "badtasksummarytoken",
                createdAtMs = 1,
                updatedAtMs = 2,
            )
        )
        database.taskArtifactDao().upsert(
            TaskArtifactEntity(
                id = "artifact-bad-conversation",
                taskConversationId = bad.id.toString(),
                type = "text",
                title = "badartifacttitle",
                description = "badartifactdescriptiontoken",
                content = "badartifactbodytoken",
                createdAtMs = 3,
            )
        )
        database.openHelper.writableDatabase.execSQL(
            "UPDATE ConversationEntity SET suggestions = 'not-json' WHERE id = ?",
            arrayOf(bad.id.toString()),
        )

        maintenance.rebuildAllIndexes()

        assertTrue(
            "incomplete rebuild must keep the durable marker pending for retry",
            maintenance.hasPendingRebuild(),
        )
        assertEquals(FtsRecoveryPhase.REBUILD, FtsRecoveryMarker.read(context))
        assertTrue(fts.checkIntegrity() == FtsIntegrityState.Healthy)
        assertEquals(1, repository.searchMessages("goodrebuildtoken", assistantId = good.assistantId).size)
        assertTrue(
            "unreadable conversation must be skipped, not abort the whole rebuild",
            repository.searchMessages("badrebuildtoken", assistantId = bad.assistantId).isEmpty(),
        )
        assertNotNull(database.conversationDao().getConversationById(bad.id.toString()))
        val badTaskHit = repository.searchMessagesScoped(
            keyword = "badtasksummarytoken",
            scope = MessageSearchScope.TASKS,
        ).single()
        assertEquals(bad.id.toString(), badTaskHit.conversationId)
        val badArtifactHit = repository.searchMessagesScoped(
            keyword = "badartifactbodytoken",
            scope = MessageSearchScope.ARTIFACTS,
        ).single()
        assertEquals(bad.id.toString(), badArtifactHit.conversationId)

        // Once the row becomes readable, the retained marker lets a retry cover the skipped
        // conversation's message index and clear the marker.
        database.openHelper.writableDatabase.execSQL(
            "UPDATE ConversationEntity SET suggestions = '[]' WHERE id = ?",
            arrayOf(bad.id.toString()),
        )
        maintenance.rebuildAllIndexes()
        assertFalse(maintenance.hasPendingRebuild())
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.read(context))
        assertEquals(1, repository.searchMessages("badrebuildtoken", assistantId = bad.assistantId).size)
        assertEquals(
            bad.id.toString(),
            repository.searchMessagesScoped("badtasksummarytoken", scope = MessageSearchScope.TASKS)
                .single().conversationId,
        )
        assertEquals(
            bad.id.toString(),
            repository.searchMessagesScoped("badartifactbodytoken", scope = MessageSearchScope.ARTIFACTS)
                .single().conversationId,
        )
    }

    @Test
    fun searchVmRebuildReportsFailureInsteadOfCrashingOnUnsafeDatabase() = runBlocking {
        seedMixedCorruption("searchvmmixedtoken")
        val application = context.applicationContext as Application
        val vm = SearchVM(application, repository)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync { vm.rebuildIndex() }
        var rebuilding = true
        var error: String? = null
        withTimeout(10_000) {
            while (rebuilding || error == null) {
                delay(20)
                instrumentation.runOnMainSync {
                    rebuilding = vm.isRebuilding
                    error = vm.rebuildError
                }
            }
        }

        assertFalse(rebuilding)
        assertNotNull("SearchVM must expose a user-visible rebuild error", error)
        assertEquals(FtsRecoveryPhase.NONE, FtsRecoveryMarker.read(context))
        assertTrue(
            "unsafe database must remain untouched after failed manual rebuild",
            fts.checkIntegrity() is FtsIntegrityState.Unsafe,
        )
    }

    private class QueuedDispatcher : AutoCloseable {
        private val executor = Executors.newSingleThreadExecutor()
        private val gate = CountDownLatch(1)
        private val started = CountDownLatch(1)
        private val executorDispatcher = executor.asCoroutineDispatcher()
        val dispatcher: CoroutineDispatcher get() = executorDispatcher

        init {
            executor.submit(Runnable {
                started.countDown()
                gate.await()
            })
            check(started.await(5, TimeUnit.SECONDS)) { "blocker did not start" }
        }

        fun release() {
            gate.countDown()
        }

        override fun close() {
            gate.countDown()
            executorDispatcher.close()
            executor.shutdownNow()
        }
    }

    /**
     * Fake SharedPreferences matching Android's commit ordering: pending edits are applied to
     * the in-memory map before the synchronous disk write is reported as failed. This lets tests
     * prove that a failed marker commit cannot leave a phantom in-memory phase.
     */
    private class ScriptedMarkerContext(base: Context) : ContextWrapper(base) {
        var rejectAllCommits: Boolean = false
        var rejectPhase: String? = null

        private val values = mutableMapOf<String, Any>()
        private val prefs = object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = values.toMutableMap()
            override fun getString(key: String?, defValue: String?): String? =
                if (key != null && values.containsKey(key)) values[key] as? String else defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                if (key != null && values.containsKey(key)) values[key] as? MutableSet<String> else defValues
            override fun getInt(key: String?, defValue: Int): Int =
                if (key != null && values.containsKey(key)) values[key] as? Int ?: defValue else defValue
            override fun getLong(key: String?, defValue: Long): Long =
                if (key != null && values.containsKey(key)) values[key] as? Long ?: defValue else defValue
            override fun getFloat(key: String?, defValue: Float): Float =
                if (key != null && values.containsKey(key)) values[key] as? Float ?: defValue else defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean =
                if (key != null && values.containsKey(key)) values[key] as? Boolean ?: defValue else defValue
            override fun contains(key: String?): Boolean = key != null && values.containsKey(key)
            override fun edit(): SharedPreferences.Editor = ScriptedEditor(values, this@ScriptedMarkerContext)
            override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) = Unit
        }

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getApplicationContext(): Context = this

        private class ScriptedEditor(
            private val values: MutableMap<String, Any>,
            private val owner: ScriptedMarkerContext,
        ) : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearRequested = false
            private val removed = Any()

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value ?: removed
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toMutableSet() ?: removed
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = removed
            }
            override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }

            override fun commit(): Boolean {
                val requestedPhase = pending[KEY_RECOVERY_PHASE] as? String
                if (clearRequested) values.clear()
                pending.forEach { (key, value) ->
                    val stored = value
                    if (stored == null || stored === removed) {
                        values.remove(key)
                    } else {
                        values[key] = stored
                    }
                }
                pending.clear()
                clearRequested = false
                val rejected = owner.rejectAllCommits ||
                    (owner.rejectPhase != null && requestedPhase == owner.rejectPhase)
                return !rejected
            }

            override fun apply() {
                commit()
            }
        }
    }
}
