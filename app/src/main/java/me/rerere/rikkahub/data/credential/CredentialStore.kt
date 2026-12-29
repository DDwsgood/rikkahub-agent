package me.rerere.rikkahub.data.credential

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal sealed interface CredentialLoadResult<out T> {
    data object Absent : CredentialLoadResult<Nothing>

    data class Loaded<T>(
        val state: T,
        val recoveredFrom: CredentialRecoverySource? = null,
        val legacyFormat: Boolean = false,
        val quarantinedPath: String? = null,
    ) : CredentialLoadResult<T>

    data class Unreadable(
        val failure: CredentialFailure,
        val cause: Throwable? = null,
        val quarantinedPath: String? = null,
    ) : CredentialLoadResult<Nothing>
}

internal enum class CredentialFailure {
    CORRUPT,
    KEY_UNAVAILABLE,
    IO,
    UNSUPPORTED_FORMAT,
}

internal enum class CredentialRecoverySource {
    BACKUP,
    BACKUP_STAGING,
    BACKUP_OLD,
    LEGACY_TMP,
    STAGING,
    PRIMARY_OLD,
}

internal sealed interface CredentialStatus {
    data object Loading : CredentialStatus
    data object Ready : CredentialStatus
    data object Degraded : CredentialStatus
    data class Unreadable(val failure: CredentialFailure) : CredentialStatus
}

internal interface AccountStateStorage<T> {
    suspend fun load(): CredentialLoadResult<T>
    suspend fun save(state: T)
    suspend fun saveRevocation(state: T) = save(state)
    suspend fun replaceAfterUnreadable(state: T)
}

internal class CredentialKeyUnavailableException(
    message: String = "Credential key is unavailable",
    cause: Throwable? = null,
) : Exception(message, cause)

internal class CredentialCorruptException(
    message: String = "Credential payload is corrupt",
    cause: Throwable? = null,
) : Exception(message, cause)

internal class CredentialUnsupportedFormatException(
    message: String = "Credential format is not supported",
    cause: Throwable? = null,
) : Exception(message, cause)

internal class CredentialWriteException(
    message: String = "Failed to persist credentials",
    cause: Throwable? = null,
) : Exception(message, cause)

internal class CredentialUnreadableException(
    val failure: CredentialFailure,
    provider: String,
) : IllegalStateException(
    "$provider credentials are unreadable (${failure.name.lowercase()}); " +
        "the credential file was preserved. Sign in again to replace it."
)

private sealed interface CandidateRead<out T> {
    data class Success<T>(
        val rawBytes: ByteArray,
        val state: T,
        val legacyFormat: Boolean,
    ) : CandidateRead<T>

    data class Failed(
        val failure: CredentialFailure,
        val cause: Throwable?,
    ) : CandidateRead<Nothing>
}

private data class CandidateFailure(
    val failure: CredentialFailure,
    val cause: Throwable?,
)

private data class RecoveryCandidate(
    val file: File,
    val source: CredentialRecoverySource,
    val priority: Int,
)

