package me.rerere.rikkahub.data.bot

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.DeliverableSourceGuard
import me.rerere.rikkahub.data.files.decodeBoundedUtf8
import me.rerere.rikkahub.data.files.readBoundedBytes
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.subagent.SubAgentProfileResolver
import me.rerere.workspace.WorkspaceSdcardMode
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import kotlin.uuid.Uuid

internal const val MAX_EXPOSED_ARTIFACT_BYTES = 64 * 1024
internal const val MAX_EXPOSED_ARTIFACT_CHARS = 24_000
internal const val MAX_TOTAL_EXPOSED_ARTIFACT_CHARS = 48_000

internal fun isExposedReadableArtifact(artifact: TaskArtifact): Boolean =
    artifact.exposeToParent &&
        !artifact.content.isNullOrBlank() &&
        artifact.type != ArtifactType.IMAGE &&
        artifact.type != ArtifactType.VIDEO &&
        artifact.type != ArtifactType.RIKKA_UI

private fun toolError(error: String, detail: String): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("error", error)
            put("detail", detail)
        }.toString()
    )
)

private fun toolJson(obj: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(obj.toString()))

private const val TRUNCATION_MARKER = "\n...[truncated]"

private fun clipArtifactText(text: String, cap: Int, truncated: Boolean = false): String {
    if (!truncated && text.length <= cap) return text
    if (cap < TRUNCATION_MARKER.length) return ""
    var end = minOf(text.length, cap - TRUNCATION_MARKER.length)
    if (end > 0 && text[end - 1].isHighSurrogate()) end--
    return text.substring(0, end) + TRUNCATION_MARKER
}

internal class ArtifactContentBudget {
    private var remaining = MAX_TOTAL_EXPOSED_ARTIFACT_CHARS

    fun take(artifact: TaskArtifact): String? {
        if (!isExposedReadableArtifact(artifact) || remaining == 0) return null
        val body = clipArtifactText(artifact.content.orEmpty(), minOf(remaining, MAX_EXPOSED_ARTIFACT_CHARS))
        remaining -= body.length
        return body.ifEmpty { null }
    }
}

private fun encodeArtifactMetadata(artifact: TaskArtifact, budget: ArtifactContentBudget): JsonObject = buildJsonObject {
    put("id", artifact.id)
    put("type", artifact.type.wire)
    put("title", artifact.title)
    put("description", artifact.description)
    artifact.uriOrPath?.takeIf { it.isNotBlank() }?.let { put("uri_or_path", it) }
    artifact.mimeType?.takeIf { it.isNotBlank() }?.let { put("mime_type", it) }
    put("expose_to_parent", artifact.exposeToParent)
    budget.take(artifact)?.let { put("content", it) }
    put("created_at_ms", artifact.createdAtMs)
}

private fun encodePendingEscalation(pending: PendingTaskEscalation): JsonObject = buildJsonObject {
    put("id", pending.id)
    put("kind", pending.kind)
    if (pending.question.isNotBlank()) put("question", pending.question)
    if (pending.options.isNotEmpty()) {
        put("options", buildJsonArray { pending.options.forEach { add(it) } })
    }
    if (pending.blockingReason.isNotBlank()) put("blocking_reason", pending.blockingReason)
    pending.suggestedDefault?.let { put("suggested_default", it) }
    put("can_parent_answer", pending.canParentAnswer)
    pending.requestedPack?.let { put("requested_pack", it.wire) }
    pending.targetScope?.let { put("target_scope", it) }
    put("created_at_ms", pending.createdAtMs)
}

/**
 * Runtime tool/readiness snapshot supplied by the host (ChatService) for task introspection.
 * Default only knows the static catalog; ChatService injects live workspace/MCP/Termux state.
 */
data class TaskToolReadiness(
    val availableTools: List<String> = emptyList(),
    val baselineTools: List<String> = CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS.sorted(),
    val packTools: Map<String, List<String>> = emptyMap(),
    val unavailableNotes: List<String> = listOf(
        "workspace_ready=false (PRoot status not supplied by caller)",
        "connected_mcp_tools=0 (MCP status not supplied by caller)",
    ),
    /** True only when the persistent workspace toolchain (WORKSPACE pack) is READY. */
    val workspaceReady: Boolean = false,
    val mcpToolCount: Int = 0,
    /**
     * True only when the task-only temporary scratch shell is actually available right now:
     * active Task Session, global WORKSPACE enabled, bound workspace READY, and the task itself
     * lacks WORKSPACE. Distinct from [workspaceReady].
     */
    val scratchShellAvailable: Boolean = false,
)

internal fun staticTaskToolReadiness(packs: Set<CapabilityPack>): TaskToolReadiness {
    val packTools = packs.associate { it.wire to CapabilityPackCatalog.workerToolsForPack(it) }
    val available = (CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS + packTools.values.flatten())
        .distinct()
        .sorted()
    return TaskToolReadiness(
        availableTools = available,
        baselineTools = CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS.sorted(),
        packTools = packTools,
        unavailableNotes = buildList {
            if (CapabilityPack.WORKSPACE in packs) add("workspace_ready=false (PRoot not verified)")
            if (CapabilityPack.PRIVACY_EXTERNAL in packs) add("connected_mcp_tools=0 (MCP not verified)")
        },
        workspaceReady = false,
        mcpToolCount = 0,
        scratchShellAvailable = false,
    )
}

// =================================================================================================
// Main Bot Orchestration Tools
// =================================================================================================

fun mainBotOrchestrationTools(
    engine: TaskSessionEngine,
    taskSessionRepo: TaskSessionRepository,
    taskArtifactRepo: TaskArtifactRepository,
    escalationCoordinator: TaskEscalationCoordinator,
    workspaceRepo: WorkspaceRepository,
    settingsStore: SettingsStore,
    parentConversationId: Uuid? = MAIN_BOT_CONVERSATION_ID,
    turnRoutingProvider: () -> Pair<Long?, Long?> = { null to null },
    toolReadinessProvider: suspend (packs: Set<CapabilityPack>, taskId: Uuid?) -> TaskToolReadiness =
        { packs, _ -> staticTaskToolReadiness(packs) },
): List<Tool> = listOf(
    taskDispatchTool(engine, settingsStore, parentConversationId, turnRoutingProvider, toolReadinessProvider),
    taskWaitTool(engine, parentConversationId),
    taskListTool(taskSessionRepo),
    taskInspectTool(taskSessionRepo, taskArtifactRepo, toolReadinessProvider),
    taskSteerTool(engine),
    taskAnswerTool(escalationCoordinator),
    taskCancelTool(engine, taskSessionRepo),
    workspaceStatusTool(workspaceRepo, settingsStore),
    workspaceManageTool(workspaceRepo, settingsStore),
)

fun taskWorkerLifecycleTools(
    engine: TaskSessionEngine,
    taskArtifactRepo: TaskArtifactRepository,
    taskConversationId: Uuid,
    taskWorkspaceId: Uuid? = null,
    scratchTmpExporter: (suspend (rootfsPath: String, out: java.io.OutputStream) -> Unit)? = null,
    activeScratchShellProvider: (() -> Boolean)? = null,
): List<Tool> = listOf(
    taskRegisterArtifactTool(
        engine = engine,
        taskArtifactRepo = taskArtifactRepo,
        taskConversationId = taskConversationId,
        taskWorkspaceId = taskWorkspaceId,
        scratchTmpExporter = scratchTmpExporter,
        activeScratchShellProvider = activeScratchShellProvider,
    ),
    taskFailTool(engine, taskConversationId),
    taskAskClarificationTool(engine, taskConversationId),
    taskRequestCapabilityTool(engine, taskConversationId),
)

