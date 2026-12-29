package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.ImportedDatabaseReconciler
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.fts.FtsRecoveryMarker
import me.rerere.rikkahub.data.db.fts.FtsRecoveryPhase
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.SharedPrefsWebFileOwnershipStore
import me.rerere.rikkahub.data.files.WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY
import me.rerere.rikkahub.data.files.WebFileOwnershipCodec
import me.rerere.rikkahub.data.files.WebFileOwnershipStore
import me.rerere.rikkahub.data.files.isExistingUploadFile
import me.rerere.rikkahub.data.files.restoreExactSnapshot
import me.rerere.rikkahub.utils.JsonInstant
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import me.rerere.workspace.WorkspaceSafeFiles
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

/** Hard bounds applied while extracting a user-supplied backup archive. */
data class BackupZipLimits(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
    val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    val maxSettingsBytes: Long = DEFAULT_MAX_SETTINGS_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 20_000
        const val DEFAULT_MAX_ENTRY_BYTES = 128L * 1024 * 1024
        const val DEFAULT_MAX_TOTAL_BYTES = 1024L * 1024 * 1024
        const val DEFAULT_MAX_SETTINGS_BYTES = 2L * 1024 * 1024
        val DEFAULT = BackupZipLimits()
    }
}

/**
 * Writes archive entries while enforcing the exact same bounds [BackupManager.stageBackupArchive]
 * enforces on restore, so a created backup is always restorable by this app.
 */
internal class BackupArchiveWriter(
    private val zip: ZipOutputStream,
    private val limits: BackupZipLimits,
) {
    private val seenNames = mutableSetOf<String>()
    private var entriesWritten = 0
    private var totalBytes = 0L

    val entryCount: Int get() = entriesWritten

    fun writeBytes(name: String, bytes: ByteArray, maxEntryBytes: Long = limits.maxEntryBytes) {
        ByteArrayInputStream(bytes).use { writeStream(name, it, maxEntryBytes) }
    }

    private fun tooLarge(message: String): Nothing =
        throw RecoveryCodeException("backup_too_large", message)

    fun writeFile(name: String, file: File, maxEntryBytes: Long = limits.maxEntryBytes) {
        val size = file.length()
        if (size > maxEntryBytes) {
            tooLarge("Backup entry '$name' exceeds size limit ($maxEntryBytes bytes)")
        }
        if (size >= 0L && totalBytes + size > limits.maxTotalBytes) {
            tooLarge("Backup exceeds total size limit (${limits.maxTotalBytes} bytes)")
        }
        file.inputStream().use { writeStream(name, it, maxEntryBytes) }
    }

    fun writeStream(name: String, input: InputStream, maxEntryBytes: Long = limits.maxEntryBytes) {
        BackupManager.validateZipEntryName(name)
        require(seenNames.add(name)) { "Duplicate backup entry: $name" }
        entriesWritten++
        if (entriesWritten > limits.maxEntries) {
            tooLarge("Backup contains too many entries (limit ${limits.maxEntries})")
        }
        if (limits.maxTotalBytes - totalBytes <= 0L) {
            tooLarge("Backup exceeds total size limit (${limits.maxTotalBytes} bytes)")
        }
        zip.putNextEntry(ZipEntry(name))
        val buffer = ByteArray(16 * 1024)
        var entryBytes = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            entryBytes += read
            if (entryBytes > maxEntryBytes) {
                tooLarge("Backup entry '$name' exceeds size limit ($maxEntryBytes bytes)")
            }
            if (totalBytes + entryBytes > limits.maxTotalBytes) {
                tooLarge("Backup exceeds total size limit (${limits.maxTotalBytes} bytes)")
            }
            zip.write(buffer, 0, read)
        }
        totalBytes += entryBytes
        zip.closeEntry()
    }
}

