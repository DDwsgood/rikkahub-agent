package me.rerere.rikkahub.web.routes

import io.ktor.server.routing.Route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.takeWhile
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.WebAuth
import me.rerere.rikkahub.web.dto.ConversationListInvalidateEvent
import me.rerere.rikkahub.web.dto.FolderListEvent
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toWebSettingsDto
import me.rerere.rikkahub.web.webAccessError
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Multiplexed server-sent events stream.
 *
 * A single `/api/events` connection carries several event types, distinguished by the
 * SSE `event:` field, so new event kinds can be added without opening a new connection:
 *  - `settings`                     -> full Settings snapshot
 *  - `conversation_list_invalidate` -> the Main Bot conversation list changed
 *  - `folders`                      -> the Main Bot folder list changed
 *
 * Per-conversation streaming (generation updates) keeps its own dedicated connection
 * at `/api/conversations/{id}/stream`.
 */
internal fun Route.eventsRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    webAuth: WebAuth,
) {
    sse("/events") {
        heartbeat {
            period = 15.seconds
        }

        // Redacted settings snapshot (allowlist DTO; never streams API keys/passwords/tokens).
        // distinctUntilChanged AFTER projection so credential-only changes never emit noisy events.
        val settingsEvents = settingsStore.settingsFlow
            .map { settings -> settings.toWebSettingsDto() }
            .distinctUntilChanged()
            .map { dto ->
                EventPayload(event = "settings", json = JsonInstant.encodeToString(dto))
            }

        // Conversation list invalidation for the pinned Main Bot only. Never follow the
        // drifting legacy assistant pointer: Web clients only show/serve Main Bot
        // conversations, so a drifted pointer would silence invalidations for the visible list.
        val conversationListEvents = webConversationListEvents(
            conversationsOfAssistant = { assistantId ->
                conversationRepo.getConversationsOfAssistant(assistantId)
            },
            generationJobs = chatService.getConversationJobs(),
        )

        // Main Bot folder list (Room flow emits on any change).
        val folderEvents = webFolderEvents(
            foldersOfAssistant = { assistantId -> folderRepo.getFoldersOfAssistant(assistantId) },
        )

        // Heartbeats don't drive the data flows, so merge a periodic ticker to re-evaluate
        // authentication/revocation while the stream is idle (password change, logout).
        val authRecheckTicker = flow {
            while (true) {
                delay(5.seconds)
                emit(EventPayload(event = "tick", json = ""))
            }
        }

        merge(
            settingsEvents,
            conversationListEvents,
            folderEvents,
            authRecheckTicker,
        ).takeWhile {
            call.webAccessError(webAuth) == null
        }.collect { payload ->
            if (payload.event != "tick") {
                send(data = payload.json, event = payload.event)
            }
        }
    }
}

internal fun webConversationListEvents(
    conversationsOfAssistant: (Uuid) -> Flow<List<Conversation>>,
    generationJobs: Flow<Map<Uuid, Job?>>,
): Flow<EventPayload> = combine(
    conversationsOfAssistant(WEB_MAIN_BOT_ASSISTANT_ID),
    generationJobs,
) { conversations, jobs ->
    // Key per conversation folds in generation state (so start/stop invalidates the
    // sidebar even when content isn't persisted) and folderId (so moving a
    // conversation between folders invalidates other clients' folder views).
    conversations.map { conversation ->
        buildString {
            append(conversation.id)
            append('|')
            append(conversation.updateAt.toEpochMilli())
            append('|')
            append(jobs[conversation.id] != null)
            append('|')
            append(conversation.folderId?.toString().orEmpty())
        }
    }
}
    .distinctUntilChanged()
    .map {
        EventPayload(
            event = "conversation_list_invalidate",
            json = JsonInstant.encodeToString(
                webConversationListInvalidationEvent(System.currentTimeMillis())
            )
        )
    }

internal fun webFolderEvents(
    foldersOfAssistant: (Uuid) -> Flow<List<Folder>>,
): Flow<EventPayload> = foldersOfAssistant(WEB_MAIN_BOT_ASSISTANT_ID).map { folders ->
    EventPayload(
        event = "folders",
        json = JsonInstant.encodeToString(webFolderListEvent(folders))
    )
}

/** Event payloads always report the pinned Main Bot, independent of any legacy drift. */
internal fun webConversationListInvalidationEvent(timestamp: Long): ConversationListInvalidateEvent =
    ConversationListInvalidateEvent(
        assistantId = WEB_MAIN_BOT_ASSISTANT_ID.toString(),
        timestamp = timestamp,
    )

internal fun webFolderListEvent(folders: List<Folder>): FolderListEvent =
    FolderListEvent(
        assistantId = WEB_MAIN_BOT_ASSISTANT_ID.toString(),
        folders = folders.map { it.toDto() },
    )

internal data class EventPayload(
    val event: String,
    val json: String,
)
