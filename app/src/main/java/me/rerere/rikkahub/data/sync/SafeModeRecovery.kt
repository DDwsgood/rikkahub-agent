package me.rerere.rikkahub.data.sync

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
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
    private const val SQLITE_HEADER = "SQLite format 3\u0000"
    private val SQLITE_HEADER_BYTES = SQLITE_HEADER.toByteArray(Charsets.US_ASCII)

    data class RawDatabaseFiles(
        val main: File,
        val wal: File?,
        val shm: File?,
        val journal: File?,
    )

    /** Raw DataStore file for settings; works even when the file is oversized or corrupt. */
    fun rawSettingsFile(context: Context): File = SettingsStore.preferencesFile(context)

    fun isZipFile(file: File): Boolean {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(4)
                if (input.read(header) != 4) return@use false
                header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    (
                        (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                            (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()) ||
                            (header[2] == 0x07.toByte() && header[3] == 0x08.toByte())
                        )
            }
        }.getOrDefault(false)
    }

    fun isSqliteDatabaseFile(file: File): Boolean {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(SQLITE_HEADER_BYTES.size)
                input.read(header) == header.size && header.contentEquals(SQLITE_HEADER_BYTES)
            }
        }.getOrDefault(false)
    }

    /**
     * Collects the main database file and every existing SQLite sidecar. Rejects missing files
     * and symbolic links so an export cannot follow an unexpected path out of app storage.
     */
    fun collectRawDatabaseFiles(databaseFile: File): RawDatabaseFiles {
        requireRegularFile(databaseFile, "Database file")
        fun sidecar(suffix: String): File? {
            val file = File(databaseFile.path + suffix)
            if (!file.exists()) return null
            requireRegularFile(file, "Database sidecar $suffix")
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
     * Exports a database archive. Tries a consistent read-only SQLite snapshot first (which
     * folds committed WAL rows into a standalone `rikka_hub.db`); if the database is too damaged
     * for SQLite to open or vacuum, falls back to copying the raw database plus WAL/SHM/journal
     * bytes so the user still gets the original data off-device for external recovery.
     */
    fun createDatabaseArchive(context: Context, databaseFile: File, destination: File) {
        requireRegularFile(databaseFile, "Database file")
        destination.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs()) { "Cannot create export directory" }
        }
        val tempDir = destination.parentFile ?: context.cacheDir
        val originalFiles = collectRawDatabaseFiles(databaseFile)
        // A file without a SQLite header cannot be opened by SQLite at all; copy it and its
        // sidecars directly without risking SQLite deleting stale sidecars on a failed open.
        if (!isSqliteDatabaseFile(databaseFile)) {
            try {
                FileOutputStream(destination).use { output ->
                    writeRawDatabaseArchive(originalFiles, output)
                }
            } catch (e: Exception) {
                destination.delete()
                throw e
            }
            return
        }

        // Opening a corrupt database read-only may make SQLite remove its -wal/-shm sidecars
        // while closing the failed pager. Preserve those originals first so the raw fallback
        // still exports the exact bytes that were on disk before the snapshot attempt.
        val sidecarBackupDir = Files.createTempDirectory(tempDir.toPath(), "raw-sidecars-").toFile()
        var snapshotFailure: Exception? = null
        try {
            val preservedSidecars = mutableMapOf<String, File>()
            listOfNotNull(originalFiles.wal, originalFiles.shm, originalFiles.journal).forEach { sidecar ->
                val copy = File(sidecarBackupDir, sidecar.name)
                sidecar.inputStream().use { input ->
                    FileOutputStream(copy).use { output -> input.copyTo(output, COPY_BUFFER_SIZE) }
                }
                preservedSidecars[sidecar.name] = copy
            }
            val snapshot = try {
                val temp = Files.createTempFile(tempDir.toPath(), "db-snapshot-", ".db").toFile()
                try {
                    DatabaseBackup.createFileSnapshot(context, databaseFile, temp)
                    temp
                } catch (e: Exception) {
                    temp.delete()
                    throw e
                }
            } catch (e: Exception) {
                snapshotFailure = e
                runCatching { Log.w(TAG, "Database snapshot failed; exporting raw database files", e) }
                // A failed SQLite open may have removed or truncated the original sidecars.
                // Put the preserved bytes back so exporting never destroys user data.
                for ((name, copy) in preservedSidecars) {
                    val original = File(databaseFile.parentFile, name)
                    if (original.exists() && !original.isFile) continue
                    try {
                        copy.inputStream().use { input ->
                            FileOutputStream(original).use { output ->
                                input.copyTo(output, COPY_BUFFER_SIZE)
                            }
                        }
                    } catch (restoreError: Exception) {
                        e.addSuppressed(restoreError)
                        runCatching { Log.w(TAG, "Failed to restore preserved database sidecar", restoreError) }
                    }
                }
                null
            }
            if (snapshot != null) {
                try {
                    FileOutputStream(destination).use { output ->
                        ZipOutputStream(output).use { zip ->
                            addFile(zip, DatabaseBackup.ARCHIVE_DATABASE, snapshot)
                        }
                    }
                } catch (e: Exception) {
                    destination.delete()
                    throw e
                } finally {
                    snapshot.delete()
                }
                return
            }
            try {
                val rawFiles = RawDatabaseFiles(
                    main = originalFiles.main,
                    wal = originalFiles.wal?.let { preservedSidecars[it.name] },
                    shm = originalFiles.shm?.let { preservedSidecars[it.name] },
                    journal = originalFiles.journal?.let { preservedSidecars[it.name] },
                )
                FileOutputStream(destination).use { output ->
                    writeRawDatabaseArchive(rawFiles, output)
                }
            } catch (e: Exception) {
                snapshotFailure?.let(e::addSuppressed)
                destination.delete()
                throw e
            }
        } finally {
            sidecarBackupDir.deleteRecursively()
        }
    }

    fun createDatabaseArchive(context: Context, destination: File) {
        createDatabaseArchive(
            context = context,
            databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME),
            destination = destination,
        )
    }

    fun copyRawSettingsFile(source: File, output: OutputStream) {
        requireRegularFile(source, "Settings file")
        FileInputStream(source).use { input ->
            input.copyTo(output, COPY_BUFFER_SIZE)
        }
    }

    fun copyFileToUri(context: Context, source: File, uri: Uri) {
        requireRegularFile(source, "Export file")
        val output = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Cannot open the selected file")
        output.use { out ->
            FileInputStream(source).use { input ->
                input.copyTo(out, COPY_BUFFER_SIZE)
            }
        }
    }

    suspend fun exportRawSettingsToUri(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val source = rawSettingsFile(context)
        requireRegularFile(source, "Settings file")
        copyFileToUri(context, source, uri)
    }

    suspend fun exportDatabaseToUri(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val temp = File.createTempFile("safe_mode_db_", ".zip", context.cacheDir)
        try {
            createDatabaseArchive(context, temp)
            copyFileToUri(context, temp, uri)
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
        require(file.isFile && file.length() > 0) { "Selected file is missing or empty" }
        require(!Files.isSymbolicLink(file.toPath())) {
            "Selected file must not be a symbolic link"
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

    private fun addFile(zip: ZipOutputStream, name: String, file: File) {
        zip.putNextEntry(ZipEntry(name))
        FileInputStream(file).use { input ->
            input.copyTo(zip, COPY_BUFFER_SIZE)
        }
        zip.closeEntry()
    }

    private fun requireRegularFile(file: File, label: String) {
        require(file.isFile) { "$label not found" }
        require(!Files.isSymbolicLink(file.toPath())) { "$label must not be a symbolic link" }
    }
}
