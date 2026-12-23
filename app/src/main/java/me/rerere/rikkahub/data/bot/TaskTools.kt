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
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.subagent.SubAgentProfileResolver
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import kotlin.uuid.Uuid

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

private fun encodeArtifactMetadata(artifact: TaskArtifact): JsonObject = buildJsonObject {
    put("id", artifact.id)
    put("type", artifact.type.wire)
    put("title", artifact.title)
    put("description", artifact.description)
    artifact.uriOrPath?.takeIf { it.isNotBlank() }?.let { put("uri_or_path", it) }
    artifact.mimeType?.takeIf { it.isNotBlank() }?.let { put("mime_type", it) }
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
    val workspaceReady: Boolean = false,
    val mcpToolCount: Int = 0,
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
    toolReadinessProvider: suspend (Set<CapabilityPack>) -> TaskToolReadiness = { packs -> staticTaskToolReadiness(packs) },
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
): List<Tool> = listOf(
    taskReportTool(engine, taskArtifactRepo, taskConversationId, taskWorkspaceId),
    taskAskClarificationTool(engine, taskConversationId),
    taskRequestCapabilityTool(engine, taskConversationId),
)

fun taskDispatchTool(
    engine: TaskSessionEngine,
    settingsStore: SettingsStore,
    parentConversationId: Uuid? = MAIN_BOT_CONVERSATION_ID,
    turnRoutingProvider: () -> Pair<Long?, Long?> = { null to null },
    toolReadinessProvider: suspend (Set<CapabilityPack>) -> TaskToolReadiness = { packs -> staticTaskToolReadiness(packs) },
): Tool {
    val enabledTemplates = runCatching {
        SubAgentProfileResolver.enabledProfiles(settingsStore.settingsFlow.value.subAgents)
    }.getOrDefault(emptyList())

    val description = buildString {
        append(
            "Dispatch an isolated Task Session worker in the background. ALWAYS returns immediately with `task_id` " +
                "(non-blocking), allowing you to dispatch multiple tasks in parallel or in batches. " +
                "Request only the minimum extra capability_packs required (effective packs = globalEnabledPacks ∩ capability_packs). " +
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
                    put("task", buildJsonObject {
                        put("type", "string")
                        put("description", "Clear, self-contained task brief with goals and acceptance criteria.")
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
                            "Minimum capability packs needed: workspace, browser_interact, phone_daily, " +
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
                    put("presentation_mode", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add("internal_report")
                            add("direct_deliverable")
                        })
                        put(
                            "description",
                            "internal_report (default) when Main Bot synthesizes the answer; " +
                                "direct_deliverable when the worker produces a user-facing interactive rikka_ui or visual deliverable.",
                        )
                    })
                    put("workspace_cwd", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional working directory inside workspace rootfs, e.g. /workspace.")
                    })
                    put("context_slice", buildJsonObject {
                        put("type", "string")
                        put("description", "Focused user constraints/facts relevant to this task (never full chat history).")
                    })
                },
                required = listOf("title", "task"),
            )
        },
        execute = { args ->
            val obj = args.jsonObject
            val rawTask = obj["task"]?.jsonPrimitive?.contentOrNull
                ?: obj["task_brief"]?.jsonPrimitive?.contentOrNull
                ?: return@Tool toolError("invalid_task", "task is required")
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
            val presentationMode = obj["presentation_mode"]?.jsonPrimitive?.contentOrNull
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?.let(TaskPresentationMode::fromWire)
            val (activeTgChatId, activeTgReplyToId) = turnRoutingProvider()

            val request = TaskDispatchRequest(
                title = rawTitle,
                task = rawTask,
                capabilityPacks = parsedPacks,
                modelTier = modelTier,
                modelOverride = obj["model_override"]?.jsonPrimitive?.contentOrNull,
                templateName = obj["template"]?.jsonPrimitive?.contentOrNull,
                presentationMode = presentationMode,
                workspaceCwd = obj["workspace_cwd"]?.jsonPrimitive?.contentOrNull,
                contextSlice = obj["context_slice"]?.jsonPrimitive?.contentOrNull,
                targetTelegramChatId = activeTgChatId,
                replyToTelegramMessageId = activeTgReplyToId,
            )

            when (val outcome = engine.dispatch(parentConversationId, request)) {
                is DispatchOutcome.Rejected -> toolError(outcome.error, outcome.detail)
                is DispatchOutcome.Dispatched -> {
                    val s = outcome.session
                    val readiness = runCatching { toolReadinessProvider(s.grantedPacks) }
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
                        put("presentation_mode", s.presentationMode.wire)
                        put("run_in_background", true)
                        put("workspace_ready", readiness.workspaceReady)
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
                                snap.artifacts.forEach { add(encodeArtifactMetadata(it)) }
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
    toolReadinessProvider: suspend (Set<CapabilityPack>) -> TaskToolReadiness = { packs -> staticTaskToolReadiness(packs) },
): Tool = Tool(
    name = "task_inspect",
    description = "Inspect a Task Session's summary, status, granted packs, progress, and artifact metadata (never dumps raw full logs or raw HTML).",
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
        val readiness = runCatching { toolReadinessProvider(session.grantedPacks) }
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
            put("trip_count", session.tripCount)
            put("tokens_in", session.tokensIn)
            put("tokens_out", session.tokensOut)
            put("created_at_ms", session.createdAtMs)
            put("updated_at_ms", session.updatedAtMs)
            session.finishedAtMs?.let { put("finished_at_ms", it) }
            session.summary?.let { put("summary", it) }
            session.pendingEscalation?.let { put("pending_escalation", encodePendingEscalation(it)) }
            put("workspace_ready", readiness.workspaceReady)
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
                artifacts.forEach { add(encodeArtifactMetadata(it)) }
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
        val settings = settingsStore.awaitLoadedSettings()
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
        "Temporary/scratch files live in /tmp (cleared on app restart and by clean_tmp); deliverables belong in /workspace, which clean_tmp never touches. " +
        "Deliberately refuses modifying sdcard_mode without explicit human approval in Settings.",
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
        val settings = settingsStore.awaitLoadedSettings()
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

fun taskReportTool(
    engine: TaskSessionEngine,
    taskArtifactRepo: TaskArtifactRepository,
    taskConversationId: Uuid,
    taskWorkspaceId: Uuid? = null,
): Tool = Tool(
    name = "task_report",
    description = "Submit your final structured task report to the Main Bot, persisting any deliverables as artifacts (with stable short IDs). Always call this when finishing a task.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("status", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("succeeded")
                        add("failed")
                    })
                    put("description", "Final outcome of the task: succeeded or failed.")
                })
                put("summary", buildJsonObject {
                    put("type", "string")
                    put("description", "High-density final summary for the Main Bot. Do NOT embed raw HTML or giant logs here; register them as artifacts instead.")
                })
                put("artifacts", buildJsonObject {
                    put("type", "array")
                    put("description", "Optional structured deliverables referenced inline via <artifact id=\"...\" />.")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("id", buildJsonObject { put("type", "string") })
                            put("type", buildJsonObject {
                                put("type", "string")
                                put("enum", buildJsonArray {
                                    ArtifactType.entries.forEach { add(it.wire) }
                                })
                            })
                            put("title", buildJsonObject { put("type", "string") })
                            put("description", buildJsonObject { put("type", "string") })
                            put("uri_or_path", buildJsonObject { put("type", "string") })
                            put("content", buildJsonObject { put("type", "string") })
                            put("mime_type", buildJsonObject { put("type", "string") })
                        })
                        put("required", buildJsonArray {
                            add("type")
                            add("title")
                        })
                    })
                })
                put("suggested_memories", buildJsonObject {
                    put("type", "array")
                    put("description", "Rarely needed: ultra-brief long-term user facts ONLY (never task summaries, task decisions, or workspace inventories). Omit in almost all tasks.")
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
            required = listOf("status", "summary"),
        )
    },
    execute = { args ->
        val obj = args.jsonObject
        val statusRaw = obj["status"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return@Tool toolError("invalid_status", "status is required (succeeded or failed)")
        val requestedStatus = when (statusRaw) {
            "succeeded", "success", "ok", "done" -> TaskSessionStatus.SUCCEEDED
            "failed", "failure", "error" -> TaskSessionStatus.FAILED
            else -> return@Tool toolError("invalid_status", "status must be 'succeeded' or 'failed', got '$statusRaw'")
        }
        val summary = obj["summary"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@Tool toolError("invalid_summary", "summary is required and must not be blank")

        val now = System.currentTimeMillis()
        val parsedArtifacts = parseArtifactsStrict(
            raw = obj["artifacts"],
            taskConversationId = taskConversationId,
            nowMs = now,
        )
        val rawArtifacts = parsedArtifacts.artifacts
        val liveGlobalPacks = runCatching {
            org.koin.java.KoinJavaComponent.getKoin()
                .get<SettingsStore>()
                .settingsFlow.value.enabledCapabilityPacks
        }.getOrDefault(emptySet())
        val hasWorkspaceAccess = CapabilityPack.WORKSPACE in
            engine.resolveLiveAuthorizedPacks(taskConversationId, liveGlobalPacks)
        val staging = stageAndSanitizeArtifactsStrict(
            artifacts = rawArtifacts,
            taskConversationId = taskConversationId,
            taskWorkspaceId = taskWorkspaceId,
            hasWorkspaceAccess = hasWorkspaceAccess,
        )
        val allRejected = parsedArtifacts.rejectedReasons + staging.rejectedReasons
        val status = if (allRejected.isEmpty()) requestedStatus else TaskSessionStatus.FAILED
        val artifacts = staging.staged
        val suggestedMemories = parseSuggestedMemories(obj["suggested_memories"])

        if (artifacts.isNotEmpty()) {
            taskArtifactRepo.saveAll(artifacts)
        }
        engine.recordTaskReport(
            taskConversationId = taskConversationId,
            payload = TaskReportPayload(
                status = status,
                summary = summary,
                artifacts = artifacts,
                suggestedMemories = suggestedMemories,
                submittedAtMs = now,
            ),
        )

        toolJson(buildJsonObject {
            put("ok", allRejected.isEmpty())
            put("status", status.wire)
            put("artifact_ids", buildJsonArray { artifacts.forEach { add(it.id) } })
            put("artifacts_saved", artifacts.size)
            if (allRejected.isNotEmpty()) {
                put("rejected_artifacts", buildJsonArray { allRejected.forEach { add(it) } })
            }
            put("suggested_memories_count", suggestedMemories.size)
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
    description = "Request an additional capability pack when required work falls outside your granted packs. Suspends while waiting for approval; once approved, new tools activate on your next step.",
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
                        "Capability pack '${pack.wire}' is now active and its tools are available on your next step."
                    } else {
                        "Capability pack '${pack.wire}' was denied. Continue without it or report failure via task_report."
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
)

/**
 * P0-04: Validates artifact `uriOrPath` ownership strictly against THIS task's bound workspace
 * and capability authorization, restricts staged local artifact access to THIS task's own
 * `files/task_artifacts/<taskId>/` directory plus unified managed roots, and rejects missing or
 * unauthorized deliverables instead of silently saving an empty-path record as succeeded.
 */
internal suspend fun stageAndSanitizeArtifactsStrict(
    artifacts: List<TaskArtifact>,
    taskConversationId: Uuid,
    taskWorkspaceId: Uuid? = null,
    hasWorkspaceAccess: Boolean = true,
    appFilesDirOverride: java.io.File? = null,
    appCacheDirOverride: java.io.File? = null,
    workspaceExporter: (suspend (workspaceId: String, relPath: String, out: java.io.OutputStream) -> Unit)? = null,
): ArtifactStagingResult {
    if (artifacts.isEmpty()) return ArtifactStagingResult(emptyList())
    val koin = runCatching { org.koin.java.KoinJavaComponent.getKoin() }.getOrNull()
    val appContext = if (appFilesDirOverride == null) {
        runCatching { koin?.get<android.content.Context>() }.getOrNull()
    } else null
    val filesDir = appFilesDirOverride ?: appContext?.filesDir
    val cacheDir = appCacheDirOverride ?: appContext?.cacheDir
    val workspaceRepo = if (workspaceExporter == null) {
        runCatching { koin?.get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
    } else null

    val staged = mutableListOf<TaskArtifact>()
    val rejected = mutableListOf<String>()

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

            ArtifactType.TEXT -> {
                staged += artifact
            }

            ArtifactType.RIKKA_UI -> {
                val body = artifact.content.orEmpty()
                val isLegacyHtml = artifact.mimeType.equals("text/html", ignoreCase = true) ||
                    me.rerere.rikkahub.ui.components.rikkaui.RikkaUiFormatDetector.isLegacyHtmlWidget(body)
                if (isLegacyHtml) {
                    staged += artifact.copy(mimeType = artifact.mimeType?.takeIf { it.isNotBlank() } ?: "text/html")
                } else {
                    val check = me.rerere.rikkahub.ui.components.rikkaui.RikkaUiChecker.check(body)
                    if (check.ok) {
                        staged += artifact.copy(mimeType = artifact.mimeType?.takeIf { it.isNotBlank() } ?: "text/x-rikka-ui")
                    } else {
                        val firstErr = check.issues.firstOrNull {
                            it.severity == me.rerere.rikkahub.ui.components.rikkaui.DiagnosticSeverity.ERROR
                        }?.message ?: "invalid_rikka_ui"
                        rejected += "${artifact.title}: invalid_rikka_ui($firstErr)"
                    }
                }
            }

            ArtifactType.IMAGE, ArtifactType.VIDEO, ArtifactType.FILE -> {
                if (rawPath == null) {
                    rejected += "${artifact.title}: missing_uri_or_path"
                    continue
                }
                if (rawPath.startsWith("http://", ignoreCase = true) ||
                    rawPath.startsWith("https://", ignoreCase = true)
                ) {
                    staged += artifact
                    continue
                }
                if (SENSITIVE_ARTIFACT_PATH_REGEX.containsMatchIn(rawPath)) {
                    rejected += "${artifact.title}: sensitive_path_blocked"
                    continue
                }
                if (filesDir == null) {
                    // Fail closed: without a managed app files root we cannot prove the path is
                    // inside an allowed task/managed directory.
                    rejected += "${artifact.title}: app_files_dir_unavailable"
                    continue
                }

                val taskArtifactSubdir = java.io.File(filesDir, "task_artifacts/$taskConversationId")
                val allowedManagedRoots = buildList {
                    add(taskArtifactSubdir)
                    add(java.io.File(filesDir, "chat_files"))
                    add(java.io.File(filesDir, "upload"))
                    if (cacheDir != null) {
                        add(java.io.File(cacheDir, "workspace_share"))
                        add(java.io.File(cacheDir, "telegram_outbox"))
                    }
                }.mapNotNull { runCatching { it.canonicalPath }.getOrNull() }

                // Case 1: PRoot `/workspace/...` path -> MUST have WORKSPACE pack + bound taskWorkspaceId.
                val normalizedRootfs = runCatching {
                    me.rerere.rikkahub.data.files.WorkspacePublicExport.normalizeRootfsPath(rawPath)
                }.getOrNull()
                if (normalizedRootfs != null &&
                    (normalizedRootfs == "/workspace" || normalizedRootfs.startsWith("/workspace/"))
                ) {
                    if (!hasWorkspaceAccess) {
                        rejected += "${artifact.title}: workspace_pack_not_authorized"
                        continue
                    }
                    val boundWsId = taskWorkspaceId?.toString()
                    val relPath = normalizedRootfs.removePrefix("/workspace").removePrefix("/")
                    if (boundWsId.isNullOrBlank()) {
                        rejected += "${artifact.title}: task_has_no_bound_workspace"
                        continue
                    }
                    if (relPath.isEmpty() || SENSITIVE_ARTIFACT_PATH_REGEX.containsMatchIn(relPath)) {
                        rejected += "${artifact.title}: invalid_workspace_path"
                        continue
                    }
                    val safeName = relPath.substringAfterLast('/')
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                        .take(64)
                        .ifBlank { "deliverable.bin" }
                    taskArtifactSubdir.mkdirs()
                    val stagedFile = java.io.File(taskArtifactSubdir, "${artifact.id}_$safeName")
                    val exported = runCatching {
                        stagedFile.outputStream().use { out ->
                            if (workspaceExporter != null) {
                                workspaceExporter(boundWsId, relPath, out)
                            } else if (workspaceRepo != null) {
                                workspaceRepo.exportFile(
                                    id = boundWsId,
                                    area = me.rerere.workspace.WorkspaceStorageArea.FILES,
                                    path = relPath,
                                    outputStream = out,
                                )
                            } else {
                                error("workspace_exporter_unavailable")
                            }
                        }
                        stagedFile.takeIf { it.exists() && it.isFile && it.length() > 0L }?.canonicalPath
                    }.getOrNull()
                    if (exported != null) {
                        staged += artifact.copy(uriOrPath = exported)
                    } else {
                        runCatching { stagedFile.delete() }
                        rejected += "${artifact.title}: workspace_export_failed($relPath)"
                    }
                    continue
                }

                // Case 2: Local host file -> ONLY allow files inside THIS task's artifact subdir or unified managed dirs.
                val localFile = runCatching {
                    if (rawPath.startsWith("file:", ignoreCase = true)) {
                        java.io.File(java.net.URI(rawPath))
                    } else {
                        java.io.File(rawPath)
                    }
                }.getOrNull()
                val canonical = runCatching { localFile?.canonicalPath }.getOrNull()
                val insideManaged = canonical != null &&
                    localFile?.exists() == true &&
                    localFile.isFile &&
                    allowedManagedRoots.any { root -> canonical.startsWith(root + java.io.File.separator) }
                if (insideManaged && canonical != null) {
                    staged += artifact.copy(uriOrPath = canonical)
                } else {
                    rejected += "${artifact.title}: unauthorized_or_missing_local_file"
                }
            }
        }
    }
    return ArtifactStagingResult(staged = staged, rejectedReasons = rejected)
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
