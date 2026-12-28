package me.rerere.rikkahub.web.routes

import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import me.rerere.rikkahub.data.bot.CORE_MEMORY_MAX_TOKENS
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.CoreMemoryStore
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.WebCapabilityPackDto
import me.rerere.rikkahub.web.dto.WebCapabilityPacksResponse
import me.rerere.rikkahub.web.dto.WebCoreMemoryDto
import me.rerere.rikkahub.web.dto.toWebDto
import kotlin.uuid.Uuid

/**
 * Web task ownership predicate shared by the task/artifact routes: only `SessionKind.TASK`
 * rows whose parent conversation is a visible Main Bot conversation are exposed. Tasks owned
 * by legacy assistants or parented to private Task/Scratchpad sessions resolve like missing.
 */
internal suspend fun isWebVisibleTask(
    task: TaskSession,
    conversationVisible: suspend (Uuid) -> Boolean,
): Boolean {
    if (task.sessionKind != SessionKind.TASK) return false
    val parentId = task.parentConversationId ?: return false
    return conversationVisible(parentId)
}

internal suspend fun filterWebVisibleTasks(
    tasks: List<TaskSession>,
    conversationVisible: suspend (Uuid) -> Boolean,
): List<TaskSession> {
    val visible = mutableListOf<TaskSession>()
    for (task in tasks) {
        if (isWebVisibleTask(task, conversationVisible)) visible.add(task)
    }
    return visible
}

/**
 * Resolves one task for the Web task/artifact routes. Ownership and strict session visibility
 * are evaluated in the SQL join query (same whitelist as `WebConversationAccess`); hidden and
 * missing tasks both resolve to the same 404 message.
 */
internal suspend fun requireVisibleTaskForWeb(
    taskSessionRepository: TaskSessionRepository?,
    rawId: String?,
): TaskSession {
    val repo = taskSessionRepository
        ?: throw NotFoundException("Task session API unavailable")
    val taskId = rawId.toUuid("task id")
    return repo.getVisibleTask(taskId, WEB_MAIN_BOT_ASSISTANT_ID)
        ?: throw NotFoundException("Task session not found")
}

internal fun requireArtifactBelongsToTask(task: TaskSession, artifact: TaskArtifact?): TaskArtifact =
    artifact?.takeIf { it.taskConversationId == task.conversationId }
        ?: throw NotFoundException("Task artifact not found")

/**
 * Read-only Bot inspection API. All conversation-like ids are validated against the
 * task session table and must be SessionKind.TASK parented to a visible Main Bot
 * conversation — arbitrary UUIDs never create rows and scratchpad/main sessions or
 * other-assistant tasks are never exposed through the task endpoints.
 */
fun Route.botRoutes(
    settingsStore: SettingsStore,
    taskSessionRepository: TaskSessionRepository?,
    taskArtifactRepository: TaskArtifactRepository?,
    coreMemoryStore: CoreMemoryStore?,
    @Suppress("UNUSED_PARAMETER") conversationRepo: ConversationRepository? = null,
) {
    route("/bot") {
        get("/capability-packs") {
            val settings = settingsStore.awaitLoadedSettings()
            call.respond(buildWebCapabilityPacksResponse(settings.enabledCapabilityPacks))
        }

        get("/tasks") {
            val repo = taskSessionRepository
                ?: throw NotFoundException("Task session API unavailable")
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 100)
                .coerceIn(1, 200)
            val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0)
                .coerceAtLeast(0)
            val tasks = repo.listVisibleTasks(
                assistantId = WEB_MAIN_BOT_ASSISTANT_ID,
                limit = limit,
                offset = offset,
            )
            call.respond(tasks.map { it.toWebDto() })
        }

        get("/tasks/{id}") {
            val task = requireVisibleTaskForWeb(taskSessionRepository, call.parameters["id"])
            call.respond(task.toWebDto())
        }

        get("/tasks/{id}/artifacts") {
            val artifactRepo = taskArtifactRepository
                ?: throw NotFoundException("Task artifact API unavailable")
            val task = requireVisibleTaskForWeb(taskSessionRepository, call.parameters["id"])
            val artifacts = artifactRepo.listForTask(task.conversationId)
            call.respond(artifacts.map { it.toWebDto(includeContent = false) })
        }

        get("/tasks/{id}/artifacts/{artifactId}") {
            val artifactRepo = taskArtifactRepository
                ?: throw NotFoundException("Task artifact API unavailable")
            val task = requireVisibleTaskForWeb(taskSessionRepository, call.parameters["id"])
            val artifactId = call.parameters["artifactId"]
                ?: throw BadRequestException("Missing artifact id")
            val artifact = requireArtifactBelongsToTask(task, artifactRepo.getById(artifactId))
            call.respond(artifact.toWebDto(includeContent = true))
        }

        get("/core-memory") {
            val store = coreMemoryStore
                ?: throw NotFoundException("Core memory API unavailable")
            val snapshot = store.snapshot()
            call.respond(
                WebCoreMemoryDto(
                    content = snapshot.content,
                    estimatedTokens = snapshot.estimatedTokens,
                    maxTokens = CORE_MEMORY_MAX_TOKENS,
                    updatedAtMs = snapshot.updatedAtMs,
                )
            )
        }
    }
}

internal fun buildWebCapabilityPacksResponse(enabled: Set<CapabilityPack>): WebCapabilityPacksResponse =
    WebCapabilityPacksResponse(
        packs = CapabilityPack.entries.map { pack ->
            WebCapabilityPackDto(
                wire = pack.wire,
                name = pack.name,
                highRisk = pack in CapabilityPack.HIGH_RISK,
                enabled = pack in enabled,
                tools = toolsForPack(pack).sorted(),
            )
        },
        enabled = enabled.map { it.wire }.sorted(),
        baselineTools = CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS.sorted(),
    )

internal fun toolsForPack(pack: CapabilityPack): List<String> =
    CapabilityPackCatalog.workerToolsForPack(pack)