/**
 * Raised when a full backup requested the database but neither the live Room snapshot nor the
 * read-only file snapshot could produce a consistent copy. Callers should explicitly degrade
 * (for example export settings/files and direct the user to the separate raw database export)
 * instead of silently dropping the database or packaging an unvalidated half-backup.
 */
class BackupDatabaseUnavailableException(cause: Throwable) :
    IllegalStateException("Database could not be read safely for backup", cause)

/** Shared archive format and restore lifecycle for local, WebDAV and S3 backups. */
class BackupManager(
    private val context: Context,
    private val database: AppDatabase?,
    private val settingsStore: SettingsStore,
    private val json: Json,
    private val webFileOwnershipStore: WebFileOwnershipStore? = null,
) {
    private val restoreMutex = Mutex()

    @Volatile
    internal var beforeCreateBackupReturnHook: (suspend () -> Unit)? = null

    @Volatile
    internal var createStagingDirectoryHook: ((File) -> File)? = null

    private fun ownershipStoreOrNull(): WebFileOwnershipStore? =
        webFileOwnershipStore ?: runCatching { SharedPrefsWebFileOwnershipStore(context) }.getOrNull()

    suspend fun createBackup(
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeSettings: Boolean,
        limits: BackupZipLimits = BackupZipLimits.DEFAULT,
    ): File {
        val archiveRef = AtomicReference<File?>(null)
        val stagingRef = AtomicReference<File?>(null)
        suspend fun cleanupTempFiles() {
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    archiveRef.getAndSet(null)?.let { archive ->
                        runCatching { Files.deleteIfExists(archive.toPath()) }
                    }
                    stagingRef.getAndSet(null)?.let { staging ->
                        WorkspaceSafeFiles.deleteRecursivelyNoFollow(staging)
                    }
                }
            }
        }
        val archive = try {
            withContext(Dispatchers.IO) {
                val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                val archive = File.createTempFile("backup_${timestamp}_", ".zip", context.cacheDir)
                archiveRef.set(archive)
                var staging: File? = null
                try {
                    val createdStaging = (createStagingDirectoryHook ?: { dir: File ->
                        Files.createTempDirectory(dir.toPath(), "backup-").toFile()
                    })(context.cacheDir)
                    staging = createdStaging
                    stagingRef.set(createdStaging)
                    require(includeDatabase || includeFiles || includeSettings) { "Select data to back up" }
                    ZipOutputStream(FileOutputStream(archive)).use { zip ->
                        val writer = BackupArchiveWriter(zip, limits)
                        if (includeSettings) {
                            val settings = try {
                                settingsStore.awaitLoadedSettings()
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                throw IllegalArgumentException(
                                    "Settings are unavailable (DataStore read failed); cannot create a settings backup",
                                    t,
                                )
                            }
                            require(!settings.init) {
                                "Settings are unavailable (DataStore read failed); cannot create a settings backup"
                            }
                            val encoded = json.encodeToString(settings).toByteArray(Charsets.UTF_8)
                            writer.writeBytes("settings.json", encoded, limits.maxSettingsBytes)
                        }
                        if (includeDatabase) {
                            requireNotNull(database) { "Database is unavailable for backup" }
                            val snapshot = File(createdStaging, SQLiteConfiguration.DATABASE_NAME)
                            createDatabaseSnapshot(snapshot)
                            writer.writeFile(DatabaseBackup.ARCHIVE_DATABASE, snapshot)
                        }
                        if (includeFiles) {
                            val ownershipSnapshot = ownershipStoreOrNull()?.snapshot().orEmpty()
                            val backedUpOwnership = linkedMapOf<String, Uuid>()
                            for (name in backupAttachmentPaths(context.filesDir)) {
                                currentCoroutineContext().ensureActive()
                                WorkspaceSafeFiles.openInputStreamNoFollow(context.filesDir, name).use { input ->
                                    writer.writeStream(name, input)
                                }
                                if (name in ownershipSnapshot) {
                                    backedUpOwnership[name] = ownershipSnapshot.getValue(name)
                                }
                            }
                            if (backedUpOwnership.isNotEmpty()) {
                                val ownershipJson = WebFileOwnershipCodec.encode(json, backedUpOwnership)
                                writer.writeBytes(
                                    WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY,
                                    ownershipJson.toByteArray(Charsets.UTF_8),
                                    limits.maxSettingsBytes,
                                )
                            }
                        }
                        require(writer.entryCount > 0) { "No selected data found to back up" }
                    }
                    beforeCreateBackupReturnHook?.invoke()
                    archive
                } finally {
                    staging?.let { stagingDir ->
                        val deleted = WorkspaceSafeFiles.deleteRecursivelyNoFollow(stagingDir)
                        if (deleted && stagingRef.get() === stagingDir) stagingRef.set(null)
                    }
                }
            }
        } catch (t: Throwable) {
            // Covers staging creation failure and prompt cancellation when withContext returns.
            cleanupTempFiles()
            throw t
        }
        archiveRef.set(null)
        stagingRef.set(null)
        return archive
    }

    private fun createDatabaseSnapshot(destination: File) {
        val db = requireNotNull(database) { "Database is unavailable for backup" }
        try {
            DatabaseBackup.createSnapshot(db.openHelper.writableDatabase, destination)
        } catch (e: Exception) {
            // Migration failure / downgrade install can make Room unable to open the live
            // database, yet the file on disk is still the last complete data. Fall back to a
            // read-only file snapshot so Safe Mode can still export the database.
            runCatching {
                Log.w(
                    TAG,
                    "Room snapshot failed, falling back to database file " +
                        "(type=${e::class.java.simpleName})",
                )
            }
            val destinationPath = destination.toPath()
            if (Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) {
                check(destination.delete()) { "Cannot remove partial snapshot" }
            }
            try {
                DatabaseBackup.createFileSnapshot(
                    context,
                    context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
                    destination,
                )
            } catch (fallback: Exception) {
                e.addSuppressed(fallback)
                throw BackupDatabaseUnavailableException(e)
            }
        }
    }

    /**
     * Stages a single raw SQLite database file through the same validation, migration,
     * reconciliation and rollback pipeline as a backup archive. The source file is never
     * modified and live data is untouched until [applyPendingRestore] runs on next startup.
     */
    suspend fun stageDatabaseRestore(databaseFile: File) = withContext(Dispatchers.IO) {
        require(databaseFile.isFile && databaseFile.length() > 0) {
            "Database file is missing or empty"
        }
        require(!Files.isSymbolicLink(databaseFile.toPath())) {
            "Database file must not be a symbolic link"
        }
        val archive = File.createTempFile("restore_db_", ".zip", context.cacheDir)
        try {
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
                databaseFile.inputStream().use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }
            stageRestore(
                archive = archive,
                includeDatabase = true,
                includeFiles = false,
                includeSettings = false,
            )
        } finally {
            archive.delete()
        }
    }

    suspend fun stageRestore(
        archive: File,
        includeDatabase: Boolean,
        includeFiles: Boolean,
        includeSettings: Boolean,
        limits: BackupZipLimits = BackupZipLimits.DEFAULT,
    ) =
        withContext(Dispatchers.IO) {
            restoreMutex.withLock {
                val restore = pendingRestore(context)
                stageBackupArchive(
                    restore = restore,
                    archive = archive,
                    includeDatabase = includeDatabase,
                    includeFiles = includeFiles,
                    includeSettings = includeSettings,
                    databaseName = SQLiteConfiguration.DATABASE_NAME,
                    limits = limits,
                ) { stagedDatabase, settingsFile, ownershipFile ->
                    if (stagedDatabase.exists()) {
                        DatabaseBackup.normalize(context, stagedDatabase)
                        // A backup exported from upstream RikkaHub lacks the fork-only tables and
                        // carries upstream's schema version; reconcile the staged copy before Room
                        // opens it so the import neither fails validation nor crashes on first launch.
                        ImportedDatabaseReconciler.reconcileDatabaseFile(stagedDatabase)
                        // Reject unsupported schemas before publishing; run supported old migrations on the copy.
                        // Staged validation runs inside the restore flow itself — it must not
                        // wait on the live-database startup gate.
                        val room = AppDatabaseFactory.create(
                            context,
                            stagedDatabase.absolutePath,
                            awaitStartupGate = false,
                        )
                        try {
                            DatabaseBackup.rebaseRestoredTaskArtifactPaths(
                                database = room.openHelper.writableDatabase,
                                filesDir = context.filesDir,
                            )
                            DatabaseBackup.checkpoint(room.openHelper.writableDatabase)
                        } finally {
                            room.close()
                        }
                        DatabaseBackup.removeSidecars(stagedDatabase)
                    }

                    normalizeStagedSettings(settingsFile, json, limits)
                    // Legacy archives have no ownership entry; a missing file is compatible and
                    // leaves ownership fail-closed until files are referenced or re-uploaded.
                    normalizeStagedOwnership(ownershipFile, json, limits)
                }
            }
        }

    companion object {
        private const val TAG = "BackupManager"

        /**
         * Validates and normalizes the staged settings.json using the caller's zip limits
         * (never a hardcoded default). Persists the migrated value once, including generated
         * IDs, so restart/retry is deterministic.
         */
        internal suspend fun normalizeStagedSettings(
            settingsFile: File,
            json: Json,
            limits: BackupZipLimits,
        ) {
            if (!settingsFile.exists()) return
            if (settingsFile.length() > limits.maxSettingsBytes) {
                throw RecoveryCodeException(
                    "backup_too_large",
                    "Backup settings.json exceeds size limit",
                )
            }
            val settings = SettingsStore.parseValidatedRestoreSettings(
                json = json,
                settingsJson = SettingsJsonMigrator.migrate(settingsFile.readText()),
            )
            // Re-encode with the canonical encoder so the normalized file always carries the
            // full field set and a serialized `init=false` marker.
            PendingRestore.writeDurably(settingsFile, JsonInstant.encodeToString(settings))
        }

        internal fun normalizeStagedOwnership(
            ownershipFile: File,
            json: Json,
            limits: BackupZipLimits,
        ) {
            if (!ownershipFile.exists()) return
            if (ownershipFile.length() > limits.maxSettingsBytes) {
                throw RecoveryCodeException(
                    "backup_too_large",
                    "Backup web_file_ownership.json exceeds size limit",
                )
            }
            val owners = WebFileOwnershipCodec.decode(json, ownershipFile.readText())
            PendingRestore.writeDurably(ownershipFile, WebFileOwnershipCodec.encode(json, owners))
        }

        /**
         * Extracts selected archive entries into a fresh staging directory, enforces archive
         * safety bounds, invokes [onStaged] for format-specific validation/normalization, and
         * publishes only after success. Any failure removes the staging directory and leaves
         * any existing live data/pending restore untouched.
         */
        internal suspend fun stageBackupArchive(
            restore: PendingRestore,
            archive: File,
            includeDatabase: Boolean,
            includeFiles: Boolean,
            includeSettings: Boolean,
            databaseName: String,
            limits: BackupZipLimits = BackupZipLimits.DEFAULT,
            onStaged: suspend (stagedDatabase: File, settingsFile: File, ownershipFile: File) -> Unit = { _, _, _ -> },
        ) {
            val staging = restore.createStagingDirectory()
            try {
                val payload = File(staging, "payload")
                val stagedDatabase = File(payload, "database/$databaseName")
                val stagedWal = File(stagedDatabase.path + "-wal")
                val settingsFile = File(staging, "settings.json")
                val ownershipFile = File(staging, WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY)
                val seen = mutableSetOf<String>()
                var restoredEntries = 0
                var totalBytes = 0L
                var entryCount = 0
                ZipFile(archive).use { zip ->
                    for (entry in zip.entries()) {
                        currentCoroutineContext().ensureActive()
                        entryCount++
                        if (entryCount > limits.maxEntries) {
                            throw RecoveryCodeException(
                                "backup_too_large",
                                "Backup archive contains too many entries (limit ${limits.maxEntries})",
                            )
                        }
                        validateZipEntryName(entry.name)
                        if (entry.name == DatabaseBackup.JOURNAL) {
                            // A hot rollback journal is not restored by the in-app pipeline; silently
                            // dropping it could import uncommitted/inconsistent pages, so fail closed.
                            throw RecoveryCodeException(
                                "backup_contains_journal",
                                "Backup contains a SQLite rollback journal (${entry.name}); use external SQLite recovery",
                            )
                        }
                        if (entry.isDirectory) continue
                        val target = when (entry.name) {
                            "settings.json" -> if (includeSettings) settingsFile else null
                            WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY -> if (includeFiles) ownershipFile else null
                            DatabaseBackup.ARCHIVE_DATABASE -> if (includeDatabase) stagedDatabase else null
                            DatabaseBackup.WAL -> if (includeDatabase) stagedWal else null
                            DatabaseBackup.SHM -> null // Rebuilt by SQLite; never restore shared-memory state.
                            else -> if (includeFiles && isSupportedBackupAttachment(entry.name)) {
                                PendingRestore.resolveInside(File(payload, "files"), entry.name)
                            } else null
                        } ?: continue
                        require(seen.add(entry.name)) { "Duplicate backup entry: ${entry.name}" }
                        val entryLimit = if (target == settingsFile || target == ownershipFile) {
                            limits.maxSettingsBytes
                        } else {
                            limits.maxEntryBytes
                        }
                        val remainingTotal = limits.maxTotalBytes - totalBytes
                        if (remainingTotal <= 0L) {
                            throw RecoveryCodeException(
                                "backup_too_large",
                                "Backup archive exceeds total extracted size limit (${limits.maxTotalBytes} bytes)",
                            )
                        }
                        val maxForEntry = minOf(entryLimit, remainingTotal)
                        if (entry.size >= 0L && entry.size > maxForEntry) {
                            throw RecoveryCodeException(
                                "backup_too_large",
                                "Backup entry '${entry.name}' exceeds size limit ($maxForEntry bytes)",
                            )
                        }
                        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) {
                            "Cannot create backup staging directory"
                        }
                        val copied = zip.getInputStream(entry).use { input ->
                            FileOutputStream(target).use { output ->
                                val bytes = copyWithLimit(input, output, entry.name, maxForEntry)
                                output.fd.sync()
                                bytes
                            }
                        }
                        totalBytes += copied
                        if (totalBytes > limits.maxTotalBytes) {
                            throw RecoveryCodeException(
                                "backup_too_large",
                                "Backup archive exceeds total extracted size limit (${limits.maxTotalBytes} bytes)",
                            )
                        }
                        restoredEntries++
                    }
                }
                require(restoredEntries > 0) { "No selected data found in the backup" }
                require(!stagedWal.exists() || stagedDatabase.exists()) { "Backup WAL has no matching database" }
                onStaged(stagedDatabase, settingsFile, ownershipFile)
                currentCoroutineContext().ensureActive()
                restore.publish(staging)
            } finally {
                WorkspaceSafeFiles.deleteRecursivelyNoFollow(staging)
            }
        }

        /** Source-compatible overload for callers that do not inspect the ownership file. */
        internal suspend fun stageBackupArchive(
            restore: PendingRestore,
            archive: File,
            includeDatabase: Boolean,
            includeFiles: Boolean,
            includeSettings: Boolean,
            databaseName: String,
            limits: BackupZipLimits = BackupZipLimits.DEFAULT,
            onStaged: suspend (stagedDatabase: File, settingsFile: File) -> Unit,
        ) {
            stageBackupArchive(
                restore = restore,
                archive = archive,
                includeDatabase = includeDatabase,
                includeFiles = includeFiles,
                includeSettings = includeSettings,
                databaseName = databaseName,
                limits = limits,
                onStaged = { stagedDatabase, settingsFile, _ ->
                    onStaged(stagedDatabase, settingsFile)
                },
            )
        }

        private fun copyWithLimit(
            input: InputStream,
            output: OutputStream,
            entryName: String,
            maxBytes: Long,
        ): Long {
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw RecoveryCodeException(
                        "backup_too_large",
                        "Backup entry '$entryName' exceeds size limit ($maxBytes bytes)",
                    )
                }
                output.write(buffer, 0, read)
            }
            return total
        }

        internal fun validateZipEntryName(name: String) {
            require(
                name.isNotEmpty() &&
                    '\u0000' !in name &&
                    '\\' !in name &&
                    !name.startsWith('/')
            ) { "Invalid backup entry path: $name" }
            val withoutTrailingSlash = if (name.endsWith('/')) name.dropLast(1) else name
            val segments = withoutTrailingSlash.split('/')
            require(withoutTrailingSlash.isNotEmpty() && segments.none { it.isEmpty() || it == "." || it == ".." }) {
                "Invalid backup entry path: $name"
            }
        }

        private val flatFolders = setOf(FileFolders.UPLOAD, FileFolders.FONTS, FileFolders.IMAGES)
        private val trees = setOf(FileFolders.SKILLS, FileFolders.TASK_ARTIFACTS, "workspace", "chat_drafts")
        private val botStores = setOf(
            "datastore/core_memory.preferences_pb",
            "datastore/workflow_timecron_slot_checkpoints.preferences_pb",
        )
        private val workspaceRoot = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

        internal fun isSupportedBackupAttachment(name: String): Boolean {
            if (name in botStores) return true
            val parts = name.split('/')
            if (parts.size < 2 || '\\' in name || '\u0000' in name || name != name.trim() ||
                parts.any { it.isBlank() || it == "." || it == ".." }) return false
            return when (parts.first()) {
                in flatFolders -> parts.size == 2
                in trees -> true
                "workspaces" -> parts.size >= 4 && workspaceRoot.matches(parts[1]) && parts[2] == "files"
                else -> false
            }
        }

        // Descend only into user-owned trees. In particular, never enumerate a Linux rootfs,
        // caches or arbitrary DataStores, even when a workspace contains symbolic links.
        internal fun backupAttachmentPaths(root: File): Sequence<String> = sequence {
            val pending = ArrayDeque<String>()
            pending.add("")
            while (pending.isNotEmpty()) {
                val dir = pending.removeFirst()
                for (entry in WorkspaceSafeFiles.listDirNoFollow(root, dir)) {
                    if (entry.isSymbolicLink) continue
                    val path = if (dir.isEmpty()) entry.name else "$dir/${entry.name}"
                    if (entry.isRegularFile && isSupportedBackupAttachment(path)) yield(path)
                    if (!entry.isDirectory) continue
                    val parts = path.split('/')
                    val descend = when (parts.first()) {
                        in flatFolders, "datastore" -> parts.size == 1
                        in trees -> true
                        "workspaces" -> parts.size == 1 || (workspaceRoot.matches(parts[1]) &&
                            (parts.size == 2 || parts[2] == "files"))
                        else -> false
                    }
                    if (descend) pending.addLast(path)
                }
            }
        }

        private fun pendingRestore(context: Context) = PendingRestore(
            root = File(context.noBackupFilesDir, "backup-restore"),
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            filesDir = context.filesDir,
        )

        /** Cheap check used at Application startup to arm the non-blocking startup gate. */
        fun hasPendingRestore(context: Context): Boolean = pendingRestore(context).hasPending()

        /** Background startup maintenance: purge abandoned staging and stale failed-restore dirs. */
        fun cleanupAbandonedRestoreArtifacts(context: Context) {
            pendingRestore(context).cleanupAbandoned()
        }

        /**
         * Applies a staged restore. Must finish before Room/SettingsStore consumers read live
         * data; RikkaHubApp runs this on a background coroutine and holds AppStartupGate
         * until it completes so the main thread never blocks.
         */
        suspend fun applyPendingRestore(context: Context, json: Json): Boolean =
            applyPendingRestore(context, json, webFileOwnershipStore = null)

        internal suspend fun applyPendingRestore(
            context: Context,
            json: Json,
            webFileOwnershipStore: WebFileOwnershipStore?,
            beforeCommitHook: (() -> Unit)? = null,
        ): Boolean = withContext(Dispatchers.IO) {
            val restore = pendingRestore(context)
            if (!restore.hasPending()) {
                restore.cleanupAbandoned()
                return@withContext false
            }
            val ownershipStore = webFileOwnershipStore
                ?: runCatching { SharedPrefsWebFileOwnershipStore(context) }.getOrNull()
            var settingsSnapshot: SettingsStore.Companion.SettingsRestoreSnapshot? = null
            var ownershipSnapshot: Map<String, Uuid> = emptyMap()
            var installedUploads: Set<String> = emptySet()
            val applied = restore.applyWithOwnership(
                prepareInstall = { uploads ->
                    if (restore.hasPendingSettings()) {
                        settingsSnapshot = SettingsStore.captureRestoreSnapshot(context)
                    }
                    installedUploads = uploads
                    if (uploads.isNotEmpty() || restore.hasPendingOwnership()) {
                        ownershipSnapshot = checkNotNull(ownershipStore) {
                            "Web file ownership store unavailable"
                        }.snapshot()
                    }
                },
                beforeCommit = beforeCommitHook ?: {
                    // Any restored database may lack FTS tables (upstream backups) or need
                    // their derived indexes rebuilt from authoritative rows. Refuse to commit
                    // without a durable marker; PendingRestore rolls back all subsystems when
                    // this hook fails and blocks startup if rollback cannot complete.
                    if (!FtsRecoveryMarker.write(context, FtsRecoveryPhase.REBUILD)) {
                        throw IllegalStateException(
                            "Backup restore could not persist the FTS recovery marker",
                        )
                    }
                },
                restoreOwnership = { ownershipJson ->
                    val store = ownershipStore
                        ?: throw IllegalStateException("Web file ownership store unavailable")
                    val owners = ownershipJson?.let { WebFileOwnershipCodec.decode(json, it) }.orEmpty()
                    val merged = (ownershipSnapshot - installedUploads) +
                        owners.filterKeys { it in installedUploads }
                    store.restoreExactSnapshot(
                        merged.filterKeys { isExistingUploadFile(context.filesDir, it) }, context.filesDir,
                    )
                },
                rollbackOwnership = {
                    val store = ownershipStore
                    if (store != null) {
                        store.restoreExactSnapshot(
                            entries = ownershipSnapshot,
                            filesDir = context.filesDir,
                        )
                    }
                },
                rollbackSettings = {
                    val snapshot = settingsSnapshot
                    if (snapshot != null) {
                        SettingsStore.rollbackRestore(context, snapshot)
                    }
                },
                restoreSettings = { settingsJson ->
                    SettingsStore.restoreBeforeInitialization(
                        context,
                        SettingsStore.parseValidatedRestoreSettings(json, settingsJson),
                    )
                },
            )
            if (applied && ownershipStore != null) {
                // Prune stale entries even for legacy backups without ownership metadata so a
                // deleted/missing upload can never leave a stale grant behind.
                runCatching { ownershipStore.pruneMissing(context.filesDir) }
            }
            applied
        }
    }
}
