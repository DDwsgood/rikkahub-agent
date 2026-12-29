package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.WorkspacePublicExport
import me.rerere.rikkahub.data.preferences.TermuxRuntime
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceTreeResult
import org.koin.java.KoinJavaComponent.getKoin

private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024
private const val MAX_WORKSPACE_BATCH_ITEMS = 25
private const val MAX_WORKSPACE_READ_CONCURRENCY = 8

/**
 * Default risk classification for workspace tools. All workspace tools are governed uniformly
 * by the 3-tier permission system (MANUAL / AUTO_REVIEW / FULL_ACCESS + global Always Allow +
 * HARDLINE) rather than per-workspace independent approval switches.
 */
val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    // Exports leave the workspace sandbox for shared Downloads; always reviewed.
    "workspace_export_to_downloads" to true,
    "workspace_create_folder" to false,
    "workspace_read_folder" to false,
    "workspace_shell" to true,
)

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean> = emptyMap()): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

/** Resolve the live grant once per invocation, including cached tools and batch edits. */
internal suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    hasWorkspaceAccess: (() -> Boolean)? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val overrides = workspaceRepository.getById(workspaceId)?.toolApprovalOverrides().orEmpty()
    val tools = workspaceTools(WorkspaceAccess(workspaceId, workspaceRepository, false, cwd), overrides)
    if (hasWorkspaceAccess == null) return tools
    val shared = workspaceTools(WorkspaceAccess(workspaceId, workspaceRepository, true, null), overrides)
        .associateBy { it.name }
    return tools.map { tool ->
        tool.copy(execute = { input ->
            val current = if (hasWorkspaceAccess()) tool else shared.getValue(tool.name)
            current.execute(input)
        })
    }
}

internal const val SCRATCH_SHELL_DESCRIPTION =
    "Without the workspace pack, /workspace and /sdcard are not mounted. Use the shared /tmp for cwd and files. " +
        "The full toolchain (bash, python3, pip3, node, npm, git, rg, fd, jq, curl, ssh, zip, uv) and installed packages " +
        "are shared. Do not change persistent configuration or global packages, access unrelated data, or bypass " +
        "missing mounts. Install temporary dependencies under /tmp and preserve other tasks' files."

private class WorkspaceAccess(
    val id: String,
    val repo: WorkspaceRepository,
    val sharedWorker: Boolean,
    val cwd: String?,
) {
    // Native file tools resolve host paths directly, independently of PRoot's bind table.
    fun checkedPath(raw: String): String {
        val path = WorkspacePublicExport.normalizeRootfsPath(raw)
        if (sharedWorker) {
            val volume = path.removePrefix("/").substringBefore('/')
            require(volume != "workspace" && volume != "sdcard") { "/$volume is not mounted. Use /tmp or request workspace." }
        }
        return path
    }

    suspend fun mkdir(path: String) = repo.createFolderInRootfs(id, checkedPath(path))
    suspend fun tree(path: String) = repo.readFolderTree(id, checkedPath(path))
    suspend fun export(path: String, filename: String?) =
        repo.exportWorkspacePathToDownloads(id, checkedPath(path), filename, sharedWorker)
}