internal class EncryptedCredentialStore<T>(
    baseFile: File,
    private val crypto: CredentialCrypto,
    private val encode: (T) -> ByteArray,
    private val decode: (ByteArray) -> T,
    private val validate: (T) -> Unit = {},
    private val fileOps: CredentialFileOps = RealCredentialFileOps(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val tag: String = "EncryptedCredentialStore",
) : AccountStateStorage<T> {
    private val primaryFile = baseFile.absoluteFile
    private val directory = requireNotNull(primaryFile.parentFile) {
        "Credential file has no parent directory: ${primaryFile.name}"
    }
    private val backupFile = File(directory, "${primaryFile.name}.bak")
    private val stagingFile = File(directory, "${primaryFile.name}.new")
    private val backupStagingFile = File(directory, "${primaryFile.name}.bak.new")
    private val legacyTmpFile = File(directory, "${primaryFile.name}.tmp")
    private val recoverFile = File(directory, "${primaryFile.name}.recover")
    private val backupRepairFile = File(directory, "${primaryFile.name}.bak.repair")
    private val storeMutex: Mutex = lockFor(primaryFile)

    override suspend fun load(): CredentialLoadResult<T> = storeMutex.withLock {
        withContext(ioDispatcher) { loadLocked() }
    }

    override suspend fun save(state: T) = persist(state, revocation = false)

    override suspend fun saveRevocation(state: T) = persist(state, revocation = true)

    private suspend fun persist(state: T, revocation: Boolean) {
        var committed = false
        try {
            storeMutex.withLock {
                // Cancellation before the non-cancellable write section begins must abort without
                // touching disk. Once the write starts it runs to completion and is reported as
                // committed so the repository can keep the matching in-memory state.
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable + ioDispatcher) {
                    saveLocked(state, quarantineUnreadablePrimary = true, revocation = revocation)
                    committed = true
                }
            }
        } catch (e: CancellationException) {
            // Once the write has been committed to disk, report completion so the repository can
            // commit the matching in-memory state. Cancellation is observed at the next suspension.
            if (!committed) throw e
        }
    }

    /**
     * Explicit replacement path for a user-initiated sign-in after the previous state was
     * unreadable. The unreadable file is copied to a quarantine file before the atomic write, and
     * the previous valid backup is left untouched if the unreadable primary cannot be backed up.
     */
    override suspend fun replaceAfterUnreadable(state: T) {
        var committed = false
        try {
            storeMutex.withLock {
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable + ioDispatcher) {
                    replaceAfterUnreadableLocked(state)
                    committed = true
                }
            }
        } catch (e: CancellationException) {
            if (!committed) throw e
        }
    }

    private fun replaceAfterUnreadableLocked(state: T) {
        ensureDirectory()
        val primary = primaryFile
        if (fileOps.exists(primary)) {
            val bytes = try {
                fileOps.readBytes(primary)
            } catch (e: Exception) {
                throw CredentialWriteException(
                    "Could not read unreadable credentials before replacing them",
                    e,
                )
            }
            val quarantined = quarantinePrimary(primary, bytes)
                ?: throw CredentialWriteException(
                    "Could not preserve unreadable credentials before replacing them",
                )
            CredentialLog.warn(tag, "Preserved unreadable credentials at $quarantined before writing new state")
        }
        saveLocked(state, quarantineUnreadablePrimary = false)
    }

    private fun loadLocked(): CredentialLoadResult<T> {
        val primary = primaryFile
        if (!hasAnyActiveFiles()) {
            deleteQuietly(recoverFile)
            deleteQuietly(backupRepairFile)
            return CredentialLoadResult.Absent
        }

        var lastFailure: CandidateFailure? = null
        val primaryExists = fileOps.exists(primary)
        if (primaryExists) {
            when (val candidate = readCandidate(primary)) {
                is CandidateRead.Success -> {
                    cleanupAfterPrimaryValid()
                    return CredentialLoadResult.Loaded(
                        state = candidate.state,
                        legacyFormat = candidate.legacyFormat,
                    )
                }

                is CandidateRead.Failed -> {
                    lastFailure = CandidateFailure(candidate.failure, candidate.cause)
                    CredentialLog.warn(
                        tag,
                        "Primary credential file is unreadable: failure=${candidate.failure}",
                        candidate.cause,
                    )
                }
            }
        }

        var quarantinedPath: String? = null
        if (primaryExists) {
            val failure = requireNotNull(lastFailure)
            // Only ciphertext corruption may be automatically recovered. Transient I/O or keystore
            // failures and newer/unsupported formats must leave the primary untouched and must not
            // fall back to an older backup (which could roll back valid state).
            if (failure.failure != CredentialFailure.CORRUPT) {
                return CredentialLoadResult.Unreadable(
                    failure = failure.failure,
                    cause = failure.cause,
                    quarantinedPath = null,
                )
            }
            quarantinedPath = quarantinePrimary(primary)
            if (quarantinedPath == null) {
                CredentialLog.warn(
                    tag,
                    "Unreadable primary could not be quarantined; refusing to restore over it",
                )
                return CredentialLoadResult.Unreadable(
                    failure = CredentialFailure.CORRUPT,
                    cause = failure.cause,
                    quarantinedPath = null,
                )
            }
        }

        for (candidate in recoveryCandidates()) {
            when (val read = readCandidate(candidate.file)) {
                is CandidateRead.Success -> {
                    val restoreError = restorePrimary(read.rawBytes)
                    if (restoreError != null) {
                        return CredentialLoadResult.Unreadable(
                            failure = lastFailure?.failure ?: CredentialFailure.IO,
                            cause = restoreError,
                            quarantinedPath = quarantinedPath,
                        )
                    }
                    cleanupAfterPrimaryValid()
                    val suffix = if (quarantinedPath != null) {
                        ", quarantined at $quarantinedPath"
                    } else {
                        ""
                    }
                    CredentialLog.warn(
                        tag,
                        "Recovered credentials from ${candidate.source}$suffix",
                    )
                    return CredentialLoadResult.Loaded(
                        state = read.state,
                        recoveredFrom = candidate.source,
                        legacyFormat = read.legacyFormat,
                        quarantinedPath = quarantinedPath,
                    )
                }

                is CandidateRead.Failed -> {
                    // Only deterministic ciphertext corruption may be skipped in favor of an
                    // older candidate. Transient I/O/keystore failures and newer/unsupported
                    // formats must stop recovery and leave every artifact untouched; falling back
                    // past them could roll back newer credentials or overwrite a future-version
                    // backup with stale data.
                    if (read.failure != CredentialFailure.CORRUPT) {
                        CredentialLog.warn(
                            tag,
                            "Refusing to recover past ${candidate.source}: failure=${read.failure}",
                            read.cause,
                        )
                        return CredentialLoadResult.Unreadable(
                            failure = read.failure,
                            cause = read.cause,
                            quarantinedPath = quarantinedPath,
                        )
                    }
                    if (lastFailure == null) {
                        lastFailure = CandidateFailure(read.failure, read.cause)
                    }
                }
            }
        }

        val failure = lastFailure ?: CandidateFailure(CredentialFailure.IO, null)
        CredentialLog.warn(
            tag,
            "Credential load failed: failure=${failure.failure}, quarantined=${quarantinedPath != null}",
            failure.cause,
        )
        return CredentialLoadResult.Unreadable(
            failure = failure.failure,
            cause = failure.cause,
            quarantinedPath = quarantinedPath,
        )
    }

    private fun hasAnyActiveFiles(): Boolean {
        if (fileOps.exists(primaryFile) || fileOps.exists(backupFile) ||
            fileOps.exists(stagingFile) || fileOps.exists(backupStagingFile) ||
            fileOps.exists(legacyTmpFile)
        ) {
            return true
        }
        return primaryOldFiles().isNotEmpty() || backupOldFiles().isNotEmpty()
    }

    private fun recoveryCandidates(): List<RecoveryCandidate> {
        val result = ArrayList<RecoveryCandidate>()
        fun add(file: File, source: CredentialRecoverySource, priority: Int) {
            if (fileOps.exists(file)) result += RecoveryCandidate(file, source, priority)
        }
        add(stagingFile, CredentialRecoverySource.STAGING, 0)
        add(backupStagingFile, CredentialRecoverySource.BACKUP_STAGING, 1)
        add(backupFile, CredentialRecoverySource.BACKUP, 2)
        add(legacyTmpFile, CredentialRecoverySource.LEGACY_TMP, 3)
        primaryOldFiles().forEach {
            result += RecoveryCandidate(it, CredentialRecoverySource.PRIMARY_OLD, 4)
        }
        backupOldFiles().forEach {
            result += RecoveryCandidate(it, CredentialRecoverySource.BACKUP_OLD, 5)
        }
        // An interrupted save's `.new` staging file is the newest uncommitted state and must win
        // over the rotated backup, even though the backup may have been written a moment later.
        // All other candidates are ordered by modification time, with deterministic tie-breaking
        // that prefers committed backups over stale legacy temp files.
        return result.sortedWith(
            compareBy<RecoveryCandidate> {
                if (it.source == CredentialRecoverySource.STAGING) 0 else 1
            }
                .thenByDescending { it.file.lastModified() }
                .thenBy { it.priority }
                .thenBy { it.file.name }
        )
    }

    private fun primaryOldFiles(): List<File> {
        val prefix = "${primaryFile.name}.old-"
        return fileOps.listFiles(directory).filter { it.name.startsWith(prefix) }
    }

    private fun backupOldFiles(): List<File> {
        val prefix = "${backupFile.name}.old-"
        return fileOps.listFiles(directory).filter { it.name.startsWith(prefix) }
    }

    private fun quarantineFiles(): List<File> {
        val prefix = "${primaryFile.name}.corrupt-"
        return fileOps.listFiles(directory).filter { it.name.startsWith(prefix) }
    }

    private fun readCandidate(file: File): CandidateRead<T> {
        val bytes = try {
            fileOps.readBytes(file)
        } catch (e: Exception) {
            return CandidateRead.Failed(CredentialFailure.IO, e)
        }
        return try {
            val payload = crypto.decrypt(bytes)
            val state = decode(payload.plaintext)
            validate(state)
            CandidateRead.Success(bytes, state, payload.legacyFormat)
        } catch (e: CredentialKeyUnavailableException) {
            CandidateRead.Failed(CredentialFailure.KEY_UNAVAILABLE, e)
        } catch (e: CredentialUnsupportedFormatException) {
            CandidateRead.Failed(CredentialFailure.UNSUPPORTED_FORMAT, e)
        } catch (e: CredentialCorruptException) {
            CandidateRead.Failed(CredentialFailure.CORRUPT, e)
        } catch (e: Exception) {
            CandidateRead.Failed(CredentialFailure.CORRUPT, e)
        }
    }

    private fun saveLocked(state: T, quarantineUnreadablePrimary: Boolean, revocation: Boolean = false) {
        ensureDirectory()
        val encoded = try {
            encode(state)
        } catch (e: Exception) {
            throw CredentialWriteException("Failed to encode credentials", e)
        }
        val encrypted = try {
            crypto.encrypt(encoded)
        } catch (e: Exception) {
            throw CredentialWriteException("Failed to encrypt credentials", e)
        }

        val staging = stagingFile
        val backupStaging = backupStagingFile
        val primary = primaryFile
        val backup = backupFile
        try {
            // 1) Write the new state to a staging file and fsync it before touching the primary.
            fileOps.writeAndSync(staging, encrypted)
            val roundTrips = try {
                val payload = crypto.decrypt(fileOps.readBytes(staging))
                val decoded = decode(payload.plaintext)
                validate(decoded)
                decoded == state
            } catch (e: Exception) {
                throw CredentialWriteException("Staged credentials failed validation", e)
            }
            if (!roundTrips) throw CredentialWriteException("Staged credentials did not round-trip")

            // A successful revocation must survive loss of the primary. Retire every older
            // recovery candidate before publishing the primary, including interrupted rotations.
            if (revocation) {
                fileOps.writeAndSync(backupStaging, encrypted)
                fileOps.atomicReplace(backupStaging, backup)
                for (candidate in recoveryCandidates()) {
                    if (candidate.file == staging || candidate.file == backup) continue
                    if (!fileOps.delete(candidate.file) && fileOps.exists(candidate.file)) {
                        throw CredentialWriteException("Could not retire stale credential recovery file")
                    }
                }
                fileOps.syncDirectory(directory)
            } else if (fileOps.exists(primary)) {
                val primaryBytes = try {
                    fileOps.readBytes(primary)
                } catch (e: Exception) {
                    throw CredentialWriteException("Could not read current credentials for backup", e)
                }
                val primaryValid = try {
                    val payload = crypto.decrypt(primaryBytes)
                    val decoded = decode(payload.plaintext)
                    validate(decoded)
                    true
                } catch (e: Exception) {
                    false
                }
                if (primaryValid) {
                    fileOps.writeAndSync(backupStaging, primaryBytes)
                    fileOps.atomicReplace(backupStaging, backup)
                    fileOps.syncDirectory(directory)
                } else if (quarantineUnreadablePrimary) {
                    val quarantined = quarantinePrimary(primary, primaryBytes)
                        ?: throw CredentialWriteException(
                            "Could not preserve unreadable credentials before replacing them",
                        )
                    CredentialLog.warn(
                        tag,
                        "Primary credentials were unreadable during save; quarantined at $quarantined",
                    )
                }
            }

            // 3) Atomically replace the primary and make the rename durable.
            fileOps.atomicReplace(staging, primary)
            fileOps.syncDirectory(directory)
            // Post-commit cleanup is best-effort: the new state is already durable, so cleanup
            // failures must never turn a committed save into a reported failure.
            runCatching { cleanupAfterPrimaryValid() }
        } catch (e: CancellationException) {
            cleanupStaging(staging, backupStaging)
            throw e
        } catch (e: CredentialWriteException) {
            cleanupStaging(staging, backupStaging)
            throw e
        } catch (e: Exception) {
            cleanupStaging(staging, backupStaging)
            throw CredentialWriteException("Failed to persist credentials", e)
        }
    }

    private fun cleanupAfterPrimaryValid() {
        normalizeBackup()
        deleteQuietly(stagingFile)
        deleteQuietly(legacyTmpFile)
        deleteQuietly(recoverFile)
        deleteQuietly(backupRepairFile)
        primaryOldFiles().forEach { deleteQuietly(it) }
        pruneQuarantines()
    }

    /**
     * Ensures `.bak` is the best available valid backup before stale backup artifacts are deleted.
     *
     * A transient I/O/keystore failure or an unsupported (newer) format on `.bak` leaves `.bak` and
     * every variant untouched: overwriting them could destroy the only readable copy. Variants that
     * could not be classified deterministically are likewise never deleted. When `.bak` is valid
     * but a newer valid `.bak.new`/`.bak.old-*` exists (for example after a crash mid backup
     * rotation), the newer copy is promoted before stale variants are cleaned up.
     *
     * Promotion moves the chosen candidate file itself into place instead of rewriting its bytes
     * through a temporary repair file. The rename preserves the candidate's modification time, so
     * a newer candidate that failed transiently during an earlier load is still recognized as newer
     * after an older candidate was promoted. Rewriting `.bak` with a fresh timestamp would make the
     * newer candidate look stale and cause it to be deleted on the next load.
     */
    private fun normalizeBackup() {
        val backupRead = if (fileOps.exists(backupFile)) readCandidate(backupFile) else null
        if (backupRead is CandidateRead.Failed && backupRead.failure != CredentialFailure.CORRUPT) {
            CredentialLog.warn(
                tag,
                "Leaving backup credential files untouched after backup read failed: " +
                    "failure=${backupRead.failure}",
                backupRead.cause,
            )
            return
        }

        val variants = buildList {
            if (fileOps.exists(backupStagingFile)) {
                add(RecoveryCandidate(backupStagingFile, CredentialRecoverySource.BACKUP_STAGING, 0))
            }
            backupOldFiles().forEach {
                add(RecoveryCandidate(it, CredentialRecoverySource.BACKUP_OLD, 1))
            }
        }.sortedWith(
            compareByDescending<RecoveryCandidate> { it.file.lastModified() }
                .thenBy { it.priority }
                .thenBy { it.file.name }
        )

        var hadIndeterminateFailure = false
        val validVariants = ArrayList<Pair<RecoveryCandidate, CandidateRead.Success<T>>>()
        for (candidate in variants) {
            when (val read = readCandidate(candidate.file)) {
                is CandidateRead.Success -> validVariants += candidate to read
                is CandidateRead.Failed -> {
                    if (read.failure != CredentialFailure.CORRUPT) {
                        hadIndeterminateFailure = true
                        CredentialLog.warn(
                            tag,
                            "Keeping backup variant ${candidate.file.name} after read failed: " +
                                "failure=${read.failure}",
                            read.cause,
                        )
                    }
                }
            }
        }

        val currentBackup = backupRead as? CandidateRead.Success<T>
        val replacement = if (currentBackup == null) {
            // `.bak` is missing or deterministically corrupt: promote the newest valid variant.
            validVariants.firstOrNull()
        } else {
            // `.bak` is valid: consider only the newest valid variant so an older variant can never
            // be promoted past a newer copy, and require it to be at least as new as `.bak`.
            val newest = validVariants.firstOrNull()
            val backupMtime = backupFile.lastModified()
            newest?.takeIf { (candidate, _) ->
                if (candidate.source == CredentialRecoverySource.BACKUP_STAGING) {
                    candidate.file.lastModified() >= backupMtime
                } else {
                    candidate.file.lastModified() > backupMtime
                }
            }
        }

        if (replacement != null) {
            val (candidate, _) = replacement
            val repaired = try {
                // Move the candidate itself so `.bak` keeps the candidate's source mtime.
                fileOps.atomicReplace(candidate.file, backupFile)
                fileOps.syncDirectory(directory)
                true
            } catch (e: Exception) {
                runCatching { fileOps.delete(backupRepairFile) }
                CredentialLog.warn(
                    tag,
                    "Could not repair backup credential file from ${candidate.file.name}",
                    e,
                )
                false
            }
            if (!repaired) {
                // Never delete variants when promoting the best candidate failed; the variant may
                // be the only complete copy left.
                return
            }
            CredentialLog.warn(tag, "Repaired backup credential file from ${candidate.file.name}")
        }

        if (!hadIndeterminateFailure) {
            deleteBackupVariants()
        }
    }

    private fun deleteBackupVariants() {
        deleteQuietly(backupStagingFile)
        backupOldFiles().forEach { deleteQuietly(it) }
    }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw CredentialWriteException("Could not create credential directory")
        }
    }

    private fun cleanupStaging(staging: File, backupStaging: File) {
        runCatching { fileOps.delete(staging) }
        runCatching { fileOps.delete(backupStaging) }
    }

    private fun deleteQuietly(file: File) {
        runCatching { fileOps.delete(file) }
    }

    private fun quarantinePrimary(source: File, knownBytes: ByteArray? = null): String? {
        val bytes = try {
            knownBytes ?: fileOps.readBytes(source)
        } catch (e: Exception) {
            CredentialLog.warn(tag, "Could not read unreadable credential file for quarantine", e)
            return null
        }
        // Reuse an identical quarantine copy so repeated loads of the same unreadable file do not
        // accumulate duplicate copies.
        val existing = quarantineFiles().firstOrNull { file ->
            runCatching {
                fileOps.readBytes(file).contentEquals(bytes)
            }.getOrDefault(false)
        }
        if (existing != null) {
            pruneQuarantines(protected = existing)
            return existing.path
        }
        val dest = File(
            directory,
            "${primaryFile.name}.corrupt-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}",
        )
        return try {
            fileOps.writeAndSync(dest, bytes)
            fileOps.syncDirectory(directory)
            pruneQuarantines(protected = dest)
            dest.path
        } catch (e: Exception) {
            runCatching { fileOps.delete(dest) }
            CredentialLog.warn(tag, "Failed to quarantine unreadable credential file", e)
            null
        }
    }

    private fun pruneQuarantines(protected: File? = null) {
        val files = quarantineFiles().sortedWith(
            compareByDescending<File> { it.lastModified() }.thenByDescending { it.name }
        )
        if (files.size <= MAX_QUARANTINE_FILES) return
        val keep = LinkedHashSet<String>()
        protected?.let { keep += it.absolutePath }
        for (file in files) {
            if (keep.size >= MAX_QUARANTINE_FILES) break
            keep += file.absolutePath
        }
        for (file in files) {
            if (file.absolutePath !in keep) deleteQuietly(file)
        }
    }

    private fun restorePrimary(bytes: ByteArray): Throwable? {
        val recover = recoverFile
        return try {
            fileOps.writeAndSync(recover, bytes)
            fileOps.atomicReplace(recover, primaryFile)
            fileOps.syncDirectory(directory)
            null
        } catch (e: Exception) {
            runCatching { fileOps.delete(recover) }
            CredentialLog.warn(tag, "Could not restore credential primary file", e)
            e
        }
    }

    private companion object {
        const val MAX_QUARANTINE_FILES = 3
        val storeLocks = ConcurrentHashMap<String, Mutex>()

        fun lockFor(file: File): Mutex {
            val key = file.absoluteFile.normalize().path
            return storeLocks.getOrPut(key) { Mutex() }
        }
    }
}
