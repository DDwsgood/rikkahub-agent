package me.rerere.rikkahub.web.routes

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import java.net.URLDecoder
import kotlin.uuid.Uuid

internal const val WEB_FILE_NOT_FOUND = "File not found"
private const val MAX_UPLOAD_PATH_LENGTH = 512

/**
 * Explicit ownership of files uploaded through the Web API.
 *
 * `managed_files` has no owner column yet (adding one requires a coordinated Room migration),
 * so Web uploads record their owning principal in app-private SharedPreferences. The gate only
 * ever writes [WEB_MAIN_BOT_ASSISTANT_ID] here; local-app uploads remain ownerless and are
 * authorized through the visible-conversation/settings reference predicates below.
 */
internal interface WebFileOwnershipStore {
    suspend fun ownerOf(relativePath: String): Uuid?
    suspend fun claim(relativePath: String, assistantId: Uuid)
    suspend fun release(relativePath: String)
}

internal class SharedPrefsWebFileOwnershipStore(context: Context) : WebFileOwnershipStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(WEB_FILE_OWNERSHIP_PREFS, Context.MODE_PRIVATE)

    override suspend fun ownerOf(relativePath: String): Uuid? = withContext(Dispatchers.IO) {
        prefs.getString(relativePath, null)?.let { raw ->
            runCatching { Uuid.parse(raw) }.getOrNull()
        }
    }

    override suspend fun claim(relativePath: String, assistantId: Uuid) {
        withContext(Dispatchers.IO) {
            prefs.edit().putString(relativePath, assistantId.toString()).commit()
        }
    }

    override suspend fun release(relativePath: String) {
        withContext(Dispatchers.IO) {
            prefs.edit().remove(relativePath).commit()
        }
    }

    private companion object {
        const val WEB_FILE_OWNERSHIP_PREFS = "web_file_ownership"
    }
}

/**
 * Storage boundary behind [WebFilesAccess]. Implementations MUST evaluate the Main Bot
 * ownership and private-session exclusion predicates in SQL, never by post-filtering rows
 * returned globally. Kept as an interface so the gate is testable on the JVM without Room.
 */
internal interface WebFileReferenceStore {
    suspend fun isReferencedByVisibleConversation(relativePath: String, assistantId: Uuid): Boolean
    suspend fun isReferencedByNonVisibleConversation(relativePath: String, assistantId: Uuid): Boolean
    suspend fun isReferencedByVisibleSettings(relativePath: String, assistantId: Uuid): Boolean
}

internal fun ConversationRepository.asWebFileReferenceStore(
    settingsProvider: suspend () -> Settings,
): WebFileReferenceStore =
    object : WebFileReferenceStore {
        override suspend fun isReferencedByVisibleConversation(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = hasVisibleFileReferenceForAssistant(relativePath, assistantId)

        override suspend fun isReferencedByNonVisibleConversation(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = hasNonVisibleFileReferenceForAssistant(relativePath, assistantId)

        override suspend fun isReferencedByVisibleSettings(
            relativePath: String,
            assistantId: Uuid,
        ): Boolean = settingsReferencesUploadPath(settingsProvider(), assistantId, relativePath)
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
 * Deletion is stricter: an otherwise visible file is still rejected when any non-visible
 * conversation references it, so a Web delete cannot break private/other-assistant data.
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
        val ownedByWeb = ownershipStore.ownerOf(canonical) == WEB_MAIN_BOT_ASSISTANT_ID
        val referencedByVisibleConversation = !ownedByWeb &&
            referenceStore.isReferencedByVisibleConversation(canonical, WEB_MAIN_BOT_ASSISTANT_ID)
        if (!ownedByWeb && !referencedByVisibleConversation) {
            throw NotFoundException(WEB_FILE_NOT_FOUND)
        }
        if (referenceStore.isReferencedByNonVisibleConversation(canonical, WEB_MAIN_BOT_ASSISTANT_ID)) {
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
        if (ownershipStore.ownerOf(canonical) == WEB_MAIN_BOT_ASSISTANT_ID) return true
        if (referenceStore.isReferencedByVisibleConversation(canonical, WEB_MAIN_BOT_ASSISTANT_ID)) return true
        return referenceStore.isReferencedByVisibleSettings(canonical, WEB_MAIN_BOT_ASSISTANT_ID)
    }
}

internal fun uploadPathForEntity(entity: ManagedFileEntity): String? {
    if (entity.folder != FileFolders.UPLOAD) return null
    return runCatching { normalizeUploadPath(entity.relativePath) }.getOrNull()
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

internal fun normalizeUploadPath(path: String): String {
    if (
        path.isEmpty() ||
        path.length > MAX_UPLOAD_PATH_LENGTH ||
        !path.startsWith("upload/") ||
        path.contains('%') ||
        path.contains('\\') ||
        path.any { it.isISOControl() } ||
        path != path.trim()
    ) {
        throw BadRequestException("Invalid upload path")
    }
    val leaf = path.removePrefix("upload/")
    if (
        leaf.isEmpty() ||
        leaf == "." ||
        leaf == ".." ||
        leaf != leaf.trim() ||
        leaf.any { it == '/' || it == '\\' || it.isISOControl() } ||
        leaf.contains('%')
    ) {
        throw BadRequestException("Invalid upload path")
    }
    return "upload/$leaf"
}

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
): Boolean {
    val urls = buildList {
        (settings.displaySetting.userAvatar as? Avatar.Image)?.url?.let(::add)
        settings.assistants.firstOrNull { it.id == assistantId }?.let { assistant ->
            (assistant.avatar as? Avatar.Image)?.url?.let(::add)
            assistant.background?.let(::add)
        }
    }
    return urls.any { urlReferencesUploadPath(it, relativePath) }
}

internal fun urlReferencesUploadPath(url: String, relativePath: String): Boolean {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return false
    // Only local files under app filesDir may be matched; external URLs are never proxied.
    if (!trimmed.startsWith("file://", ignoreCase = true) && !trimmed.startsWith("/")) return false
    val decoded = runCatching { URLDecoder.decode(trimmed, "UTF-8") }.getOrDefault(trimmed)
    fun matches(value: String): Boolean {
        val normalized = value.replace('\\', '/')
        return normalized == relativePath || normalized.endsWith("/$relativePath")
    }
    return matches(trimmed) || matches(decoded)
}

/**
 * Bounded upload policy for the Web upload route: per-request file count and byte cap plus a
 * cumulative upload-directory quota and minimum free-space reserve.
 */
internal object WebUploadLimits {
    const val MAX_FILES_PER_REQUEST = 16
    const val MAX_BYTES_PER_REQUEST = 20 * 1024 * 1024
    const val MAX_STORED_BYTES: Long = 1024L * 1024 * 1024
    const val MIN_FREE_SPACE_BYTES: Long = 32L * 1024 * 1024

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
