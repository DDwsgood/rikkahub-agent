package me.rerere.rikkahub.web.routes

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.draftsReferenceUploadPath
import me.rerere.rikkahub.data.files.normalizeUploadPathOrNull
import me.rerere.rikkahub.data.files.textOrJsonReferencesUploadPath
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import java.io.File
import kotlin.uuid.Uuid

internal const val WEB_FILE_NOT_FOUND = "File not found"

/**
 * Storage boundary behind [WebFilesAccess]. Implementations MUST evaluate the Main Bot
 * ownership and private-session exclusion predicates in SQL, never by post-filtering rows
 * returned globally. Kept as an interface so the gate is testable on the JVM without Room.
 */
internal interface WebFileReferenceStore {
    suspend fun isReferencedByVisibleConversation(relativePath: String, assistantId: Uuid): Boolean
    suspend fun isReferencedByVisibleConversationOutsideSelectedBranch(
        relativePath: String,
        assistantId: Uuid,
    ): Boolean = false
    suspend fun isReferencedByNonVisibleConversation(relativePath: String, assistantId: Uuid): Boolean
    suspend fun isReferencedByVisibleSettings(relativePath: String, assistantId: Uuid): Boolean
    suspend fun isReferencedByOtherSettings(relativePath: String, assistantId: Uuid): Boolean = false
    suspend fun isReferencedByDraft(relativePath: String): Boolean = false
    suspend fun isReferencedByTaskArtifact(relativePath: String): Boolean = false
}

