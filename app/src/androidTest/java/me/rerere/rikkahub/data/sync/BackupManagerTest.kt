package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SharedPrefsWebFileOwnershipStore
import me.rerere.rikkahub.data.files.WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class BackupManagerTest {
    private lateinit var directory: File
    private lateinit var context: Context
    private lateinit var liveDatabase: AppDatabase
    private lateinit var manager: BackupManager

    @Before fun setUp() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        app.getSharedPreferences("fts_index_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("web_file_ownership", Context.MODE_PRIVATE).edit().clear().commit()
        directory = Files.createTempDirectory(app.cacheDir.toPath(), "backup-manager-test-").toFile()
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = File(directory, "files").apply { mkdirs() }
            override fun getCacheDir() = File(directory, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
            override fun getDatabasePath(name: String): File = if (File(name).isAbsolute) File(name)
                else File(directory, "databases/$name").also { it.parentFile!!.mkdirs() }
        }
        liveDatabase = AppDatabaseFactory.create(context)
        liveDatabase.openHelper.writableDatabase.execSQL("CREATE TABLE backup_probe (text TEXT)")
        liveDatabase.openHelper.writableDatabase.execSQL("INSERT INTO backup_probe VALUES ('live')")
        manager = BackupManager(context, liveDatabase, GlobalContext.get().get<SettingsStore>(), JsonInstant)
    }

    @After fun tearDown() {
        liveDatabase.close()
        directory.deleteRecursively()
        InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("fts_index_recovery", Context.MODE_PRIVATE).edit().clear().commit()
        InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("web_file_ownership", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun restoreUpstreamBackupWithoutFtsRebuildsSearchIndex() = runBlocking {
        val archive = File(directory, "upstream-missing-fts.zip")
        writeSourceArchive(archive, corruptFts = false, dropFts = true)

        manager.stageRestore(archive, includeDatabase = true, includeFiles = false, includeSettings = false)
        liveDatabase.close()
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))

        liveDatabase = AppDatabaseFactory.create(context)
        val appScope = AppScope()
        try {
            val fts = MessageFtsManager(liveDatabase)
            val maintenance = SearchIndexMaintenance(
                context = context,
                database = liveDatabase,
                messageFtsManager = fts,
                conversationDAO = liveDatabase.conversationDao(),
                messageNodeDAO = liveDatabase.messageNodeDao(),
                favoriteDAO = liveDatabase.favoriteDao(),
                appScope = appScope,
            )
            assertTrue("restore must schedule a full FTS rebuild", maintenance.hasPendingRebuild())
            assertTrue("restored upstream backup initially has empty FTS", fts.search("restoretoken").isEmpty())

            maintenance.resumePendingRebuildIfNeeded()
            withTimeout(10_000) {
                while (maintenance.hasPendingRebuild() || fts.search("restoretoken").isEmpty()) {
                    delay(50)
                }
            }
            assertEquals(1, fts.search("restoretoken").size)
            assertFalse(maintenance.hasPendingRebuild())
        } finally {
            appScope.cancel()
        }
    }

    @Test fun restoreFtsOnlyCorruptBackupIsAcceptedAndRebuilt() = runBlocking {
        val archive = File(directory, "fts-corrupt.zip")
        writeSourceArchive(archive, corruptFts = true, dropFts = false)

        manager.stageRestore(archive, includeDatabase = true, includeFiles = false, includeSettings = false)
        liveDatabase.close()
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))

        liveDatabase = AppDatabaseFactory.create(context)
        val appScope = AppScope()
        try {
            val fts = MessageFtsManager(liveDatabase)
            val maintenance = SearchIndexMaintenance(
                context = context,
                database = liveDatabase,
                messageFtsManager = fts,
                conversationDAO = liveDatabase.conversationDao(),
                messageNodeDAO = liveDatabase.messageNodeDao(),
                favoriteDAO = liveDatabase.favoriteDao(),
                appScope = appScope,
            )
            assertTrue("restore must schedule a full FTS rebuild", maintenance.hasPendingRebuild())

            maintenance.resumePendingRebuildIfNeeded()
            withTimeout(10_000) {
                while (maintenance.hasPendingRebuild() || fts.search("restoretoken").isEmpty()) {
                    delay(50)
                }
            }
            assertEquals(1, fts.search("restoretoken").size)
            assertFalse(maintenance.hasPendingRebuild())
        } finally {
            appScope.cancel()
        }
    }

    private suspend fun writeSourceArchive(archive: File, corruptFts: Boolean, dropFts: Boolean) {
        val source = File(directory, "source-${archive.nameWithoutExtension}")
        val room = AppDatabaseFactory.create(context, source.path)
        try {
            val db = room.openHelper.writableDatabase
            val conversationId = java.util.UUID.randomUUID().toString()
            val nodeId = java.util.UUID.randomUUID().toString()
            room.conversationDao().insert(
                me.rerere.rikkahub.data.db.entity.ConversationEntity(
                    id = conversationId,
                    assistantId = DEFAULT_ASSISTANT_ID.toString(),
                    title = "Restored",
                    nodes = "[]",
                    createAt = 1,
                    updateAt = 2,
                    chatSuggestions = "[]",
                    isPinned = false,
                )
            )
            room.messageNodeDao().insert(
                me.rerere.rikkahub.data.db.entity.MessageNodeEntity(
                    id = nodeId,
                    conversationId = conversationId,
                    nodeIndex = 0,
                    messages = JsonInstant.encodeToString(listOf(UIMessage.user("restoretoken"))),
                    selectIndex = 0,
                )
            )
            if (corruptFts) {
                db.execSQL(
                    "INSERT INTO message_fts(text, node_id, message_id, conversation_id, title, update_at) " +
                        "VALUES ('restoretoken', ?, ?, ?, 'Restored', '2')",
                    arrayOf(nodeId, nodeId, conversationId),
                )
                db.execSQL("DELETE FROM message_fts_data WHERE id > 10")
            }
            if (dropFts) {
                db.execSQL("DROP TABLE IF EXISTS message_fts")
                db.execSQL("DROP TABLE IF EXISTS memory_fts")
            }
            DatabaseBackup.checkpoint(db)
        } finally {
            room.close()
        }
        ZipOutputStream(archive.outputStream()).use { addFile(it, DatabaseBackup.ARCHIVE_DATABASE, source) }
    }

    @Test fun restoreForkV35BackupSwapsMessageNodeIndexAndPreservesRows() = runBlocking {
        val source = File(directory, "v35-source")
        val conversationId = "conv-v35"
        withRoom(source) { room ->
            val db = room.openHelper.writableDatabase
            db.execSQL(
                "INSERT INTO `ConversationEntity` (`id`, `assistant_id`, `title`, `nodes`, `create_at`, `update_at`) " +
                    "VALUES (?, ?, ?, '[]', 1, 2)",
                arrayOf<Any?>(conversationId, DEFAULT_ASSISTANT_ID.toString(), "V35 Backup"),
            )
            val messages = JsonInstant.encodeToString(listOf(UIMessage.user("v35 restore token")))
            listOf("n0" to 0, "n1a" to 1, "n1b" to 1).forEach { (id, nodeIndex) ->
                db.execSQL(
                    "INSERT INTO `message_node` (`id`, `conversation_id`, `node_index`, `messages`, `select_index`) " +
                        "VALUES (?, ?, ?, ?, 0)",
                    arrayOf<Any?>(id, conversationId, nodeIndex, messages),
                )
            }
            DatabaseBackup.checkpoint(db)
        }
        // Downgrade the fixture file to the exact fork v35 shape (legacy index + hash/version).
        android.database.sqlite.SQLiteDatabase.openDatabase(
            source.path,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        ).use { raw ->
            raw.execSQL("DROP INDEX IF EXISTS `index_message_node_conversation_id_node_index`")
            raw.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_message_node_conversation_id` " +
                    "ON `message_node` (`conversation_id`)"
            )
            raw.execSQL(
                "UPDATE room_master_table SET identity_hash = ? WHERE id = 42",
                arrayOf<Any?>("e7dfbe3087129c3c5442e28fd8a790e4"),
            )
            raw.version = 35
            raw.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }

        val archive = File(directory, "v35-backup.zip")
        ZipOutputStream(archive.outputStream()).use { addFile(it, DatabaseBackup.ARCHIVE_DATABASE, source) }

        manager.stageRestore(archive, includeDatabase = true, includeFiles = false, includeSettings = false)
        liveDatabase.close()
        assertTrue("restore should apply", BackupManager.applyPendingRestore(context, JsonInstant))

        liveDatabase = AppDatabaseFactory.create(context)
        val db = liveDatabase.openHelper.readableDatabase
        db.query("PRAGMA user_version").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(36, c.getInt(0))
        }
        val indexNames = db.query("PRAGMA index_list(`message_node`)").use { c ->
            val nameIdx = c.getColumnIndexOrThrow("name")
            buildList { while (c.moveToNext()) add(c.getString(nameIdx)) }
        }
        assertFalse(
            "legacy index must be gone after restoring a v35 backup: $indexNames",
            indexNames.contains("index_message_node_conversation_id"),
        )
        assertTrue(
            "composite index must exist after restoring a v35 backup: $indexNames",
            indexNames.contains("index_message_node_conversation_id_node_index"),
        )
        val indexColumns = db.query("PRAGMA index_info(`index_message_node_conversation_id_node_index`)").use { c ->
            val seqIdx = c.getColumnIndexOrThrow("seqno")
            val nameIdx = c.getColumnIndexOrThrow("name")
            val entries = mutableListOf<Pair<Int, String>>()
            while (c.moveToNext()) entries += c.getInt(seqIdx) to c.getString(nameIdx)
            entries.sortedBy { it.first }.map { it.second }
        }
        assertEquals(listOf("conversation_id", "node_index"), indexColumns)
        val ids = db.query(
            "SELECT id FROM message_node WHERE conversation_id = ? ORDER BY node_index, id",
            arrayOf<Any?>(conversationId),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        assertEquals(listOf("n0", "n1a", "n1b"), ids)
        val plan = db.query(
            "EXPLAIN QUERY PLAN SELECT * FROM message_node WHERE conversation_id = 'conv-v35' " +
                "ORDER BY node_index ASC LIMIT 2 OFFSET 1"
        ).use { c ->
            val detailIdx = c.getColumnIndexOrThrow("detail")
            buildList { while (c.moveToNext()) add(c.getString(detailIdx)) }
        }
        assertTrue(
            "restored query plan should use the composite index, got: $plan",
            plan.any { it.contains("index_message_node_conversation_id_node_index") },
        )
        assertFalse(
            "restored ordered paging must not need a temp B-tree, got: $plan",
            plan.any { it.contains("TEMP B-TREE", ignoreCase = true) },
        )
    }

    @Test fun createBackupFallsBackToReadOnlyFileSnapshotWhenRoomCannotOpen() = runBlocking {
        val corrupt = File(directory, "corrupt-room-db").apply { writeText("not a database") }
        val brokenRoom = AppDatabaseFactory.create(context, corrupt.path)
        val archive = try {
            val fallbackManager = BackupManager(
                context = context,
                database = brokenRoom,
                settingsStore = GlobalContext.get().get<SettingsStore>(),
                json = JsonInstant,
            )
            fallbackManager.createBackup(
                includeDatabase = true,
                includeFiles = false,
                includeSettings = false,
            )
        } finally {
            brokenRoom.close()
        }
        try {
            ZipFile(archive).use { zip ->
                val entry = requireNotNull(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE))
                val extracted = File(directory, "fallback-snapshot")
                zip.getInputStream(entry).use { input ->
                    extracted.outputStream().use { output -> input.copyTo(output) }
                }
                assertFalse(File(extracted.path + "-wal").exists())
                assertFalse(File(extracted.path + "-shm").exists())
                val restored = AppDatabaseFactory.create(context, extracted.path)
                try {
                    val value = restored.openHelper.readableDatabase
                        .query("SELECT text FROM backup_probe").use { cursor ->
                            assertTrue(cursor.moveToFirst())
                            cursor.getString(0)
                        }
                    assertEquals("live", value)
                } finally {
                    restored.close()
                }
            }
        } finally {
            archive.delete()
        }
    }

    @Test fun rawDatabaseImportStagesValidatedCopyAndOnlyReplacesLiveOnApply() = runBlocking {
        val source = File(directory, "raw-import-source")
        withRoom(source) { room ->
            val db = room.openHelper.writableDatabase
            db.execSQL("CREATE TABLE backup_probe (text TEXT)")
            db.execSQL("INSERT INTO backup_probe VALUES ('imported')")
            DatabaseBackup.checkpoint(db)
        }
        SafeModeRecovery.stageImportedFile(manager, source)
        assertEquals("staging must not touch live database", "live", probe(liveDatabase))
        assertTrue(
            File(context.noBackupFilesDir, "backup-restore/pending/payload/database/rikka_hub").isFile,
        )
        liveDatabase.close()
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        liveDatabase = AppDatabaseFactory.create(context)
        assertEquals("imported", probe(liveDatabase))
    }

    @Test fun corruptRawDatabaseImportFailsBeforePublishingAndKeepsLiveDatabase() = runBlocking {
        val bad = File(directory, "raw-corrupt.db")
        bad.writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + "not a valid database".toByteArray())
        val cacheBefore = context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val failure = runCatching {
            SafeModeRecovery.stageImportedFile(manager, bad)
        }.exceptionOrNull()
        assertTrue("corrupt raw database must be rejected, got $failure", failure != null)
        assertFalse(
            "rejected import must not publish pending restore",
            File(context.noBackupFilesDir, "backup-restore/pending").exists(),
        )
        assertEquals("corrupt import must keep live database", "live", probe(liveDatabase))
        assertEquals(
            "rejected import must clean cache temp archives/staging",
            cacheBefore,
            context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty(),
        )

        val missingError = runCatching {
            manager.stageDatabaseRestore(File(directory, "missing.db"))
        }.exceptionOrNull()
        assertTrue("missing database file must fail, got $missingError", missingError is IllegalArgumentException)
    }

    @Test fun createBackupFailsExplicitlyForCorruptLiveDatabaseAndCleansTemporaryFiles() = runBlocking {
        val corruptDir = File(directory, "corrupt-live")
        val corruptDb = File(corruptDir, "rikka_hub").apply {
            parentFile?.mkdirs()
            writeText("not a sqlite database")
        }
        val corruptContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String): File =
                if (File(name).isAbsolute) File(name) else File(corruptDir, name)
        }
        val corruptBytes = corruptDb.readBytes()
        val brokenRoom = AppDatabaseFactory.create(corruptContext, corruptDb.path)
        try {
            val corruptManager = BackupManager(
                context = corruptContext,
                database = brokenRoom,
                settingsStore = GlobalContext.get().get<SettingsStore>(),
                json = JsonInstant,
            )
            val cacheBefore = corruptContext.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty()
            val error = runCatching {
                corruptManager.createBackup(
                    includeDatabase = true,
                    includeFiles = false,
                    includeSettings = false,
                )
            }.exceptionOrNull()
            assertTrue(
                "corrupt live database must fail with explicit fallback signal, got $error",
                error is BackupDatabaseUnavailableException,
            )
            assertEquals(
                "failed full backup must not leave temp archives/staging",
                cacheBefore,
                corruptContext.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty(),
            )
            assertTrue("corrupt source database must be preserved", corruptDb.isFile)
            assertTrue(
                "corrupt source database bytes must be unchanged",
                corruptDb.readBytes().contentEquals(corruptBytes),
            )
            assertFalse(
                "failed backup must not publish a pending restore",
                File(corruptContext.noBackupFilesDir, "backup-restore/pending").exists(),
            )
        } finally {
            runCatching { brokenRoom.close() }
        }
    }

    @Test fun oldArchiveIgnoresShmAndLeavesLiveDatabaseUntouchedUntilStartup() = runBlocking {
        val source = File(directory, "source")
        val archive = File(directory, "legacy.zip")
        withRoom(source) { room ->
            val db = room.openHelper.writableDatabase
            db.execSQL("CREATE TABLE backup_probe (text TEXT)")
            DatabaseBackup.checkpoint(db)
            db.query("PRAGMA wal_autocheckpoint=0").use { assertTrue(it.moveToFirst()) }
            db.execSQL("INSERT INTO backup_probe VALUES ('archived')")
            ZipOutputStream(archive.outputStream()).use { zip ->
                addFile(zip, DatabaseBackup.ARCHIVE_DATABASE, source)
                addFile(zip, DatabaseBackup.WAL, File(source.path + "-wal"))
                zip.putNextEntry(ZipEntry(DatabaseBackup.SHM))
                zip.write("deliberately invalid SHM".toByteArray())
                zip.closeEntry()
            }
        }
        manager.stageRestore(archive, includeDatabase = true, includeFiles = false, includeSettings = true)
        assertEquals("live", probe(liveDatabase))
        val staged = File(context.noBackupFilesDir, "backup-restore/pending/payload/database/rikka_hub")
        assertTrue(staged.isFile)
        assertFalse(File(staged.path + "-wal").exists())
        assertFalse(File(staged.path + "-shm").exists())
        liveDatabase.close()
        BackupManager.applyPendingRestore(context, JsonInstant)
        liveDatabase = AppDatabaseFactory.create(context)
        assertEquals("archived", probe(liveDatabase))
        ZipFile(archive).use { assertTrue(it.getEntry(DatabaseBackup.SHM) != null) }
    }

    @Test fun newArchiveContainsStandaloneDatabaseAndNoWalOrShm() = runBlocking {
        val archive = manager.createBackup(includeDatabase = true, includeFiles = false, includeSettings = true)
        ZipFile(archive).use { zip ->
            assertTrue(zip.getEntry("settings.json") != null)
            assertTrue(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE) != null)
            assertEquals(null, zip.getEntry(DatabaseBackup.WAL))
            assertEquals(null, zip.getEntry(DatabaseBackup.SHM))
        }
        manager.stageRestore(archive, includeDatabase = true, includeFiles = false, includeSettings = true)
        assertEquals("live", probe(liveDatabase))
    }

    @Test fun unsupportedSchemaIsRejectedBeforePublishing() = runBlocking {
        val future = File(directory, "future")
        withRoom(future) {
            it.openHelper.writableDatabase.version = 9999
        }
        val archive = File(directory, "future.zip")
        ZipOutputStream(archive.outputStream()).use { addFile(it, DatabaseBackup.ARCHIVE_DATABASE, future) }
        var failed = false
        try {
            manager.stageRestore(archive, includeDatabase = true, includeFiles = false, includeSettings = true)
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
        assertFalse(File(context.noBackupFilesDir, "backup-restore/pending").exists())
        assertEquals("live", probe(liveDatabase))
    }

    @Test fun createBackupEnforcesRestoreLimitsAndProducesRestorableArchive() = runBlocking {
        val upload = File(context.filesDir, "upload").apply { mkdirs() }
        File(upload, "small.txt").writeText("hello")
        val limits = BackupZipLimits(
            maxEntries = 10,
            maxEntryBytes = 16L,
            maxTotalBytes = 32L,
            maxSettingsBytes = 16L,
        )

        val archive = manager.createBackup(
            includeDatabase = false,
            includeFiles = true,
            includeSettings = false,
            limits = limits,
        )
        assertTrue(archive.isFile)
        ZipFile(archive).use { zip ->
            assertEquals(
                "hello",
                zip.getInputStream(zip.getEntry("upload/small.txt")).use { it.readBytes().decodeToString() },
            )
        }
        manager.stageRestore(
            archive,
            includeDatabase = false,
            includeFiles = true,
            includeSettings = false,
            limits = limits,
        )
        assertEquals(
            "hello",
            File(context.noBackupFilesDir, "backup-restore/pending/payload/files/upload/small.txt").readText(),
        )
        archive.delete()

        File(upload, "big.bin").writeBytes(ByteArray(64))
        val cacheBefore = context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val attachmentError = runCatching {
            manager.createBackup(
                includeDatabase = false,
                includeFiles = true,
                includeSettings = false,
                limits = limits,
            )
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $attachmentError", attachmentError is IllegalArgumentException)
        assertTrue(
            "error should identify the oversized entry: ${attachmentError?.message}",
            attachmentError?.message?.contains("big.bin") == true &&
                attachmentError.message?.contains("exceeds size limit") == true,
        )
        assertEquals(
            "failed backup archive must be deleted from cache",
            cacheBefore,
            context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty(),
        )

        val settingsError = runCatching {
            manager.createBackup(
                includeDatabase = false,
                includeFiles = false,
                includeSettings = true,
                limits = BackupZipLimits(maxSettingsBytes = 2L),
            )
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $settingsError", settingsError is IllegalArgumentException)
        assertTrue(
            "settings limit error should mention settings.json: ${settingsError?.message}",
            settingsError?.message?.contains("settings.json") == true,
        )
        assertEquals(
            "failed settings backup archive must be deleted from cache",
            cacheBefore,
            context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty(),
        )

        // A files-only selection with no backing files would be rejected by restore as empty.
        File(upload, "small.txt").delete()
        File(upload, "big.bin").delete()
        val emptyFilesError = runCatching {
            manager.createBackup(includeDatabase = false, includeFiles = true, includeSettings = false)
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $emptyFilesError", emptyFilesError is IllegalArgumentException)
        assertTrue(emptyFilesError?.message?.contains("No selected data") == true)
        assertEquals(
            "failed empty backup archive must be deleted from cache",
            cacheBefore,
            context.cacheDir.listFiles()?.map { it.name }?.toSet().orEmpty(),
        )
    }

    @Test fun webFileOwnershipSurvivesBackupRestoreAndStaleEntriesArePruned() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SharedPrefsWebFileOwnershipStore(context)
        val upload = File(context.filesDir, "upload").apply { mkdirs() }
        val owned = File(upload, "owned.png").apply { writeText("owned") }
        val owner = Uuid.random()
        store.claim("upload/owned.png", owner)
        store.claim("upload/missing.png", Uuid.random())

        val archive = manager.createBackup(
            includeDatabase = false,
            includeFiles = true,
            includeSettings = false,
        )
        ZipFile(archive).use { zip ->
            assertNotNull(zip.getEntry("upload/owned.png"))
            assertNotNull(zip.getEntry(WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY))
        }

        owned.delete()
        app.getSharedPreferences("web_file_ownership", Context.MODE_PRIVATE).edit().clear().commit()
        assertNull(store.ownerOf("upload/owned.png"))

        manager.stageRestore(
            archive = archive,
            includeDatabase = false,
            includeFiles = true,
            includeSettings = false,
        )
        assertTrue(BackupManager.applyPendingRestore(context, JsonInstant))
        assertTrue(owned.isFile)
        assertEquals(owner, store.ownerOf("upload/owned.png"))
        assertNull("missing uploads must not be restored as stale owners", store.ownerOf("upload/missing.png"))
    }

    @Test fun filesManagerDeleteReleasesSharedPrefsOwnership() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        app.getSharedPreferences("web_file_ownership", Context.MODE_PRIVATE).edit().clear().commit()
        val store = SharedPrefsWebFileOwnershipStore(context)
        val scope = AppScope()
        val filesManager = FilesManager(
            context = context,
            repository = FilesRepository(liveDatabase.managedFileDao()),
            appScope = scope,
            webFileOwnershipStore = store,
        )
        try {
            val entity = filesManager.saveUploadFromBytes(
                bytes = "owned".toByteArray(),
                displayName = "owned.txt",
                mimeType = "text/plain",
            )
            val owner = Uuid.random()
            store.claim(entity.relativePath, owner)
            assertEquals(owner, store.ownerOf(entity.relativePath))
            assertTrue(filesManager.delete(entity.id, deleteFromDisk = true))
            assertNull(store.ownerOf(entity.relativePath))
            assertFalse(File(context.filesDir, entity.relativePath).exists())
        } finally {
            scope.cancel()
        }
    }

    private fun probe(database: AppDatabase): String = database.openHelper.readableDatabase
        .query("SELECT text FROM backup_probe").use { check(it.moveToFirst()); it.getString(0) }

    private fun addFile(zip: ZipOutputStream, name: String, file: File) {
        zip.putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    private fun <T> withRoom(file: File, block: (AppDatabase) -> T): T {
        val room = AppDatabaseFactory.create(context, file.path)
        return try {
            block(room)
        } finally {
            room.close()
        }
    }
}