fun taskDispatchTool(
    engine: TaskSessionEngine,
    settingsStore: SettingsStore,
    parentConversationId: Uuid? = MAIN_BOT_CONVERSATION_ID,
    turnRoutingProvider: () -> Pair<Long?, Long?> = { null to null },
    toolReadinessProvider: suspend (packs: Set<CapabilityPack>, taskId: Uuid?) -> TaskToolReadiness =
        { packs, _ -> staticTaskToolReadiness(packs) },
): Tool {
    val enabledTemplates = runCatching {
        SubAgentProfileResolver.enabledProfiles(
            settingsStore.settingsFlow.value.takeIf { !it.init }?.subAgents.orEmpty(),
        )
    }.getOrDefault(emptyList())

    val description = buildString {
        append(
            "Dispatch an isolated Task Session worker in the background. ALWAYS returns immediately with `task_id` " +
                "(non-blocking), allowing you to dispatch multiple tasks in parallel or in batches. " +
                "The system AUTOMATICALLY forwards the user's recent conversation messages verbatim to the worker " +
                "in `<user_request_verbatim>` — NEVER rewrite, expand, or invent extra constraints, paths, or " +
                "acceptance criteria. Leave `scope_note` empty for normal single-task dispatches; provide a short " +
                "`scope_note` ONLY when splitting into parallel subtasks or narrowing a follow-up. " +
                "Grant the enabled `capability_packs` needed for the task (effective packs = globalEnabledPacks ∩ capability_packs). " +
                "After dispatching tasks, if you have no other immediate work to perform, call `task_wait(task_ids=[...])` " +
                "to wait until all tasks finish or a new user message arrives."
        )
        if (enabledTemplates.isNotEmpty()) {
            appendLine()
            appendLine()
            append("Available task templates (pass name as `template`):\n")
            append(enabledTemplates.joinToString("\n") { tpl ->
                val desc = tpl.description.takeIf { it.isNotBlank() } ?: "custom template"
                "- ${tpl.name}: $desc"
            })
        }
    }

    return Tool(
        name = "task_dispatch",
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("title", buildJsonObject {
                        put("type", "string")
                        put("description", "Short human-readable title for the task status card.")
                    })
                    put("scope_note", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Optional narrow scope boundary ONLY when splitting a request into parallel subtasks " +
                                "or refining a follow-up (e.g. 'Handle only Part A; ignore Part B'). Leave empty for " +
                                "single-task dispatches — the worker already receives the user's verbatim request. " +
                                "Never rewrite user requirements or invent extra checks/paths.",
                        )
                    })
                    put("capability_packs", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject {
                            put("type", "string")
                            put("enum", buildJsonArray {
                                CapabilityPack.entries.forEach { add(it.wire) }
                            })
                        })
                        put(
                            "description",
                            "Enabled capability packs needed for this task: workspace, browser_interact, phone_daily, " +
                                "screen_auto, privacy_external.",
                        )
                    })
                    put("model_tier", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add("fast")
                            add("balanced")
                            add("deep")
                            add("custom")
                        })
                        put(
                            "description",
                            "Semantic model tier: fast (most non-scientific/non-coding tasks not needing deep research, and broad search), " +
                                "balanced (default; most research and coding), or deep (deep architecture, complex analysis, difficult debugging — " +
                                "only when extremely difficult, balanced fell short, or user requests).",
                        )
                    })
                    put("model_override", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional explicit model UUID, provider modelId, or displayName.")
                    })
                    put("template", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional configured TaskTemplate name supplying prompt/pack/tier defaults.")
                    })
                    put("workspace_cwd", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Optional working directory inside the workspace rootfs, e.g. /workspace. " +
                                "Only applies when this task is granted the `workspace` capability pack.",
                        )
                    })
                    put("context_slice", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional recalled memory or earlier pruned facts not present in recent user turns.")
                    })
                    put("context_turns", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Optional number of recent user conversation turns to forward verbatim into " +
                                "<user_request_verbatim> (default 1: only the current user message; range 1..${TaskSessionEngine.MAX_CONTEXT_TURNS}). " +
                                "Increase only when the task directly depends on immediately preceding turns.",
                        )
                    })
                },
                required = listOf("title"),
            )
        },
        execute = { args ->
            val obj = args.jsonObject
            val rawTask = (
                obj["scope_note"]?.jsonPrimitive?.contentOrNull
                    ?: obj["task"]?.jsonPrimitive?.contentOrNull
                    ?: obj["task_brief"]?.jsonPrimitive?.contentOrNull
                ).orEmpty()
            val rawTitle = obj["title"]?.jsonPrimitive?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: rawTask.trim().take(60)

            val rawPackArray = (obj["capability_packs"] ?: obj["requested_packs"])
                ?.let { runCatching { it.jsonArray }.getOrNull() }
            val parsedPacks = linkedSetOf<CapabilityPack>()
            val unknownPacks = mutableListOf<String>()
            rawPackArray?.forEach { elem ->
                val raw = elem.jsonPrimitive.contentOrNull?.trim().orEmpty()
                if (raw.isEmpty()) return@forEach
                val pack = CapabilityPack.fromWire(raw)
                if (pack != null) parsedPacks += pack else unknownPacks += raw
            }
            if (unknownPacks.isNotEmpty()) {
                return@Tool toolError(
                    error = "invalid_capability_pack",
                    detail = "Unknown capability_packs: ${unknownPacks.joinToString(", ")}. " +
                        "Valid values: ${CapabilityPack.entries.joinToString(", ") { it.wire }}",
                )
            }

            val modelTier = obj["model_tier"]?.jsonPrimitive?.contentOrNull
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?.let(ModelTier::fromWire)
            val (activeTgChatId, activeTgReplyToId) = turnRoutingProvider()

            val contextTurns = obj["context_turns"]?.jsonPrimitive?.intOrNull
                ?.coerceIn(1, TaskSessionEngine.MAX_CONTEXT_TURNS)
                ?: TaskSessionEngine.DEFAULT_CONTEXT_TURNS

            val request = TaskDispatchRequest(
                title = rawTitle,
                task = rawTask,
                capabilityPacks = parsedPacks,
                modelTier = modelTier,
                modelOverride = obj["model_override"]?.jsonPrimitive?.contentOrNull,
                templateName = obj["template"]?.jsonPrimitive?.contentOrNull,
                presentationMode = TaskPresentationMode.INTERNAL_REPORT,
                workspaceCwd = obj["workspace_cwd"]?.jsonPrimitive?.contentOrNull,
                contextSlice = obj["context_slice"]?.jsonPrimitive?.contentOrNull,
                contextTurns = contextTurns,
                targetTelegramChatId = activeTgChatId,
                replyToTelegramMessageId = activeTgReplyToId,
            )

            when (val outcome = engine.dispatch(parentConversationId, request)) {
                is DispatchOutcome.Rejected -> toolError(outcome.error, outcome.detail)
                is DispatchOutcome.Dispatched -> {
                    val s = outcome.session
                    val readiness = runCatching { toolReadinessProvider(s.grantedPacks, s.conversationId) }
                        .getOrDefault(staticTaskToolReadiness(s.grantedPacks))
                    toolJson(buildJsonObject {
                        put("task_id", s.conversationId.toString())
                        put("title", s.title)
                        put("status", s.status.wire)
                        put("model_tier", s.modelTier.wire)
                        s.resolvedModelId?.let { put("resolved_model_id", it.toString()) }
                        put("granted_packs", buildJsonArray {
                            s.grantedPacks.sortedBy { it.wire }.forEach { add(it.wire) }
                        })
                        put("run_in_background", true)
                        put("workspace_ready", readiness.workspaceReady)
                        put("scratch_shell_available", readiness.scratchShellAvailable)
                        put("connected_mcp_tools", readiness.mcpToolCount)
                        put("available_tools", buildJsonArray {
                            readiness.availableTools.forEach { add(it) }
                        })
                        if (readiness.unavailableNotes.isNotEmpty()) {
                            put("unavailable", buildJsonArray {
                                readiness.unavailableNotes.forEach { add(it) }
                            })
                        }
                    })
                }
            }
        },
    )
}

fun taskWaitTool(
    engine: TaskSessionEngine,
    parentConversationId: Uuid? = MAIN_BOT_CONVERSATION_ID,
): Tool = Tool(
    name = "task_wait",
    description = "Wait in an idle state until ALL specified background tasks finish (succeeded/failed/cancelled), " +
        "a waited task requests parent-answerable clarification, or a new user message arrives. " +
        "Call this whenever tasks are running and you have no other immediate work to do.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_ids", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "List of task_id UUIDs to wait for.")
                })
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional single task_id UUID shorthand when waiting for one task.")
                })
            },
            required = emptyList(),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val rawIds = buildList {
            obj["task_ids"]?.let { runCatching { it.jsonArray }.getOrNull() }?.forEach { elem ->
                elem.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
            obj["task_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }.distinct()

        if (rawIds.isEmpty()) {
            return@Tool toolError("missing_task_ids", "Provide at least one task_id in `task_ids`.")
        }
        val parsedIds = mutableListOf<Uuid>()
        for (raw in rawIds) {
            val uuid = runCatching { Uuid.parse(raw) }.getOrNull()
                ?: return@Tool toolError("invalid_task_id", "Invalid task_id UUID: $raw")
            parsedIds += uuid
        }

        val waitResult = engine.awaitTasks(
            parentConversationId = parentConversationId ?: MAIN_BOT_CONVERSATION_ID,
            taskIds = parsedIds,
        )
        if (waitResult.error != null) {
            return@Tool toolError(waitResult.error, waitResult.detail ?: waitResult.error)
        }
        val budget = ArtifactContentBudget()
        toolJson(buildJsonObject {
            put("reason", waitResult.reason)
            put("tasks", buildJsonArray {
                waitResult.tasks.forEach { snap ->
                    addJsonObject {
                        put("task_id", snap.taskId.toString())
                        put("title", snap.title)
                        put("status", snap.status.wire)
                        snap.summary?.let { put("summary", it) }
                        if (snap.artifacts.isNotEmpty()) {
                            put("artifacts", buildJsonArray {
                                snap.artifacts.forEach { add(encodeArtifactMetadata(it, budget)) }
                            })
                        }
                        snap.pendingEscalation?.let { put("pending_escalation", encodePendingEscalation(it)) }
                    }
                }
            })
        })
    },
)

fun taskListTool(taskSessionRepo: TaskSessionRepository): Tool = Tool(
    name = "task_list",
    description = "List active or recent Task Sessions with status, model_tier, trip_count, and pending escalation summary.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("active_only", buildJsonObject {
                    put("type", "boolean")
                    put("description", "When true, return only queued/running/awaiting tasks.")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Max tasks to return (default 20, max 100).")
                })
            },
            required = emptyList(),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val activeOnly = obj["active_only"]?.jsonPrimitive?.booleanOrNull ?: false
        val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: 20).coerceIn(1, 100)
        val tasks = taskSessionRepo.listTasks(limit = if (activeOnly) 100 else limit)
            .let { list -> if (activeOnly) list.filter { it.status.isActive }.take(limit) else list }

        toolJson(buildJsonObject {
            put("count", tasks.size)
            put("tasks", buildJsonArray {
                tasks.forEach { task ->
                    addJsonObject {
                        put("task_id", task.conversationId.toString())
                        put("title", task.title)
                        put("status", task.status.wire)
                        put("model_tier", task.modelTier.wire)
                        put("trigger_source", task.triggerSource.wire)
                        put("trip_count", task.tripCount)
                        put("granted_packs", buildJsonArray {
                            task.grantedPacks.sortedBy { it.wire }.forEach { add(it.wire) }
                        })
                        if (task.oneTimeExceptionPacks.isNotEmpty()) {
                            put("one_time_packs", buildJsonArray {
                                task.oneTimeExceptionPacks.sortedBy { it.wire }.forEach { add(it.wire) }
                            })
                        }
                        put("updated_at_ms", task.updatedAtMs)
                        task.pendingEscalation?.let { put("pending_escalation", encodePendingEscalation(it)) }
                    }
                }
            })
        })
    },
)

