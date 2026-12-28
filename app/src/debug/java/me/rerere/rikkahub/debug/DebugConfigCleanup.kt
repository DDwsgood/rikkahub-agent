package me.rerere.rikkahub.debug

import java.io.File

/**
 * Pure source-file cleanup/report decision helper for [DebugConfigImporter].
 *
 * Kept free of Android/Koin dependencies so JVM tests can exercise failure cleanup semantics
 * (empty/oversized/invalid config, deleteSource=false, delete failure) without a device.
 */
internal class DebugSourceCleanup(
    val deleteSource: Boolean,
    private val attempts: Int = 2,
    private val deleteFile: (File) -> Boolean = { it.delete() },
) {
    var sourceFile: File? = null
        private set
    var hadSource: Boolean = false
        private set
    var sourceDeleted: Boolean = false
        private set
    var deleteAttempted: Boolean = false
        private set

    /** Call as soon as the path is canonical and allowed (before size/read/JSON/persistence). */
    fun track(file: File) {
        sourceFile = file
        hadSource = true
    }

    fun deleteWithRetry(target: File): Boolean {
        repeat(attempts.coerceAtLeast(1)) {
            val deleted = runCatching { deleteFile(target) }.getOrDefault(false)
            if (deleted || !target.exists()) return true
        }
        return !target.exists()
    }

    fun finalize(): Boolean {
        if (!deleteSource) return false
        if (deleteAttempted) return sourceDeleted
        deleteAttempted = true
        val target = sourceFile ?: return false
        val deleted = deleteWithRetry(target)
        sourceDeleted = deleted
        if (deleted) sourceFile = null
        return deleted
    }

    /** Last-resort cleanup for cancellation/exception paths before returning a report. */
    fun finalizePending() {
        if (!deleteSource || deleteAttempted) return
        val target = sourceFile ?: return
        deleteAttempted = true
        val deleted = deleteWithRetry(target)
        if (deleted || !target.exists()) {
            sourceDeleted = true
            sourceFile = null
        }
    }

    fun sourceRetained(): Boolean =
        if (!deleteSource) true else sourceFile?.exists() == true

    fun sourceWarnings(): List<String> =
        if (deleteSource && hadSource && deleteAttempted && !sourceDeleted) {
            listOf("source_delete_failed")
        } else {
            emptyList()
        }
}