private fun workspaceTools(access: WorkspaceAccess, overrides: Map<String, Boolean>): List<Tool> {
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name, overrides)
    return listOf(
        createReadFileTool(access, ::needsApproval),
        createWriteFileTool(access, ::needsApproval),
        createEditFileTool(access, ::needsApproval),
        createExportToDownloadsTool(access, ::needsApproval),
        createCreateFolderTool(access, ::needsApproval),
        createReadFolderTool(access, ::needsApproval),
        createShellTool(access, ::needsApproval),
    )
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createReadFileTool(
    access: WorkspaceAccess,
    needsApproval: (String) -> Boolean,
) = Tool(
    name = "workspace_read_file",
    description = """
        Read one or more files by absolute Linux path. Use /tmp for temporary files. Pass `path` for a single file, or `paths` (array, up to $MAX_WORKSPACE_BATCH_ITEMS)
        to read multiple files in a single call. Supports UTF-8 text and common image formats.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = false)
                put("paths", buildJsonObject {
                    put("type", "array")
                    put("description", "Multiple absolute Rootfs paths to read in one call (up to $MAX_WORKSPACE_BATCH_ITEMS).")
                    put("items", buildJsonObject { put("type", "string") })
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = {
        needsApproval("workspace_read_file") ||
            ToolApprovalDefaults.workspacePathRequiresApproval(
                "workspace_read_file",
                it as? JsonObject,
            )
    },
    execute = { input ->
        val obj = input.jsonObject
        val batchPaths = obj.stringList("paths")
        if (batchPaths != null) {
            require(obj.string("path").isNullOrBlank()) {
                "Pass either 'path' or 'paths', not both"
            }
            require(batchPaths.isNotEmpty()) { "paths must not be empty" }
            require(batchPaths.size <= MAX_WORKSPACE_BATCH_ITEMS) {
                "paths supports at most $MAX_WORKSPACE_BATCH_ITEMS files per call"
            }
            val sem = Semaphore(MAX_WORKSPACE_READ_CONCURRENCY)
            data class ReadOutcome(
                val entry: JsonObject,
                val images: List<UIMessagePart.Image>,
            )
            val outcomes = coroutineScope {
                batchPaths.map { rawPath ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            var path = rawPath
                            try {
                                path = WorkspacePublicExport.normalizeRootfsPath(rawPath)
                                if (path.isImagePath()) {
                                    val parts = access.readImageInRootfs(path)
                                    val imgs = parts.filterIsInstance<UIMessagePart.Image>()
                                    ReadOutcome(
                                        entry = buildJsonObject {
                                            put("path", path)
                                            put("type", "image")
                                            put("images", imgs.size)
                                        },
                                        images = imgs,
                                    )
                                } else {
                                    val text = access.readTextInRootfs(path)
                                    ReadOutcome(
                                        entry = buildJsonObject {
                                            put("path", path)
                                            put("text", text)
                                        },
                                        images = emptyList(),
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                ReadOutcome(
                                    entry = buildJsonObject {
                                        put("path", path)
                                        put("error", (t.message ?: t.javaClass.simpleName).take(500))
                                    },
                                    images = emptyList(),
                                )
                            }
                        }
                    }
                }.awaitAll()
            }
            buildList {
                add(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("files", buildJsonArray { outcomes.forEach { add(it.entry) } })
                        }.toString()
                    )
                )
                outcomes.forEach { addAll(it.images) }
            }
        } else {
            val path = obj.absolutePath("path")
            if (path.isImagePath()) {
                access.readImageInRootfs(path)
            } else {
                val text = access.readTextInRootfs(path)
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("path", path)
                            put("text", text)
                        }.toString()
                    )
                )
            }
        }
    },
)

private fun createWriteFileTool(
    access: WorkspaceAccess,
    needsApproval: (String) -> Boolean,
) = Tool(
    name = "workspace_write_file",
    description = """
        Write one or more UTF-8 text files in the bound workspace Rootfs (absolute path;
        use /tmp without the workspace pack). Pass `path` + `text` for a single file, or `files`
        (array of {path, text, overwrite?}, up to $MAX_WORKSPACE_BATCH_ITEMS) to write multiple
        files in one call. Keep only projects meant to persist in /workspace, in their own
        subdirectory, never loose in its root; everything else goes in /tmp (cleared on app restart
        and by clean_tmp).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = false)
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 text content to write (single-file mode)")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to overwrite an existing file. Defaults to true.")
                })
                put("files", buildJsonObject {
                    put("type", "array")
                    put("description", "Multiple files to write in one call (up to $MAX_WORKSPACE_BATCH_ITEMS).")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            putPathProperty(required = true)
                            put("text", buildJsonObject {
                                put("type", "string")
                                put("description", "UTF-8 text content to write")
                            })
                            put("overwrite", buildJsonObject {
                                put("type", "boolean")
                                put("description", "Whether to overwrite an existing file. Defaults to true.")
                            })
                        })
                        put("required", buildJsonArray {
                            add(JsonPrimitive("path"))
                            add(JsonPrimitive("text"))
                        })
                    })
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = {
        needsApproval("workspace_write_file") ||
            ToolApprovalDefaults.workspacePathRequiresApproval(
                "workspace_write_file",
                it as? JsonObject,
            )
    },
    execute = { input ->
        val params = input.jsonObject
        val batchFiles = params["files"] as? JsonArray
        if (batchFiles != null) {
            require(params.string("path").isNullOrBlank()) {
                "Pass either 'path' or 'files', not both"
            }
            require(batchFiles.isNotEmpty()) { "files must not be empty" }
            require(batchFiles.size <= MAX_WORKSPACE_BATCH_ITEMS) {
                "files supports at most $MAX_WORKSPACE_BATCH_ITEMS items per call"
            }
            val results = buildJsonArray {
                batchFiles.forEachIndexed { idx, elem ->
                    val item = elem as? JsonObject
                    var path: String? = item?.string("path")
                    try {
                        val obj = item ?: error("files[$idx] must be an object")
                        val normalized = obj.absolutePath("path")
                        path = normalized
                        val text = obj.string("text") ?: error("files[$idx].text is required")
                        val overwrite = obj["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
                        val entry = access.writeTextInRootfs(normalized, text, overwrite)
                        add(entry.toJson())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        add(buildJsonObject {
                            path?.takeIf { it.isNotBlank() }?.let { put("path", it) }
                            if (path.isNullOrBlank()) put("index", idx)
                            put("error", (t.message ?: t.javaClass.simpleName).take(500))
                        })
                    }
                }
            }
            listOf(UIMessagePart.Text(buildJsonObject { put("files", results) }.toString()))
        } else {
            val path = params.absolutePath("path")
            val text = params.string("text") ?: error("text is required")
            val overwrite = params["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
            val entry = access.writeTextInRootfs(path, text, overwrite)
            listOf(UIMessagePart.Text(entry.toJson().toString()))
        }
    },
)

private fun createEditFileTool(
    access: WorkspaceAccess,
    needsApproval: (String) -> Boolean,
) = Tool(
    name = "workspace_edit_file",
    description = """
        Replace old_text with new_text in one or more UTF-8 files in the bound workspace Rootfs
        (absolute path; use /tmp without the workspace pack). Pass `path` + `old_text` + `new_text` for a
        single edit, or `edits` (array of {path, old_text, new_text, replace_all?}, up to
        $MAX_WORKSPACE_BATCH_ITEMS) to apply multiple edits across one or more files in one call.
        old_text must occur exactly once unless replace_all=true. Falls back to whitespace-tolerant matching.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = false)
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact text to replace (single-edit mode)")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Replacement text (single-edit mode)")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to replace every occurrence. Defaults to false.")
                })
                put("edits", buildJsonObject {
                    put("type", "array")
                    put("description", "Multiple edits to apply in order (up to $MAX_WORKSPACE_BATCH_ITEMS). Each item can specify its own `path` or inherit top-level `path`.")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            putPathProperty(required = false)
                            put("old_text", buildJsonObject {
                                put("type", "string")
                                put("description", "Exact text to replace")
                            })
                            put("new_text", buildJsonObject {
                                put("type", "string")
                                put("description", "Replacement text")
                            })
                            put("replace_all", buildJsonObject {
                                put("type", "boolean")
                                put("description", "Whether to replace every occurrence. Defaults to false.")
                            })
                        })
                        put("required", buildJsonArray {
                            add(JsonPrimitive("old_text"))
                            add(JsonPrimitive("new_text"))
                        })
                    })
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = {
        needsApproval("workspace_edit_file") ||
            ToolApprovalDefaults.workspacePathRequiresApproval(
                "workspace_edit_file",
                it as? JsonObject,
            )
    },
    execute = { input ->
        val params = input.jsonObject
        val batchEdits = params["edits"] as? JsonArray
        if (batchEdits != null) {
            require(batchEdits.isNotEmpty()) { "edits must not be empty" }
            require(batchEdits.size <= MAX_WORKSPACE_BATCH_ITEMS) {
                "edits supports at most $MAX_WORKSPACE_BATCH_ITEMS items per call"
            }
            val defaultRawPath = params.string("path")?.takeIf { it.isNotBlank() }
            val diffItems = mutableListOf<JsonObject>()
            val resultItems = buildJsonArray {
                batchEdits.forEachIndexed { idx, elem ->
                    val item = elem as? JsonObject
                    var path: String? = defaultRawPath
                    try {
                        val obj = item ?: error("edits[$idx] must be an object")
                        val rawPath = obj.string("path")?.takeIf { it.isNotBlank() }
                            ?: defaultRawPath
                            ?: error("edits[$idx].path is required")
                        val normalizedPath = WorkspacePublicExport.normalizeRootfsPath(rawPath)
                        path = normalizedPath
                        val oldText = obj.string("old_text") ?: error("edits[$idx].old_text is required")
                        val newText = obj.string("new_text") ?: error("edits[$idx].new_text is required")
                        val replaceAll = obj["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                        require(oldText.isNotEmpty()) { "old_text must not be empty" }
                        val original = access.readTextInRootfs(normalizedPath)
                        val result = try {
                            replaceText(original, oldText, newText, replaceAll)
                        } catch (e: IllegalArgumentException) {
                            error("${e.message} (path: $normalizedPath)")
                        }
                        val entry = access.writeTextInRootfs(normalizedPath, result.updated, overwrite = true)
                        val diff = generateUnifiedDiff(original, result.updated, entry.path)
                        if (diff != null) {
                            diffItems.add(buildJsonObject {
                                put("index", idx)
                                put("path", entry.path)
                                put("diff", diff)
                            })
                        }
                        add(buildJsonObject {
                            put("path", entry.path)
                            put("replacements", result.replacements)
                            if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                            put("sizeBytes", entry.sizeBytes)
                            put("updatedAt", entry.updatedAt)
                        })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        add(buildJsonObject {
                            path?.let { put("path", it) }
                            if (path.isNullOrBlank()) put("index", idx)
                            put("error", (t.message ?: t.javaClass.simpleName).take(500))
                        })
                    }
                }
            }
            val meta = if (diffItems.isNotEmpty()) {
                buildJsonObject {
                    put("batch_diffs", JsonArray(diffItems))
                }
            } else {
                null
            }
            listOf(
                UIMessagePart.Text(
                    text = buildJsonObject { put("edits", resultItems) }.toString(),
                    metadata = meta,
                )
            )
        } else {
            val path = params.absolutePath("path")
            val oldText = params.string("old_text") ?: error("old_text is required")
            val newText = params.string("new_text") ?: error("new_text is required")
            val replaceAll = params["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
            require(oldText.isNotEmpty()) { "old_text must not be empty" }

            val original = access.readTextInRootfs(path)
            // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
            val result = try {
                replaceText(original, oldText, newText, replaceAll)
            } catch (e: IllegalArgumentException) {
                error("${e.message} (path: $path)")
            }
            val entry = access.writeTextInRootfs(path, result.updated, overwrite = true)
            val diff = generateUnifiedDiff(original, result.updated, entry.path)
            listOf(
                UIMessagePart.Text(
                    text = buildJsonObject {
                        put("path", entry.path)
                        put("replacements", result.replacements)
                        if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                        put("sizeBytes", entry.sizeBytes)
                        put("updatedAt", entry.updatedAt)
                    }.toString(),
                    // diff 存入 metadata 供 UI 渲染 diff view, 不会随工具结果发送给 API
                    metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
                )
            )
        }
    },
)

private fun createCreateFolderTool(
    access: WorkspaceAccess,
    needsApproval: (String) -> Boolean,
) = Tool(
    name = "workspace_create_folder",
    description = """
        Create a directory (and any missing parent directories) using the assistant's bound workspace Rootfs.
        Paths must be absolute inside Rootfs. Use /tmp for temporary files and /workspace only with persistent workspace access.
        Does nothing (succeeds) if the directory already exists.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
            },
            required = listOf("path"),
        )
    },
    needsApproval = {
        needsApproval("workspace_create_folder") ||
            ToolApprovalDefaults.workspacePathRequiresApproval(
                "workspace_create_folder",
                it as? JsonObject,
            )
    },
    execute = {
        val path = it.jsonObject.absolutePath("path")
        val entry = access.mkdir(path)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createReadFolderTool(
    access: WorkspaceAccess,
    needsApproval: (String) -> Boolean,
) = Tool(
    name = "workspace_read_folder",
    description = """
        Recursively list a directory using the assistant's bound workspace Rootfs, as an indented tree.
        Paths must be absolute inside Rootfs. Use /tmp for temporary files and /workspace only with persistent workspace access.
        The listing is capped in entry count and depth; a truncation notice is included when a cap is hit.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
            },
            required = listOf("path"),
        )
    },
    needsApproval = {
        needsApproval("workspace_read_folder") ||
            ToolApprovalDefaults.workspacePathRequiresApproval(
                "workspace_read_folder",
                it as? JsonObject,
            )
    },
    execute = {
        val path = it.jsonObject.absolutePath("path")
        val result = access.tree(path)
        listOf(UIMessagePart.Text(formatWorkspaceTree(path, result)))
    },
)

private fun createShellTool(
    access: WorkspaceAccess,
    needsApproval: (String) -> Boolean,
) = Tool(
    name = "workspace_shell",
    description = buildString {
        append("Run a Linux command. Use background=true for servers or watchers across calls; do not append &. ")
        append("With persistent workspace access, cwd is relative to /workspace. Keep projects in subdirectories; ")
        append("use /tmp for transient files. Respect /sdcard permissions and never bulk-delete user data. ")
        append(SCRATCH_SHELL_DESCRIPTION)
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command to run")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Clear, concise description of what this command does in active voice, usually 5-10 words, " +
                            "written in the user's language. It is shown to the user in place of the raw command."
                    )
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Working directory relative to /workspace with persistent access, otherwise /tmp."
                    )
                })
                put("timeout", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Foreground command timeout in seconds. Defaults to the configured shell timeout in Workspace & Environment settings. Ignored when background=true."
                    )
                })
                put("background", buildJsonObject {
                    put("type", "boolean")
                    put(
                        "description",
                        "Whether to run the command persistently in the background (survives across tool calls, for dev servers or watchers). Do NOT append '&'. Defaults to false."
                    )
                })
            },
            required = listOf("command"),
        )
    },
    needsApproval = { needsApproval("workspace_shell") },
    execute = {
        val params = it.jsonObject
        val command = params.string("command") ?: error("command is required")
        if (!access.sharedWorker) {
            WorkspaceSdcardGuard.check(command, access.repo.sdcardMode(access.id))?.let { error(it) }
        }
        WorkspacePathGuard.checkShellCommand(command)?.let { error(it) }
        val cwd = normalizeWorkspaceCwd(params.string("cwd") ?: access.cwd.orEmpty(), temporary = access.sharedWorker)
        val runInBackground = params["background"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        if (runInBackground) {
            val id = access.repo.startBackground(access.id, command, cwd, sharedWorker = access.sharedWorker).id
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("id", id)
                        put("status", "running")
                        put("background", true)
                        put("command", command)
                    }.toString()
                )
            )
        } else {
            val configuredDefaultMs = TermuxRuntime.commandTimeoutMs.coerceAtLeast(1_000L)
            val timeoutMillis = params.string("timeout")?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?.let { sec ->
                    // Clamp seconds before converting to millis so huge JSON numbers cannot
                    // overflow Long into a negative timeout.
                    val clampedSeconds = sec.coerceIn(
                        1L,
                        me.rerere.rikkahub.data.preferences.TermuxDefaults.MAX_COMMAND_TIMEOUT_SECONDS.toLong(),
                    )
                    me.rerere.rikkahub.data.preferences.TermuxDefaults.clampCommandTimeoutMs(clampedSeconds * 1_000L)
                }
                ?: configuredDefaultMs
            val result = access.repo.executeCommand(access.id, command, cwd, timeoutMillis, sharedWorker = access.sharedWorker)
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("exitCode", result.exitCode)
                        put("stdout", result.stdout)
                        put("stderr", result.stderr)
                        put("timedOut", result.timedOut)
                        if (result.truncated) put("truncated", true)
                    }.toString()
                )
            )
        }
    },
)

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private suspend fun WorkspaceAccess.readTextInRootfs(
    path: String,
): String = String(readRootfsBuffer(path), Charsets.UTF_8)

/**
 * 按 Rootfs 内绝对路径读入内存。路径映射交给 WorkspaceManager, 由它统一处理
 * /workspace、bind mount 与 Rootfs 内部路径。读取过程在流中强制 [MAX_READ_FILE_BYTES]
 * 上限 (不依赖导出前 stat 检查, 避免文件在 stat 后增长导致无界内存占用)。
 */
private suspend fun WorkspaceAccess.readRootfsBuffer(
    path: String,
): ByteArray {
    val normalized = checkedPath(path)
    val size = repo.rootfsFileSize(id, normalized)
    require(size <= MAX_READ_FILE_BYTES) {
        "File is too large to read: $path (${size / 1024 / 1024}MB, max ${MAX_READ_FILE_BYTES / 1024 / 1024}MB). Use shell commands like head, tail, or grep to read parts of it."
    }
    return repo.readRootfsBytes(id, normalized, MAX_READ_FILE_BYTES)
}

private suspend fun WorkspaceAccess.readImageInRootfs(
    path: String,
): List<UIMessagePart> {
    val bytes = readRootfsBuffer(path)

    val filesManager = getKoin().get<FilesManager>()
    val uris = filesManager.createChatFilesByByteArrays(listOf(bytes))
    return listOf(
        UIMessagePart.Image(url = uris.first().toString()),
        UIMessagePart.Text(
            buildJsonObject {
                put("path", path)
                put("description", "Image file read successfully")
            }.toString()
        ),
    )
}

private suspend fun WorkspaceAccess.writeTextInRootfs(
    path: String,
    text: String,
    overwrite: Boolean,
): WorkspaceFileEntry {
    // Write directly through the pinned host volume root using FD-relative O_NOFOLLOW so
    // symlinks inside /workspace or /tmp cannot escape approval boundaries or /sdcard RO mode.
    return repo.writeRootfsText(id, checkedPath(path), text, overwrite)
}

private fun createExportToDownloadsTool(
    access: WorkspaceAccess,
    needsApproval: (String) -> Boolean,
) = Tool(
    name = "workspace_export_to_downloads",
    description = """
        Export a file from /workspace/ (or /tmp/ without the workspace pack) into the phone's public Downloads folder
        (Download/RikkaHub/<workspace>/) so the user can immediately view, share, or open
        it in any Android file manager, Gallery, WeChat, or WPS without root or Termux.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(required = true)
                put("filename", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional output filename override in Downloads")
                })
                put("paths", buildJsonObject {
                    put("type", "array")
                    put("description", "Optional array of Rootfs paths to export in one call (up to $MAX_WORKSPACE_BATCH_ITEMS).")
                    put("items", buildJsonObject { put("type", "string") })
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = {
        needsApproval("workspace_export_to_downloads") ||
            ToolApprovalDefaults.requiresApproval(
                "workspace_export_to_downloads",
                it as? JsonObject,
            )
    },
    execute = { input ->
        val obj = input.jsonObject
        val batchPaths = obj.stringList("paths")
        if (batchPaths != null) {
            require(obj.string("path").isNullOrBlank()) {
                "Pass either 'path' or 'paths', not both"
            }
            require(batchPaths.isNotEmpty()) { "paths must not be empty" }
            require(batchPaths.size <= MAX_WORKSPACE_BATCH_ITEMS) {
                "paths supports at most $MAX_WORKSPACE_BATCH_ITEMS files per call"
            }
            val exportedItems = buildJsonArray {
                batchPaths.forEach { rawPath ->
                    var path = rawPath
                    try {
                        path = WorkspacePublicExport.normalizeRootfsPath(rawPath)
                        val exported = access.export(path, null)
                        add(buildJsonObject {
                            put("success", true)
                            put("source_path", path)
                            put("display_path", exported.displayPath)
                            exported.contentUri?.let { uri -> put("content_uri", uri) }
                            put("bytes_written", exported.bytesWritten)
                        })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        add(buildJsonObject {
                            put("success", false)
                            put("source_path", path)
                            put("error", (t.message ?: t.javaClass.simpleName).take(500))
                        })
                    }
                }
            }
            listOf(UIMessagePart.Text(buildJsonObject { put("files", exportedItems) }.toString()))
        } else {
            val path = obj.absolutePath("path")
            val filename = obj.string("filename")?.takeIf { name -> name.isNotBlank() }
            val exported = access.export(path, filename)
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("success", true)
                        put("source_path", path)
                        put("display_path", exported.displayPath)
                        exported.contentUri?.let { uri -> put("content_uri", uri) }
                        put("bytes_written", exported.bytesWritten)
                    }.toString()
                )
            )
        }
    },
)

