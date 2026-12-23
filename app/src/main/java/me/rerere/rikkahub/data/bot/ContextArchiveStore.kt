package me.rerere.rikkahub.data.bot

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.ai.ContextArchiver
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Instant
import kotlin.uuid.Uuid

private val Context.contextArchiveDataStore by preferencesDataStore(name = "context_archive")

/** Token cap for the recent-task digest written by the periodic Memory Curation session. */
const val RECENT_TASK_DIGEST_MAX_TOKENS = 1_500

data class RecentTaskDigest(
    val content: String = "",
    val updatedAtMs: Long = 0L,
)

/** The compaction an archive replaced, kept so the user can undo that archive. */
@Serializable
data class ArchiveUndoRecord(
    val conversationId: String,
    /** Identifies the archive this record belongs to; a later compaction makes it stale. */
    val archiveCreatedAtMs: Long,
    val previousSummary: String? = null,
    val previousTailStartNodeId: String? = null,
    val previousSourceEndNodeId: String? = null,
    val previousSummaryModelId: String? = null,
    val previousIsAuto: Boolean = true,
    val previousSourceTokenEstimate: Int = 0,
    val previousCreatedAtMs: Long = 0L,
) {
    internal fun matches(current: ConversationCompaction?): Boolean =
        current != null && ContextArchiver.isArchive(current) &&
            conversationId == current.conversationId.toString() &&
            archiveCreatedAtMs == current.createdAt.toEpochMilli()

    fun previousCompaction(): ConversationCompaction? {
        val summary = previousSummary?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            ConversationCompaction(
                conversationId = Uuid.parse(conversationId),
                summary = summary,
                tailStartNodeId = previousTailStartNodeId?.let(Uuid::parse),
                sourceEndNodeId = Uuid.parse(previousSourceEndNodeId!!),
                summaryModelId = Uuid.parse(previousSummaryModelId!!),
                isAuto = previousIsAuto,
                sourceTokenEstimate = previousSourceTokenEstimate,
                createdAt = Instant.ofEpochMilli(previousCreatedAtMs),
            )
        }.getOrNull()
    }

    companion object {
        fun of(archive: ConversationCompaction, previous: ConversationCompaction?): ArchiveUndoRecord {
            val active = previous?.takeIf { it.hasActiveSummary }
            return ArchiveUndoRecord(
                conversationId = archive.conversationId.toString(),
                archiveCreatedAtMs = archive.createdAt.toEpochMilli(),
                previousSummary = active?.summary,
                previousTailStartNodeId = active?.tailStartNodeId?.toString(),
                previousSourceEndNodeId = active?.sourceEndNodeId?.toString(),
                previousSummaryModelId = active?.summaryModelId?.toString(),
                previousIsAuto = active?.isAuto ?: true,
                previousSourceTokenEstimate = active?.sourceTokenEstimate ?: 0,
                previousCreatedAtMs = active?.createdAt?.toEpochMilli() ?: 0L,
            )
        }
    }
}

internal data class ArchiveState(val undo: ArchiveUndoRecord? = null, val holdUntilMs: Long = 0L)

/** Written before changing Room. The active Room row determines whether the operation committed. */
@Serializable
internal data class ArchiveTransition(val undo: ArchiveUndoRecord, val restoreUntilMs: Long? = null) {
    fun resolve(current: ConversationCompaction?, before: ArchiveState): ArchiveState = when {
        undo.matches(current) -> ArchiveState(undo = undo)
        restoreUntilMs != null -> ArchiveState(holdUntilMs = restoreUntilMs)
        else -> before
    }
}

/** Main Bot archive state that must survive process restarts. */
class ContextArchiveStore(private val context: Context) {
    private val store = context.contextArchiveDataStore

    private val keyDigest = stringPreferencesKey("recent_task_digest")
    private val keyDigestUpdatedAtMs = longPreferencesKey("recent_task_digest_updated_at_ms")
    private val keyHoldUntilMs = longPreferencesKey("auto_archive_hold_until_ms")
    private val keyUndo = stringPreferencesKey("archive_undo")
    private val keyTransition = stringPreferencesKey("archive_transition")

    suspend fun recentTaskDigest(): RecentTaskDigest = store.data.first().let { prefs ->
        RecentTaskDigest(
            content = prefs[keyDigest].orEmpty(),
            updatedAtMs = prefs[keyDigestUpdatedAtMs] ?: 0L,
        )
    }

    suspend fun writeRecentTaskDigest(content: String, nowMs: Long = System.currentTimeMillis()) {
        store.edit { prefs ->
            prefs[keyDigest] = content.trim()
            prefs[keyDigestUpdatedAtMs] = nowMs
        }
    }

    /** Called under the main compaction lock, including before staging the next operation. */
    internal suspend fun state(current: ConversationCompaction?): ArchiveState {
        val prefs = store.data.first()
        val before = ArchiveState(
            undo = prefs[keyUndo]?.let { JsonInstant.decodeFromString<ArchiveUndoRecord>(it) },
            holdUntilMs = prefs[keyHoldUntilMs] ?: 0L,
        )
        val raw = prefs[keyTransition] ?: return before
        val resolved = JsonInstant.decodeFromString<ArchiveTransition>(raw).resolve(current, before)
        store.edit { next ->
            if (resolved.undo == null) next.remove(keyUndo)
            else next[keyUndo] = JsonInstant.encodeToString(resolved.undo)
            next[keyHoldUntilMs] = resolved.holdUntilMs
            next.remove(keyTransition)
        }
        return resolved
    }

    internal suspend fun prepare(transition: ArchiveTransition) {
        store.edit { it[keyTransition] = JsonInstant.encodeToString(transition) }
    }
}
