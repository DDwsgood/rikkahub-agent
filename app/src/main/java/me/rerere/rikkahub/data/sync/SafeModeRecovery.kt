package me.rerere.rikkahub.data.sync

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * File-level recovery helpers used by Safe Mode before Room or the settings DataStore can be
 * opened normally. Database and settings exports always read originals without modifying or
 * deleting them; restores go through [BackupManager.stageRestore] so validation, migrations,
 * pending-restore journaling and rollback stay on the normal path.
 */
internal object SafeModeRecovery {
    private const val TAG = "SafeModeRecovery"
    private const val COPY_BUFFER_SIZE = 32 * 1024
    private const val MIN_IMPORT_FREE_SPACE_BYTES = 16L * 1024 * 1024
    private const val SQLITE_HEADER = "SQLite format 3\u0000"
    private val SQLITE_HEADER_BYTES = SQLITE_HEADER.toByteArray(Charsets.US_ASCII)

    data class RawDatabaseFiles(
        val main: File,
        val wal: File?,
        val shm: File?,
        val journal: File?,
    ) {
        fun files(): List<File> = listOfNotNull(main, wal, shm, journal)
    }

    /** Result of a database export; false means the archive exceeds restore limits. */
    data class DatabaseExportResult(val restorableByApp: Boolean)

    /** Raw DataStore file for settings; works even when the file is oversized or corrupt. */
    fun rawSettingsFile(context: Context): File = SettingsStore.preferencesFile(context)

