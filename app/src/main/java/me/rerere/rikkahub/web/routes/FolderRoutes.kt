package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.ConflictException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.CreateFolderRequest
import me.rerere.rikkahub.web.dto.RenameFolderRequest
import me.rerere.rikkahub.web.dto.toDto
import kotlin.uuid.Uuid

/**
 * Single-Main-Bot invariant for Web routes: folders and visible conversations always belong to
 * the pinned Main Bot assistant, never to the drifting legacy assistant pointer.
 */
internal val WEB_MAIN_BOT_ASSISTANT_ID: Uuid = DEFAULT_ASSISTANT_ID

internal suspend fun listWebFolders(
    foldersOfAssistant: (Uuid) -> Flow<List<Folder>>,
): List<Folder> = foldersOfAssistant(WEB_MAIN_BOT_ASSISTANT_ID).first()

internal suspend fun createWebFolder(
    createFolder: suspend (Uuid, String) -> Folder,
    rawName: String,
): Folder {
    val name = rawName.trim()
    if (name.isEmpty()) {
        throw BadRequestException("Folder name must not be blank")
    }
    return createFolder(WEB_MAIN_BOT_ASSISTANT_ID, name)
}

internal fun requireWebMainBotFolder(folder: Folder?): Folder {
    val existing = folder ?: throw NotFoundException("Folder not found")
    if (existing.assistantId != WEB_MAIN_BOT_ASSISTANT_ID) {
        throw NotFoundException("Folder not found")
    }
    return existing
}

fun Route.folderRoutes(
    chatService: ChatService,
    folderRepo: FolderRepository,
    @Suppress("UNUSED_PARAMETER") settingsStore: SettingsStore,
) {
    route("/folders") {
        // GET /api/folders - List Main Bot folders
        get {
            val folders = listWebFolders { assistantId -> folderRepo.getFoldersOfAssistant(assistantId) }
            call.respond(folders.map { it.toDto() })
        }

        // POST /api/folders - Create a folder under the Main Bot
        post {
            val request = call.receive<CreateFolderRequest>()
            val folder = createWebFolder(
                createFolder = { assistantId, name -> folderRepo.createFolder(assistantId, name) },
                rawName = request.name,
            )
            call.respond(HttpStatusCode.Created, folder.toDto())
        }

        // POST /api/folders/{id}/rename - Rename a Main Bot folder
        post("/{id}/rename") {
            val uuid = call.parameters["id"].toUuid("folder id")
            val request = call.receive<RenameFolderRequest>()
            val name = request.name.trim()
            if (name.isEmpty()) {
                throw BadRequestException("Folder name must not be blank")
            }

            requireWebMainBotFolder(folderRepo.getFolderById(uuid))
            folderRepo.renameFolder(uuid, name)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // DELETE /api/folders/{id} - Delete a Main Bot folder (conversations are kept, just unfiled)
        delete("/{id}") {
            val uuid = call.parameters["id"].toUuid("folder id")
            requireWebMainBotFolder(folderRepo.getFolderById(uuid))

            // Refuse to delete while a conversation inside is still generating
            if (chatService.hasGeneratingConversationInFolder(uuid)) {
                throw ConflictException("Folder has a generating conversation")
            }

            chatService.deleteFolder(uuid)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
