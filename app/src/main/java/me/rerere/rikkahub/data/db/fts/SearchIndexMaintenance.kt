package me.rerere.rikkahub.data.db.fts

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.repository.conversationEntityToConversationModel
import me.rerere.rikkahub.data.repository.loadMessageNodesLocked
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "SearchIndexMaintenance"
private const val PREFS_NAME = "fts_index_recovery"
private const val KEY_REBUILD_PENDING = "rebuild_pending"

/**
 * Owns FTS index recovery, serialization and full rebuilds for both `message_fts` and
 * `memory_fts`.
 *
 * Derived search tables share the live SQLite file with authoritative user data. When SQLite
 * reports corruption on an index operation:
 *  - if PRAGMA quick_check proves every problem is an FTS5 malformed inverted index for
 *    message_fts/memory_fts, both FTS tables are dropped and recreated in one transaction,
 *    a durable pending-rebuild marker is persisted, and a background rebuild is scheduled;
 *  - any other problem (main database damage, unknown error text, quick_check failure) is
 *    fail-closed: nothing is written and the original SQLiteDatabaseCorruptException is
 *    rethrown to the caller.
 */
class SearchIndexMaintenance(
    context: Context,
    private val database: AppDatabase,
    private val messageFtsManager: MessageFtsManager,
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val appScope: AppScope,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val rebuildMutex = Mutex()
    private val recoveryMutex = Mutex()
    private val rebuildScheduled = AtomicBoolean(false)
    private val resetEpoch = AtomicLong(0L)

    fun hasPendingRebuild(): Boolean = prefs.getBoolean(KEY_REBUILD_PENDING, false)

    private fun setPendingRebuild() {
        // commit() so the marker is durable before any DROP/CREATE transaction can commit.
        prefs.edit().putBoolean(KEY_REBUILD_PENDING, true).commit()
    }

    private fun clearPendingRebuild() {
        prefs.edit().putBoolean(KEY_REBUILD_PENDING, false).commit()
    }

    /**
     * Runs an FTS read/write operation with automatic index-only recovery. The block must only
     * touch derived search tables (or read authoritative tables) and must be safe to skip via
     * [fallback]: when recovery resets the index, a background full rebuild repopulates it.
     */
    suspend fun <T> withIndexRecovery(fallback: T, block: suspend () -> T): T {
        val epochBefore = resetEpoch.get()
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SQLiteDatabaseCorruptException) {
            Log.e(TAG, "withIndexRecovery: FTS operation hit corruption; checking quick_check", e)
            val recovered = recoverFromCorruption(epochBefore)
            if (!recovered) throw e
            fallback
        }
    }

    /**
     * Runs inside NonCancellable so cancellation of a caller (for example a debounced search
     * using collectLatest) cannot leave freshly dropped tables without a scheduled rebuild.
     */
    private suspend fun recoverFromCorruption(epochBefore: Long): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            recoveryMutex.withLock {
                if (resetEpoch.get() != epochBefore) {
                    // A concurrent corruption handler already reset both tables and scheduled
                    // the full rebuild; this operation observes the same repair.
                    return@withLock true
                }
                rebuildMutex.withLock {
                    val hadPending = hasPendingRebuild()
                    // Mark before reset: a process death between DROP/CREATE commit and the
                    // background rebuild finishing is recovered on next startup.
                    setPendingRebuild()
                    val result = messageFtsManager.resetIfOnlyIndexCorrupt()
                    if (result == null) {
                        // quick_check did not prove FTS-only corruption or reset rolled back:
                        // leave the database untouched and let the caller rethrow.
                        if (!hadPending) clearPendingRebuild()
                        false
                    } else {
                        resetEpoch.incrementAndGet()
                        true
                    }
                }.also { recovered ->
                    if (recovered) scheduleRebuildLocked()
                }
            }
        }

    /** Only called while [recoveryMutex] is held. */
    private fun scheduleRebuildLocked() {
        if (!rebuildScheduled.compareAndSet(false, true)) return
        appScope.launch(Dispatchers.IO) {
            try {
                rebuildMutex.withLock {
                    try {
                        rebuildAllRowsLocked()
                        clearPendingRebuild()
                    } finally {
                        // Clear under the mutex so a reset waiting to acquire it always sees the
                        // scheduler idle and cannot have its new rebuild silently skipped.
                        rebuildScheduled.set(false)
                    }
                }
            } catch (e: CancellationException) {
                rebuildScheduled.set(false)
                throw e
            } catch (t: Throwable) {
                rebuildScheduled.set(false)
                // Pending marker is retained so startup/manual rebuild can retry.
                Log.e(TAG, "background FTS rebuild failed; pending marker retained", t)
            }
        }
    }

    /** Startup / manual resume for a rebuild that was interrupted by process death. */
    suspend fun resumePendingRebuildIfNeeded() {
        if (!hasPendingRebuild()) return
        withContext(NonCancellable + Dispatchers.IO) {
            recoveryMutex.withLock {
                if (hasPendingRebuild()) scheduleRebuildLocked()
            }
        }
    }

    /**
     * Full rebuild of message_fts (messages, task sessions, artifacts) and memory_fts. Each
     * conversation's authoritative read and its index write happen in one Room transaction so
     * a concurrent conversation save cannot be overwritten by a stale rebuild snapshot.
     */
    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        withIndexRecovery(Unit) {
            rebuildMutex.withLock {
                rebuildAllRowsLocked(onProgress)
                clearPendingRebuild()
            }
        }
    }

    /**
     * Drops and recreates both FTS tables, then rebuilds all rows. Used by Doctor and manual
     * repair; reuses the same mutex/transaction/orphan+memory sync logic as [rebuildAllIndexes].
     * Returns the number of conversation rows indexed.
     */
    suspend fun repairAndRebuildIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }): Int {
        val conversationCount = conversationDAO.getAllIds().size
        return withIndexRecovery(conversationCount) {
            rebuildMutex.withLock {
                messageFtsManager.dropAndRecreate()
                val count = rebuildAllRowsLocked(onProgress)
                clearPendingRebuild()
                count
            }
        }
    }

    private suspend fun rebuildAllRowsLocked(
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): Int {
        messageFtsManager.deleteAll()
        val allIds = conversationDAO.getAllIds()
        val indexedIds = HashSet<String>(allIds.size)
        val total = allIds.size + 1
        allIds.forEachIndexed { index, id ->
            database.withTransaction {
                val entity = conversationDAO.getConversationById(id) ?: return@withTransaction
                val nodes = loadMessageNodesLocked(id, messageNodeDAO, favoriteDAO)
                val conversation = conversationEntityToConversationModel(entity, nodes)
                // Transaction-inner write: do not switch dispatchers (see MessageFtsManager).
                messageFtsManager.indexConversationLocked(conversation)
                indexedIds += entity.id
            }
            onProgress(index + 1, total)
        }
        messageFtsManager.syncOrphanTaskSessions(indexedIds)
        messageFtsManager.syncAllMemories()
        onProgress(total, total)
        return allIds.size
    }
}
