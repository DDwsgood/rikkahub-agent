package me.rerere.rikkahub.web.routes

import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.bot.CORE_MEMORY_MAX_TOKENS
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.CoreMemoryStore
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.datastore.SettingsStore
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
 * Read-only Bot inspection API. All conversation-like ids are validated against the
 * task session table and must be SessionKind.TASK — arbitrary UUIDs never create rows and
 * scratchpad/main sessions are never exposed through the task endpoints.
 */
fun Route.botRoutes(
    settingsStore: SettingsStore,
    taskSessionRepository: TaskSessionRepository?,
    taskArtifactRepository: TaskArtifactRepository?,
    coreMemoryStore: CoreMemoryStore?,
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
            val tasks = repo.listTasks(limit)
                .filter { it.sessionKind == SessionKind.TASK }
            call.respond(tasks.map { it.toWebDto() })
        }

        get("/tasks/{id}") {
            val repo = taskSessionRepository
                ?: throw NotFoundException("Task session API unavailable")
            val taskId = call.parameters["id"].toUuid("task id")
            val task = repo.getById(taskId)?.takeIf { it.sessionKind == SessionKind.TASK }
                ?: throw NotFoundException("Task session not found")
            call.respond(task.toWebDto())
        }

        get("/tasks/{id}/artifacts") {
            val taskRepo = taskSessionRepository
                ?: throw NotFoundException("Task session API unavailable")
            val artifactRepo = taskArtifactRepository
                ?: throw NotFoundException("Task artifact API unavailable")
            val taskId = call.parameters["id"].toUuid("task id")
            val task = taskRepo.getById(taskId)?.takeIf { it.sessionKind == SessionKind.TASK }
                ?: throw NotFoundException("Task session not found")
            val artifacts = artifactRepo.listForTask(task.conversationId)
            call.respond(artifacts.map { it.toWebDto(includeContent = false) })
        }

        get("/tasks/{id}/artifacts/{artifactId}") {
            val taskRepo = taskSessionRepository
                ?: throw NotFoundException("Task session API unavailable")
            val artifactRepo = taskArtifactRepository
                ?: throw NotFoundException("Task artifact API unavailable")
            val taskId = call.parameters["id"].toUuid("task id")
            val task = taskRepo.getById(taskId)?.takeIf { it.sessionKind == SessionKind.TASK }
                ?: throw NotFoundException("Task session not found")
            val artifactId = call.parameters["artifactId"]
                ?: throw BadRequestException("Missing artifact id")
            val artifact = artifactRepo.getById(artifactId)
                ?.takeIf { it.taskConversationId == task.conversationId }
                ?: throw NotFoundException("Task artifact not found")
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
