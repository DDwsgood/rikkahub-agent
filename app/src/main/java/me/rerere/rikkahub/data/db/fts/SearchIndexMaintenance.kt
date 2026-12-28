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

internal const val FTS_RECOVERY_PREFS = "fts_index_recovery"
private const val KEY_RECOVERY_PHASE = "recovery_phase"

internal enum class FtsRecoveryPhase(val wire: String) {
    NONE("none"),
    RESET_AND_REBUILD("reset_and_rebuild"),
    REBUILD("rebuild"),
}

/**
 * Durable recovery state persisted in SharedPreferences with synchronous commit(). The marker
 * is always written before a destructive FTS transaction so process death or cancellation can
 * resume the same state machine on the next launch.
 */
internal object FtsRecoveryMarker {
    // Compatibility with the earlier boolean marker from the same feature branch.
    private const val LEGACY_KEY_REBUILD_PENDING = "rebuild_pending"

    fun read(context: Context): FtsRecoveryPhase {
        val prefs = context.getSharedPreferences(FTS_RECOVERY_PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_RECOVERY_PHASE)) {
            val wire = prefs.getString(KEY_RECOVERY_PHASE, null)
            return FtsRecoveryPhase.entries.firstOrNull { it.wire == wire } ?: FtsRecoveryPhase.NONE
        }
        return if (prefs.getBoolean(LEGACY_KEY_REBUILD_PENDING, false)) {
            FtsRecoveryPhase.REBUILD
        } else {
            FtsRecoveryPhase.NONE
        }
    }

    fun write(context: Context, phase: FtsRecoveryPhase) {
        context.getSharedPreferences(FTS_RECOVERY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECOVERY_PHASE, phase.wire)
            .remove(LEGACY_KEY_REBUILD_PENDING)
            .commit()
    }
}

/**
 * Owns FTS index recovery, serialization and full rebuilds for both `message_fts` and
 * `memory_fts`.
 *
 * Derived search tables share the live SQLite file with authoritative user data. When SQLite
 * reports corruption on an index operation:
 *  - if a full PRAGMA integrity_check proves every problem is an FTS5 malformed inverted index
 *    for message_fts/memory_fts, both FTS tables are dropped and recreated in one transaction,
 *    a durable pending-rebuild marker is persisted before the destructive transaction, and a
 *    background rebuild is scheduled;
 *  - any other problem (main database damage, mixed errors, unknown error text, integrity_check
 *    failure) is fail-closed: nothing is written and the original
 *    SQLiteDatabaseCorruptException is rethrown to the caller.
 *
 * Recovery marker phases:
 *  - RESET_AND_REBUILD: written before the DROP/CREATE transaction. On startup the database is
 *    re-validated; only FTS-only corruption (or an already healthy database) advances to REBUILD.
 *  - REBUILD: the tables are known to be safe to recreate; every rebuild path (background,
 *    startup resume, manual and Doctor repair) unconditionally DROP/CREATEs both FTS tables
 *    before re-indexing, so a pending marker always implies fresh tables and is cleared only
 *    after the complete rebuild succeeds.
 */