fun taskInspectTool(
    taskSessionRepo: TaskSessionRepository,
    taskArtifactRepo: TaskArtifactRepository,
    toolReadinessProvider: suspend (packs: Set<CapabilityPack>, taskId: Uuid?) -> TaskToolReadiness =
        { packs, _ -> staticTaskToolReadiness(packs) },
): Tool = Tool(
    name = "task_inspect",
    description = "Inspect a Task Session's summary, status, granted packs, progress, and artifact metadata " +
        "(never dumps raw full logs or raw HTML). `workspace_ready` and `workspace_cwd` only apply when the " +
        "task is granted the `workspace` capability pack.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "UUID of the Task Session to inspect.")
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = { args ->
        val rawId = args.jsonObject["task_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return@Tool toolError("invalid_task_id", "task_id is required")
        val taskId = runCatching { Uuid.parse(rawId) }.getOrNull()
            ?: return@Tool toolError("invalid_task_id", "task_id is not a valid UUID: $rawId")

        val session = taskSessionRepo.getById(taskId)
            ?: return@Tool toolError("unknown_task_id", "No task session found with id $rawId")
        if (session.sessionKind != SessionKind.TASK) {
            return@Tool toolError(
                "not_a_task_session",
                "Conversation $rawId is '${session.sessionKind.wire}', not a task session",
            )
        }
        val artifacts = taskArtifactRepo.listForTask(taskId)
        val readiness = runCatching { toolReadinessProvider(session.grantedPacks, session.conversationId) }
            .getOrDefault(staticTaskToolReadiness(session.grantedPacks))

        toolJson(buildJsonObject {
            put("task_id", session.conversationId.toString())
            put("title", session.title)
            put("status", session.status.wire)
            put("model_tier", session.modelTier.wire)
            session.resolvedModelId?.let { put("resolved_model_id", it.toString()) }
            put("trigger_source", session.triggerSource.wire)
            put("presentation_mode", session.presentationMode.wire)
            put("granted_packs", buildJsonArray {
                session.grantedPacks.sortedBy { it.wire }.forEach { add(it.wire) }
            })
            if (session.oneTimeExceptionPacks.isNotEmpty()) {
                put("one_time_packs", buildJsonArray {
                    session.oneTimeExceptionPacks.sortedBy { it.wire }.forEach { add(it.wire) }
                })
            }
            session.workspaceCwd?.let { put("workspace_cwd", it) }
            if (session.workspaceCwd != null && CapabilityPack.WORKSPACE !in session.grantedPacks) {
                put("workspace_cwd_note", "Only applied when the workspace capability pack is granted.")
            }
            put("trip_count", session.tripCount)
            put("tokens_in", session.tokensIn)
            put("tokens_out", session.tokensOut)
            put("created_at_ms", session.createdAtMs)
            put("updated_at_ms", session.updatedAtMs)
            session.finishedAtMs?.let { put("finished_at_ms", it) }
            session.summary?.let { put("summary", it) }
            session.pendingEscalation?.let { put("pending_escalation", encodePendingEscalation(it)) }
            put("workspace_ready", readiness.workspaceReady)
            put("scratch_shell_available", readiness.scratchShellAvailable)
            put("connected_mcp_tools", readiness.mcpToolCount)
            put("available_tools", buildJsonArray {
                readiness.availableTools.forEach { add(it) }
            })
            if (readiness.unavailableNotes.isNotEmpty()) {
                put("unavailable", buildJsonArray {
                    readiness.unavailableNotes.forEach { add(it) }
                })
            }
            put("artifacts", buildJsonArray {
                val budget = ArtifactContentBudget()
                artifacts.forEach { add(encodeArtifactMetadata(it, budget)) }
            })
        })
    },
)

fun taskSteerTool(engine: TaskSessionEngine): Tool = Tool(
    name = "task_steer",
    description = "Inject mid-run guidance into a running Task Session (or resume a finished Task Session with follow-up instructions).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "UUID of the target Task Session.")
                })
                put("message", buildJsonObject {
                    put("type", "string")
                    put("description", "Guidance or follow-up instruction to inject into the task.")
                })
            },
            required = listOf("task_id", "message"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val rawId = obj["task_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return@Tool toolError("invalid_task_id", "task_id is required")
        val taskId = runCatching { Uuid.parse(rawId) }.getOrNull()
            ?: return@Tool toolError("invalid_task_id", "task_id is not a valid UUID: $rawId")
        val message = obj["message"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@Tool toolError("invalid_message", "message must not be blank")

        when (val outcome = engine.steerTaskDetailed(taskId, message)) {
            is SteerTaskOutcome.Steered -> toolJson(buildJsonObject {
                put("ok", true)
                put("task_id", rawId)
            })
            is SteerTaskOutcome.Rejected -> toolError(outcome.error, outcome.detail)
        }
    },
)

fun taskAnswerTool(escalationCoordinator: TaskEscalationCoordinator): Tool = Tool(
    name = "task_answer",
    description = "Answer a suspended Task Session's `task_ask_clarification` directly when you already know the answer from long-term memory or conversation context.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "UUID of the suspended Task Session awaiting clarification.")
                })
                put("answer", buildJsonObject {
                    put("type", "string")
                    put("description", "Clear, direct answer to resume the suspended task.")
                })
                put("escalation_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional pending escalation id; rejects stale cards for a newer question.")
                })
            },
            required = listOf("task_id", "answer"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val rawId = obj["task_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return@Tool toolError("invalid_task_id", "task_id is required")
        val taskId = runCatching { Uuid.parse(rawId) }.getOrNull()
            ?: return@Tool toolError("invalid_task_id", "task_id is not a valid UUID: $rawId")
        val answer = obj["answer"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@Tool toolError("invalid_answer", "answer must not be blank")

        val expectedEscalationId = obj["escalation_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }

        val pending = escalationCoordinator.getPending(taskId)
        if (pending != null && pending.kind == TaskEscalationCoordinator.KIND_CLARIFICATION && !pending.canParentAnswer) {
            return@Tool toolError(
                error = "user_decision_required",
                detail = "This clarification explicitly requires the user's direct answer (can_parent_answer=false); Main Bot cannot answer on the user's behalf.",
            )
        }

        val resolved = escalationCoordinator.resolveAnswer(
            taskConversationId = taskId,
            answer = answer,
            answeredByParent = true,
            expectedEscalationId = expectedEscalationId,
        )
        if (!resolved) {
            return@Tool toolError(
                error = "no_pending_clarification",
                detail = "Task $rawId is not currently awaiting a matching parent-answerable clarification.",
            )
        }
        toolJson(buildJsonObject {
            put("ok", true)
            put("task_id", rawId)
            put("answered_by_parent", true)
        })
    },
)

fun taskCancelTool(
    engine: TaskSessionEngine,
    taskSessionRepo: TaskSessionRepository,
): Tool = Tool(
    name = "task_cancel",
    description = "Cancel a running or awaiting Task Session and clear any pending escalations. Only TASK sessions can be cancelled; Main Bot and scratchpad sessions are rejected.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task_id", buildJsonObject {
                    put("type", "string")
                    put("description", "UUID of the Task Session to cancel.")
                })
            },
            required = listOf("task_id"),
        )
    },
    execute = { args ->
        val rawId = args.jsonObject["task_id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return@Tool toolError("invalid_task_id", "task_id is required")
        val taskId = runCatching { Uuid.parse(rawId) }.getOrNull()
            ?: return@Tool toolError("invalid_task_id", "task_id is not a valid UUID: $rawId")

        val session = taskSessionRepo.getById(taskId)
            ?: return@Tool toolError("unknown_task_id", "No task session found with id $rawId")
        if (session.sessionKind != SessionKind.TASK) {
            return@Tool toolError(
                "not_a_task_session",
                "Conversation $rawId is '${session.sessionKind.wire}', not a task session",
            )
        }
        val cancelled = engine.cancelTask(taskId)
        toolJson(buildJsonObject {
            put("ok", cancelled)
            put("task_id", rawId)
        })
    },
)

fun workspaceStatusTool(
    workspaceRepo: WorkspaceRepository,
    settingsStore: SettingsStore,
): Tool = Tool(
    name = "workspace_status",
    description = "Inspect PRoot workspace status: default workspace id/name, shell readiness, sdcard mount mode, active background processes, and top-level directory summary.",
    needsApproval = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("workspace_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional workspace ID; defaults to the Bot's bound workspace or first workspace.")
                })
            },
            required = emptyList(),
        )
    },
    execute = { args ->
        val requestedId = args.jsonObject["workspace_id"]?.jsonPrimitive?.contentOrNull?.trim()
        val settings = try {
            settingsStore.awaitLoadedSettings().takeIf { !it.init }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        } ?: return@Tool toolError(
            error = "settings_unavailable",
            detail = "Settings are unavailable; cannot resolve workspace authorization.",
        )
        val allWorkspaces = workspaceRepo.getAll()
        val target = resolveTargetWorkspace(requestedId, allWorkspaces, settings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }?.workspaceId?.toString())

        if (target == null) {
            return@Tool toolJson(buildJsonObject {
                put("proot_setup_completed", settings.prootSetupCompleted)
                put("workspaces_count", allWorkspaces.size)
                put("workspace_found", false)
                put("detail", if (requestedId != null) "Workspace not found: $requestedId" else "No workspace created yet.")
            })
        }

        val sdcardMode = runCatching { workspaceRepo.effectiveSdcardMode(target).name }.getOrDefault(target.sdcardMode)
        val sharedDirEnabled = runCatching { workspaceRepo.isSharedDirEnabled(target.id) }.getOrDefault(false)
        val processes = runCatching { workspaceRepo.listBackground(target.id) }.getOrDefault(emptyList())
        val topEntries = runCatching {
            workspaceRepo.listFiles(target.id, WorkspaceStorageArea.FILES, "", limit = 100)
        }.getOrDefault(emptyList())

        val fileCount = topEntries.count { !it.isDirectory }
        val dirCount = topEntries.count { it.isDirectory }
        val totalListedBytes = topEntries.filter { !it.isDirectory }.sumOf { it.sizeBytes }

        toolJson(buildJsonObject {
            put("proot_setup_completed", settings.prootSetupCompleted)
            put("workspaces_count", allWorkspaces.size)
            put("workspace_found", true)
            put("workspace", buildJsonObject {
                put("id", target.id)
                put("name", target.name)
                put("shell_status", target.shellStatus)
                put("shell_ready", target.shellStatus == WorkspaceShellStatus.READY.name)
                put("sdcard_mode", sdcardMode)
                put("shared_dir_enabled", sharedDirEnabled)
                put("shell_compatibility_mode", target.shellCompatibilityMode)
            })
            put("background_processes_count", processes.size)
            put("running_background_count", processes.count { it.running })
            put("background_processes", buildJsonArray {
                processes.forEach { proc ->
                    addJsonObject {
                        put("id", proc.id)
                        put("command", proc.command)
                        put("cwd", proc.cwd)
                        put("running", proc.running)
                        proc.exitCode?.let { put("exit_code", it) }
                        put("started_at_ms", proc.startedAtMillis)
                    }
                }
            })
            put("directory_summary", buildJsonObject {
                put("root_path", "/workspace")
                put("listed_entries", topEntries.size)
                put("directories", dirCount)
                put("files", fileCount)
                put("listed_files_bytes", totalListedBytes)
                put("sample_entries", buildJsonArray {
                    topEntries.take(20).forEach { entry ->
                        addJsonObject {
                            put("name", entry.name)
                            put("path", "/workspace/${entry.path.trimStart('/')}")
                            put("is_directory", entry.isDirectory)
                            put("size_bytes", entry.sizeBytes)
                        }
                    }
                })
            })
        })
    },
)

