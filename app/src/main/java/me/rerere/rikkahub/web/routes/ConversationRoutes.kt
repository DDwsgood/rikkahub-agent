package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.takeWhile
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.ForbiddenException
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.WebAuth
import me.rerere.rikkahub.web.webAccessError
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.ConversationListDto
import me.rerere.rikkahub.web.dto.CreateConversationRequest
import me.rerere.rikkahub.web.dto.ConversationNodeUpdateEvent
import me.rerere.rikkahub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkahub.web.dto.EditMessageRequest
import me.rerere.rikkahub.web.dto.ErrorEvent
import me.rerere.rikkahub.web.dto.ForkConversationRequest
import me.rerere.rikkahub.web.dto.ForkConversationResponse
import me.rerere.rikkahub.web.dto.MoveConversationRequest
import me.rerere.rikkahub.web.dto.MoveConversationToFolderRequest
import me.rerere.rikkahub.web.dto.PagedResult
import me.rerere.rikkahub.web.dto.RegenerateRequest
import me.rerere.rikkahub.web.dto.SelectMessageNodeRequest
import me.rerere.rikkahub.web.dto.SendMessageRequest
import me.rerere.rikkahub.web.dto.ToolApprovalRequest
import me.rerere.rikkahub.web.dto.MessageSearchResultDto
import me.rerere.rikkahub.web.dto.UpdateConversationInjectionsRequest
import me.rerere.rikkahub.web.dto.UpdateConversationTitleRequest
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toListDto
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** Main Bot assistant row for Web route ownership/new-conversation defaults. */
internal fun mainBotAssistantForWeb(settings: Settings): Assistant? =
    settings.assistants.firstOrNull { it.id == WEB_MAIN_BOT_ASSISTANT_ID }

/**
 * Bot-mode session metadata for a conversation created/forked by the Web UI.
 *
 * Web conversations are persistent Main Bot chats (not private scratchpads/tasks), so they
 * receive an explicit `MAIN_BOT` session row pinned to the global capability packs. Without
 * a row, `ChatService.resolveSessionToolPolicy` classifies them as strict-empty unscoped
 * sessions and silently drops Main Bot orchestration/memory/pack-gated tools. Pre-migration
 * (legacy multi-assistant) installs keep the historical row-less behavior.
 */
internal fun webConversationSessionRow(
    settings: Settings,
    conversationId: Uuid,
    title: String,
    nowMs: Long = System.currentTimeMillis(),
): TaskSession? {
    if (!settings.botModeMigrated) return null
    return TaskSession(
        conversationId = conversationId,
        parentConversationId = null,
        agentRunId = null,
        sessionKind = SessionKind.MAIN_BOT,
        triggerSource = TaskTriggerSource.USER_DISPATCH,
        title = title,
        modelTier = ModelTier.BALANCED,
        resolvedModelId = CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED),
        grantedPacks = settings.enabledCapabilityPacks,
        presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
        status = TaskSessionStatus.RUNNING,
        createdAtMs = nowMs,
        updatedAtMs = nowMs,
    )
}

/**
 * Single-Bot Web ownership contract: `POST /conversations/{id}/move` may only target the
 * pinned Main Bot. The Web API never adopts a deprecated legacy assistant.
 */
internal fun requireWebMainBotMoveTarget(settings: Settings, targetAssistantId: Uuid) {
    if (targetAssistantId != WEB_MAIN_BOT_ASSISTANT_ID) {
        throw BadRequestException("Conversations can only belong to the main bot")
    }
    if (settings.assistants.none { it.id == WEB_MAIN_BOT_ASSISTANT_ID }) {
        throw BadRequestException("Assistant not found")
    }
}

internal data class WebToolApprovalCommand(
    val toolCallId: String,
    val approved: Boolean,
    val reason: String,
    val answer: String?,
    val scope: ChatService.ApprovalScope,
    val toolName: String?,
)

internal suspend fun listWebConversations(
    conversationsOfAssistant: suspend (Uuid) -> List<Conversation>,
    privateIds: Set<Uuid>,
    generationJobs: Map<Uuid, Job?>,
): List<ConversationListDto> =
    conversationsOfAssistant(WEB_MAIN_BOT_ASSISTANT_ID)
        .filterNot { it.id in privateIds }
        .map { conversation ->
            conversation.toListDto(isGenerating = generationJobs[conversation.id] != null)
        }