    private fun readHeader(file: File, size: Int): ByteArray? {
        val path = file.toPath()
        if (Files.isSymbolicLink(path) || !RecoveryFileOps.isRegularFileNoFollow(file)) return null
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(size)
                var offset = 0
                while (offset < size) {
                    val read = input.read(header, offset, size - offset)
                    if (read < 0) return@use null
                    offset += read
                }
                header
            }
        }.getOrNull()
    }

    fun isZipFile(file: File): Boolean {
        val header = readHeader(file, 4) ?: return false
        return header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (
                (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                    (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()) ||
                    (header[2] == 0x07.toByte() && header[3] == 0x08.toByte())
                )
    }

    fun isSqliteDatabaseFile(file: File): Boolean {
        val header = readHeader(file, SQLITE_HEADER_BYTES.size) ?: return false
        return header.contentEquals(SQLITE_HEADER_BYTES)
    }

    /**
     * Collects the main database file and every existing SQLite sidecar. Uses NOFOLLOW checks so
     * dangling symlinks count as present-but-invalid and are rejected rather than skipped.
     */
    fun collectRawDatabaseFiles(databaseFile: File): RawDatabaseFiles {
        RecoveryFileOps.requireRegularFile(databaseFile, "Database file")
        fun sidecar(suffix: String): File? {
            val file = File(databaseFile.path + suffix)
            if (!RecoveryFileOps.existsNoFollow(file)) return null
            RecoveryFileOps.requireRegularFile(file, "Database sidecar $suffix")
            return file
        }
        return RawDatabaseFiles(
            main = databaseFile,
            wal = sidecar("-wal"),
            shm = sidecar("-shm"),
            journal = sidecar("-journal"),
        )
    }

    /**
     * Writes the raw database and any sidecars into an archive with the same entry names the
     * backup restore pipeline understands (`rikka_hub.db`, `rikka_hub-wal`, `rikka_hub-shm`).
     * A hot rollback journal (`rikka_hub-journal`) is included for external SQLite recovery;
     * in-app import rejects archives containing it rather than silently dropping rollback state.
     * The caller supplies already-validated regular files; streams are read-only.
     */
    fun writeRawDatabaseArchive(files: RawDatabaseFiles, output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            addFile(zip, DatabaseBackup.ARCHIVE_DATABASE, files.main)
            files.wal?.let { addFile(zip, DatabaseBackup.WAL, it) }
            files.shm?.let { addFile(zip, DatabaseBackup.SHM, it) }
            files.journal?.let { addFile(zip, DatabaseBackup.JOURNAL, it) }
        }
    }

    /**
     * Exports a database archive without ever writing to the live database directory. The main
     * file and sidecars are first copied into a private temporary directory (best effort while a
     * writer may still be active); SQLite is only opened read-only on a second temporary copy.
     * A successful snapshot becomes a standalone `rikka_hub.db`; if the snapshot fails, the
     * previously fixed raw copies (main + WAL/SHM/journal) are archived as a best-effort raw copy
     * that is not a consistent SQLite snapshot. Any snapshot failure only cleans temporary files.
     */
    internal fun createDatabaseArchive(
        databaseFile: File,
        destination: File,
        snapshotter: (sourceDatabase: File, snapshotDestination: File) -> Unit,
    ): DatabaseExportResult {
        RecoveryFileOps.requireRegularFile(databaseFile, "Database file")
        requireWritableDestination(destination, "Export archive")
        val destinationParent = destination.parentFile
            ?: databaseFile.parentFile
            ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        ensureRealDirectory(destinationParent, "export directory")
        val workDir = Files.createTempDirectory(destinationParent.toPath(), "safe-mode-export-").toFile()
        runCatching {
            workDir.setReadable(true, true)
            workDir.setWritable(true, true)
            workDir.setExecutable(true, true)
        }
        try {
            val originals = collectRawDatabaseFiles(databaseFile)
            val rawDir = File(workDir, "raw")
            ensureRealDirectory(rawDir, "temporary export directory")
            val rawCopies = RawDatabaseFiles(
                main = copyToDirectory(originals.main, rawDir),
                wal = originals.wal?.let { copyToDirectory(it, rawDir) },
                shm = originals.shm?.let { copyToDirectory(it, rawDir) },
                journal = originals.journal?.let { copyToDirectory(it, rawDir) },
            )

            var snapshotFile: File? = null
            if (isSqliteDatabaseFile(rawCopies.main)) {
                val snapshotInputDir = File(workDir, "snapshot-input")
                ensureRealDirectory(snapshotInputDir, "temporary snapshot directory")
                val snapshotMain = copyToDirectory(rawCopies.main, snapshotInputDir)
                rawCopies.wal?.let { copyToDirectory(it, snapshotInputDir) }
                rawCopies.shm?.let { copyToDirectory(it, snapshotInputDir) }
                rawCopies.journal?.let { copyToDirectory(it, snapshotInputDir) }
                val snapshotDestination =
                    RecoveryFileOps.createUniqueNonExistentFile(workDir, "db-snapshot-", ".db")
                try {
                    snapshotter(snapshotMain, snapshotDestination)
                    RecoveryFileOps.requireRegularFile(snapshotDestination, "Database snapshot")
                    snapshotFile = snapshotDestination
                } catch (e: Exception) {
                    RecoveryFileOps.deleteRecursivelyNoFollow(snapshotDestination)
                    runCatching {
                        Log.w(
                            TAG,
                            "Database snapshot failed; exporting best-effort raw database copies " +
                                "(type=${e::class.java.simpleName})",
                        )
                    }
                }
            }

            val snapshotToWrite = snapshotFile
            val entryFiles = try {
                FileOutputStream(destination).use { output ->
                    if (snapshotToWrite != null) {
                        ZipOutputStream(output).use { zip ->
                            addFile(zip, DatabaseBackup.ARCHIVE_DATABASE, snapshotToWrite)
                        }
                        listOf(snapshotToWrite)
                    } else {
                        writeRawDatabaseArchive(rawCopies, output)
                        rawCopies.files()
                    }
                }
            } catch (t: Throwable) {
                RecoveryFileOps.deleteRecursivelyNoFollow(destination)
                throw t
            }
            return DatabaseExportResult(
                restorableByApp = isDatabaseArchiveRestorable(entryFiles, BackupZipLimits.DEFAULT),
            )
        } finally {
            RecoveryFileOps.deleteRecursivelyNoFollow(workDir)
        }
    }

    fun createDatabaseArchive(
        context: Context,
        databaseFile: File,
        destination: File,
    ): DatabaseExportResult = createDatabaseArchive(databaseFile, destination) { source, snapshotDestination ->
        DatabaseBackup.createFileSnapshot(context, source, snapshotDestination)
    }

    fun createDatabaseArchive(context: Context, destination: File): DatabaseExportResult =
        createDatabaseArchive(
            context = context,
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            destination = destination,
        )

    /**
     * Whether every archive entry fits the default restore limits (`BackupZipLimits.DEFAULT`).
     * Used to warn when a database export is larger than what the in-app importer can accept.
     */
    internal fun isDatabaseArchiveRestorable(
        files: List<File>,
        limits: BackupZipLimits = BackupZipLimits.DEFAULT,
    ): Boolean {
        if (files.isEmpty() || files.size > limits.maxEntries) return false
        var total = 0L
        for (file in files) {
            if (!RecoveryFileOps.isRegularFileNoFollow(file)) return false
            val size = file.length()
            if (size > limits.maxEntryBytes) return false
            total += size
            if (total > limits.maxTotalBytes) return false
        }
        return true
    }

    /**
     * Copies a SAF import stream into a private cache temp file with a streaming size limit,
     * free-space reservation and cooperative cancellation. The temp file is always deleted if
     * copying fails or is cancelled; the caller must delete it after staging.
     */
    internal suspend fun copyImportStreamToTempFile(
        source: InputStream,
        directory: File,
        maxBytes: Long = BackupZipLimits.DEFAULT_MAX_TOTAL_BYTES,
        minFreeBytes: Long = MIN_IMPORT_FREE_SPACE_BYTES,
        onProgress: suspend (Long) -> Unit = {},
    ): File {
        ensureRealDirectory(directory, "import cache directory")
        val usable = directory.usableSpace
        val maxAllowed = if (usable > 0L) {
            val available = usable - minFreeBytes
            if (available <= 0L) {
                throw SafeModeCopyException(SafeModeCopyFailure.INSUFFICIENT_SPACE, maxBytes)
            }
            minOf(maxBytes, available)
        } else {
            maxBytes
        }
        val destination = File.createTempFile("safe_mode_import_", ".tmp", directory)
        try {
            var total = 0L
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            FileOutputStream(destination).use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = source.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxAllowed) {
                        val failure = if (maxAllowed < maxBytes) {
                            SafeModeCopyFailure.INSUFFICIENT_SPACE
                        } else {
                            SafeModeCopyFailure.TOO_LARGE
                        }
                        throw SafeModeCopyException(failure, maxAllowed)
                    }
                    output.write(buffer, 0, read)
                    onProgress(total)
                }
                output.fd.sync()
            }
            return destination
        } catch (t: Throwable) {
            destination.delete()
            throw t
        }
    }

    fun copyRawSettingsFile(source: File, output: OutputStream) {
        RecoveryFileOps.requireRegularFile(source, "Settings file")
        openRegularInput(source).use { input ->
            input.copyTo(output, COPY_BUFFER_SIZE)
        }
    }

    fun copyFileToUri(context: Context, source: File, uri: Uri) {
        RecoveryFileOps.requireRegularFile(source, "Export file")
        val output = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Cannot open the selected file")
        output.use { out ->
            openRegularInput(source).use { input ->
                input.copyTo(out, COPY_BUFFER_SIZE)
            }
        }
    }

    suspend fun exportRawSettingsToUri(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val source = rawSettingsFile(context)
        RecoveryFileOps.requireRegularFile(source, "Settings file")
        copyFileToUri(context, source, uri)
    }

    suspend fun exportDatabaseToUri(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val temp = File.createTempFile("safe_mode_db_", ".zip", context.cacheDir)
        try {
            val result = createDatabaseArchive(context, temp)
            copyFileToUri(context, temp, uri)
            result.restorableByApp
        } finally {
            temp.delete()
        }
    }

    /**
     * Stages an imported file through the standard backup pipeline. ZIP archives restore
     * database/files/settings; raw SQLite files are wrapped and validated as a database-only
     * restore. Corrupt, unsupported or missing inputs fail before touching live data.
     */
    suspend fun stageImportedFile(backupManager: BackupManager, file: File) {
        require(!Files.isSymbolicLink(file.toPath())) {
            "Selected file must not be a symbolic link"
        }
        require(RecoveryFileOps.isRegularFileNoFollow(file) && file.length() > 0) {
            "Selected file is missing or empty"
        }
        when {
            isZipFile(file) -> backupManager.stageRestore(
                archive = file,
                includeDatabase = true,
                includeFiles = true,
                includeSettings = true,
            )

            isSqliteDatabaseFile(file) -> backupManager.stageDatabaseRestore(file)

            else -> throw IllegalArgumentException(
                "Selected file is not a backup archive or SQLite database"
            )
        }
    }

    private fun copyToDirectory(source: File, directory: File): File {
        val destination = File(directory, source.name)
        RecoveryFileOps.copyFileNoFollow(source, destination)
        return destination
    }

    private fun openRegularInput(file: File): InputStream =
        Files.newInputStream(
            file.toPath(),
            StandardOpenOption.READ,
            LinkOption.NOFOLLOW_LINKS,
        )

    private fun addFile(zip: ZipOutputStream, name: String, file: File) {
        RecoveryFileOps.requireRegularFile(file, "Archive source")
        zip.putNextEntry(ZipEntry(name))
        openRegularInput(file).use { input ->
            input.copyTo(zip, COPY_BUFFER_SIZE)
        }
        zip.closeEntry()
    }

    private fun requireWritableDestination(destination: File, label: String) {
        val path = destination.toPath()
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(path)) { "$label must not be a symbolic link" }
            require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                "$label must be a regular file"
            }
        }
    }

    private fun ensureRealDirectory(directory: File, label: String) {
        if (RecoveryFileOps.existsNoFollow(directory)) {
            require(RecoveryFileOps.isDirectoryNoFollow(directory)) { "Cannot use $label" }
        } else {
            check(directory.mkdirs() && RecoveryFileOps.isDirectoryNoFollow(directory)) {
                "Cannot create $label"
            }
        }
    }
}
