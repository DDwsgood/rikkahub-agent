package me.rerere.rikkahub.data.credential

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
    LEGACY_TMP,
    STAGING,
}

internal sealed interface CredentialStatus {
    data object Loading : CredentialStatus
    data object Ready : CredentialStatus
    data class Unreadable(val failure: CredentialFailure) : CredentialStatus
}

internal interface AccountStateStorage<T> {
    suspend fun load(): CredentialLoadResult<T>
    suspend fun save(state: T)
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
    private val storeMutex: Mutex = lockFor(primaryFile)

    override suspend fun load(): CredentialLoadResult<T> = storeMutex.withLock {
        withContext(ioDispatcher) { loadLocked() }
    }

    override suspend fun save(state: T) = storeMutex.withLock {
        withContext(ioDispatcher) { saveLocked(state, quarantineUnreadablePrimary = true) }
    }

    /**
     * Explicit replacement path for a user-initiated sign-in after the previous state was
     * unreadable. The unreadable file is copied to a quarantine file before the atomic write, and
     * the previous valid backup is left untouched if the unreadable primary cannot be backed up.
     */
    override suspend fun replaceAfterUnreadable(state: T) = storeMutex.withLock {
        withContext(ioDispatcher) {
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
    }

    private fun loadLocked(): CredentialLoadResult<T> {
        val primary = primaryFile
        val backup = backupFile
        val legacyTmp = legacyTmpFile
        val staging = stagingFile
        if (!fileOps.exists(primary) && !fileOps.exists(backup) &&
            !fileOps.exists(legacyTmp) && !fileOps.exists(staging)
        ) {
            return CredentialLoadResult.Absent
        }

        var lastFailure: CandidateFailure? = null
        val primaryExists = fileOps.exists(primary)
        if (primaryExists) {
            when (val candidate = readCandidate(primary)) {
                is CandidateRead.Success -> return CredentialLoadResult.Loaded(
                    state = candidate.state,
                    legacyFormat = candidate.legacyFormat,
                )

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

        // Preserve a corrupt/unreadable primary before any restoration overwrites its path.
        // A missing key is not corruption of the ciphertext, so that path does not write anything
        // on load; explicit sign-in quarantines it through replaceAfterUnreadable instead.
        val quarantinedPath = if (
            primaryExists && lastFailure?.failure != CredentialFailure.KEY_UNAVAILABLE
        ) {
            quarantinePrimary(primary)
        } else {
            null
        }

        var recovered: CredentialLoadResult.Loaded<T>? = null
        fun tryCandidate(candidateFile: File, source: CredentialRecoverySource) {
            if (recovered != null || !fileOps.exists(candidateFile)) return
            when (val candidate = readCandidate(candidateFile)) {
                is CandidateRead.Success -> {
                    val canRestore = !primaryExists || quarantinedPath != null
                    val restored = if (canRestore) {
                        restorePrimary(candidate.rawBytes)
                    } else {
                        CredentialLog.warn(
                            tag,
                            "Skipping primary restore from $source because the unreadable primary could not be quarantined",
                        )
                        false
                    }
                    val suffix = buildString {
                        if (quarantinedPath != null) append(", quarantined at $quarantinedPath")
                        if (!restored) append(", primary left untouched")
                    }
                    CredentialLog.warn(tag, "Recovered credentials from $source$suffix")
                    recovered = CredentialLoadResult.Loaded(
                        state = candidate.state,
                        recoveredFrom = source,
                        legacyFormat = candidate.legacyFormat,
                        quarantinedPath = quarantinedPath,
                    )
                }

                is CandidateRead.Failed -> {
                    if (lastFailure == null) {
                        lastFailure = CandidateFailure(candidate.failure, candidate.cause)
                    }
                }
            }
        }

        tryCandidate(backup, CredentialRecoverySource.BACKUP)
        // Old versions wrote a fixed `.tmp`; new versions only use `.new` for staging.
        tryCandidate(legacyTmp, CredentialRecoverySource.LEGACY_TMP)
        tryCandidate(staging, CredentialRecoverySource.STAGING)
        recovered?.let { return it }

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

    private fun saveLocked(state: T, quarantineUnreadablePrimary: Boolean) {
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

            // 2) Preserve the previous committed primary as `.bak` before replacing it.
            if (fileOps.exists(primary)) {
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
                    if (quarantined != null) {
                        CredentialLog.warn(
                            tag,
                            "Primary credentials were unreadable during save; quarantined at $quarantined",
                        )
                    }
                }
            }

            // 3) Atomically replace the primary and make the rename durable.
            fileOps.atomicReplace(staging, primary)
            fileOps.syncDirectory(directory)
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

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw CredentialWriteException("Could not create credential directory")
        }
    }

    private fun cleanupStaging(staging: File, backupStaging: File) {
        runCatching { fileOps.delete(staging) }
        runCatching { fileOps.delete(backupStaging) }
    }

    private fun quarantinePrimary(source: File, knownBytes: ByteArray? = null): String? {
        val bytes = try {
            knownBytes ?: fileOps.readBytes(source)
        } catch (e: Exception) {
            CredentialLog.warn(tag, "Could not read unreadable credential file for quarantine", e)
            return null
        }
        val dest = File(
            directory,
            "${primaryFile.name}.corrupt-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}",
        )
        return try {
            fileOps.writeAndSync(dest, bytes)
            fileOps.syncDirectory(directory)
            dest.path
        } catch (e: Exception) {
            runCatching { fileOps.delete(dest) }
            CredentialLog.warn(tag, "Failed to quarantine unreadable credential file", e)
            null
        }
    }

    private fun restorePrimary(bytes: ByteArray): Boolean {
        val recover = recoverFile
        return try {
            fileOps.writeAndSync(recover, bytes)
            fileOps.atomicReplace(recover, primaryFile)
            fileOps.syncDirectory(directory)
            true
        } catch (e: Exception) {
            runCatching { fileOps.delete(recover) }
            CredentialLog.warn(tag, "Could not restore credential primary file", e)
            false
        }
    }

    private companion object {
        val storeLocks = ConcurrentHashMap<String, Mutex>()

        fun lockFor(file: File): Mutex {
            val key = file.absoluteFile.normalize().path
            return storeLocks.getOrPut(key) { Mutex() }
        }
    }
}
