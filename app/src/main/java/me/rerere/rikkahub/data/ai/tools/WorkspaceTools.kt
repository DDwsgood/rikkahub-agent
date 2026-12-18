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
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceTreeResult
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream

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
    "workspace_export_to_downloads" to false,
    "workspace_create_folder" to false,
    "workspace_read_folder" to false,
    "workspace_shell" to true,
)

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean> = emptyMap()): Boolean =
    WorkspaceToolDefaultApprovals[name] ?: false

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    fun needsApproval(name: String) = resolveWorkspaceToolApproval(name)

    val shellCwd = cwd?.removePrefix("/workspace/")?.removePrefix("/workspace")

    return listOf(
        createReadFileTool(workspaceId, ::needsApproval, workspaceRepository),
        createWriteFileTool(workspaceId, ::needsApproval, workspaceRepository),
        createEditFileTool(workspaceId, ::needsApproval, workspaceRepository),
        createExportToDownloadsTool(workspaceId, ::needsApproval, workspaceRepository),
        createCreateFolderTool(workspaceId, ::needsApproval, workspaceRepository),
        createReadFolderTool(workspaceId, ::needsApproval, workspaceRepository),
        createShellTool(workspaceId, ::needsApproval, workspaceRepository, shellCwd),
    )
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createReadFileTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_read_file",
    description = """
        Read one or more files in the bound workspace Rootfs (absolute path; /workspace is the
        files area). Pass `path` for a single file, or `paths` (array, up to $MAX_WORKSPACE_BATCH_ITEMS)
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
    needsApproval = { needsApproval("workspace_read_file") },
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
            val normalizedPaths = batchPaths.map { WorkspacePublicExport.normalizeRootfsPath(it) }
            val sem = Semaphore(MAX_WORKSPACE_READ_CONCURRENCY)
            data class ReadOutcome(
                val entry: JsonObject,
                val images: List<UIMessagePart.Image>,
            )
            val outcomes = coroutineScope {
                normalizedPaths.map { path ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            try {
                                if (path.isImagePath()) {
                                    val parts = workspaceRepository.readImageInRootfs(workspaceId, path)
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
                                    val text = workspaceRepository.readTextInRootfs(workspaceId, path)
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
                workspaceRepository.readImageInRootfs(workspaceId, path)
            } else {
                val text = workspaceRepository.readTextInRootfs(workspaceId, path)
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
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_write_file",
    description = """
        Write one or more UTF-8 text files in the bound workspace Rootfs (absolute path;
        /workspace is the files area). Pass `path` + `text` for a single file, or `files`
        (array of {path, text, overwrite?}, up to $MAX_WORKSPACE_BATCH_ITEMS) to write multiple
        files in one call.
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
        needsApproval("workspace_write_file") || it.anyWritePathOutsideWritableRoots()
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
                    val item = elem as? JsonObject ?: error("files[$idx] must be an object")
                    val path = item.absolutePath("path")
                    val text = item.string("text") ?: error("files[$idx].text is required")
                    val overwrite = item["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
                    try {
                        val entry = workspaceRepository.writeTextInRootfs(workspaceId, path, text, overwrite)
                        add(entry.toJson())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        add(buildJsonObject {
                            put("path", path)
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
            val entry = workspaceRepository.writeTextInRootfs(workspaceId, path, text, overwrite)
            listOf(UIMessagePart.Text(entry.toJson().toString()))
        }
    },
)

private fun createEditFileTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_edit_file",
    description = """
        Replace old_text with new_text in one or more UTF-8 files in the bound workspace Rootfs
        (absolute path; /workspace is the files area). Pass `path` + `old_text` + `new_text` for a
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
        needsApproval("workspace_edit_file") || it.anyEditPathOutsideWritableRoots()
    },
    execute = { input ->
        val params = input.jsonObject
        val batchEdits = params["edits"] as? JsonArray
        if (batchEdits != null) {
            require(batchEdits.isNotEmpty()) { "edits must not be empty" }
            require(batchEdits.size <= MAX_WORKSPACE_BATCH_ITEMS) {
                "edits supports at most $MAX_WORKSPACE_BATCH_ITEMS items per call"
            }
            val defaultPath = params.string("path")?.let { WorkspacePublicExport.normalizeRootfsPath(it) }
            val diffItems = mutableListOf<JsonObject>()
            val resultItems = buildJsonArray {
                batchEdits.forEachIndexed { idx, elem ->
                    val item = elem as? JsonObject ?: error("edits[$idx] must be an object")
                    val path = item.string("path")?.let { WorkspacePublicExport.normalizeRootfsPath(it) }
                        ?: defaultPath
                        ?: error("edits[$idx].path is required")
                    val oldText = item.string("old_text") ?: error("edits[$idx].old_text is required")
                    val newText = item.string("new_text") ?: error("edits[$idx].new_text is required")
                    val replaceAll = item["replace_all"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                    try {
                        require(oldText.isNotEmpty()) { "old_text must not be empty" }
                        val original = workspaceRepository.readTextInRootfs(workspaceId, path)
                        val result = try {
                            replaceText(original, oldText, newText, replaceAll)
                        } catch (e: IllegalArgumentException) {
                            error("${e.message} (path: $path)")
                        }
                        val entry = workspaceRepository.writeTextInRootfs(workspaceId, path, result.updated, overwrite = true)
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
                            put("path", path)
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

            val original = workspaceRepository.readTextInRootfs(workspaceId, path)
            // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
            val result = try {
                replaceText(original, oldText, newText, replaceAll)
            } catch (e: IllegalArgumentException) {
                error("${e.message} (path: $path)")
            }
            val entry = workspaceRepository.writeTextInRootfs(workspaceId, path, result.updated, overwrite = true)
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
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_create_folder",
    description = """
        Create a directory (and any missing parent directories) using the assistant's bound workspace Rootfs.
        Paths must be absolute inside Rootfs. Use /workspace for the workspace files area.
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
    needsApproval = { needsApproval("workspace_create_folder") || it.pathOutsideWritableRoots("path") },
    execute = {
        val path = it.jsonObject.absolutePath("path")
        val entry = workspaceRepository.createFolderInRootfs(workspaceId, path)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createReadFolderTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_read_folder",
    description = """
        Recursively list a directory using the assistant's bound workspace Rootfs, as an indented tree.
        Paths must be absolute inside Rootfs. Use /workspace for the workspace files area.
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
    needsApproval = { needsApproval("workspace_read_folder") },
    execute = {
        val path = it.jsonObject.absolutePath("path")
        val result = workspaceRepository.readFolderTree(workspaceId, path)
        listOf(UIMessagePart.Text(formatWorkspaceTree(path, result)))
    },
)

private fun createShellTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
) = Tool(
    name = "workspace_shell",
    description = buildString {
        append("Run a shell command in the assistant's bound workspace Rootfs. The workspace files area is mounted at /workspace. ")
        append("Use cwd for a path relative to the workspace files root. ")
        append("Set background=true to run a long-lived process persistently in the background (for dev servers or watchers; do NOT append '&'). ")
        append("Shared device storage may be mounted at /sdcard depending on the workspace's sdcard mode: ")
        append("when mounted, treat files under /sdcard as the USER'S PERSONAL data (photos, documents) — ")
        append("never bulk-delete or overwrite public directories such as /sdcard/DCIM, /sdcard/Pictures or /sdcard/Download; ")
        append("in read-only mode all writes, deletes and redirects into /sdcard are refused. ")
        if (!defaultCwd.isNullOrBlank()) {
            append("Defaults to '$defaultCwd'. ")
        }
        append("Requires Rootfs to be installed and ready.")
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
                        if (!defaultCwd.isNullOrBlank()) {
                            "Working directory relative to the workspace files root. Defaults to '$defaultCwd'."
                        } else {
                            "Working directory relative to the workspace files root. Defaults to root."
                        }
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
        // sdcard 挂载守卫: 只拦指向 /sdcard 挂载区的写/删形状 (READ_ONLY 全拦,
        // READ_WRITE 拦公共目录级毁灭)。模式在调用时新鲜读取, 与挂载决策一致。
        // 注意: 即使工具被 "Always Allow", 这里也会拒绝 (proot 绑定内核层可写,
        // 这层是 READ_ONLY 语义的唯一强制点)。
        val sdcardMode = workspaceRepository.sdcardMode(workspaceId)
        WorkspaceSdcardGuard.check(command, sdcardMode)?.let { error(it) }
        WorkspacePathGuard.checkShellCommand(command)?.let { error(it) }
        val cwd = (params.string("cwd") ?: defaultCwd.orEmpty())
            .removePrefix("/workspace/").removePrefix("/workspace")
        val runInBackground = params["background"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        if (runInBackground) {
            val status = workspaceRepository.startBackground(workspaceId, command, cwd)
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("id", status.id)
                        put("status", "running")
                        put("background", true)
                        put("command", status.command)
                    }.toString()
                )
            )
        } else {
            val configuredDefaultMs = TermuxRuntime.commandTimeoutMs.coerceAtLeast(1_000L)
            val timeoutMillis = params.string("timeout")?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?.let { sec ->
                    me.rerere.rikkahub.data.preferences.TermuxDefaults.clampCommandTimeoutMs(sec * 1_000L)
                }
                ?: configuredDefaultMs
            val result = workspaceRepository.executeCommand(workspaceId, command, cwd, timeoutMillis)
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

private suspend fun WorkspaceRepository.readTextInRootfs(
    workspaceId: String,
    path: String,
): String = readRootfsBuffer(workspaceId, path).toString(Charsets.UTF_8.name())

/**
 * 按 Rootfs 内绝对路径读入内存。路径映射交给 WorkspaceManager, 由它统一处理
 * /workspace、bind mount 与 Rootfs 内部路径。
 */
private suspend fun WorkspaceRepository.readRootfsBuffer(
    workspaceId: String,
    path: String,
): ByteArrayOutputStream {
    val size = rootfsFileSize(workspaceId, path)
    require(size <= MAX_READ_FILE_BYTES) {
        "File is too large to read: $path (${size / 1024 / 1024}MB, max ${MAX_READ_FILE_BYTES / 1024 / 1024}MB). Use shell commands like head, tail, or grep to read parts of it."
    }
    return ByteArrayOutputStream(size.toInt()).also { exportRootfsFile(workspaceId, path, it) }
}

private suspend fun WorkspaceRepository.readImageInRootfs(
    workspaceId: String,
    path: String,
): List<UIMessagePart> {
    val bytes = readRootfsBuffer(workspaceId, path).toByteArray()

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

private suspend fun WorkspaceRepository.writeTextInRootfs(
    workspaceId: String,
    path: String,
    text: String,
    overwrite: Boolean,
): WorkspaceFileEntry {
    // Write directly through the pinned host volume root using FD-relative O_NOFOLLOW so
    // symlinks inside /workspace or /tmp cannot escape approval boundaries or /sdcard RO mode.
    return writeRootfsText(
        id = workspaceId,
        path = path,
        text = text,
        overwrite = overwrite,
    )
}

private suspend fun WorkspaceRepository.createFolderInRootfs(
    workspaceId: String,
    path: String,
): WorkspaceFileEntry {
    val pathArg = path.shellQuote()
    val result = runRootfsCommand(
        workspaceId = workspaceId,
        action = "Create folder",
        command = """
            if [ -e $pathArg ] && [ ! -d $pathArg ]; then
              printf '%s\n' ${"Path already exists and is not a directory: $path".shellQuote()} >&2
              exit 1
            fi
            mkdir -p -- $pathArg || exit 1
            ${statEntryCommand(path)}
        """.trimIndent(),
    )
    return result.stdout.parseRootfsEntry()
}

private suspend fun WorkspaceRepository.runRootfsCommand(
    workspaceId: String,
    action: String,
    command: String,
    stdin: ByteArray? = null,
): WorkspaceCommandResult {
    val result = executeCommand(
        id = workspaceId,
        command = command,
        timeoutMillis = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin = stdin,
    )
    if (result.timedOut) {
        error("$action timed out")
    }
    if (result.exitCode != 0) {
        val message = result.stderr.ifBlank { result.stdout }.trim()
        error(if (message.isBlank()) "$action failed with exit code ${result.exitCode}" else message)
    }
    if (result.truncated) {
        error("$action output is too large")
    }
    return result
}

private fun statEntryCommand(path: String): String {
    val pathArg = path.shellQuote()
    return """
        if [ -d $pathArg ]; then entry_type=d; else entry_type=f; fi
        entry_size=${'$'}(stat -c '%s' -- $pathArg) || exit 1
        entry_mtime=${'$'}(stat -c '%Y' -- $pathArg) || exit 1
        printf '%s\0%s\0%s\0%s\0' "${'$'}entry_type" "${'$'}entry_size" "${'$'}entry_mtime" $pathArg
    """.trimIndent()
}

private fun String.parseRootfsEntry(): WorkspaceFileEntry =
    parseRootfsEntries().singleOrNull() ?: error("Invalid file metadata output")

private fun String.parseRootfsEntries(): List<WorkspaceFileEntry> {
    val fields = split('\u0000').dropLastWhile { it.isEmpty() }
    require(fields.size % 4 == 0) { "Invalid file metadata output" }
    return fields.chunked(4).map { chunk ->
        val type = chunk[0]
        val size = chunk[1].toLongOrNull() ?: error("Invalid file size: ${chunk[1]}")
        val updatedAt = (chunk[2].toLongOrNull() ?: error("Invalid file mtime: ${chunk[2]}")) * 1_000L
        val path = chunk[3]
        WorkspaceFileEntry(
            path = path,
            name = path.rootfsName(),
            isDirectory = type == "d",
            sizeBytes = size,
            updatedAt = updatedAt,
        )
    }
}

private fun createExportToDownloadsTool(
    workspaceId: String,
    needsApproval: (String) -> Boolean,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_export_to_downloads",
    description = """
        Export a file from /workspace/ into the phone's public Downloads folder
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
    needsApproval = { needsApproval("workspace_export_to_downloads") },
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
                    val path = WorkspacePublicExport.normalizeRootfsPath(rawPath)
                    try {
                        val exported = workspaceRepository.exportWorkspacePathToDownloads(
                            id = workspaceId,
                            rootfsPath = path,
                            customFileName = null,
                        )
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
            val exported = workspaceRepository.exportWorkspacePathToDownloads(
                id = workspaceId,
                rootfsPath = path,
                customFileName = filename,
            )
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

        "workspace_create_folder", "workspace_read_folder" -> {
            val raw = args.string("path")?.takeIf { it.isNotBlank() } ?: return@runCatching null
            listOf(WorkspacePublicExport.normalizeRootfsPath(raw))
        }

        else -> null
    }
}.getOrNull()

private fun kotlinx.serialization.json.JsonElement.anyWritePathOutsideWritableRoots(): Boolean {
    val obj = this as? JsonObject ?: return true
    val targets = resolveWorkspaceToolTargetPaths("workspace_write_file", obj) ?: return true
    return targets.any { it.isOutsideWritableRoots() }
}

private fun kotlinx.serialization.json.JsonElement.anyEditPathOutsideWritableRoots(): Boolean {
    val obj = this as? JsonObject ?: return true
    val targets = resolveWorkspaceToolTargetPaths("workspace_edit_file", obj) ?: return true
    return targets.any { it.isOutsideWritableRoots() }
}

private fun kotlinx.serialization.json.JsonObject.absolutePath(name: String): String {
    val raw = string(name) ?: error("$name is required")
    return WorkspacePublicExport.normalizeRootfsPath(raw)
}

// 免强制审批的可写安全区: 工作区文件目录、临时目录和技能目录
private val WRITABLE_ROOT_PREFIXES = listOf("/workspace", "/tmp", "/skills")

private fun kotlinx.serialization.json.JsonElement.pathOutsideWritableRoots(name: String): Boolean =
    runCatching {
        jsonObject.absolutePath(name).isOutsideWritableRoots()
    }.getOrDefault(true)

internal fun String.isOutsideWritableRoots(): Boolean {
    val normalized = WorkspacePublicExport.normalizeRootfsPath(this)
    return WRITABLE_ROOT_PREFIXES.none { prefix ->
        normalized == prefix || normalized.startsWith("$prefix/")
    }
}

private fun String.rootfsName(): String =
    trimEnd('/').substringAfterLast('/').ifBlank { "/" }

private fun String.shellQuote(): String =
    "'" + replace("'", "'\"'\"'") + "'"

private fun Boolean.shellFlag(): Int = if (this) 1 else 0

private fun JsonObjectBuilder.putPathProperty(required: Boolean) {
    put("path", buildJsonObject {
        put("type", "string")
        put(
            "description",
            if (required) {
                "Absolute path inside Rootfs. Use /workspace for the workspace files area."
            } else {
                "Optional absolute path inside Rootfs. Use /workspace for the workspace files area."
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