fun workspaceManageTool(
    workspaceRepo: WorkspaceRepository,
    settingsStore: SettingsStore,
): Tool = Tool(
    name = "workspace_manage",
    description = "Safely manage workspace processes and directories. Supported actions: list_processes, kill_process, clean_tmp, create_dir, list_dir. " +
        "/tmp is cleared on app restart and by clean_tmp; /workspace is persistent and never touched by clean_tmp. " +
        "Deliberately refuses modifying sdcard_mode without explicit human approval in Settings.",
    needsApproval = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("list_processes")
                        add("kill_process")
                        add("clean_tmp")
                        add("create_dir")
                        add("list_dir")
                    })
                })
                put("workspace_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional workspace ID; defaults to the Bot's bound workspace.")
                })
                put("process_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Required for kill_process (e.g. bg_1).")
                })
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Relative path under /workspace (or /workspace/...) for create_dir / list_dir.")
                })
            },
            required = listOf("action"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val action = obj["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return@Tool toolError("invalid_action", "action is required")

        // Security floor: never permit silent sdcardMode changes/upgrades to READ_WRITE via tool calls.
        if (action.contains("sdcard") || obj.containsKey("sdcard_mode") || obj.containsKey("sdcardMode")) {
            return@Tool toolError(
                error = "human_approval_required",
                detail = "Changing workspace sdcard_mode (especially upgrading to READ_WRITE) requires explicit human approval in Workspace Settings and cannot be performed by tools.",
            )
        }

        val requestedId = obj["workspace_id"]?.jsonPrimitive?.contentOrNull?.trim()
        val settings = try {
            settingsStore.awaitLoadedSettings().takeIf { !it.init }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        } ?: return@Tool toolError(
            error = "settings_unavailable",
            detail = "Settings are unavailable; cannot resolve workspace authorization.",
        )
        val allWorkspaces = workspaceRepo.getAll()
        val target = resolveTargetWorkspace(
            requestedId = requestedId,
            workspaces = allWorkspaces,
            defaultWorkspaceId = settings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }?.workspaceId?.toString(),
        ) ?: return@Tool toolError(
            error = "workspace_not_found",
            detail = requestedId?.let { "Workspace not found: $it" } ?: "No workspace available.",
        )

        when (action) {
            "list_processes" -> {
                val processes = workspaceRepo.listBackground(target.id)
                toolJson(buildJsonObject {
                    put("workspace_id", target.id)
                    put("count", processes.size)
                    put("processes", buildJsonArray {
                        processes.forEach { proc ->
                            addJsonObject {
                                put("id", proc.id)
                                put("command", proc.command)
                                put("cwd", proc.cwd)
                                put("running", proc.running)
                                proc.exitCode?.let { put("exit_code", it) }
                                put("started_at_ms", proc.startedAtMillis)
                                put("stdout_tail", proc.stdout.takeLast(500))
                                put("stderr_tail", proc.stderr.takeLast(500))
                            }
                        }
                    })
                })
            }

            "kill_process" -> {
                val processId = obj["process_id"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@Tool toolError("invalid_process_id", "process_id is required for kill_process")
                val killed = workspaceRepo.killBackground(target.id, processId)
                toolJson(buildJsonObject {
                    put("ok", killed)
                    put("workspace_id", target.id)
                    put("process_id", processId)
                })
            }

            "clean_tmp" -> {
                val cleaned = runCatching { workspaceRepo.clearGuestTempDir(target.id) }.getOrDefault(false)
                toolJson(buildJsonObject {
                    put("ok", cleaned)
                    put("workspace_id", target.id)
                    put("cleared_path", "/tmp")
                    put("kept", "/workspace")
                })
            }

            "create_dir" -> {
                val rawPath = obj["path"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: return@Tool toolError("invalid_path", "path is required for create_dir")
                val relPath = normalizeWorkspaceRelativePath(rawPath)
                    ?: return@Tool toolError(
                        error = "invalid_path",
                        detail = "path must stay inside /workspace without '..' traversal: $rawPath",
                    )
                if (target.shellStatus != WorkspaceShellStatus.READY.name) {
                    return@Tool toolError(
                        error = "workspace_not_ready",
                        detail = "PRoot shell is not ready (status=${target.shellStatus}); initialize workspace rootfs first.",
                    )
                }
                val absPath = if (relPath.isEmpty()) "/workspace" else "/workspace/$relPath"
                try {
                    workspaceRepo.createFolderInRootfs(target.id, absPath)
                } catch (err: Throwable) {
                    return@Tool toolError(
                        error = "create_dir_failed",
                        detail = err.message?.takeIf { it.isNotBlank() }
                            ?: "${err::class.simpleName}: create_dir failed",
                    )
                }
                toolJson(buildJsonObject {
                    put("ok", true)
                    put("workspace_id", target.id)
                    put("path", absPath)
                })
            }

            "list_dir" -> {
                val rawPath = obj["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val relPath = normalizeWorkspaceRelativePath(rawPath)
                    ?: return@Tool toolError(
                        error = "invalid_path",
                        detail = "path must stay inside /workspace without '..' traversal: $rawPath",
                    )
                val entries = workspaceRepo.listFiles(
                    id = target.id,
                    area = WorkspaceStorageArea.FILES,
                    path = relPath,
                    limit = 100,
                )
                val displayPath = if (relPath.isEmpty()) "/workspace" else "/workspace/$relPath"
                toolJson(buildJsonObject {
                    put("workspace_id", target.id)
                    put("path", displayPath)
                    put("count", entries.size)
                    put("entries", buildJsonArray {
                        entries.forEach { entry ->
                            addJsonObject {
                                put("name", entry.name)
                                put("path", "/workspace/${entry.path.trimStart('/')}")
                                put("is_directory", entry.isDirectory)
                                put("size_bytes", entry.sizeBytes)
                                put("updated_at_ms", entry.updatedAt)
                            }
                        }
                    })
                })
            }

            else -> toolError(
                error = "unknown_action",
                detail = "Unsupported action '$action'. Supported: list_processes, kill_process, clean_tmp, create_dir, list_dir.",
            )
        }
    },
)

// =================================================================================================
// Task Worker Lifecycle Tools (ONLY exposed inside isolated TASK sessions)
// =================================================================================================

private val WORKER_ALLOWED_ARTIFACT_TYPES: List<ArtifactType> = listOf(
    ArtifactType.FILE,
    ArtifactType.IMAGE,
    ArtifactType.VIDEO,
    ArtifactType.URL,
    ArtifactType.TEXT,
)

fun taskRegisterArtifactTool(
    engine: TaskSessionEngine,
    taskArtifactRepo: TaskArtifactRepository,
    taskConversationId: Uuid,
    taskWorkspaceId: Uuid? = null,
    appFilesDirOverride: java.io.File? = null,
    appCacheDirOverride: java.io.File? = null,
    primaryStorageRootOverride: java.io.File? = null,
    rootfsExporter: (suspend (workspaceId: String, rootfsPath: String, out: java.io.OutputStream) -> Unit)? = null,
    scratchTmpExporter: (suspend (rootfsPath: String, out: java.io.OutputStream) -> Unit)? = null,
    globalPacksProvider: (() -> Set<CapabilityPack>)? = null,
    activeScratchShellProvider: (() -> Boolean)? = null,
): Tool = Tool(
    name = "task_register_artifact",
    description = "Register a deliverable or factual-evidence artifact (file, image, video, url, or text) so the user " +
        "can access deliverables via <artifact id=\"...\" /> and the Main Bot can directly verify readable factual " +
        "evidence in your task report. Proactively register key evidence (source excerpts/URLs, structured tables, " +
        "parsed text extracts, command/test verification logs) with `expose_to_parent = true` on non-trivial tasks. " +
        "Classify report-style Markdown documents (research reports, analyses, summaries, proposals, briefings, notes, " +
        "evidence logs) as `type = \"text\"` (with `mime_type = \"text/markdown\"`, passing inline `content` or " +
        "a `/tmp/*.md` path) — NEVER as `type = \"file\"`. Reserve `type = \"file\"` for source code, HTML pages, " +
        "data exports (CSV/JSON/XLSX), binary deliverables (PDF/DOCX/archives), or persistent workspace files. " +
        "Files written under `/tmp` resolve against the active shell: the temporary scratch shell's isolated `/tmp` " +
        "while it is active, otherwise the bound workspace rootfs `/tmp`. Scratch `/tmp` files are NOT migrated when " +
        "the `workspace` pack is granted later — register them with this tool before the turn ends. " +
        "NEVER set `expose_to_parent = true` on binary files (convert binary data such as Excel/PDF to readable text " +
        "in `/tmp` using tools like openpyxl/python3 first).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("type", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        WORKER_ALLOWED_ARTIFACT_TYPES.forEach { add(it.wire) }
                    })
                    put(
                        "description",
                        "Artifact type: text (for report-style Markdown, analyses, summaries, briefings, notes), " +
                            "file (for source code, HTML, data exports, binary documents, or workspace files), " +
                            "image, video, or url.",
                    )
                })
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Concise human-readable title for the deliverable.")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional short summary of what this artifact contains.")
                })
                put("uri_or_path", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "File path or URL: `/workspace/...`, `/tmp/...`, `/sdcard/...`, SAF `content://...`, " +
                            "or `https://...`.",
                    )
                })
                put("content", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional inline readable text content (primarily for `text` artifacts).")
                })
                put("mime_type", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional MIME type (e.g. text/markdown, text/csv, application/pdf).")
                })
                put("expose_to_parent", buildJsonObject {
                    put("type", "boolean")
                    put(
                        "description",
                        "When true, the artifact's readable text content is embedded directly into the task report " +
                            "seen by the Main Bot (binary files are never exposed). Default false. Recommended `true` " +
                            "for readable factual evidence, research notes, extracted tables, and verification outputs " +
                            "that help the Main Bot verify claims directly; for binary files (e.g. .xlsx, .pdf), " +
                            "convert needed data to readable text in `/tmp` first.",
                    )
                })
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional short label slug appended to the generated artifact ID.")
                })
            },
            required = listOf("type", "title"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val typeWire = obj["type"].primitiveTextOrNull()?.trim().orEmpty()
        if (typeWire.equals("rikka_ui", ignoreCase = true) || typeWire.equals("rikka-ui", ignoreCase = true)) {
            return@Tool toolError(
                error = "invalid_artifact_type",
                detail = "Unsupported artifact type '$typeWire'. Valid types: file, image, video, url, text.",
            )
        }
        val now = System.currentTimeMillis()
        val parsed = parseArtifactsStrict(
            raw = buildJsonArray { add(obj) },
            taskConversationId = taskConversationId,
            nowMs = now,
        )
        if (parsed.rejectedReasons.isNotEmpty() || parsed.artifacts.isEmpty()) {
            return@Tool toolError(
                error = "invalid_artifact",
                detail = parsed.rejectedReasons.joinToString("; ").ifEmpty { "Malformed artifact payload." },
            )
        }
        val koin = runCatching { org.koin.java.KoinJavaComponent.getKoin() }.getOrNull()
        val koinSettingsStore = koin?.let { runCatching { it.get<SettingsStore>() }.getOrNull() }
        val liveGlobalPacks = when {
            globalPacksProvider != null -> globalPacksProvider.invoke()
            koinSettingsStore != null -> {
                val loaded = try {
                    koinSettingsStore.awaitLoadedSettings().takeIf { !it.init }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    null
                } ?: return@Tool toolError(
                    error = "settings_unavailable",
                    detail = "Settings are unavailable; cannot verify capability authorization.",
                )
                loaded.enabledCapabilityPacks
            }
            else -> emptySet()
        }
        val livePacks = engine.resolveLiveAuthorizedPacks(taskConversationId, liveGlobalPacks)
        val hasWorkspaceAccess = CapabilityPack.WORKSPACE in livePacks
        val workspaceSdcardMounted = if (hasWorkspaceAccess && taskWorkspaceId != null) {
            runCatching {
                val repo = koin?.get<WorkspaceRepository>()
                val ws = repo?.getById(taskWorkspaceId.toString())
                ws != null && repo.effectiveSdcardMode(ws) != WorkspaceSdcardMode.NONE
            }.getOrDefault(false)
        } else {
            false
        }
        val hasSafAccess = CapabilityPack.PHONE_DAILY in livePacks

        val staging = stageAndSanitizeArtifactsStrict(
            artifacts = parsed.artifacts,
            taskConversationId = taskConversationId,
            taskWorkspaceId = taskWorkspaceId,
            hasWorkspaceAccess = hasWorkspaceAccess,
            hasSdcardAccess = hasSafAccess || workspaceSdcardMounted,
            hasSafAccess = hasSafAccess,
            ownsAttachment = { path -> engine.ownsTaskAttachment(taskConversationId, path) },
            appFilesDirOverride = appFilesDirOverride,
            appCacheDirOverride = appCacheDirOverride,
            primaryStorageRootOverride = primaryStorageRootOverride,
            rootfsExporter = rootfsExporter,
            scratchTmpExporter = scratchTmpExporter,
            scratchTmpActive = activeScratchShellProvider?.invoke(),
        )
        if (staging.rejectedReasons.isNotEmpty() || staging.staged.isEmpty()) {
            return@Tool toolError(
                error = "artifact_rejected",
                detail = staging.rejectedReasons.joinToString("; ").ifEmpty { "Artifact failed validation." },
            )
        }
        val saved = staging.staged.single()
        taskArtifactRepo.save(saved)
        toolJson(buildJsonObject {
            put("ok", true)
            put("artifact_id", saved.id)
            put("type", saved.type.wire)
            put("title", saved.title)
            saved.uriOrPath?.let { put("uri_or_path", it) }
            put("expose_to_parent", saved.exposeToParent)
            if (staging.warnings.isNotEmpty()) {
                put("warnings", buildJsonArray { staging.warnings.forEach { add(it) } })
            }
        })
    },
)