private fun JsonObject.stringList(name: String): List<String>? {
    val arr = this[name] as? JsonArray ?: return null
    return arr.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }
}

/**
 * Single authoritative target-path resolver shared between execution checks and
 * [me.rerere.rikkahub.data.ai.approval.AutoApprovalPolicy].
 *
 * Returns `null` when arguments are missing, malformed, or ambiguously mix conflicting singular
 * and batch parameters (`path` + `paths` on read, or `path` + `files` on write) so approval
 * never fast-paths a call whose inspected path could diverge from the executed target(s).
 * For `workspace_edit_file`, top-level `path` is a valid default inherited by edit items that
 * omit `path`; every item's effective path is returned.
 */
internal fun resolveWorkspaceToolTargetPaths(
    toolName: String,
    args: JsonObject,
): List<String>? = runCatching {
    when (toolName) {
        "workspace_read_file" -> {
            val single = args.string("path")?.takeIf { it.isNotBlank() }
            val batchRaw = args["paths"]
            if (batchRaw != null) {
                if (single != null) return@runCatching null // conflicting singular + batch
                val arr = batchRaw as? JsonArray ?: return@runCatching null
                if (arr.isEmpty()) return@runCatching null
                arr.map { elem ->
                    val raw = (elem as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                        ?: return@runCatching null
                    WorkspacePublicExport.normalizeRootfsPath(raw)
                }
            } else {
                val raw = single ?: return@runCatching null
                listOf(WorkspacePublicExport.normalizeRootfsPath(raw))
            }
        }

        "workspace_write_file" -> {
            val single = args.string("path")?.takeIf { it.isNotBlank() }
            val filesRaw = args["files"]
            if (filesRaw != null) {
                if (single != null) return@runCatching null // conflicting singular + batch
                val arr = filesRaw as? JsonArray ?: return@runCatching null
                if (arr.isEmpty()) return@runCatching null
                arr.map { elem ->
                    val obj = elem as? JsonObject ?: return@runCatching null
                    val raw = obj.string("path")?.takeIf { it.isNotBlank() } ?: return@runCatching null
                    WorkspacePublicExport.normalizeRootfsPath(raw)
                }
            } else {
                val raw = single ?: return@runCatching null
                listOf(WorkspacePublicExport.normalizeRootfsPath(raw))
            }
        }

        "workspace_edit_file" -> {
            val defaultPath = args.string("path")?.takeIf { it.isNotBlank() }?.let {
                WorkspacePublicExport.normalizeRootfsPath(it)
            }
            val editsRaw = args["edits"]
            if (editsRaw != null) {
                val arr = editsRaw as? JsonArray ?: return@runCatching null
                if (arr.isEmpty()) return@runCatching null
                arr.map { elem ->
                    val obj = elem as? JsonObject ?: return@runCatching null
                    val itemPath = obj.string("path")?.takeIf { it.isNotBlank() }?.let {
                        WorkspacePublicExport.normalizeRootfsPath(it)
                    } ?: defaultPath ?: return@runCatching null
                    itemPath
                }
            } else {
                val raw = defaultPath ?: return@runCatching null
                listOf(raw)
            }
        }

        "workspace_export_to_downloads" -> {
            val single = args.string("path")?.takeIf { it.isNotBlank() }
            val batchRaw = args["paths"]
            if (batchRaw != null) {
                if (single != null) return@runCatching null
                val arr = batchRaw as? JsonArray ?: return@runCatching null
                if (arr.isEmpty()) return@runCatching null
                arr.map { elem ->
                    val raw = (elem as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?.takeIf { it.isNotBlank() }
                        ?: return@runCatching null
                    WorkspacePublicExport.normalizeRootfsPath(raw)
                }
            } else {
                val raw = single ?: return@runCatching null
                listOf(WorkspacePublicExport.normalizeRootfsPath(raw))
            }
        }

        "workspace_create_folder", "workspace_read_folder" -> {
            val raw = args.string("path")?.takeIf { it.isNotBlank() } ?: return@runCatching null
            listOf(WorkspacePublicExport.normalizeRootfsPath(raw))
        }

        else -> null
    }
}.getOrNull()

/**
 * Resolve relative or absolute cwd under /workspace with a grant, or the shared /tmp without it.
 */
internal fun normalizeWorkspaceCwd(raw: String, temporary: Boolean = false): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val root = if (temporary) "/tmp" else "/workspace"
    val absolute = if (trimmed.startsWith("/")) trimmed else "$root/$trimmed"
    val normalized = WorkspacePublicExport.normalizeRootfsPath(absolute)
    return when {
        normalized == root -> ""
        normalized.startsWith("$root/") -> normalized.removePrefix("$root/")
        else -> throw IllegalArgumentException("Working directory must stay inside $root: $raw")
    }
}

private fun kotlinx.serialization.json.JsonObject.absolutePath(name: String): String {
    val raw = string(name) ?: error("$name is required")
    return WorkspacePublicExport.normalizeRootfsPath(raw)
}

// 免强制审批的可写安全区: 工作区文件目录和临时目录；技能会持久影响后续会话，写入需要审批
private val WRITABLE_ROOT_PREFIXES = listOf("/workspace", "/tmp")

internal fun String.isOutsideWritableRoots(): Boolean {
    val normalized = WorkspacePublicExport.normalizeRootfsPath(this)
    return WRITABLE_ROOT_PREFIXES.none { prefix ->
        normalized == prefix || normalized.startsWith("$prefix/")
    }
}

private fun Boolean.shellFlag(): Int = if (this) 1 else 0

private fun JsonObjectBuilder.putPathProperty(required: Boolean) {
    put("path", buildJsonObject {
        put("type", "string")
        put(
            "description",
            if (required) {
                "Absolute path inside Rootfs. Use /tmp for temporary files and /workspace only with persistent workspace access."
            } else {
                "Optional absolute path inside Rootfs. Use /tmp for temporary files and /workspace only with persistent workspace access."
            }
        )
    })
}

/**
 * 纯函数: 把递归目录树格式化为紧凑的缩进文本 (面向模型), 命中截断上限时显式提示。
 */
internal fun formatWorkspaceTree(rootPath: String, result: WorkspaceTreeResult): String = buildString {
    append(rootPath.trimEnd('/').ifEmpty { "/" }).append('/')
    if (result.entries.isEmpty()) {
        append(if (result.truncated) " (empty, truncated)" else " (empty)")
        return@buildString
    }
    result.entries.forEach { entry ->
        append('\n')
        append("  ".repeat(entry.depth))
        append(entry.name)
        if (entry.isDirectory) {
            append('/')
        } else {
            append(" (").append(entry.sizeBytes).append(" bytes)")
        }
    }
    if (result.truncated) {
        append('\n')
        append("... (truncated: showing ${result.entries.size} entries; narrow the path for a complete listing)")
    }
}

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
