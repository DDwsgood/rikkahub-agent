package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

// ============================================================
//  Batch file operations (Phase enhancement item 5.5)
//
//  batch_copy / batch_move / batch_delete operate over either an explicit list of paths
//  or a glob pattern resolved under a root. Every resolved path still goes through
//  PathSafetyGuard — no batch op may bypass the safety check. Each tool returns a
//  structured {success, failed: [{path, error}]} summary; one bad path never aborts the
//  whole batch. file:// paths only (no content:// — the single-path tools cover that).
// ============================================================

private const val BATCH_PATH_CAP = 500

/**
 * Resolve the set of source paths for a batch op. Either [paths] (explicit list, expanded
 * via AgentWorkspace) or [root] + [pattern] (glob matched against the filename of each
 * direct child of root). Returns the resolved list or an error envelope string.
 */
private fun resolveBatchSources(obj: JsonObject): Result<List<String>> {
    val explicit = obj["paths"]?.jsonArray
        ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }
    if (!explicit.isNullOrEmpty()) {
        if (explicit.size > BATCH_PATH_CAP) {
            return Result.failure(
                IllegalArgumentException("too many paths (${explicit.size}); cap is $BATCH_PATH_CAP")
            )
        }
        return Result.success(explicit.map(AgentWorkspace::expand))
    }
    val root = obj["root"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?.let(AgentWorkspace::expand)
    val pattern = obj["pattern"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    if (root == null || pattern == null) {
        return Result.failure(
            IllegalArgumentException("provide either paths (list) or root + pattern (glob)")
        )
    }
    PathSafetyGuard.check(root)?.let { v ->
        return Result.failure(IllegalArgumentException(v.detail))
    }
    allFilesAccessGuard(root)?.let { envelope ->
        val detail = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(envelope)
                .jsonObject["detail"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: "permission_denied"
        return Result.failure(IllegalArgumentException(detail))
    }
    val rootDir = File(root)
    if (!rootDir.isDirectory) {
        return Result.failure(IllegalArgumentException("root is not a directory: $root"))
    }
    val regex = globToRegex(pattern)
    val matched = try {
        rootDir.listFiles()?.filter { regex.matches(it.name) }?.map { it.absolutePath } ?: emptyList()
    } catch (_: SecurityException) {
        return Result.failure(IllegalArgumentException("permission denied listing root: $root"))
    }
    if (matched.size > BATCH_PATH_CAP) {
        return Result.failure(
            IllegalArgumentException("pattern matched ${matched.size} files; cap is $BATCH_PATH_CAP")
        )
    }
    return Result.success(matched)
}

private fun batchSourcesSchema() = buildJsonObject {
    put("paths", buildJsonObject {
        put("type", "array")
        put("items", buildJsonObject { put("type", "string") })
        put("description", "Explicit list of file:// paths. Mutually exclusive with root+pattern.")
    })
    put("root", buildJsonObject {
        put("type", "string")
        put("description", "Directory to glob under (used with pattern)")
    })
    put("pattern", buildJsonObject {
        put("type", "string")
        put("description", "Glob matched against the filename of each direct child of root, e.g. *.log")
    })
}

private fun batchErr(detail: String) =
    fmTextPart(fmErrEnvelope("bad_request", detail))

internal fun deleteTreeNoFollow(file: File): Boolean {
    val path = file.toPath()
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
    if (Files.isSymbolicLink(path)) {
        runCatching { Files.deleteIfExists(path) }
        return !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    }
    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        return runCatching { Files.deleteIfExists(path); !Files.exists(path, LinkOption.NOFOLLOW_LINKS) }
            .getOrDefault(false)
    }
    val children = file.listFiles() ?: return false
    var ok = true
    for (child in children) {
        if (!deleteTreeNoFollow(child)) ok = false
    }
    val removed = runCatching { Files.deleteIfExists(path) }.isSuccess &&
        !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    return ok && removed
}

/** Copy [src] to [dst] without following symbolic links; returns false on any failure. */
internal fun copyTreeNoFollow(src: File, dst: File): Boolean {
    val srcPath = src.toPath()
    if (Files.isSymbolicLink(srcPath)) return false
    if (Files.isDirectory(srcPath, LinkOption.NOFOLLOW_LINKS)) {
        if (Files.exists(dst.toPath(), LinkOption.NOFOLLOW_LINKS) && !dst.mkdirs()) {
            if (!Files.isDirectory(dst.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        } else if (!dst.exists() && !dst.mkdirs()) {
            return false
        }
        val children = src.listFiles() ?: return false
        for (child in children) {
            if (!copyTreeNoFollow(child, File(dst, child.name))) return false
        }
        return true
    }
    return try {
        src.copyTo(dst, overwrite = false)
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

internal fun targetInsideSource(src: File, target: File): Boolean {
    val srcCanon = runCatching { src.canonicalPath }.getOrNull() ?: return false
    val targetCanon = runCatching { target.canonicalPath }.getOrNull() ?: return false
    return targetCanon == srcCanon || targetCanon.startsWith(srcCanon + File.separator)
}

/** Copies [src] into [target] atomically-ish with backup/restore; returns an error reason or null. */
internal fun placeCopiedEntry(src: File, target: File, overwrite: Boolean): String? {
    val targetPath = target.toPath()
    val targetExists = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
    if (targetExists && !overwrite) return "destination_exists"
    if (targetExists && Files.isSymbolicLink(targetPath)) return "destination_symlink"
    if (targetInsideSource(src, target)) return "target_inside_source"
    val parent = target.parentFile ?: return "io_error"
    if (!parent.mkdirs() && !parent.isDirectory) return "io_error"

    val token = System.nanoTime()
    val tmp = File(parent, ".${target.name}.rkcopy-${token}")
    val backup = if (targetExists) File(parent, ".${target.name}.rkcopy-old-${token}") else null
    try {
        if (!copyTreeNoFollow(src, tmp)) {
            deleteTreeNoFollow(tmp)
            return "io_error"
        }
        if (backup != null && !target.renameTo(backup)) {
            deleteTreeNoFollow(tmp)
            return "io_error"
        }
        if (!tmp.renameTo(target)) {
            deleteTreeNoFollow(tmp)
            if (backup != null) backup.renameTo(target)
            return "io_error"
        }
        if (backup != null) deleteTreeNoFollow(backup)
        return null
    } catch (e: SecurityException) {
        deleteTreeNoFollow(tmp)
        if (backup != null && !Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) backup.renameTo(target)
        throw e
    } catch (e: IOException) {
        deleteTreeNoFollow(tmp)
        if (backup != null && !Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) backup.renameTo(target)
        return e.message ?: "io_error"
    }
}

/** Moves [src] onto [target] with backup/restore; returns an error reason or null. */
internal fun placeMovedEntry(
    src: File,
    target: File,
    overwrite: Boolean,
    renameSourceToTarget: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    deleteSourceTree: (File) -> Boolean = ::deleteTreeNoFollow,
): String? {
    val targetPath = target.toPath()
    val srcPath = src.toPath()
    if (Files.isSymbolicLink(srcPath)) return "symlink_not_supported"
    val targetExists = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
    val samePath = runCatching { src.canonicalFile == target.canonicalFile }.getOrDefault(false)
    if (samePath) return if (overwrite) null else "destination_exists"
    if (targetExists && !overwrite) return "destination_exists"
    if (targetExists && Files.isSymbolicLink(targetPath)) return "destination_symlink"
    if (targetInsideSource(src, target)) return "target_inside_source"
    val parent = target.parentFile ?: return "io_error"
    if (!parent.mkdirs() && !parent.isDirectory) return "io_error"

    val token = System.nanoTime()
    val backup = if (targetExists) File(parent, ".${target.name}.rkmv-old-${token}") else null
    val tmp = File(parent, ".${target.name}.rkmv-new-${token}")
    if (backup != null && !target.renameTo(backup)) return "io_error"
    fun restoreBackup() {
        if (backup != null && Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            backup.renameTo(target)
        }
    }
    var sourceDeletionStarted = false
    try {
        var placed = renameSourceToTarget(src, target)
        var placedByCopy = false
        if (!placed) {
            if (!copyTreeNoFollow(src, tmp)) {
                deleteTreeNoFollow(tmp)
                restoreBackup()
                return "io_error"
            }
            if (!tmp.renameTo(target)) {
                deleteTreeNoFollow(tmp)
                restoreBackup()
                return "io_error"
            }
            placed = true
            placedByCopy = true
        }
        if (placed && placedByCopy) {
            sourceDeletionStarted = true
            val deleted = try {
                deleteSourceTree(src)
            } catch (_: Exception) {
                false
            }
            if (!deleted) {
                // The complete copy already lives at target. If source deletion failed
                // partially, deleting target to restore the old overwritten file would lose
                // the only complete copy of the source data. Keep target, drop the backup.
                if (backup != null) deleteTreeNoFollow(backup)
                return "source_delete_failed"
            }
        }
        if (backup != null) deleteTreeNoFollow(backup)
        return null
    } catch (e: SecurityException) {
        deleteTreeNoFollow(tmp)
        if (!sourceDeletionStarted && backup != null &&
            Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            deleteTreeNoFollow(target)
            restoreBackup()
        } else if (sourceDeletionStarted && backup != null) {
            deleteTreeNoFollow(backup)
        }
        throw e
    } catch (e: IOException) {
        deleteTreeNoFollow(tmp)
        if (!sourceDeletionStarted && backup != null &&
            Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            deleteTreeNoFollow(target)
            restoreBackup()
        } else if (sourceDeletionStarted && backup != null) {
            deleteTreeNoFollow(backup)
        }
        return e.message ?: "io_error"
    }
}

// ---------- batch_copy ----------

fun batchCopyTool(): Tool = Tool(
    name = "sdcard_batch_copy",
    description = """
        Copy many files into dst_dir in one call. Provide either paths (explicit list)
        or root + pattern (glob). overwrite defaults false. Unsafe paths are refused.
        Returns {success: N, failed: [{path, error}]}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("dst_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Destination directory; each source is copied into it")
                })
                put("overwrite", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("dst_dir"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val dstDir = obj["dst_dir"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?.let(AgentWorkspace::expand)
            ?: return@Tool batchErr("dst_dir is required")
        PathSafetyGuard.check(dstDir)?.let { v -> return@Tool batchErr(v.detail) }
        allFilesAccessGuard(dstDir)?.let { return@Tool fmTextPart(it) }
        val overwrite = obj["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
        val sources = resolveBatchSources(obj).getOrElse { return@Tool batchErr(it.message ?: "bad input") }

        val destination = File(dstDir)
        var success = 0
        val failed = mutableListOf<Pair<String, String>>()
        for (path in sources) {
            val v = PathSafetyGuard.check(path)
            if (v != null) { failed += path to v.detail; continue }
            val accessError = allFilesAccessGuard(path)
            if (accessError != null) { failed += path to "permission_denied"; continue }
            val src = File(path)
            if (!Files.exists(src.toPath(), LinkOption.NOFOLLOW_LINKS)) { failed += path to "not_found"; continue }
            val target = File(destination, src.name)
            PathSafetyGuard.check(target.absolutePath)?.let { tv ->
                failed += path to tv.detail
                continue
            }
            try {
                val parentAccessError = allFilesAccessGuard(target.parentFile?.absolutePath ?: dstDir)
                if (parentAccessError != null) { failed += path to "permission_denied"; continue }
                val err = placeCopiedEntry(src, target, overwrite)
                if (err == null) success++ else failed += path to err
            } catch (e: SecurityException) {
                failed += path to (e.message ?: "permission_denied")
            } catch (e: IOException) {
                failed += path to (e.message ?: "io_error")
            }
        }
        fmTextPart(batchSummary(success, failed))
    },
)

// ---------- batch_move ----------

fun batchMoveTool(): Tool = Tool(
    name = "sdcard_batch_move",
    description = """
        Move many files into dst_dir in one call. Provide either paths (explicit list)
        or root + pattern (glob). overwrite defaults false. Unsafe paths are refused.
        Returns {success: N, failed: [{path, error}]}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("dst_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Destination directory; each source is moved into it")
                })
                put("overwrite", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("dst_dir"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val dstDir = obj["dst_dir"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?.let(AgentWorkspace::expand)
            ?: return@Tool batchErr("dst_dir is required")
        PathSafetyGuard.check(dstDir)?.let { v -> return@Tool batchErr(v.detail) }
        allFilesAccessGuard(dstDir)?.let { return@Tool fmTextPart(it) }
        val overwrite = obj["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
        val sources = resolveBatchSources(obj).getOrElse { return@Tool batchErr(it.message ?: "bad input") }

        val destination = File(dstDir)
        var success = 0
        val failed = mutableListOf<Pair<String, String>>()
        for (path in sources) {
            val v = PathSafetyGuard.check(path)
            if (v != null) { failed += path to v.detail; continue }
            val accessError = allFilesAccessGuard(path)
            if (accessError != null) { failed += path to "permission_denied"; continue }
            val src = File(path)
            if (!Files.exists(src.toPath(), LinkOption.NOFOLLOW_LINKS)) { failed += path to "not_found"; continue }
            val target = File(destination, src.name)
            PathSafetyGuard.check(target.absolutePath)?.let { tv ->
                failed += path to tv.detail
                continue
            }
            try {
                val parentAccessError = allFilesAccessGuard(target.parentFile?.absolutePath ?: dstDir)
                if (parentAccessError != null) { failed += path to "permission_denied"; continue }
                val err = placeMovedEntry(src, target, overwrite)
                if (err == null) success++ else failed += path to err
            } catch (e: SecurityException) {
                failed += path to (e.message ?: "permission_denied")
            } catch (e: IOException) {
                failed += path to (e.message ?: "io_error")
            }
        }
        fmTextPart(batchSummary(success, failed))
    },
)

// ---------- batch_delete ----------

fun batchDeleteTool(): Tool = Tool(
    name = "sdcard_batch_delete",
    description = """
        Delete many files or directories in one call. Provide either paths (explicit
        list) or root + pattern (glob). Non-empty directories need recursive=true.
        Unsafe paths are refused. Returns {success: N, failed: [{path, error}]}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("recursive", buildJsonObject { put("type", "boolean") })
            },
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val recursive = obj["recursive"]?.jsonPrimitive?.booleanOrNull ?: false
        val sources = resolveBatchSources(obj).getOrElse { return@Tool batchErr(it.message ?: "bad input") }

        var success = 0
        val failed = mutableListOf<Pair<String, String>>()
        for (path in sources) {
            // Delete unlinks a final symlink without following it; canonical-prefix
            // checks still reject links resolving into protected/sensitive storage.
            val v = PathSafetyGuard.check(path, allowFinalSymlink = true)
            if (v != null) { failed += path to v.detail; continue }
            val accessError = allFilesAccessGuard(path)
            if (accessError != null) { failed += path to "permission_denied"; continue }
            val file = File(path)
            val filePath = file.toPath()
            if (!Files.exists(filePath, LinkOption.NOFOLLOW_LINKS)) { failed += path to "not_found"; continue }
            val isRealDir = !Files.isSymbolicLink(filePath) &&
                Files.isDirectory(filePath, LinkOption.NOFOLLOW_LINKS)
            if (isRealDir && !file.listFiles().isNullOrEmpty() && !recursive) {
                failed += path to "not_empty"; continue
            }
            try {
                val ok = deleteTreeNoFollow(file)
                if (ok) success++ else failed += path to "delete_failed"
            } catch (e: SecurityException) {
                failed += path to (e.message ?: "permission_denied")
            }
        }
        fmTextPart(batchSummary(success, failed))
    },
)

private fun batchSummary(success: Int, failed: List<Pair<String, String>>): String =
    buildJsonObject {
        put("success", success)
        put("failed", buildJsonArray {
            failed.forEach { (path, error) ->
                addJsonObject {
                    put("path", path)
                    put("error", error)
                }
            }
        })
    }.toString()