fun taskFailTool(
    engine: TaskSessionEngine,
    taskConversationId: Uuid,
): Tool = Tool(
    name = "task_fail",
    description = "Explicitly mark this task as FAILED when it cannot be completed due to an unrecoverable error, " +
        "denied capability, or missing prerequisite. After calling `task_fail`, stop without redundant wrap-up prose. " +
        "Do not call this for successful tasks — for normal completion, simply write your verified plain Markdown " +
        "summary directly as your final reply.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("reason", buildJsonObject {
                    put("type", "string")
                    put("description", "Clear, verified explanation of why the task failed and what was attempted.")
                })
                put("suggested_memories", buildJsonObject {
                    put("type", "array")
                    put("description", "Rarely needed: ultra-brief long-term user facts ONLY. Omit in almost all tasks.")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("content", buildJsonObject { put("type", "string") })
                            put("category", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray {
                                    MemoryCategory.entries.forEach { add(it.wire) }
                                })
                            })
                            put("pinned", buildJsonObject { put("type", "boolean") })
                        })
                        put("required", buildJsonArray { add("content") })
                    })
                })
            },
            required = listOf("reason"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@Tool toolError("invalid_reason", "reason is required and must not be blank")
        val now = System.currentTimeMillis()
        // The engine attaches this turn's registered artifacts when finalizing the failure.
        val suggestedMemories = parseSuggestedMemories(obj["suggested_memories"])
        engine.recordTaskReport(
            taskConversationId = taskConversationId,
            payload = TaskReportPayload(
                status = TaskSessionStatus.FAILED,
                summary = reason,
                suggestedMemories = suggestedMemories,
                submittedAtMs = now,
            ),
        )
        toolJson(buildJsonObject {
            put("ok", true)
            put("status", TaskSessionStatus.FAILED.wire)
        })
    },
)