class SearchIndexMaintenance(
    private val context: Context,
    private val database: AppDatabase,
    private val messageFtsManager: MessageFtsManager,
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val appScope: AppScope,
) {
    private val rebuildMutex = Mutex()
    private val recoveryMutex = Mutex()
    private val rebuildScheduled = AtomicBoolean(false)
    private val resetEpoch = AtomicLong(0L)

    fun hasPendingRebuild(): Boolean = FtsRecoveryMarker.read(context) != FtsRecoveryPhase.NONE

    private fun setPhase(phase: FtsRecoveryPhase) {
        // commit() so the marker is durable before any DROP/CREATE transaction can commit.
        FtsRecoveryMarker.write(context, phase)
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
            Log.e(TAG, "withIndexRecovery: FTS operation hit corruption; checking integrity_check", e)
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
            recoveryMutex.withLock recoveryLock@{
                if (resetEpoch.get() != epochBefore) {
                    // A concurrent repair already reset both tables and scheduled the full
                    // rebuild; this operation observes the same repair.
                    return@recoveryLock true
                }
                rebuildMutex.withLock rebuildLock@{
                    if (resetEpoch.get() != epochBefore) {
                        return@rebuildLock true
                    }
                    when (val state = messageFtsManager.checkIntegrity()) {
                        is FtsIntegrityState.OnlyFtsCorrupt -> {
                            val phaseBefore = FtsRecoveryMarker.read(context)
                            // Persist the reset phase before the destructive transaction.
                            setPhase(FtsRecoveryPhase.RESET_AND_REBUILD)
                            val reset = try {
                                messageFtsManager.dropAndRecreate()
                                true
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.e(TAG, "recoverFromCorruption: drop/recreate failed; file preserved", e)
                                false
                            }
                            if (!reset) {
                                // Rolled back / not written: restore the previous marker state.
                                setPhase(phaseBefore)
                                return@rebuildLock false
                            }
                            resetEpoch.incrementAndGet()
                            setPhase(FtsRecoveryPhase.REBUILD)
                            scheduleRebuildLocked()
                            true
                        }

                        FtsIntegrityState.Healthy -> {
                            Log.e(TAG, "recoverFromCorruption: integrity_check reported ok after corruption")
                            false
                        }

                        is FtsIntegrityState.Unsafe -> {
                            Log.e(TAG, "recoverFromCorruption: not FTS-only corruption, fail-closed: ${state.problems}")
                            false
                        }

                        is FtsIntegrityState.CheckFailed -> {
                            Log.e(TAG, "recoverFromCorruption: integrity_check failed, fail-closed", state.cause)
                            false
                        }
                    }
                }
            }
        }

    /** Only called while [recoveryMutex] (and [rebuildMutex] where noted) is held. */
    private fun scheduleRebuildLocked() {
        if (!rebuildScheduled.compareAndSet(false, true)) return
        appScope.launch(Dispatchers.IO) {
            try {
                rebuildMutex.withLock {
                    try {
                        rebuildAllRowsLocked()
                        resetEpoch.incrementAndGet()
                        setPhase(FtsRecoveryPhase.NONE)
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

    /** Startup / manual resume for a recovery or rebuild interrupted by process death. */
    suspend fun resumePendingRebuildIfNeeded() {
        if (!hasPendingRebuild()) return
        withContext(NonCancellable + Dispatchers.IO) {
            recoveryMutex.withLock {
                when (FtsRecoveryMarker.read(context)) {
                    FtsRecoveryPhase.NONE -> Unit

                    FtsRecoveryPhase.REBUILD -> {
                        rebuildMutex.withLock rebuildLock@{
                            if (FtsRecoveryMarker.read(context) != FtsRecoveryPhase.REBUILD) {
                                return@rebuildLock
                            }
                            when (val state = messageFtsManager.checkIntegrity()) {
                                // Healthy or FTS-only damage is safe: the rebuild always
                                // DROP/CREATEs both derived tables before re-indexing.
                                FtsIntegrityState.Healthy,
                                is FtsIntegrityState.OnlyFtsCorrupt,
                                -> scheduleRebuildLocked()

                                is FtsIntegrityState.Unsafe -> {
                                    Log.e(
                                        TAG,
                                        "resumePendingRebuildIfNeeded: not FTS-only, preserving files: ${state.problems}",
                                    )
                                }

                                is FtsIntegrityState.CheckFailed -> {
                                    Log.e(
                                        TAG,
                                        "resumePendingRebuildIfNeeded: integrity_check failed; keeping marker",
                                        state.cause,
                                    )
                                }
                            }
                        }
                    }

                    FtsRecoveryPhase.RESET_AND_REBUILD -> {
                        rebuildMutex.withLock recoveryLock@{
                            if (FtsRecoveryMarker.read(context) != FtsRecoveryPhase.RESET_AND_REBUILD) {
                                return@recoveryLock
                            }
                            when (val state = messageFtsManager.checkIntegrity()) {
                                FtsIntegrityState.Healthy -> {
                                    // The reset transaction committed before process death.
                                    setPhase(FtsRecoveryPhase.REBUILD)
                                    scheduleRebuildLocked()
                                }

                                is FtsIntegrityState.OnlyFtsCorrupt -> {
                                    val reset = try {
                                        messageFtsManager.dropAndRecreate()
                                        true
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        Log.e(TAG, "resumePendingRebuildIfNeeded: drop/recreate failed", e)
                                        false
                                    }
                                    if (reset) {
                                        resetEpoch.incrementAndGet()
                                        setPhase(FtsRecoveryPhase.REBUILD)
                                        scheduleRebuildLocked()
                                    }
                                }

                                is FtsIntegrityState.Unsafe -> {
                                    // Main/mixed corruption: fail closed, keep the marker for
                                    // diagnostics/Doctor and perform no writes.
                                    Log.e(
                                        TAG,
                                        "resumePendingRebuildIfNeeded: not FTS-only, preserving files: ${state.problems}",
                                    )
                                }

                                is FtsIntegrityState.CheckFailed -> {
                                    Log.e(
                                        TAG,
                                        "resumePendingRebuildIfNeeded: integrity_check failed; keeping marker",
                                        state.cause,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Full rebuild of message_fts (messages, task sessions, artifacts) and memory_fts. Both FTS
     * tables are dropped/recreated so a latent malformed inverted index is repaired too, and the
     * durable pending marker is set before the destructive step and cleared only on success.
     * Runs in NonCancellable so caller cancellation cannot leave partial/empty indexes; process
     * death is recovered from the durable marker on next startup.
     */
    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        rebuildWithRecoveryLock(onProgress)
    }

    /**
     * Drops and recreates both FTS tables, then rebuilds all rows. Used by Doctor and manual
     * repair; reuses the same mutex/transaction/orphan+memory sync logic as [rebuildAllIndexes].
     * Returns the number of conversation rows indexed.
     */
    suspend fun repairAndRebuildIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }): Int {
        return rebuildWithRecoveryLock(onProgress)
    }

    private suspend fun rebuildWithRecoveryLock(
        onProgress: (current: Int, total: Int) -> Unit,
    ): Int = withContext(NonCancellable) {
        // Same lock order as recoverFromCorruption (recoveryMutex -> rebuildMutex) so a stale
        // corruption handler can never observe an in-progress manual repair and re-reset it.
        recoveryMutex.withLock {
            rebuildMutex.withLock {
                // Durable marker must exist before DROP/CREATE can commit.
                setPhase(FtsRecoveryPhase.REBUILD)
                val count = rebuildAllRowsLocked(onProgress)
                resetEpoch.incrementAndGet()
                setPhase(FtsRecoveryPhase.NONE)
                count
            }
        }
    }

    /**
     * Drops/recreates both FTS tables (one transaction) and rebuilds all rows. Each
     * conversation's authoritative read and its index write happen in one Room transaction so
     * a concurrent conversation save cannot be overwritten by a stale rebuild snapshot.
     */
    private suspend fun rebuildAllRowsLocked(
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): Int {
        messageFtsManager.dropAndRecreate()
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