internal fun dispatchWebToolApproval(
    conversationId: Uuid,
    request: ToolApprovalRequest,
    handleToolApproval: (
        Uuid,
        String,
        Boolean,
        String,
        String?,
        ChatService.ApprovalScope,
        String?
    ) -> Unit,
) {
    val command = parseWebToolApprovalRequest(request)
    handleToolApproval(
        conversationId,
        command.toolCallId,
        command.approved,
        command.reason,
        command.answer,
        command.scope,
        command.toolName,
    )
}

/**
 * Validates/normalises a Web tool-approval payload. Broader scopes require an explicit
 * tool name (which ChatService still verifies against the actual Pending tool), and unknown
 * scopes or blank identifiers are rejected instead of silently degrading.
 */
internal fun parseWebToolApprovalRequest(request: ToolApprovalRequest): WebToolApprovalCommand {
    val toolCallId = request.toolCallId.trim()
    if (toolCallId.isEmpty()) {
        throw BadRequestException("toolCallId is required")
    }
    val scope = when (val rawScope = request.scope?.trim()?.lowercase()) {
        null, "", "once" -> ChatService.ApprovalScope.Once
        "chat" -> ChatService.ApprovalScope.ChatScope
        "always" -> ChatService.ApprovalScope.Always
        else -> throw BadRequestException("Unsupported approval scope: $rawScope")
    }
    val toolName = request.toolName?.trim()?.takeIf { it.isNotEmpty() }
    if (request.toolName != null && toolName == null) {
        throw BadRequestException("toolName must not be blank")
    }
    if (scope != ChatService.ApprovalScope.Once) {
        if (!request.approved) {
            throw BadRequestException("Approval scope requires approved=true")
        }
        if (toolName == null) {
            throw BadRequestException("toolName is required for broader approval scopes")
        }
    }
    return WebToolApprovalCommand(
        toolCallId = toolCallId,
        approved = request.approved,
        reason = request.reason,
        answer = request.answer,
        scope = scope,
        toolName = toolName,
    )
}

