package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.supportsBuiltInTool
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.UpdateAssistantModelRequest
import me.rerere.rikkahub.web.dto.UpdateAssistantRequest
import me.rerere.rikkahub.web.dto.UpdateAssistantReasoningLevelRequest
import me.rerere.rikkahub.web.dto.UpdateAssistantMcpServersRequest
import me.rerere.rikkahub.web.dto.UpdateAssistantInjectionsRequest
import me.rerere.rikkahub.web.dto.UpdateBuiltInToolRequest
import me.rerere.rikkahub.web.dto.UpdateFavoriteModelsRequest
import me.rerere.rikkahub.web.dto.UpdateFavoriteModelsResponse
import me.rerere.rikkahub.web.dto.UpdateSearchEnabledRequest
import me.rerere.rikkahub.web.dto.UpdateSearchServiceRequest
import java.util.Locale
import kotlin.uuid.Uuid

fun Route.settingsRoutes(
    settingsStore: SettingsStore
) {
    route("/settings") {
        post("/assistant") {
            val request = call.receive<UpdateAssistantRequest>()
            val assistantId = request.assistantId.toUuid("assistantId")
            if (assistantId != DEFAULT_ASSISTANT_ID) throw BadRequestException("Only the main bot can be configured")

            settingsStore.update { settings ->
                if (settings.assistants.none { it.id == assistantId }) throw NotFoundException("Assistant not found")
                settings.copy(assistantId = assistantId)
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/model") {
            val request = call.receive<UpdateAssistantModelRequest>()
            val assistantId = request.assistantId.toUuid("assistantId")
            if (assistantId != DEFAULT_ASSISTANT_ID) throw BadRequestException("Only the main bot can be configured")
            val modelId = request.modelId.toUuid("modelId")

            val settings = settingsStore.awaitLoadedSettings()
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            val model = settings.findModelById(modelId)
                ?: throw NotFoundException("Model not found")
            if (model.type != ModelType.CHAT) {
                throw BadRequestException("modelId must be a chat model")
            }

            settingsStore.updateAssistantModel(assistantId, modelId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/thinking-budget") {
            val request = call.receive<UpdateAssistantReasoningLevelRequest>()
            val assistantId = request.assistantId.toUuid("assistantId")
            if (assistantId != DEFAULT_ASSISTANT_ID) throw BadRequestException("Only the main bot can be configured")

            val settings = settingsStore.awaitLoadedSettings()
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            settingsStore.updateAssistantReasoningLevel(assistantId, request.reasoningLevel)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/mcp") {
            val request = call.receive<UpdateAssistantMcpServersRequest>()
            val assistantId = request.assistantId.toUuid("assistantId")
            if (assistantId != DEFAULT_ASSISTANT_ID) throw BadRequestException("Only the main bot can be configured")

            val settings = settingsStore.awaitLoadedSettings()
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            val validServerIds = settings.mcpServers.map { it.id }.toSet()
            val requestedServerIds = request.mcpServerIds.map { it.toUuid("mcpServerIds") }.toSet()
            if (!validServerIds.containsAll(requestedServerIds)) {
                throw BadRequestException("mcpServerIds contains unknown server id")
            }

            settingsStore.updateAssistantMcpServers(assistantId, requestedServerIds)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/assistant/injections") {
            val request = call.receive<UpdateAssistantInjectionsRequest>()
            val assistantId = request.assistantId.toUuid("assistantId")
            if (assistantId != DEFAULT_ASSISTANT_ID) throw BadRequestException("Only the main bot can be configured")

            val settings = settingsStore.awaitLoadedSettings()
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
            val requestedModeInjectionIds =
                request.modeInjectionIds.map { it.toUuid("modeInjectionIds") }.toSet()
            if (!validModeInjectionIds.containsAll(requestedModeInjectionIds)) {
                throw BadRequestException("modeInjectionIds contains unknown injection id")
            }

            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val requestedLorebookIds = request.lorebookIds.map { it.toUuid("lorebookIds") }.toSet()
            if (!validLorebookIds.containsAll(requestedLorebookIds)) {
                throw BadRequestException("lorebookIds contains unknown lorebook id")
            }

            val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
            val requestedQuickMessageIds =
                request.quickMessageIds.map { it.toUuid("quickMessageIds") }.toSet()
            if (!validQuickMessageIds.containsAll(requestedQuickMessageIds)) {
                throw BadRequestException("quickMessageIds contains unknown quick message id")
            }

            settingsStore.updateAssistantInjections(
                assistantId = assistantId,
                modeInjectionIds = requestedModeInjectionIds,
                lorebookIds = requestedLorebookIds,
                quickMessageIds = requestedQuickMessageIds,
            )
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/search/enabled") {
            val request = call.receive<UpdateSearchEnabledRequest>()
            val assistantId = request.assistantId.toUuid("assistantId")
            if (assistantId != DEFAULT_ASSISTANT_ID) throw BadRequestException("Only the main bot can be configured")

            val settings = settingsStore.awaitLoadedSettings()
            if (settings.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }

            settingsStore.updateAssistantWebSearch(assistantId, request.enabled)
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/search/service") {
            val request = call.receive<UpdateSearchServiceRequest>()

            settingsStore.update { settings ->
                if (settings.searchServices.isEmpty()) {
                    throw BadRequestException("No search services configured")
                }
                if (request.index !in settings.searchServices.indices) {
                    throw BadRequestException("search service index out of range")
                }
                settings.copy(searchServiceSelected = request.index)
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/model/built-in-tool") {
            val request = call.receive<UpdateBuiltInToolRequest>()
            val modelId = request.modelId.toUuid("modelId")
            val targetTool = parseBuiltInTool(request.tool)

            settingsStore.update { settings ->
                val model = settings.findModelById(modelId)
                    ?: throw NotFoundException("Model not found")
                if (model.type != ModelType.CHAT) {
                    throw BadRequestException("modelId must be a chat model")
                }
                if (request.enabled) {
                    val provider = model.findProvider(settings.providers)
                        ?: throw BadRequestException("Model provider not found")
                    if (!provider.supportsBuiltInTool(targetTool)) {
                        throw BadRequestException("Built-in tool is not supported by this provider")
                    }
                }

                val updatedModel = model.copy(
                    tools = if (request.enabled) {
                        model.tools + targetTool
                    } else {
                        model.tools - targetTool
                    }
                )

                settings.copy(
                    providers = settings.providers.map { provider ->
                        provider.editModel(updatedModel)
                    }
                )
            }

            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        post("/favorite-models") {
            val request = call.receive<UpdateFavoriteModelsRequest>()
            val requestedFavoriteIds = request.modelIds.map { it.toUuid("modelId") }
            call.respond(HttpStatusCode.OK, updateWebFavoriteModels(settingsStore, requestedFavoriteIds))
        }
    }
}

/**
 * Persists a Web favorite-models update and returns the canonical list actually written by the
 * transaction. The awaited snapshot is an availability/fail-closed gate only: model validation
 * runs inside the serialized transaction against the latest persisted settings, because the
 * cached settingsFlow snapshot can lag a just-completed settings write.
 */
internal suspend fun updateWebFavoriteModels(
    settingsStore: SettingsStore,
    requestedFavoriteIds: List<Uuid>,
): UpdateFavoriteModelsResponse {
    val loadedSettings = settingsStore.awaitLoadedSettings()
    if (loadedSettings.init) {
        throw ConflictException("Settings are not loaded yet")
    }
    val persisted = settingsStore.updateAndGet { settings ->
        if (settings.init) {
            throw ConflictException("Settings are not loaded yet")
        }
        settings.copy(
            favoriteModels = resolveFavoriteModelIds(requestedFavoriteIds, settings),
        )
    } ?: throw ConflictException("Settings are not loaded yet")
    return UpdateFavoriteModelsResponse(
        favoriteModels = persisted.favoriteModels.map { it.toString() },
    )
}

/**
 * Validates the Web favorite list against the loaded settings: duplicate UUIDs collapse to
 * their first occurrence (preserving order), unknown model IDs are rejected with 400, and a
 * not-yet-loaded dummy settings snapshot is rejected instead of being persisted.
 */
internal fun resolveFavoriteModelIds(
    requestedIds: List<Uuid>,
    settings: Settings,
): List<Uuid> {
    if (settings.init) {
        throw ConflictException("Settings are not loaded yet")
    }
    val ids = requestedIds.distinct()
    val validModelIds = settings.providers.flatMap { it.models }.mapTo(HashSet()) { it.id }
    if (ids.any { it !in validModelIds }) {
        throw BadRequestException("modelIds contains unknown model id")
    }
    return ids
}

private fun parseBuiltInTool(tool: String): BuiltInTools {
    return when (tool.trim().lowercase(Locale.ROOT)) {
        "search" -> BuiltInTools.Search
        "url_context", "url-context", "urlcontext" -> BuiltInTools.UrlContext
        "image_generation", "image-generation", "imagegeneration" -> BuiltInTools.ImageGeneration
        else -> throw BadRequestException("Unsupported built-in tool")
    }
}
