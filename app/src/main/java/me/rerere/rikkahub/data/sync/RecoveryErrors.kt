package me.rerere.rikkahub.data.sync

import android.util.Log
import kotlinx.serialization.SerializationException
import java.io.IOException

/** Stable, non-sensitive error code carried by recovery/validation failures. */
internal class RecoveryCodeException(val code: String) : Exception(code)

internal enum class SafeModeCopyFailure {
    TOO_LARGE,
    INSUFFICIENT_SPACE,
}

/** Failure while copying a user-selected import into private cache storage. */
internal class SafeModeCopyException(
    val failure: SafeModeCopyFailure,
    val limitBytes: Long? = null,
) : IllegalStateException(
    when (failure) {
        SafeModeCopyFailure.TOO_LARGE -> "Selected file exceeds the import size limit"
        SafeModeCopyFailure.INSUFFICIENT_SPACE -> "Not enough free space for the import"
    },
)

/**
 * Whitelist-only error classification for restore/safe-mode failures. Raw exception messages
 * can contain secrets (for example kotlinx.serialization's `JSON input: ...` snippet or
 * settings JSON values), so logs and UI only ever receive a stable code and exception class
 * name.
 */
internal object RecoveryErrors {
    fun codeOf(t: Throwable): String {
        val chain = buildList {
            var current: Throwable? = t
            var depth = 0
            while (current != null && depth < 8) {
                add(current)
                val next = current.cause
                if (next === current) break
                current = next
                depth++
            }
        }
        // Specific codes win over generic wrappers (e.g. a code wrapped in IllegalArgumentException).
        for (current in chain) {
            when (current) {
                is RecoveryCodeException -> return current.code
                is SafeModeCopyException -> return when (current.failure) {
                    SafeModeCopyFailure.TOO_LARGE -> "import_file_too_large"
                    SafeModeCopyFailure.INSUFFICIENT_SPACE -> "import_insufficient_space"
                }
                is BackupDatabaseUnavailableException -> return "database_unavailable"
                is SerializationException -> return "invalid_backup_data"
            }
        }
        for (current in chain) {
            when (current) {
                is SecurityException -> return "permission_denied"
                is IOException -> return "io_error"
                is IllegalArgumentException -> return "invalid_input"
            }
        }
        return "unexpected_error"
    }

    /** Pure log line safe to emit; never includes messages, causes or stack traces. */
    fun logSummary(stage: String, t: Throwable): String =
        "stage=$stage code=${codeOf(t)} type=${t::class.java.simpleName.ifBlank { "Throwable" }}"

    fun logFailure(tag: String, stage: String, t: Throwable) {
        runCatching { Log.e(tag, logSummary(stage, t)) }
    }

    /** UI/status reason: a whitelisted code or generic category, never a raw exception message. */
    fun publicReason(t: Throwable): String = codeOf(t)
}
