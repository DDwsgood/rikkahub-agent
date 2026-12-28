package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.files.WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Failed-restore isolation directories keep diagnostic evidence for one week, then are purged. */
internal const val FAILED_RESTORE_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

/**
 * Staged restores live outside cache and are installed before any database/settings consumers start.
 * The journal and atomic moves allow an interrupted installation to resume on the next launch.
 */
internal class PendingRestore(
    private val root: File,
    private val databaseFile: File,
    private val filesDir: File,
) {
    private val pending get() = File(root, "pending")

    fun hasPending(): Boolean = pending.isDirectory

    fun hasPendingSettings(): Boolean = pending.isDirectory && File(pending, "settings.json").isFile

    fun hasPendingOwnership(): Boolean =
        pending.isDirectory && File(pending, WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY).isFile

    fun createStagingDirectory(): File {
        check(!pending.exists()) { "A backup restore is already pending. Restart the app first." }
        check(root.isDirectory || root.mkdirs()) { "Cannot create backup staging directory" }
        return Files.createTempDirectory(root.toPath(), "preparing-").toFile()
    }

    fun publish(staging: File) {
        check(!pending.exists()) { "A backup restore is already pending. Restart the app first." }
        move(staging, pending)
    }

    /**
     * Removes abandoned staging/completed directories and ages out old `failed-*` isolation
     * directories so sensitive backup payload/originals do not accumulate forever. Recent
     * `failed-*` directories are retained for failure diagnosis, and `pending` (the fail-safe
     * recovery evidence for an interrupted install) is never touched here.
     */
    fun cleanupAbandoned(nowMs: Long = System.currentTimeMillis()) {
        root.listFiles()?.forEach { dir ->
            when {
                dir.name.startsWith("completed-") || dir.name.startsWith("preparing-") ->
                    dir.deleteRecursively()
                dir.name.startsWith("failed-") &&
                    nowMs - dir.lastModified() >= FAILED_RESTORE_RETENTION_MS ->
                    dir.deleteRecursively()
            }
        }
    }

    suspend fun apply(
        beforeCommit: () -> Unit = {},
        restoreSettings: suspend (String) -> Unit,
    ): Boolean = applyWithOwnership(
        beforeCommit = beforeCommit,
        restoreOwnership = {},
        rollbackOwnership = {},
        rollbackSettings = {},
        rollbackOnCommitFailure = false,
        restoreSettings = restoreSettings,
    )

    suspend fun applyWithOwnership(
        beforeCommit: () -> Unit = {},
        restoreOwnership: suspend (String) -> Unit = {},
        rollbackOwnership: suspend () -> Unit = {},
        rollbackSettings: suspend () -> Unit = {},
        rollbackOnCommitFailure: Boolean = true,
        restoreSettings: suspend (String) -> Unit,
    ): Boolean {
        // Completed/failed remnants must never be replayed; stale failed isolation dirs are purged.
        cleanupAbandoned()
        if (!pending.isDirectory) return false

        val journal = File(pending, "journal.json")
        val entries = if (journal.exists()) {
            try {
                Json.decodeFromString<List<RestoreEntry>>(journal.readText())
            } catch (e: Exception) {
                // An existing journal may describe an interrupted installation whose live files
                // have already been replaced. Without a valid journal we cannot resume or roll
                // back safely, so keep pending data intact and block startup (fail-safe).
                throw RestoreRecoveryRequiredException(
                    "Backup restore journal is unreadable; live data may be partially restored",
                    e,
                )
            }
        } else {
            try {
                buildEntries().also { writeDurably(journal, Json.encodeToString(it)) }
            } catch (e: Exception) {
                // No live files have been changed yet, so this restore can be safely rejected.
                try {
                    move(pending, File(root, "failed-${UUID.randomUUID()}"))
                } catch (isolateError: Exception) {
                    e.addSuppressed(isolateError)
                    throw RestoreRecoveryRequiredException(
                        "Backup restore failed before install and could not be isolated",
                        e,
                    )
                }
                throw RestoreFailedException(e)
            }
        }
        var ownershipAttempted = false
        var settingsAttempted = false
        val hasInstalledDatabase = entries.any { it.install && it.path == "database/${databaseFile.name}" }
        // A missing payload source means an earlier process already installed some entries.
        // In-flight snapshots of settings/ownership would describe the new state, so rolling
        // back with them could mix new settings with old files; fail closed for recovery instead.
        val resumedInstall = entries.any { entry ->
            entry.install && !File(pending, "payload/${entry.path}").exists()
        }
        try {
            entries.forEach { entry ->
                val target = targetFile(entry.path)
                val original = File(pending, "originals/${entry.path}")
                val source = File(pending, "payload/${entry.path}")
                if (entry.install && !source.exists()) {
                    // A previous process already moved this source into place.
                    check(target.isFile) { "Interrupted restore is missing ${entry.path}" }
                } else {
                    if (entry.hadOriginal && !original.exists()) move(target, original)
                    if (entry.install) move(source, target)
                }
            }
            // Ownership is applied after files are installed so it can prune entries whose
            // files are missing, and BEFORE settings so an ownership failure leaves settings
            // untouched. Legacy backups without ownership metadata simply skip this step
            // (fail-closed on old files).
            val ownership = File(pending, WEB_FILE_OWNERSHIP_ARCHIVE_ENTRY)
            if (ownership.isFile) {
                ownershipAttempted = true
                restoreOwnership(ownership.readText())
            }
            val settings = File(pending, "settings.json")
            if (settings.isFile) {
                settingsAttempted = true
                restoreSettings(settings.readText())
            }
            // In transactional mode the pre-commit hook (e.g. durable FTS marker) is part of
            // the rollback boundary so a failure restores every subsystem together.
            if (rollbackOnCommitFailure && hasInstalledDatabase) {
                beforeCommit()
            }
        } catch (e: Exception) {
            if (rollbackOnCommitFailure && resumedInstall) {
                throw RestoreRecoveryRequiredException(
                    "Backup restore failed while resuming an interrupted installation; live data may be inconsistent",
                    e,
                )
            }
            val rollbackErrors = mutableListOf<Throwable>()
            withContext(NonCancellable) {
                if (settingsAttempted) {
                    try {
                        rollbackSettings()
                    } catch (t: Throwable) {
                        rollbackErrors += t
                    }
                }
                try {
                    rollback(entries)
                } catch (t: Throwable) {
                    rollbackErrors += t
                }
                if (ownershipAttempted) {
                    try {
                        rollbackOwnership()
                    } catch (t: Throwable) {
                        rollbackErrors += t
                    }
                }
            }
            if (rollbackErrors.isNotEmpty()) {
                rollbackErrors.forEach(e::addSuppressed)
                // Do not start the app with a partially restored database/settings/ownership.
                // Keep the journal for explicit recovery.
                throw RestoreRecoveryRequiredException(
                    "Backup restore failed and rollback did not complete; live data may be inconsistent",
                    e,
                )
            }
            try {
                move(pending, File(root, "failed-${UUID.randomUUID()}"))
            } catch (isolateError: Exception) {
                e.addSuppressed(isolateError)
                throw RestoreRecoveryRequiredException(
                    "Backup restore was rolled back but the failed staging directory could not be isolated",
                    e,
                )
            }
            throw RestoreFailedException(e)
        }

        // Legacy apply() keeps pre-commit failures outside rollback for retry semantics; the
        // transactional applyWithOwnership path already ran the hook inside the try above.
        if (!rollbackOnCommitFailure && hasInstalledDatabase) {
            beforeCommit()
        }
        // Commit by removing the pending name atomically before any live connection can be opened.
        // If this move fails, startup must block: the files are installed but the pending journal
        // remains, so the next launch can retry the same installation deterministically.
        val completed = File(root, "completed-${UUID.randomUUID()}")
        try {
            move(pending, completed)
        } catch (e: Exception) {
            throw RestoreRecoveryRequiredException(
                "Backup restore could not be committed; the next launch will retry recovery",
                e,
            )
        }
        completed.deleteRecursively()
        return true
    }

    private fun buildEntries(): List<RestoreEntry> {
        val payload = File(pending, "payload")
        val paths = payload.walkTopDown().filter { it.isFile }.map {
            it.relativeTo(payload).invariantSeparatorsPath
        }.toList().sorted()
        val entries = paths.map { path ->
            RestoreEntry(path, install = true, hadOriginal = targetFile(path).exists())
        }.toMutableList()
        if (paths.contains("database/${databaseFile.name}")) {
            // The new database is standalone. Keep the old DB's sidecars with the old DB only.
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                val path = "database/${databaseFile.name}$suffix"
                entries.add(0, RestoreEntry(path, install = false, hadOriginal = targetFile(path).exists()))
            }
        }
        return entries
    }

    private fun rollback(entries: List<RestoreEntry>) {
        entries.asReversed().forEach { entry ->
            val target = targetFile(entry.path)
            val original = File(pending, "originals/${entry.path}")
            val source = File(pending, "payload/${entry.path}")
            if (entry.install && !source.exists() && target.exists()) move(target, source)
            if (original.exists()) move(original, target)
        }
    }

    private fun targetFile(path: String): File {
        return when {
            path.startsWith("database/") -> {
                val name = path.removePrefix("database/")
                require(name in listOf(
                    databaseFile.name, databaseFile.name + "-wal",
                    databaseFile.name + "-shm", databaseFile.name + "-journal"
                )) {
                    "Invalid restore database path"
                }
                File(databaseFile.parentFile, name)
            }
            path.startsWith("files/") -> resolveInside(filesDir, path.removePrefix("files/"))
            else -> error("Invalid restore path: $path")
        }
    }

    @Serializable
    private data class RestoreEntry(val path: String, val install: Boolean, val hadOriginal: Boolean)

    companion object {
        fun resolveInside(root: File, relativePath: String): File {
            require(relativePath.isNotBlank() && !relativePath.startsWith('/') &&
                '\\' !in relativePath && relativePath.split('/').none { it == ".." || it == "." }) {
                "Invalid backup file path: $relativePath"
            }
            var component = root
            for (name in relativePath.split('/')) {
                require(name.isNotEmpty()) { "Empty restore path segment" }
                component = File(component, name)
                require(!Files.isSymbolicLink(component.toPath())) { "Linked restore path" }
            }
            val target = component.canonicalFile
            require(target.path.startsWith(root.canonicalPath + File.separator)) {
                "Backup file is outside its target directory"
            }
            return target
        }

        fun writeDurably(file: File, text: String) {
            val temporary = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(temporary).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            move(temporary, file)
        }

        private fun move(source: File, target: File) {
            val parent = requireNotNull(target.parentFile)
            check(parent.isDirectory || parent.mkdirs()) { "Cannot create restore directory" }
            Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }
}

/** Only thrown when original files are intact and the failed import has been isolated. */
internal class RestoreFailedException(cause: Exception) : Exception("Backup restore failed; original files restored", cause)

/**
 * Thrown when live files may already be replaced and the restore could neither roll back nor
 * resume/commit safely (unreadable journal, rollback failure, commit failure, or inability to
 * isolate a rolled-back staging directory). Startup must fail closed and must never open the
 * live Room database or SettingsStore on top of possibly half-restored data.
 */
internal class RestoreRecoveryRequiredException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