internal fun Route.conversationRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    webAuth: WebAuth,
    taskSessionRepository: TaskSessionRepository? = null,
) {
    suspend fun visibleId(raw: String?): Uuid {
        val id = raw.toUuid("conversation id")
        if (!conversationRepo.existsConversationById(id) || conversationRepo.isPrivateSession(id)) {
            throw NotFoundException("Conversation not found")
        }
        return id
    }
    suspend fun privateIds() = conversationRepo.historyKinds().first().filterValues {
        it == SessionKind.SCRATCHPAD || it == SessionKind.TASK
    }.keys
    fun authRecheckTicker() = flow {
        while (true) {
            delay(5.seconds)
            emit(ConversationStreamPayload.AuthRecheck)
        }
    }

    route("/conversations") {
        // POST /api/conversations - Explicitly create a (possibly empty) conversation.
        // Arbitrary UUIDs are never materialized implicitly by message/stream routes.
        post {
            val request = runCatching { call.receive<CreateConversationRequest>() }
                .getOrDefault(CreateConversationRequest())
            val uuid = request.id?.let { it.toUuid("conversation id") } ?: Uuid.random()
            if (uuid == MAIN_BOT_CONVERSATION_ID) {
                throw ConflictException("Conversation id is reserved")
            }
            if (conversationRepo.existsConversationById(uuid) || conversationRepo.isPrivateSession(uuid)) {
                throw ConflictException("Conversation already exists")
            }
            val settings = settingsStore.settingsFlow.first()
            val assistant = mainBotAssistantForWeb(settings)
            val conversation = Conversation.ofId(
                id = uuid,
                assistantId = WEB_MAIN_BOT_ASSISTANT_ID,
                newConversation = true,
            ).updateCurrentMessages(assistant?.presetMessages.orEmpty())
            conversationRepo.insertConversation(conversation)
            webConversationSessionRow(settings, conversation.id, conversation.title)?.let { session ->
                taskSessionRepository?.upsert(session)
            }
            call.respond(HttpStatusCode.Created, conversation.toDto(isGenerating = false))
        }

        // GET /api/conversations - List conversations of the Main Bot
        get {
            val generationJobs = chatService.getConversationJobs().first()
            val hidden = privateIds()
            val conversations = listWebConversations(
                conversationsOfAssistant = { assistantId ->
                    conversationRepo.getConversationsOfAssistant(assistantId).first()
                },
                privateIds = hidden,
                generationJobs = generationJobs,
            )
            call.respond(conversations)
        }

        // GET /api/conversations/paged?offset=0&limit=20&query=foo&folderId=none|<uuid>
        // folderId: absent = all conversations, "none" = unfiled only, <uuid> = that folder
        get("/paged") {
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            val folderParam = call.request.queryParameters["folderId"]?.trim()

            if (offset < 0) {
                throw BadRequestException("offset must be >= 0")
            }
            if (limit !in 1..100) {
                throw BadRequestException("limit must be in 1..100")
            }

            val page = when {
                // Search ignores folder filter (searches across all Main Bot conversations)
                query.isNotBlank() -> conversationRepo.searchConversationsOfAssistantPage(
                    assistantId = WEB_MAIN_BOT_ASSISTANT_ID,
                    titleKeyword = query,
                    offset = offset,
                    limit = limit
                )

                folderParam == null -> conversationRepo.getConversationsOfAssistantPage(
                    assistantId = WEB_MAIN_BOT_ASSISTANT_ID,
                    offset = offset,
                    limit = limit
                )

                folderParam.isEmpty() || folderParam == "none" ->
                    conversationRepo.getUnfiledConversationsOfAssistantPage(
                        assistantId = WEB_MAIN_BOT_ASSISTANT_ID,
                        offset = offset,
                        limit = limit
                    )

                else -> {
                    val folderId = folderParam.toUuid("folderId")
                    val folder = folderRepo.getFolderById(folderId)
                        ?: throw NotFoundException("Folder not found")
                    if (folder.assistantId != WEB_MAIN_BOT_ASSISTANT_ID) {
                        throw NotFoundException("Folder not found")
                    }
                    conversationRepo.getConversationsOfFolderPage(
                        folderId = folderId,
                        offset = offset,
                        limit = limit
                    )
                }
            }
            val generationJobs = chatService.getConversationJobs().first()

            val hidden = privateIds()
            call.respond(
                PagedResult(
                    items = page.items.filterNot { it.id in hidden }.map { conversation ->
                        conversation.toListDto(isGenerating = generationJobs[conversation.id] != null)
                    },
                    nextOffset = page.nextOffset
                )
            )
        }

        // GET /api/conversations/search?query=foo - Full-text search messages
        get("/search") {
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            if (query.isBlank()) {
                call.respond(emptyList<MessageSearchResultDto>())
                return@get
            }
            val results = conversationRepo.searchMessages(query)
            val hidden = privateIds().mapTo(hashSetOf()) { it.toString() }
            call.respond(results.filterNot { it.conversationId in hidden }.map { result ->
                MessageSearchResultDto(
                    nodeId = result.nodeId,
                    messageId = result.messageId,
                    conversationId = result.conversationId,
                    title = result.title,
                    updateAt = result.updateAt.toEpochMilli(),
                    snippet = result.snippet,
                )
            })
        }

        // GET /api/conversations/{id} - Get single conversation
        get("/{id}") {
            val uuid = visibleId(call.parameters["id"])
            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            val isGenerating = chatService.getGenerationJobStateFlow(uuid).first() != null
            call.respond(conversation.toDto(isGenerating))
        }

        // DELETE /api/conversations/{id} - Delete conversation
        delete("/{id}") {
            val uuid = visibleId(call.parameters["id"])
            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            if (uuid == MAIN_BOT_CONVERSATION_ID) throw ForbiddenException("Cannot delete the main bot")
            chatService.deleteHistoryConversation(conversation)
            call.respond(HttpStatusCode.NoContent)
        }

        // POST /api/conversations/{id}/pin - Toggle pinned status
        post("/{id}/pin") {
            val uuid = visibleId(call.parameters["id"])
            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            chatService.saveConversation(uuid, conversation.copy(isPinned = !conversation.isPinned))
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/regenerate-title - Regenerate conversation title
        post("/{id}/regenerate-title") {
            val uuid = visibleId(call.parameters["id"])
            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            chatService.generateTitle(uuid, conversation, force = true)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/title - Update conversation title
        post("/{id}/title") {
            val uuid = visibleId(call.parameters["id"])
            val request = call.receive<UpdateConversationTitleRequest>()
            val title = request.title.trim()

            if (title.isEmpty()) {
                throw BadRequestException("Title must not be blank")
            }

            if (!chatService.updateConversationTitle(uuid, title)) {
                throw NotFoundException("Conversation not found")
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/injections - Update conversation-scoped prompt injections
        post("/{id}/injections") {
            val uuid = visibleId(call.parameters["id"])
            val request = call.receive<UpdateConversationInjectionsRequest>()
            conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            chatService.initializeConversation(uuid)
            val conversation = chatService.getConversationFlow(uuid).first()
            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.assistants.firstOrNull { it.id == conversation.assistantId }
                ?: throw NotFoundException("Assistant not found")
            if (!assistant.allowConversationPromptInjection) {
                throw BadRequestException("Conversation prompt injection is not enabled for this assistant")
            }

            val (modeInjectionIds, lorebookIds) = validateConversationInjectionIds(
                settings = settings,
                modeInjectionIds = request.modeInjectionIds,
                lorebookIds = request.lorebookIds,
            )
            val updatedConversation = conversation.copy(
                modeInjectionIds = modeInjectionIds,
                lorebookIds = lorebookIds,
            )
            chatService.saveConversation(uuid, updatedConversation)

            val isGenerating = chatService.getGenerationJobStateFlow(uuid).first() != null
            call.respond(HttpStatusCode.OK, updatedConversation.toDto(isGenerating))
        }

        // POST /api/conversations/{id}/move - Move conversation to the Main Bot (single-bot mode)
        post("/{id}/move") {
            val uuid = visibleId(call.parameters["id"])
            if (uuid == MAIN_BOT_CONVERSATION_ID) throw ForbiddenException("Cannot move the main bot")
            val request = call.receive<MoveConversationRequest>()
            val targetAssistantId = request.assistantId.toUuid("assistant id")

            val settings = settingsStore.settingsFlow.first()
            requireWebMainBotMoveTarget(settings, targetAssistantId)

            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")
            if (conversation.assistantId == WEB_MAIN_BOT_ASSISTANT_ID) {
                // Already owned by the Main Bot; avoid clearing folder/grants on a no-op move.
                call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
                return@post
            }

            // Same rationale as ChatVM.moveConversationToAssistant — drop ChatScope grants
            // because they were authorised under the previous assistant's behaviour.
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.clearChat(uuid)
            chatService.saveConversation(uuid, conversation.copy(assistantId = targetAssistantId, folderId = null))
            if (taskSessionRepository?.getById(uuid) == null) {
                webConversationSessionRow(settings, uuid, conversation.title)?.let { session ->
                    taskSessionRepository?.upsert(session)
                }
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/folder - Move conversation to a folder (null = unfiled)
        post("/{id}/folder") {
            val uuid = visibleId(call.parameters["id"])
            val request = call.receive<MoveConversationToFolderRequest>()

            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            val targetFolderId = request.folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id")
            if (targetFolderId != null) {
                val folder = folderRepo.getFolderById(targetFolderId)
                    ?: throw NotFoundException("Folder not found")
                if (folder.assistantId != conversation.assistantId ||
                    folder.assistantId != WEB_MAIN_BOT_ASSISTANT_ID
                ) {
                    throw BadRequestException("Folder belongs to another assistant")
                }
            }

            chatService.moveConversationToFolder(uuid, targetFolderId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/messages - Send a message
        post("/{id}/messages") {
            val uuid = visibleId(call.parameters["id"])
            val request = call.receive<SendMessageRequest>()

            chatService.initializeConversation(uuid)
            applyInitialConversationInjections(
                chatService = chatService,
                settingsStore = settingsStore,
                conversationId = uuid,
                modeInjectionIds = request.modeInjectionIds,
                lorebookIds = request.lorebookIds,
            )
            chatService.sendMessage(uuid, request.parts, answer = true)

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/messages/{messageId}/edit - Edit a message as a new branch version
        post("/{id}/messages/{messageId}/edit") {
            val uuid = visibleId(call.parameters["id"])
            val messageId = call.parameters["messageId"].toUuid("message id")
            val request = call.receive<EditMessageRequest>()

            chatService.initializeConversation(uuid)
            chatService.editMessage(uuid, messageId, request.parts)

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/fork - Create a forked conversation up to message
        post("/{id}/fork") {
            val uuid = visibleId(call.parameters["id"])
            val request = call.receive<ForkConversationRequest>()
            val messageId = request.messageId.toUuid("message id")

            chatService.initializeConversation(uuid)
            val fork = chatService.forkConversationAtMessage(uuid, messageId)
            val settings = settingsStore.settingsFlow.first()
            webConversationSessionRow(settings, fork.id, fork.title)?.let { session ->
                taskSessionRepository?.upsert(session)
            }

            call.respond(HttpStatusCode.Created, ForkConversationResponse(conversationId = fork.id.toString()))
        }

        // DELETE /api/conversations/{id}/messages/{messageId} - Delete a message
        delete("/{id}/messages/{messageId}") {
            val uuid = visibleId(call.parameters["id"])
            val messageId = call.parameters["messageId"].toUuid("message id")

            chatService.initializeConversation(uuid)
            chatService.deleteMessage(uuid, messageId)

            call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
        }

        // POST /api/conversations/{id}/nodes/{nodeId}/select - Switch branch selection for a message node
        post("/{id}/nodes/{nodeId}/select") {
            val uuid = visibleId(call.parameters["id"])
            val nodeId = call.parameters["nodeId"].toUuid("node id")
            val request = call.receive<SelectMessageNodeRequest>()

            chatService.initializeConversation(uuid)
            chatService.selectMessageNode(uuid, nodeId, request.selectIndex)

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/regenerate - Regenerate message
        post("/{id}/regenerate") {
            val uuid = visibleId(call.parameters["id"])
            val request = call.receive<RegenerateRequest>()
            val messageId = request.messageId.toUuid("message id")

            chatService.initializeConversation(uuid)
            val conversation = chatService.getConversationFlow(uuid).first()
            val node = conversation.getMessageNodeByMessageId(messageId)
            val message = node?.messages?.find { it.id == messageId }
                ?: throw NotFoundException("Message not found")

            chatService.regenerateAtMessage(uuid, message)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/stop - Stop generation
        post("/{id}/stop") {
            val uuid = visibleId(call.parameters["id"])
            chatService.stopGeneration(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "stopped"))
        }

        // POST /api/conversations/{id}/tool-approval - Handle tool approval
        post("/{id}/tool-approval") {
            val uuid = visibleId(call.parameters["id"])
            val request = call.receive<ToolApprovalRequest>()
            dispatchWebToolApproval(uuid, request) { conversationId, toolCallId, approved, reason, answer, scope, toolName ->
                chatService.handleToolApproval(
                    conversationId = conversationId,
                    toolCallId = toolCallId,
                    approved = approved,
                    reason = reason,
                    answer = answer,
                    scope = scope,
                    toolName = toolName,
                )
            }
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // SSE /api/conversations/{id}/stream - Stream conversation updates
        sse("/{id}/stream") {
            val id = call.parameters["id"] ?: return@sse
            val uuid = runCatching { Uuid.parse(id) }.getOrNull() ?: return@sse
            if (!conversationRepo.existsConversationById(uuid) || conversationRepo.isPrivateSession(uuid)) {
                return@sse
            }

            chatService.initializeConversation(uuid)
            chatService.addConversationReference(uuid)

            heartbeat {
                period = 1.seconds
            }

            try {
                var sequence = 0L
                var previousDto: ConversationDto? = null

                val knownErrorIds = chatService.errors.value.map { it.id }.toMutableSet()

                val conversationEvents = combine(
                    chatService.getConversationFlow(uuid),
                    chatService
                        .getGenerationJobStateFlow(uuid)
                        .map { it != null }
                        .distinctUntilChanged()
                ) { conversation, isGenerating ->
                    ConversationStreamPayload.Conversation(conversation.toDto(isGenerating))
                }

                val errorEvents = chatService.errors.map { errors ->
                    errors
                        .asSequence()
                        .filter { it.conversationId == uuid && knownErrorIds.add(it.id) }
                        .map { chatError ->
                            chatError.error.message?.takeIf { it.isNotBlank() }
                                ?: chatError.error.toString()
                        }
                        .toList()
                }.map { events ->
                    ConversationStreamPayload.BatchErrors(events)
                }

                merge(conversationEvents, errorEvents, authRecheckTicker()).takeWhile {
                    call.webAccessError(webAuth) == null
                }.collect { payload ->
                    when (payload) {
                        ConversationStreamPayload.AuthRecheck -> Unit
                        is ConversationStreamPayload.Conversation -> {
                            sequence += 1
                            val currentDto = payload.value
                            val nodeDiff = previousDto?.singleNodeDiffOrNull(currentDto)
                            if (nodeDiff != null) {
                                val json = JsonInstant.encodeToString(
                                    ConversationNodeUpdateEvent(
                                        seq = sequence,
                                        conversationId = currentDto.id,
                                        nodeId = nodeDiff.node.id,
                                        nodeIndex = nodeDiff.nodeIndex,
                                        node = nodeDiff.node,
                                        updateAt = currentDto.updateAt,
                                        isGenerating = currentDto.isGenerating
                                    )
                                )
                                send(data = json, event = "node_update")
                            } else {
                                val json = JsonInstant.encodeToString(
                                    ConversationSnapshotEvent(
                                        seq = sequence,
                                        conversation = currentDto
                                    )
                                )
                                send(data = json, event = "snapshot")
                            }
                            previousDto = currentDto
                        }

                        is ConversationStreamPayload.BatchErrors -> {
                            payload.messages.forEach { message ->
                                val json = JsonInstant.encodeToString(
                                    ErrorEvent(message = message)
                                )
                                send(data = json, event = "error")
                            }
                        }
                    }
                }
            } finally {
                chatService.removeConversationReference(uuid)
            }
        }
    }
}

private sealed interface ConversationStreamPayload {
    data object AuthRecheck : ConversationStreamPayload
    data class Conversation(val value: ConversationDto) : ConversationStreamPayload
    data class BatchErrors(val messages: List<String>) : ConversationStreamPayload
}

private data class ConversationInjectionIds(
    val modeInjectionIds: Set<Uuid>,
    val lorebookIds: Set<Uuid>,
)

private fun validateConversationInjectionIds(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    modeInjectionIds: List<String>,
    lorebookIds: List<String>,
): ConversationInjectionIds {
    val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
    val requestedModeInjectionIds = modeInjectionIds.map { it.toUuid("modeInjectionIds") }.toSet()
    if (!validModeInjectionIds.containsAll(requestedModeInjectionIds)) {
        throw BadRequestException("modeInjectionIds contains unknown injection id")
    }

    val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
    val requestedLorebookIds = lorebookIds.map { it.toUuid("lorebookIds") }.toSet()
    if (!validLorebookIds.containsAll(requestedLorebookIds)) {
        throw BadRequestException("lorebookIds contains unknown lorebook id")
    }

    return ConversationInjectionIds(
        modeInjectionIds = requestedModeInjectionIds,
        lorebookIds = requestedLorebookIds,
    )
}

private suspend fun applyInitialConversationInjections(
    chatService: ChatService,
    settingsStore: SettingsStore,
    conversationId: Uuid,
    modeInjectionIds: List<String>?,
    lorebookIds: List<String>?,
) {
    if (modeInjectionIds == null && lorebookIds == null) {
        return
    }

    val conversation = chatService.getConversationFlow(conversationId).first()
    val settings = settingsStore.settingsFlow.first()
    val assistant = settings.assistants.firstOrNull { it.id == conversation.assistantId }
        ?: throw NotFoundException("Assistant not found")
    if (!assistant.allowConversationPromptInjection) {
        if (modeInjectionIds.orEmpty().isNotEmpty() || lorebookIds.orEmpty().isNotEmpty()) {
            throw BadRequestException("Conversation prompt injection is not enabled for this assistant")
        }
        return
    }

    val (requestedModeInjectionIds, requestedLorebookIds) = validateConversationInjectionIds(
        settings = settings,
        modeInjectionIds = modeInjectionIds ?: conversation.modeInjectionIds.map { it.toString() },
        lorebookIds = lorebookIds ?: conversation.lorebookIds.map { it.toString() },
    )

    chatService.updateConversationState(conversationId) {
        it.copy(
            modeInjectionIds = requestedModeInjectionIds,
            lorebookIds = requestedLorebookIds,
        )
    }
}
