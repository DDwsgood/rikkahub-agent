package me.rerere.rikkahub.data.files

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import kotlin.uuid.Uuid

private const val TAG = "ChatDraftStore"
private const val UNSAVED_DRAFT_TTL_MS = 7L * 24 * 60 * 60 * 1000

/** 每个会话的输入草稿存成 filesDir/chat_drafts/<会话 id>.json，空草稿不留文件 */
class ChatDraftStore(
    context: Context,
    private val filesManager: FilesManager,
) {
    private val dir = context.filesDir.resolve(FileFolders.CHAT_DRAFTS)
    private val mutex = Mutex()

    private fun fileOf(conversationId: Uuid) = dir.resolve("$conversationId.json")

    suspend fun load(conversationId: Uuid): ChatDraft? = withContext(Dispatchers.IO) {
        mutex.withLock { read(fileOf(conversationId)) }
    }

    suspend fun save(conversationId: Uuid, draft: ChatDraft) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = fileOf(conversationId)
            if (draft.isEmpty()) {
                file.delete()
                return@withLock
            }
            dir.mkdirs()
            val tmp = dir.resolve("$conversationId.json.tmp")
            tmp.writeText(JsonInstant.encodeToString(draft))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    suspend fun discard(conversationId: Uuid, current: ChatDraft? = null) = withContext(Dispatchers.IO) {
        mutex.withLock { discardLocked(fileOf(conversationId), current) }
    }

    suspend fun pruneUnsaved(isPersisted: suspend (Uuid) -> Boolean) = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - UNSAVED_DRAFT_TTL_MS
        val files = dir.listFiles { file -> file.name.endsWith(".json") }.orEmpty()
        files.forEach { file ->
            val id = Uuid.parseOrNull(file.name.removeSuffix(".json")) ?: return@forEach
            if (file.lastModified() >= cutoff || isPersisted(id)) return@forEach
            mutex.withLock { discardLocked(file, current = null) }
        }
    }

    private fun discardLocked(file: File, current: ChatDraft?) {
        val draft = current ?: read(file)
        val urls = draft?.ownedFileUrls().orEmpty()
        if (urls.isNotEmpty()) filesManager.deleteChatFiles(urls.map { it.toUri() })
        file.delete()
    }

    private fun read(file: File): ChatDraft? {
        if (!file.exists()) return null
        return runCatching { JsonInstant.decodeFromString<ChatDraft>(file.readText()) }
            .onFailure { Log.w(TAG, "Failed to read draft ${file.name}", it) }
            .getOrNull()
    }
}