fun taskAskClarificationTool(
    engine: TaskSessionEngine,
    taskConversationId: Uuid,
): Tool = Tool(
    name = "task_ask_clarification",
    description = "Suspend this task and ask for clarification when blocked by genuine ambiguity, missing preferences, or an irreversible choice.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("question", buildJsonObject {
                    put("type", "string")
                    put("description", "Clear, specific question to resolve the blocker.")
                })
                put("options", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Optional concise answer choices.")
                })
                put("blocking_reason", buildJsonObject {
                    put("type", "string")
                    put("description", "Why you cannot proceed safely without this answer.")
                })
                put("suggested_default", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional sensible default recommendation.")
                })
                put("can_parent_answer", buildJsonObject {
                    put("type", "boolean")
                    put("description", "True (default) if Main Bot may already know from memory/context; false if direct user confirmation is needed.")
                })
            },
            required = listOf("question", "blocking_reason"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val question = obj["question"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@Tool toolError("invalid_question", "question is required")
        val blockingReason = obj["blocking_reason"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@Tool toolError("invalid_blocking_reason", "blocking_reason is required")
        val options = obj["options"]?.let { runCatching { it.jsonArray }.getOrNull() }
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
            ?: emptyList()
        val suggestedDefault = obj["suggested_default"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val canParentAnswer = obj["can_parent_answer"]?.jsonPrimitive?.booleanOrNull ?: true

        val escalation = PendingTaskEscalation(
            id = "esc_${Uuid.random().toString().replace("-", "").take(8)}",
            kind = TaskEscalationCoordinator.KIND_CLARIFICATION,
            question = question,
            options = options,
            blockingReason = blockingReason,
            suggestedDefault = suggestedDefault,
            canParentAnswer = canParentAnswer,
            createdAtMs = System.currentTimeMillis(),
        )

        when (val resolution = engine.handleClarificationEscalation(taskConversationId, escalation)) {
            is EscalationResolution.Answered -> toolJson(buildJsonObject {
                put("status", "answered")
                put("answer", resolution.answer)
                put("answered_by_parent", resolution.answeredByParent)
            })

            is EscalationResolution.Cancelled -> toolJson(buildJsonObject {
                put("status", "cancelled")
                put("reason", resolution.reason)
            })

            is EscalationResolution.CapabilityDecision -> toolJson(buildJsonObject {
                put("status", if (resolution.approved) "approved" else "denied")
                resolution.note?.let { put("note", it) }
            })
        }
    },
)

fun taskRequestCapabilityTool(
    engine: TaskSessionEngine,
    taskConversationId: Uuid,
): Tool = Tool(
    name = "task_request_capability",
    description = "Request an additional capability pack when required work falls outside your granted packs. Suspends while waiting for approval; once approved, new tools activate on your next step. Scratch shell /tmp files are NOT migrated when workspace is granted — register them with task_register_artifact before requesting workspace or before the turn ends.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("requested_pack", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        CapabilityPack.entries.forEach { add(it.wire) }
                    })
                    put("description", "Exact capability pack needed: workspace, browser_interact, phone_daily, screen_auto, or privacy_external.")
                })
                put("reason", buildJsonObject {
                    put("type", "string")
                    put("description", "Concise justification for why this pack is needed.")
                })
                put("target_scope", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional narrow scope (e.g. target domain, directory, app, or action).")
                })
            },
            required = listOf("requested_pack", "reason"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val packRaw = obj["requested_pack"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return@Tool toolError("invalid_pack", "requested_pack is required")
        val pack = CapabilityPack.fromWire(packRaw)
            ?: return@Tool toolError(
                error = "invalid_pack",
                detail = "Unknown capability pack '$packRaw'. Valid values: ${CapabilityPack.entries.joinToString(", ") { it.wire }}",
            )
        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@Tool toolError("invalid_reason", "reason is required")
        val targetScope = obj["target_scope"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

        when (
            val resolution = engine.handleCapabilityEscalation(
                taskConversationId = taskConversationId,
                requestedPack = pack,
                reason = reason,
                targetScope = targetScope,
            )
        ) {
            is EscalationResolution.CapabilityDecision -> toolJson(buildJsonObject {
                put("status", if (resolution.approved) "approved" else "denied")
                put("requested_pack", pack.wire)
                put("grant_globally", resolution.grantGlobally)
                resolution.note?.let { put("note", it) }
                put(
                    "message",
                    if (resolution.approved) {
                        if (pack == CapabilityPack.WORKSPACE) {
                            "Capability pack '${pack.wire}' is now active and its tools are available on your next " +
                                "step. Files still in the temporary scratch shell's /tmp are NOT migrated to " +
                                "/workspace — register them with task_register_artifact before the turn ends; the " +
                                "scratch shell is no longer mounted while workspace tools are active."
                        } else {
                            "Capability pack '${pack.wire}' is now active and its tools are available on your next step."
                        }
                    } else {
                        "Capability pack '${pack.wire}' was denied. Continue without it or call task_fail if blocked."
                    },
                )
            })

            is EscalationResolution.Cancelled -> toolJson(buildJsonObject {
                put("status", "cancelled")
                put("requested_pack", pack.wire)
                put("reason", resolution.reason)
            })

            is EscalationResolution.Answered -> toolJson(buildJsonObject {
                put("status", "answered")
                put("answer", resolution.answer)
            })
        }
    },
)

// =================================================================================================
// Internal helpers
// =================================================================================================

internal data class ArtifactParseResult(
    val artifacts: List<TaskArtifact>,
    val rejectedReasons: List<String> = emptyList(),
)

private fun JsonElement?.primitiveTextOrNull(): String? =
    (this as? JsonPrimitive)?.contentOrNull

/**
 * Strictly validates LLM-supplied artifact entries. Previously malformed entries (wrong shape,
 * missing/unknown type, missing title) were silently dropped via `mapNotNull`, letting a
 * `task_report(status="succeeded")` return `ok:true` and finalize the task as SUCCEEDED with
 * missing deliverables. Every malformed entry now contributes a rejection reason, matching
 * the existing staging rejection contract (ok=false, status=failed).
 */
internal fun parseArtifactsStrict(
    raw: JsonElement?,
    taskConversationId: Uuid,
    nowMs: Long = System.currentTimeMillis(),
): ArtifactParseResult {
    if (raw == null) return ArtifactParseResult(emptyList())
    if (raw is JsonNull) {
        return ArtifactParseResult(
            artifacts = emptyList(),
            rejectedReasons = listOf("artifacts: expected array, got null"),
        )
    }
    val array = raw as? JsonArray ?: return ArtifactParseResult(
        artifacts = emptyList(),
        rejectedReasons = listOf("artifacts: expected array"),
    )
    val seenIds = HashSet<String>()
    val artifacts = mutableListOf<TaskArtifact>()
    val rejected = mutableListOf<String>()
    array.forEachIndexed { index, elem ->
        val obj = elem as? JsonObject
        if (obj == null) {
            rejected += "artifact[$index]: expected object"
            return@forEachIndexed
        }
        val typeWire = obj["type"].primitiveTextOrNull()?.trim()
        if (typeWire.isNullOrEmpty()) {
            rejected += "artifact[$index]: missing_type"
            return@forEachIndexed
        }
        val type = ArtifactType.entries.firstOrNull {
            it.wire.equals(typeWire, ignoreCase = true) || it.name.equals(typeWire, ignoreCase = true)
        }
        if (type == null) {
            rejected += "artifact[$index]: invalid_type($typeWire)"
            return@forEachIndexed
        }
        val title = obj["title"].primitiveTextOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        if (title == null) {
            rejected += "artifact[$index]: missing_title"
            return@forEachIndexed
        }
        val malformedField = listOf("id", "description", "uri_or_path", "content", "mime_type")
            .firstOrNull { key ->
                val value = obj[key]
                value != null && value !is JsonNull && value !is JsonPrimitive
            }
        if (malformedField != null) {
            rejected += "artifact[$index]: invalid_$malformedField"
            return@forEachIndexed
        }
        val exposeToParent = obj["expose_to_parent"]?.let { elem ->
            val prim = elem as? JsonPrimitive
            if (prim == null || prim.booleanOrNull == null) {
                rejected += "artifact[$index]: invalid_expose_to_parent"
                return@forEachIndexed
            }
            prim.booleanOrNull == true
        } ?: false
        // P1-13: Mint a globally unique, immutable artifact ID per submission so neither
        // prefix-sharing tasks nor repeated reports from the same task can overwrite prior cards.
        val labelSlug = obj["id"].primitiveTextOrNull()?.trim()
            ?.replace(Regex("[^A-Za-z0-9_-]"), "_")
            ?.trim('_')
            ?.take(16)
            ?.takeIf { it.isNotEmpty() }
        var uniqueId: String
        do {
            val nonce = Uuid.random().toString().replace("-", "").take(12)
            uniqueId = if (labelSlug != null) "art_${nonce}_$labelSlug" else "art_$nonce"
        } while (!seenIds.add(uniqueId))
        artifacts += TaskArtifact(
            id = uniqueId,
            taskConversationId = taskConversationId,
            type = type,
            title = title,
            description = obj["description"].primitiveTextOrNull()?.trim().orEmpty(),
            uriOrPath = obj["uri_or_path"].primitiveTextOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            content = obj["content"].primitiveTextOrNull(),
            mimeType = obj["mime_type"].primitiveTextOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            createdAtMs = nowMs,
            exposeToParent = exposeToParent,
        )
    }
    return ArtifactParseResult(artifacts = artifacts, rejectedReasons = rejected)
}

internal fun parseArtifacts(
    raw: JsonElement?,
    taskConversationId: Uuid,
    nowMs: Long = System.currentTimeMillis(),
): List<TaskArtifact> =
    parseArtifactsStrict(raw, taskConversationId, nowMs).artifacts

private val SENSITIVE_ARTIFACT_PATH_REGEX = Regex(
    "(?:^|[/\\\\])(?:\\.env(?:\\..*)?|id_(?:rsa|dsa|ecdsa|ed25519)|credentials?|secrets?|\\.ssh|\\.gnupg)(?:$|[/\\\\])",
    RegexOption.IGNORE_CASE,
)

internal data class ArtifactStagingResult(
    val staged: List<TaskArtifact>,
    val rejectedReasons: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
)

private val BINARY_FILE_EXTENSIONS = setOf(
    "xlsx", "xls", "xlsm", "xlsb", "docx", "doc", "pptx", "ppt", "odt", "ods", "odp",
    "pdf", "epub", "mobi", "azw3", "djvu",
    "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "zst", "apk", "aab", "jar", "war",
    "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico", "heic", "heif", "avif", "tif", "tiff",
    "mp3", "wav", "ogg", "opus", "flac", "m4a", "aac", "mp4", "mkv", "webm", "mov", "avi", "m4v",
    "sqlite", "sqlite3", "db", "so", "bin", "exe", "dll", "dylib", "o", "a", "class", "dex", "wasm",
    "ttf", "otf", "woff", "woff2", "parquet", "feather", "npy", "npz", "pkl", "pt", "onnx", "gguf",
)

private val BINARY_MIME_PREFIXES = listOf(
    "image/",
    "video/",
    "audio/",
    "font/",
    "application/pdf",
    "application/zip",
    "application/epub",
    "application/gzip",
    "application/x-tar",
    "application/x-7z",
    "application/x-rar",
    "application/vnd.openxmlformats",
    "application/vnd.ms-",
    "application/msword",
    "application/octet-stream",
    "application/vnd.android.package-archive",
)

internal fun isLikelyBinaryFile(
    nameOrPath: String?,
    mimeType: String?,
    sampleBytes: ByteArray? = null,
): Boolean {
    val ext = nameOrPath?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase().orEmpty()
    if (ext in BINARY_FILE_EXTENSIONS) return true
    val mime = mimeType?.trim()?.lowercase().orEmpty()
    if (mime.isNotEmpty() && BINARY_MIME_PREFIXES.any { mime.startsWith(it) }) return true
    if (sampleBytes != null && sampleBytes.isNotEmpty()) {
        val sampleLen = minOf(sampleBytes.size, 8192)
        var nonPrintable = 0
        for (i in 0 until sampleLen) {
            val ub = sampleBytes[i].toInt() and 0xFF
            if (ub == 0x00) return true
            if (ub < 0x09 || (ub in 0x0E..0x1F && ub != 0x1B)) nonPrintable++
        }
        if (nonPrintable * 10 > sampleLen) return true
    }
    return false
}

private fun resolveExposedReadableText(
    artifact: TaskArtifact,
    resolvedHostPath: String?,
    resolvedPublicSource: Pair<java.io.File, String>?,
    appContext: android.content.Context?,
    warnings: MutableList<String>,
): TaskArtifact {
    if (!artifact.exposeToParent) return artifact
    if (artifact.type == ArtifactType.IMAGE || artifact.type == ArtifactType.VIDEO) {
        warnings += "${artifact.title}: binary media cannot be exposed as text to Main Bot; convert needed data to readable text in /tmp first."
        return artifact.copy(exposeToParent = false)
    }
    if (artifact.type == ArtifactType.URL) {
        return artifact
    }
    val existingText = artifact.content?.takeIf { it.isNotBlank() }
    if (existingText != null) {
        val rawBytes = existingText.toByteArray(Charsets.UTF_8)
        if (isLikelyBinaryFile(artifact.uriOrPath, artifact.mimeType, rawBytes)) {
            warnings += "${artifact.title}: binary content cannot be exposed to Main Bot; extract readable text into /tmp first."
            return artifact.copy(exposeToParent = false, content = null)
        }
        val capped = clipArtifactText(existingText, MAX_EXPOSED_ARTIFACT_CHARS)
        return artifact.copy(content = capped, exposeToParent = true)
    }
    // Extract readable text from staged local file, /sdcard file, or SAF content:// URI.
    if (isLikelyBinaryFile(resolvedHostPath ?: artifact.uriOrPath, artifact.mimeType, null)) {
        warnings += "${artifact.title}: binary file cannot be exposed to Main Bot; convert needed data (e.g. with openpyxl/python3) to readable text under /tmp and register that text file with expose_to_parent=true."
        return artifact.copy(exposeToParent = false, content = null)
    }
    val readPair: Pair<ByteArray, Boolean>? = runCatching {
        when {
            resolvedPublicSource != null -> {
                DeliverableSourceGuard.openTrustedFileNoFollow(
                    resolvedPublicSource.first,
                    resolvedPublicSource.second,
                    artifact.uriOrPath ?: resolvedPublicSource.second,
                ).use { readBoundedBytes(it, MAX_EXPOSED_ARTIFACT_BYTES) }
            }
            resolvedHostPath != null && resolvedHostPath.startsWith("content://", ignoreCase = true) -> {
                val uri = android.net.Uri.parse(resolvedHostPath)
                appContext?.contentResolver?.openInputStream(uri)?.use {
                    readBoundedBytes(it, MAX_EXPOSED_ARTIFACT_BYTES)
                }
            }
            resolvedHostPath != null -> {
                java.io.File(resolvedHostPath).inputStream().use {
                    readBoundedBytes(it, MAX_EXPOSED_ARTIFACT_BYTES)
                }
            }
            else -> null
        }
    }.getOrNull()

    if (readPair == null || readPair.first.isEmpty()) {
        warnings += "${artifact.title}: file content could not be read for expose_to_parent; keeping artifact metadata only."
        return artifact.copy(exposeToParent = false)
    }
    if (isLikelyBinaryFile(resolvedHostPath ?: artifact.uriOrPath, artifact.mimeType, readPair.first)) {
        warnings += "${artifact.title}: binary file detected and cannot be exposed to Main Bot; convert needed data to readable text under /tmp first."
        return artifact.copy(exposeToParent = false, content = null)
    }
    val decoded = decodeBoundedUtf8(readPair.first, readPair.second)
    if (decoded == null) {
        warnings += "${artifact.title}: non-UTF-8/binary content cannot be exposed to Main Bot; convert needed data to readable UTF-8 text under /tmp first."
        return artifact.copy(exposeToParent = false, content = null)
    }
    return artifact.copy(content = clipArtifactText(decoded, MAX_EXPOSED_ARTIFACT_CHARS, readPair.second), exposeToParent = true)
}

/**
 * P0-04: Validates artifact `uriOrPath` ownership strictly against THIS task's bound workspace
 * and capability authorization, supports `/workspace/...`, `/tmp/...`, authorized `/sdcard/...`
 * and SAF `content://` deliverables, restricts staged local artifact access to THIS task's own
 * `files/task_artifacts/<taskId>/` directory plus its own user attachments, and enforces binary-safe
 * `expose_to_parent` text extraction.
 */
internal suspend fun stageAndSanitizeArtifactsStrict(
    artifacts: List<TaskArtifact>,
    taskConversationId: Uuid,
    taskWorkspaceId: Uuid? = null,
    hasWorkspaceAccess: Boolean = true,
    hasSdcardAccess: Boolean = false,
    hasSafAccess: Boolean = false,
    ownsAttachment: suspend (String) -> Boolean = { false },
    appFilesDirOverride: java.io.File? = null,
    appCacheDirOverride: java.io.File? = null,
    primaryStorageRootOverride: java.io.File? = null,
    workspaceExporter: (suspend (workspaceId: String, relPath: String, out: java.io.OutputStream) -> Unit)? = null,
    rootfsExporter: (suspend (workspaceId: String, rootfsPath: String, out: java.io.OutputStream) -> Unit)? = null,
    scratchTmpExporter: (suspend (rootfsPath: String, out: java.io.OutputStream) -> Unit)? = null,
    /**
     * Explicit live signal that a scratch shell instance is active for this task. When null,
     * legacy behavior is preserved: `/tmp/...` prefers scratch only without workspace access.
     * When a scratch shell is active, `/tmp/...` prefers scratch even after a dynamic WORKSPACE
     * grant, falling back to the bound workspace rootfs `/tmp` when needed.
     */
    scratchTmpActive: Boolean? = null,
): ArtifactStagingResult {
    if (artifacts.isEmpty()) return ArtifactStagingResult(emptyList())
    val koin = runCatching { org.koin.java.KoinJavaComponent.getKoin() }.getOrNull()
    val appContext = if (appFilesDirOverride == null) {
        runCatching { koin?.get<android.content.Context>() }.getOrNull()
    } else null
    val filesDir = appFilesDirOverride ?: appContext?.filesDir
    val cacheDir = appCacheDirOverride ?: appContext?.cacheDir
    val workspaceRepo = if (workspaceExporter == null && rootfsExporter == null) {
        runCatching { koin?.get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
    } else null

    val staged = mutableListOf<TaskArtifact>()
    val rejected = mutableListOf<String>()
    val warnings = mutableListOf<String>()

    for (artifact in artifacts) {
        val rawPath = artifact.uriOrPath?.trim()?.takeIf { it.isNotEmpty() }
        when (artifact.type) {
            ArtifactType.URL -> {
                if (rawPath != null &&
                    (rawPath.startsWith("http://", ignoreCase = true) ||
                        rawPath.startsWith("https://", ignoreCase = true))
                ) {
                    staged += artifact.copy(uriOrPath = rawPath)
                } else {
                    rejected += "${artifact.title}: invalid_url"
                }
            }

            ArtifactType.RIKKA_UI -> {
                val body = artifact.content.orEmpty()
                val isLegacyHtml = artifact.mimeType.equals("text/html", ignoreCase = true) ||
                    me.rerere.rikkahub.ui.components.rikkaui.RikkaUiFormatDetector.isLegacyHtmlWidget(body)
                if (isLegacyHtml) {
                    staged += artifact.copy(
                        mimeType = artifact.mimeType?.takeIf { it.isNotBlank() } ?: "text/html",
                        exposeToParent = false,
                    )
                } else {
                    val check = me.rerere.rikkahub.ui.components.rikkaui.RikkaUiChecker.check(body)
                    if (check.ok) {
                        staged += artifact.copy(
                            mimeType = artifact.mimeType?.takeIf { it.isNotBlank() } ?: "text/x-rikka-ui",
                            exposeToParent = false,
                        )
                    } else {
                        val firstErr = check.issues.firstOrNull {
                            it.severity == me.rerere.rikkahub.ui.components.rikkaui.DiagnosticSeverity.ERROR
                        }?.message ?: "invalid_rikka_ui"
                        rejected += "${artifact.title}: invalid_rikka_ui($firstErr)"
                    }
                }
            }

            ArtifactType.TEXT, ArtifactType.IMAGE, ArtifactType.VIDEO, ArtifactType.FILE -> {
                if (artifact.type == ArtifactType.TEXT && rawPath == null) {
                    if (artifact.content.isNullOrBlank()) {
                        rejected += "${artifact.title}: missing_content_or_path"
                    } else {
                        staged += resolveExposedReadableText(
                            artifact = artifact,
                            resolvedHostPath = null,
                            resolvedPublicSource = null,
                            appContext = appContext,
                            warnings = warnings,
                        )
                    }
                    continue
                }
                if (rawPath == null) {
                    rejected += "${artifact.title}: missing_uri_or_path"
                    continue
                }
                if (rawPath.startsWith("http://", ignoreCase = true) ||
                    rawPath.startsWith("https://", ignoreCase = true)
                ) {
                    staged += resolveExposedReadableText(
                        artifact = artifact.copy(uriOrPath = rawPath),
                        resolvedHostPath = null,
                        resolvedPublicSource = null,
                        appContext = appContext,
                        warnings = warnings,
                    )
                    continue
                }
                if (SENSITIVE_ARTIFACT_PATH_REGEX.containsMatchIn(rawPath)) {
                    rejected += "${artifact.title}: sensitive_path_blocked"
                    continue
                }

                // Mounting shared storage in a workspace does not grant access to SAF providers.
                if (rawPath.startsWith("content://", ignoreCase = true)) {
                    if (!hasSafAccess) {
                        rejected += "${artifact.title}: saf_access_not_authorized"
                        continue
                    }
                    val okSaf = appContext != null && runCatching {
                        DeliverableSourceGuard.isSafeExternalContentUri(appContext, android.net.Uri.parse(rawPath))
                    }.getOrDefault(false)
                    if (!okSaf) {
                        rejected += "${artifact.title}: unauthorized_or_unreadable_content_uri"
                        continue
                    }
                    staged += resolveExposedReadableText(
                        artifact = artifact.copy(uriOrPath = rawPath),
                        resolvedHostPath = rawPath,
                        resolvedPublicSource = null,
                        appContext = appContext,
                        warnings = warnings,
                    )
                    continue
                }

                // Case 1: PRoot `/workspace/...` requires WORKSPACE pack + bound taskWorkspaceId.
                // `/tmp/...` resolves against the active shell: prefer the task's isolated
                // `workspace_scratch_shell` exporter whenever a scratch shell is active (even
                // after a dynamic WORKSPACE grant), with a safe fallback to the bound workspace
                // rootfs `/tmp`; when no scratch shell is active it uses workspace `/tmp`.
                val normalizedRootfs = runCatching {
                    me.rerere.rikkahub.data.files.WorkspacePublicExport.normalizeRootfsPath(rawPath)
                }.getOrNull()
                val isWorkspaceRootfs = normalizedRootfs != null &&
                    (normalizedRootfs == "/workspace" || normalizedRootfs.startsWith("/workspace/"))
                val isTmpRootfs = normalizedRootfs != null &&
                    (normalizedRootfs == "/tmp" || normalizedRootfs.startsWith("/tmp/"))
                if (isWorkspaceRootfs || isTmpRootfs) {
                    if (filesDir == null) {
                        rejected += "${artifact.title}: app_files_dir_unavailable"
                        continue
                    }
                    val preferScratchTmp = isTmpRootfs && scratchTmpExporter != null &&
                        (scratchTmpActive ?: !hasWorkspaceAccess)
                    if (isWorkspaceRootfs && !hasWorkspaceAccess) {
                        rejected += "${artifact.title}: workspace_pack_not_authorized"
                        continue
                    }
                    if (isTmpRootfs && !preferScratchTmp && !hasWorkspaceAccess) {
                        rejected += "${artifact.title}: workspace_pack_not_authorized"
                        continue
                    }
                    val boundWsId = taskWorkspaceId?.toString()
                    if (isWorkspaceRootfs && boundWsId.isNullOrBlank()) {
                        rejected += "${artifact.title}: task_has_no_bound_workspace"
                        continue
                    }
                    val prefix = if (isWorkspaceRootfs) "/workspace" else "/tmp"
                    val relPath = normalizedRootfs.removePrefix(prefix).removePrefix("/")
                    if (relPath.isEmpty() || SENSITIVE_ARTIFACT_PATH_REGEX.containsMatchIn(relPath)) {
                        rejected += "${artifact.title}: invalid_workspace_path"
                        continue
                    }
                    val taskArtifactSubdir = java.io.File(filesDir, "task_artifacts/$taskConversationId")
                    val safeName = relPath.substringAfterLast('/')
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .take(64)
                        .ifBlank { "deliverable.bin" }
                    taskArtifactSubdir.mkdirs()
                    val stagedFile = java.io.File(taskArtifactSubdir, "${artifact.id}_$safeName")
                    suspend fun tryExport(block: suspend (java.io.OutputStream) -> Unit): String? {
                        runCatching { if (stagedFile.exists()) stagedFile.delete() }
                        return runCatching {
                            stagedFile.outputStream().use { out -> block(out) }
                            stagedFile.takeIf { it.exists() && it.isFile && it.length() > 0L }?.canonicalPath
                        }.getOrNull()
                    }
                    var exported: String? = null
                    if (isWorkspaceRootfs) {
                        exported = when {
                            rootfsExporter != null -> tryExport { out ->
                                rootfsExporter(boundWsId!!, normalizedRootfs, out)
                            }
                            workspaceExporter != null -> tryExport { out ->
                                workspaceExporter(boundWsId!!, relPath, out)
                            }
                            workspaceRepo != null -> tryExport { out ->
                                workspaceRepo.exportRootfsFile(
                                    id = boundWsId!!,
                                    path = normalizedRootfs,
                                    outputStream = out,
                                )
                            }
                            else -> null
                        }
                    } else if (isTmpRootfs) {
                        if (preferScratchTmp) {
                            val scratchExported = tryExport { out ->
                                scratchTmpExporter!!.invoke(normalizedRootfs, out)
                            }
                            exported = scratchExported ?: if (hasWorkspaceAccess && !boundWsId.isNullOrBlank()) {
                                when {
                                    rootfsExporter != null -> tryExport { out ->
                                        rootfsExporter(boundWsId!!, normalizedRootfs, out)
                                    }
                                    workspaceRepo != null -> tryExport { out ->
                                        workspaceRepo.exportRootfsFile(
                                            id = boundWsId!!,
                                            path = normalizedRootfs,
                                            outputStream = out,
                                        )
                                    }
                                    else -> null
                                }
                            } else {
                                null
                            }
                        } else if (hasWorkspaceAccess) {
                            if (boundWsId.isNullOrBlank()) {
                                rejected += "${artifact.title}: task_has_no_bound_workspace"
                                continue
                            }
                            exported = when {
                                rootfsExporter != null -> tryExport { out ->
                                    rootfsExporter(boundWsId, normalizedRootfs, out)
                                }
                                workspaceRepo != null -> tryExport { out ->
                                    workspaceRepo.exportRootfsFile(
                                        id = boundWsId,
                                        path = normalizedRootfs,
                                        outputStream = out,
                                    )
                                }
                                else -> null
                            }
                        }
                    }
                    if (exported != null) {
                        staged += resolveExposedReadableText(
                            artifact = artifact.copy(uriOrPath = exported),
                            resolvedHostPath = exported,
                            resolvedPublicSource = null,
                            appContext = appContext,
                            warnings = warnings,
                        )
                    } else {
                        runCatching { stagedFile.delete() }
                        val errKey = if (preferScratchTmp) "scratch_tmp_export_failed" else "workspace_export_failed"
                        rejected += "${artifact.title}: $errKey($normalizedRootfs)"
                    }
                    continue
                }

                // Case 2: Public shared storage (`/sdcard/...`, `/storage/emulated/0/...`, `/storage/<vol>/...`).
                val hostRawPath = if (rawPath.startsWith("file:", ignoreCase = true)) {
                    runCatching { java.io.File(java.net.URI(rawPath)).path }.getOrNull() ?: rawPath
                } else {
                    rawPath
                }
                val publicSource = DeliverableSourceGuard.resolvePublicStorageSource(
                    rawPath = hostRawPath,
                    primaryRootOverride = primaryStorageRootOverride,
                )
                if (publicSource != null) {
                    if (!hasSdcardAccess) {
                        rejected += "${artifact.title}: sdcard_access_not_authorized"
                        continue
                    }
                    if (SENSITIVE_ARTIFACT_PATH_REGEX.containsMatchIn(publicSource.second)) {
                        rejected += "${artifact.title}: sensitive_path_blocked"
                        continue
                    }
                    val readable = runCatching {
                        DeliverableSourceGuard.openTrustedFileNoFollow(
                            publicSource.first,
                            publicSource.second,
                            hostRawPath,
                        ).use { true }
                    }.getOrDefault(false)
                    if (!readable) {
                        rejected += "${artifact.title}: missing_or_unreadable_sdcard_file"
                        continue
                    }
                    val resolvedFile = java.io.File(publicSource.first, publicSource.second)
                    staged += resolveExposedReadableText(
                        artifact = artifact.copy(uriOrPath = resolvedFile.path),
                        resolvedHostPath = resolvedFile.path,
                        resolvedPublicSource = publicSource,
                        appContext = appContext,
                        warnings = warnings,
                    )
                    continue
                }

                // A path in a shared app directory is not evidence of task ownership.
                if (filesDir == null) {
                    // Fail closed: without a managed app files root we cannot prove the path is
                    // inside an allowed task/managed directory.
                    rejected += "${artifact.title}: app_files_dir_unavailable"
                    continue
                }
                val taskArtifactSubdir = java.io.File(filesDir, "task_artifacts/$taskConversationId")
                val attachmentRoots = buildList {
                    add(java.io.File(filesDir, "chat_files"))
                    add(java.io.File(filesDir, "upload"))
                    if (cacheDir != null) {
                        add(java.io.File(cacheDir, "workspace_share"))
                    }
                }.mapNotNull { runCatching { it.canonicalPath }.getOrNull() }

                val localFile = runCatching { java.io.File(hostRawPath) }.getOrNull()
                val canonical = runCatching { localFile?.canonicalPath }.getOrNull()
                val safeCanonical = canonical?.takeIf { path ->
                    localFile?.exists() == true &&
                        localFile.isFile &&
                        (path.startsWith(taskArtifactSubdir.canonicalPath + java.io.File.separator) ||
                            (attachmentRoots.any { root -> path.startsWith(root + java.io.File.separator) } &&
                                ownsAttachment(path)))
                }
                if (safeCanonical != null) {
                    staged += resolveExposedReadableText(
                        artifact = artifact.copy(uriOrPath = safeCanonical),
                        resolvedHostPath = safeCanonical,
                        resolvedPublicSource = null,
                        appContext = appContext,
                        warnings = warnings,
                    )
                } else {
                    rejected += "${artifact.title}: unauthorized_or_missing_local_file"
                }
            }
        }
    }
    return ArtifactStagingResult(staged = staged, rejectedReasons = rejected, warnings = warnings)
}

internal suspend fun stageAndSanitizeArtifacts(
    artifacts: List<TaskArtifact>,
    taskConversationId: Uuid,
    taskWorkspaceId: Uuid? = null,
    hasWorkspaceAccess: Boolean = true,
): List<TaskArtifact> = stageAndSanitizeArtifactsStrict(
    artifacts = artifacts,
    taskConversationId = taskConversationId,
    taskWorkspaceId = taskWorkspaceId,
    hasWorkspaceAccess = hasWorkspaceAccess,
).staged

internal fun parseSuggestedMemories(raw: JsonElement?): List<SuggestedMemory> {
    val array = raw as? JsonArray ?: return emptyList()
    return array.mapNotNull { elem ->
        when (elem) {
            is JsonPrimitive -> {
                val text = elem.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                SuggestedMemory(content = text)
            }

            is JsonObject -> {
                val content = elem["content"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val category = MemoryCategory.fromWire(elem["category"]?.jsonPrimitive?.contentOrNull)
                val pinned = elem["pinned"]?.jsonPrimitive?.booleanOrNull ?: false
                SuggestedMemory(content = content, category = category, pinned = pinned)
            }

            else -> null
        }
    }
}

private fun resolveTargetWorkspace(
    requestedId: String?,
    workspaces: List<WorkspaceEntity>,
    defaultWorkspaceId: String?,
): WorkspaceEntity? {
    if (!requestedId.isNullOrBlank()) {
        return workspaces.firstOrNull { it.id == requestedId || it.name.equals(requestedId, ignoreCase = true) }
    }
    if (!defaultWorkspaceId.isNullOrBlank()) {
        workspaces.firstOrNull { it.id == defaultWorkspaceId }?.let { return it }
    }
    return workspaces.firstOrNull { it.shellStatus == WorkspaceShellStatus.READY.name }
        ?: workspaces.firstOrNull()
}

private fun normalizeWorkspaceRelativePath(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "." || trimmed == "/" || trimmed == "/workspace" || trimmed == "/workspace/") {
        return ""
    }
    val stripped = when {
        trimmed.startsWith("/workspace/") -> trimmed.removePrefix("/workspace/")
        trimmed.startsWith("/") -> return null // refuse absolute paths outside /workspace
        else -> trimmed
    }
    val segments = stripped.split('/').filter { it.isNotEmpty() && it != "." }
    if (segments.any { it == ".." }) return null
    return segments.joinToString("/")
}