internal fun ConversationRepository.asWebFileReferenceStore(
    settingsProvider: suspend () -> Settings,
    filesDir: File,
): WebFileReferenceStore =
    object : WebFileReferenceStore {
        override suspend fun isReferencedByVisibleConversation(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = hasVisibleFileReferenceForAssistant(relativePath, assistantId)

        override suspend fun isReferencedByVisibleConversationOutsideSelectedBranch(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = hasVisibleConversationFileReferenceOutsideSelectedBranchForAssistant(relativePath, assistantId)

        override suspend fun isReferencedByNonVisibleConversation(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = hasNonVisibleFileReferenceForAssistant(relativePath, assistantId)

        override suspend fun isReferencedByVisibleSettings(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = settingsReferencesUploadPath(settingsProvider(), assistantId, relativePath, filesDir)

        override suspend fun isReferencedByOtherSettings(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = otherAssistantSettingsReferenceUploadPath(
            settingsProvider(),
            assistantId,
            relativePath,
            filesDir,
        )

        override suspend fun isReferencedByDraft(relativePath: String): Boolean =
            draftsReferenceUploadPath(filesDir, relativePath)

        override suspend fun isReferencedByTaskArtifact(relativePath: String): Boolean =
            hasTaskArtifactFileReferenceForAssistant(relativePath)
    }

/**
 * Single authorization gate for Web file resources.
 *
 * A file under `upload/` is Web-visible only when one of these holds for the pinned Main Bot
 * ([WEB_MAIN_BOT_ASSISTANT_ID]):
 *  1. it was uploaded by the Web API (explicit ownership); or
 *  2. it is referenced by a message in a visible Main Bot conversation (no Task/Scratchpad/
 *     unknown session-kind row, strict whitelist matching `WebConversationAccess`); or
 *  3. it is the Main Bot assistant avatar/background or the user avatar in Web-visible settings.
 *
 * Everything else in `filesDir` (`skills/`, `fonts/`, `images/`, `tool_outputs/`,
 * `task_artifacts/`, workspaces, ...) is deliberately not served through this route. Missing,
 * other-assistant, legacy-assistant, private-session and non-upload targets all resolve to the
 * same `404 File not found`, so callers cannot probe file existence or ownership.
 *
 * Deletion is stricter: an otherwise visible file is still rejected when any unselected branch
 * of a visible conversation, any non-visible conversation, any assistant's visible settings
 * (including the Main Bot's own avatar/background and the user avatar), a chat draft, or a task
 * artifact references it, so a Web delete cannot break private/other-assistant data or settings.
 */
internal class WebFilesAccess(
    private val ownershipStore: WebFileOwnershipStore,
    private val referenceStore: WebFileReferenceStore,
) {
    suspend fun isVisible(rawPath: String): Boolean {
        val canonical = normalizeUploadPath(rawPath)
        return isVisibleCanonical(canonical)
    }

    suspend fun requireVisiblePath(rawPath: String): String {
        val canonical = normalizeUploadPath(rawPath)
        if (!isVisibleCanonical(canonical)) {
            throw NotFoundException(WEB_FILE_NOT_FOUND)
        }
        return canonical
    }

    suspend fun requireVisibleEntity(entity: ManagedFileEntity): String {
        val canonical = uploadPathForEntity(entity) ?: throw NotFoundException(WEB_FILE_NOT_FOUND)
        if (!isVisibleCanonical(canonical)) {
            throw NotFoundException(WEB_FILE_NOT_FOUND)
        }
        return canonical
    }

    suspend fun requireDeletableEntity(entity: ManagedFileEntity): String {
        val canonical = uploadPathForEntity(entity) ?: throw NotFoundException(WEB_FILE_NOT_FOUND)
        // Destructive operations need explicit Web ownership or a visible conversation
        // reference; a settings-only asset (avatar/background) is readable but not deletable.
        val owner = ownershipStore.ownerOf(canonical)
        if (owner != null && owner != WEB_MAIN_BOT_ASSISTANT_ID) {
            throw NotFoundException(WEB_FILE_NOT_FOUND)
        }
        val ownedByWeb = owner == WEB_MAIN_BOT_ASSISTANT_ID
        val referencedByVisibleConversation = !ownedByWeb &&
            referenceStore.isReferencedByVisibleConversation(canonical, WEB_MAIN_BOT_ASSISTANT_ID)
        if (!ownedByWeb && !referencedByVisibleConversation) {
            throw NotFoundException(WEB_FILE_NOT_FOUND)
        }
        if (isProtectedFromDeletion(canonical)) {
            throw NotFoundException(WEB_FILE_NOT_FOUND)
        }
        return canonical
    }

    suspend fun claimUpload(relativePath: String) {
        ownershipStore.claim(normalizeUploadPath(relativePath), WEB_MAIN_BOT_ASSISTANT_ID)
    }

    suspend fun releaseUpload(relativePath: String) {
        val canonical = runCatching { normalizeUploadPath(relativePath) }.getOrNull() ?: return
        ownershipStore.release(canonical)
    }

    private suspend fun isVisibleCanonical(canonical: String): Boolean {
        val owner = ownershipStore.ownerOf(canonical)
        if (owner != null) return owner == WEB_MAIN_BOT_ASSISTANT_ID
        if (referenceStore.isReferencedByVisibleConversation(canonical, WEB_MAIN_BOT_ASSISTANT_ID)) return true
        return referenceStore.isReferencedByVisibleSettings(canonical, WEB_MAIN_BOT_ASSISTANT_ID)
    }

    private suspend fun isProtectedFromDeletion(canonical: String): Boolean {
        // Delete protection conservatively covers unselected branches of visible
        // conversations, while read visibility above stays limited to the selected branch.
        if (referenceStore.isReferencedByVisibleConversationOutsideSelectedBranch(canonical, WEB_MAIN_BOT_ASSISTANT_ID)) {
            return true
        }
        if (referenceStore.isReferencedByNonVisibleConversation(canonical, WEB_MAIN_BOT_ASSISTANT_ID)) return true
        if (referenceStore.isReferencedByVisibleSettings(canonical, WEB_MAIN_BOT_ASSISTANT_ID)) return true
        if (referenceStore.isReferencedByOtherSettings(canonical, WEB_MAIN_BOT_ASSISTANT_ID)) return true
        if (referenceStore.isReferencedByDraft(canonical)) return true
        return referenceStore.isReferencedByTaskArtifact(canonical)
    }
}

internal fun uploadPathForEntity(entity: ManagedFileEntity): String? {
    if (entity.folder != FileFolders.UPLOAD) return null
    return normalizeUploadPathOrNull(entity.relativePath)
}

/**
 * Validates and canonicalizes a Web file path to exactly `upload/<single-safe-leaf>`.
 *
 * Percent signs are rejected outright so single/double URL-encoded traversal (`%2e%2e`,
 * `%252e%252e`, `%2f`, `%252f`) can never slip through differing decode depths. Only one leaf
 * segment is allowed: nested paths, absolute paths, backslashes, control characters, dot
 * segments and prefix lookalikes such as `upload2/...` are all rejected.
 */
internal fun requireUploadPath(path: String) {
    normalizeUploadPath(path)
}

internal fun normalizeUploadPath(path: String): String =
    normalizeUploadPathOrNull(path) ?: throw BadRequestException("Invalid upload path")

/**
 * Static app-asset path validation: relative, slash-separated segments, no dot/empty segments,
 * no percent-encoded or backslash/control variants.
 */
internal fun normalizeAssetPath(rawPath: String): String {
    if (
        rawPath.isEmpty() ||
        rawPath.startsWith("/") ||
        rawPath.contains('\\') ||
        rawPath.contains('%') ||
        rawPath.any { it.isISOControl() }
    ) {
        throw BadRequestException("Invalid asset path")
    }
    val segments = rawPath.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
        throw BadRequestException("Invalid asset path")
    }
    return segments.joinToString("/")
}

internal fun settingsReferencesUploadPath(
    settings: Settings,
    assistantId: Uuid,
    relativePath: String,
    filesDir: File,
): Boolean {
    (settings.displaySetting.userAvatar as? Avatar.Image)?.url?.let { url ->
        if (urlReferencesUploadPath(url, relativePath, filesDir)) return true
    }
    val assistant = settings.assistants.firstOrNull { it.id == assistantId } ?: return false
    return assistantReferencesUploadPath(assistant, relativePath, filesDir)
}

internal fun otherAssistantSettingsReferenceUploadPath(
    settings: Settings,
    assistantId: Uuid,
    relativePath: String,
    filesDir: File,
): Boolean = settings.assistants.any { assistant ->
    assistant.id != assistantId && assistantReferencesUploadPath(assistant, relativePath, filesDir)
}

private fun assistantReferencesUploadPath(
    assistant: Assistant,
    relativePath: String,
    filesDir: File,
): Boolean {
    (assistant.avatar as? Avatar.Image)?.url?.let { url ->
        if (urlReferencesUploadPath(url, relativePath, filesDir)) return true
    }
    assistant.background?.let { url ->
        if (urlReferencesUploadPath(url, relativePath, filesDir)) return true
    }
    if (assistant.presetMessages.isNotEmpty()) {
        val encoded = runCatching { JsonInstant.encodeToString(assistant.presetMessages) }.getOrNull()
        if (encoded != null && textOrJsonReferencesUploadPath(encoded, relativePath, filesDir)) return true
    }
    return false
}

internal fun urlReferencesUploadPath(url: String, relativePath: String, filesDir: File): Boolean =
    me.rerere.rikkahub.data.files.urlReferencesUploadPath(url, relativePath, filesDir)

/**
 * Bounded upload policy for the Web upload route: per-request file count and byte cap plus a
 * cumulative upload-directory quota and minimum free-space reserve.
 */
internal object WebUploadLimits {
    const val MAX_FILES_PER_REQUEST = 16
    const val MAX_BYTES_PER_REQUEST = 20 * 1024 * 1024
    const val MAX_STORED_BYTES: Long = 1024L * 1024 * 1024
    const val MIN_FREE_SPACE_BYTES: Long = 32L * 1024 * 1024

    /** Caps concurrent multipart buffers held in memory (2 × 20 MiB worst case). */
    const val MAX_CONCURRENT_UPLOAD_REQUESTS = 2

    fun requireFileCount(count: Int) {
        if (count > MAX_FILES_PER_REQUEST) {
            throw BadRequestException("Too many files: max $MAX_FILES_PER_REQUEST")
        }
    }

    fun requireStorageCapacity(existingBytes: Long, incomingBytes: Long, usableBytes: Long) {
        if (existingBytes < 0 || incomingBytes < 0) {
            throw BadRequestException("Upload quota exceeded")
        }
        if (existingBytes > MAX_STORED_BYTES || incomingBytes > MAX_STORED_BYTES - existingBytes) {
            throw BadRequestException("Upload storage quota exceeded")
        }
        if (usableBytes < MIN_FREE_SPACE_BYTES + incomingBytes) {
            throw BadRequestException("Insufficient storage space")
        }
    }
}
