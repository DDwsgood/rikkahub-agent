package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import kotlinx.serialization.SerializationException
import me.rerere.rikkahub.R
import java.io.IOException

/** Stable, non-sensitive error code carried by recovery/validation failures. */
internal class RecoveryCodeException(
    val code: String,
    message: String = code,
) : IllegalArgumentException(message)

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
    /** Injectable string-only log sink so tests can verify log output without an Android runtime. */
    internal interface LogSink {
        fun error(tag: String, message: String)
        fun warn(tag: String, message: String)
    }

    private val defaultLogSink = object : LogSink {
        override fun error(tag: String, message: String) {
            runCatching { Log.e(tag, message) }
        }

        override fun warn(tag: String, message: String) {
            runCatching { Log.w(tag, message) }
        }
    }

    @Volatile
    internal var logSink: LogSink = defaultLogSink

    internal fun resetLogSinkForTest() {
        logSink = defaultLogSink
    }

    private fun throwableChain(t: Throwable): List<Throwable> = buildList {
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

    private fun typeName(t: Throwable): String =
        t::class.java.simpleName.ifBlank { "Throwable" }

    fun codeOf(t: Throwable): String {
        val chain = throwableChain(t)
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

    /**
     * Pure log line safe to emit; never includes exception messages or stack traces. Only the
     * outer type and sanitized cause-chain type names are included for diagnostics.
     */
    fun logSummary(stage: String, t: Throwable): String {
        val chain = throwableChain(t)
        val outerType = chain.firstOrNull()?.let(::typeName) ?: "Throwable"
        val causes = chain.drop(1).map(::typeName)
        val causeSuffix = if (causes.isEmpty()) "" else " causes=${causes.joinToString(">")}"
        return "stage=$stage code=${codeOf(t)} type=$outerType$causeSuffix"
    }

    fun logFailure(tag: String, stage: String, t: Throwable) {
        runCatching { logSink.error(tag, logSummary(stage, t)) }
    }

    fun logWarning(tag: String, stage: String, t: Throwable) {
        runCatching { logSink.warn(tag, logSummary(stage, t)) }
    }

    /** UI/status reason: a whitelisted code or generic category, never a raw exception message. */
    fun publicReason(t: Throwable): String = codeOf(t)

    fun localizedReason(context: Context, t: Throwable): String =
        localizedReason(context, publicReason(t))

    /** Localizes known whitelist codes; unknown codes fall back to the code itself. */
    fun localizedReason(context: Context, code: String): String = when (code) {
        "invalid_settings_json" -> context.getString(R.string.recovery_error_invalid_settings_json)
        "invalid_backup_data" -> context.getString(R.string.recovery_error_invalid_backup_data)
        "invalid_input" -> context.getString(R.string.recovery_error_invalid_input)
        "io_error" -> context.getString(R.string.recovery_error_io_error)
        "permission_denied" -> context.getString(R.string.recovery_error_permission_denied)
        "unexpected_error" -> context.getString(R.string.recovery_error_unexpected_error)
        "backup_too_large" -> context.getString(R.string.recovery_error_backup_too_large)
        "database_unavailable" -> context.getString(R.string.recovery_error_database_unavailable)
        "backup_contains_journal" -> context.getString(R.string.recovery_error_backup_contains_journal)
        "import_open_failed" -> context.getString(R.string.safe_mode_import_open_failed)
        "import_file_too_large" -> context.getString(R.string.safe_mode_import_too_large)
        "import_insufficient_space" -> context.getString(R.string.safe_mode_import_no_space)
        else -> code
    }
}
