package me.rerere.rikkahub.data.db.fts

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.repository.conversationEntityToConversationModel
import me.rerere.rikkahub.data.repository.loadMessageNodesLocked
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "SearchIndexMaintenance"

internal const val FTS_RECOVERY_PREFS = "fts_index_recovery"
internal const val KEY_RECOVERY_PHASE = "recovery_phase"
internal const val LEGACY_KEY_REBUILD_PENDING = "rebuild_pending"

internal enum class FtsRecoveryPhase(val wire: String) {
    NONE("none"),
    RESET_AND_REBUILD("reset_and_rebuild"),
    REBUILD("rebuild"),
}

/**
 * Durable recovery state persisted in SharedPreferences with synchronous commit(). The marker
 * is always written before a destructive FTS transaction so process death or cancellation can
 * resume the same state machine on the next launch. Unknown/corrupt marker values fail closed
 * as [FtsRecoveryPhase.RESET_AND_REBUILD] instead of silently disabling recovery.
 */
internal object FtsRecoveryMarker {
    internal fun decodePhase(wire: String?): FtsRecoveryPhase? =
        FtsRecoveryPhase.entries.firstOrNull { it.wire == wire }

    fun read(context: Context): FtsRecoveryPhase {
        val prefs = context.getSharedPreferences(FTS_RECOVERY_PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_RECOVERY_PHASE)) {
            val wire = try {
                prefs.getString(KEY_RECOVERY_PHASE, null)
            } catch (e: ClassCastException) {
                Log.e(TAG, "FtsRecoveryMarker: malformed recovery phase entry; failing closed", e)
                return FtsRecoveryPhase.RESET_AND_REBUILD
            }
            val decoded = decodePhase(wire)
            if (decoded != null) return decoded
            Log.e(TAG, "FtsRecoveryMarker: unknown recovery phase '$wire'; failing closed as RESET_AND_REBUILD")
            return FtsRecoveryPhase.RESET_AND_REBUILD
        }
        val legacyPending = try {
            prefs.getBoolean(LEGACY_KEY_REBUILD_PENDING, false)
        } catch (e: ClassCastException) {
            Log.e(TAG, "FtsRecoveryMarker: malformed legacy marker; treating as pending", e)
            true
        }
        return if (legacyPending) FtsRecoveryPhase.REBUILD else FtsRecoveryPhase.NONE
    }

    /**
     * @return true only when the phase was durably committed. On failure the previous marker
     * values are restored because Android's SharedPreferences.commit() updates its in-memory map
     * before the synchronous disk write; a failed write must not leave a phantom phase that a
     * retry could mistake for a durable marker.
     */
    fun write(context: Context, phase: FtsRecoveryPhase): Boolean {
        val prefs = try {
            context.getSharedPreferences(FTS_RECOVERY_PREFS, Context.MODE_PRIVATE)
        } catch (e: Exception) {
            Log.e(TAG, "FtsRecoveryMarker: failed to access recovery prefs for phase=$phase", e)
            return false
        }
        val previous = snapshot(prefs)
        val committed = try {
            prefs.edit()
                .putString(KEY_RECOVERY_PHASE, phase.wire)
                .remove(LEGACY_KEY_REBUILD_PENDING)
                .commit()
        } catch (e: Exception) {
            Log.e(TAG, "FtsRecoveryMarker: failed to persist phase=$phase", e)
            false
        }
        if (committed) return true
        Log.e(TAG, "FtsRecoveryMarker: commit failed for phase=$phase; restoring previous marker state")
        restore(prefs, previous)
        return false
    }

    private data class KeySnapshot(val present: Boolean, val value: Any?)
    private data class MarkerSnapshot(val phase: KeySnapshot, val legacyPending: KeySnapshot)

    private fun snapshot(prefs: SharedPreferences): MarkerSnapshot {
        val all: Map<String, *> = try {
            prefs.all
        } catch (e: Exception) {
            Log.w(TAG, "FtsRecoveryMarker: could not read marker snapshot", e)
            emptyMap<String, Any?>()
        }
        return MarkerSnapshot(
            phase = snapshotKey(prefs, all, KEY_RECOVERY_PHASE),
            legacyPending = snapshotKey(prefs, all, LEGACY_KEY_REBUILD_PENDING),
        )
    }

    private fun snapshotKey(prefs: SharedPreferences, all: Map<String, *>, key: String): KeySnapshot {
        val present = try {
            prefs.contains(key)
        } catch (e: Exception) {
            all.containsKey(key)
        }
        if (!present) return KeySnapshot(present = false, value = null)
        return KeySnapshot(present = true, value = all[key])
    }

    private fun restore(prefs: SharedPreferences, previous: MarkerSnapshot) {
        try {
            val editor = prefs.edit()
            restoreKey(editor, KEY_RECOVERY_PHASE, previous.phase)
            restoreKey(editor, LEGACY_KEY_REBUILD_PENDING, previous.legacyPending)
            if (!editor.commit()) {
                Log.e(
                    TAG,
                    "FtsRecoveryMarker: restoring previous marker state was not durable; " +
                        "in-memory map still matches the previous phase because commit applies to memory first",
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "FtsRecoveryMarker: failed to restore previous marker state", e)
        }
    }

    private fun restoreKey(editor: SharedPreferences.Editor, key: String, snapshot: KeySnapshot) {
        if (!snapshot.present) {
            editor.remove(key)
            return
        }
        when (val value = snapshot.value) {
            is String -> editor.putString(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Float -> editor.putFloat(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toMutableSet())
            null -> editor.putString(key, null)
            else -> {
                Log.w(
                    TAG,
                    "FtsRecoveryMarker: restoring unsupported marker value type ${value::class.java.name} as absent",
                )
                editor.remove(key)
            }
        }
    }
}

/**
 * Owns FTS index recovery, serialization and full rebuilds for both `message_fts` and
 * `memory_fts`.
 *
 * Derived search tables share the live SQLite file with authoritative user data. When SQLite
 * reports corruption on an index operation:
 *  - if a full PRAGMA integrity_check(1000) proves every problem is an FTS5 malformed inverted
 *    index for message_fts/memory_fts, both FTS tables are dropped and recreated in one
 *    transaction, a durable pending-rebuild marker is persisted before the destructive
 *    transaction, and a background rebuild is scheduled;
 *  - any other problem (main database damage, mixed errors, unknown error text, integrity_check
 *    failure) is fail-closed: nothing is written and the original
 *    SQLiteDatabaseCorruptException is rethrown to the caller.
 *
 * Recovery marker phases:
 *  - RESET_AND_REBUILD: written before the DROP/CREATE transaction. Unknown marker values map
 *    here fail-closed. The scheduled worker re-validates integrity and advances to REBUILD.
 *  - REBUILD: the tables are known safe to recreate; every rebuild path (background, startup
 *    resume, manual and Doctor repair) unconditionally DROP/CREATEs both FTS tables before
 *    re-indexing, so a pending marker always implies fresh tables and is cleared only after the
 *    complete rebuild succeeds.
 *
 * All marker transitions and destructive operations are serialized by [maintenanceMutex], and
 * every destructive DROP/CREATE first requires a durably committed non-NONE marker. A scheduled
 * background worker re-reads the marker under the mutex and skips itself when a manual rebuild
 * has already completed (marker NONE), so a stale queued job can never run destructive work
 * without a marker. A marker write that cannot commit refuses destructive work (fail closed);
 * cancellation or process death leaves the pending marker for the next launch.
 */
class SearchIndexMaintenance(
    private val context: Context,
    private val database: AppDatabase,
    private val messageFtsManager: MessageFtsManager,
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val appScope: AppScope,
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val maintenanceMutex = Mutex()
    private val scheduledRebuild = AtomicReference<Any?>(null)
    private val resetEpoch = AtomicLong(0L)

    fun hasPendingRebuild(): Boolean = FtsRecoveryMarker.read(context) != FtsRecoveryPhase.NONE

    /** Visible for tests/diagnostics: whether a scheduled background rebuild has not finished yet. */
    internal fun hasScheduledRebuild(): Boolean = scheduledRebuild.get() != null

    /**
     * Persists a marker phase off the main thread and outside caller cancellation. Returns false
     * when commit() failed; callers must not perform destructive FTS work in that case.
     */
    private suspend fun persistPhase(phase: FtsRecoveryPhase): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            FtsRecoveryMarker.write(context, phase).also { persisted ->
                if (!persisted) {
                    Log.e(TAG, "persistPhase: could not durably persist phase=$phase")
                }
            }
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
     * Every wait is performed under the single maintenance mutex so an epoch change is only
     * trusted after re-running integrity_check (a concurrent main-database corruption must not
     * be swallowed as a stale FTS exception).
     */
    private suspend fun recoverFromCorruption(epochBefore: Long): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            maintenanceMutex.withLock recovery@{
                when (val state = messageFtsManager.checkIntegrity()) {
                    is FtsIntegrityState.OnlyFtsCorrupt -> {
                        val phaseBefore = FtsRecoveryMarker.read(context)
                        // Persist the reset phase before the destructive transaction.
                        if (!persistPhase(FtsRecoveryPhase.RESET_AND_REBUILD)) {
                            Log.e(
                                TAG,
                                "recoverFromCorruption: could not persist RESET_AND_REBUILD marker; refusing to drop tables",
                            )
                            return@recovery false
                        }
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
                            if (!persistPhase(phaseBefore)) {
                                Log.e(TAG, "recoverFromCorruption: reset failed and marker restore failed")
                            }
                            return@recovery false
                        }
                        resetEpoch.incrementAndGet()
                        if (!persistPhase(FtsRecoveryPhase.REBUILD)) {
                            // The previous RESET_AND_REBUILD marker is still durable; a later
                            // resume/background pass will retry the transition before dropping.
                            Log.e(
                                TAG,
                                "recoverFromCorruption: reset committed but REBUILD marker could not be persisted",
                            )
                        }
                        scheduleRebuildLocked()
                        true
                    }

                    FtsIntegrityState.Healthy -> {
                        if (resetEpoch.get() != epochBefore) {
                            // A concurrent repair already reset/rebuilt both tables and this
                            // operation observed a stale FTS corruption exception.
                            Log.w(TAG, "recoverFromCorruption: stale corruption after concurrent repair")
                            true
                        } else {
                            Log.e(TAG, "recoverFromCorruption: integrity_check reported ok after corruption")
                            false
                        }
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

    /**
     * Schedules one background worker. Must be called while holding [maintenanceMutex]. The
     * worker re-reads the marker under the same mutex before doing anything destructive; if the
     * marker is NONE (for example a queued worker outlived a completed manual rebuild) it exits
     * without touching the tables.
     */
    private fun scheduleRebuildLocked() {
        if (scheduledRebuild.get() != null) return
        val token = Any()
        scheduledRebuild.set(token)
        val job = appScope.launch(backgroundDispatcher) {
            try {
                maintenanceMutex.withLock {
                    try {
                        runPendingRebuildLocked()
                    } finally {
                        // Clear while still holding the mutex so a newly scheduled reset always
                        // observes the scheduler idle and cannot be silently skipped.
                        scheduledRebuild.compareAndSet(token, null)
                    }
                }
            } catch (e: CancellationException) {
                scheduledRebuild.compareAndSet(token, null)
                Log.w(TAG, "background FTS rebuild cancelled; pending marker retained")
                throw e
            } catch (t: Throwable) {
                scheduledRebuild.compareAndSet(token, null)
                Log.e(TAG, "background FTS rebuild failed; pending marker retained", t)
            }
        }
        job.invokeOnCompletion {
            // Covers cancellation/failure before the coroutine could acquire the mutex.
            scheduledRebuild.compareAndSet(token, null)
        }
    }

    /**
     * Single background state-machine step, always executed while holding [maintenanceMutex].
     * The marker is the source of truth for whether work is still pending.
     */
    private suspend fun runPendingRebuildLocked() {
        val phase = FtsRecoveryMarker.read(context)
        if (phase == FtsRecoveryPhase.NONE) {
            Log.i(TAG, "scheduled FTS rebuild skipped: no pending marker (already completed)")
            return
        }
        when (val state = messageFtsManager.checkIntegrity()) {
            FtsIntegrityState.Healthy,
            is FtsIntegrityState.OnlyFtsCorrupt,
            -> {
                // Re-validate and require a successful durable commit immediately before any
                // DROP/CREATE. Committing even when the marker already reads REBUILD avoids
                // trusting an in-memory value left by a previously failed commit.
                if (!persistPhase(FtsRecoveryPhase.REBUILD)) {
                    Log.e(
                        TAG,
                        "scheduled FTS rebuild: could not persist REBUILD marker; refusing to drop tables",
                    )
                    return
                }
                val outcome = rebuildAllRowsLocked()
                if (outcome.isComplete) {
                    if (!persistPhase(FtsRecoveryPhase.NONE)) {
                        Log.e(
                            TAG,
                            "scheduled FTS rebuild finished but could not clear pending marker; next launch will retry",
                        )
                    }
                } else {
                    Log.w(
                        TAG,
                        "scheduled FTS rebuild incomplete: skipped ${outcome.skippedConversationIds.size} " +
                            "conversation(s); keeping pending marker for retry",
                    )
                }
            }

            is FtsIntegrityState.Unsafe -> {
                Log.e(
                    TAG,
                    "scheduled FTS rebuild: not FTS-only corruption; preserving files and marker: ${state.problems}",
                )
            }

            is FtsIntegrityState.CheckFailed -> {
                Log.e(
                    TAG,
                    "scheduled FTS rebuild: integrity_check failed; preserving files and marker",
                    state.cause,
                )
            }
        }
    }

    /** Startup / manual resume for a recovery or rebuild interrupted by process death. */
    suspend fun resumePendingRebuildIfNeeded() {
        if (!hasPendingRebuild()) return
        withContext(NonCancellable + Dispatchers.IO) {
            maintenanceMutex.withLock {
                val phase = FtsRecoveryMarker.read(context)
                if (phase == FtsRecoveryPhase.NONE) return@withLock
                when (val state = messageFtsManager.checkIntegrity()) {
                    // Healthy or FTS-only damage is safe: the scheduled worker re-validates
                    // and unconditionally DROP/CREATEs both derived tables before re-indexing.
                    FtsIntegrityState.Healthy,
                    is FtsIntegrityState.OnlyFtsCorrupt,
                    -> scheduleRebuildLocked()

                    is FtsIntegrityState.Unsafe -> {
                        Log.e(
                            TAG,
                            "resumePendingRebuildIfNeeded: not FTS-only, preserving files and marker: ${state.problems}",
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

    /**
     * Full rebuild of message_fts (messages, task sessions, artifacts) and memory_fts. Both FTS
     * tables are dropped/recreated so a latent malformed inverted index is repaired too, and the
     * durable pending marker is set before the destructive step and cleared only on success.
     * Runs in NonCancellable so caller cancellation cannot leave partial/empty indexes; process
     * death is recovered from the durable marker on next startup. Refuses to write anything
     * when integrity_check cannot prove the database is healthy or only FTS-damaged.
     */
    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        rebuildWithRecoveryLock(onProgress)
    }

    /**
     * Drops and recreates both FTS tables, then rebuilds all rows. Used by Doctor and manual
     * repair; reuses the same mutex/transaction/orphan+memory sync logic as [rebuildAllIndexes].
     * Refuses destructive work on main/mixed corruption or a failed integrity check.
     * Returns the number of conversation rows processed.
     */
    suspend fun repairAndRebuildIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }): Int {
        return rebuildWithRecoveryLock(onProgress)
    }

    private suspend fun rebuildWithRecoveryLock(
        onProgress: (current: Int, total: Int) -> Unit,
    ): Int = withContext(NonCancellable) {
        maintenanceMutex.withLock {
            when (val state = messageFtsManager.checkIntegrity()) {
                FtsIntegrityState.Healthy,
                is FtsIntegrityState.OnlyFtsCorrupt,
                -> {
                    // Require a successful durable commit immediately before DROP/CREATE. Always
                    // committing (even if the marker already reads REBUILD) guarantees we never
                    // trust a stale in-memory value after a failed commit, and refuses
                    // destructive work when the marker cannot be persisted.
                    if (!persistPhase(FtsRecoveryPhase.REBUILD)) {
                        throw IllegalStateException(
                            "Could not persist FTS recovery marker; refusing to rebuild search index",
                        )
                    }
                    val outcome = rebuildAllRowsLocked(onProgress)
                    if (outcome.isComplete) {
                        if (!persistPhase(FtsRecoveryPhase.NONE)) {
                            Log.e(
                                TAG,
                                "manual FTS rebuild finished but could not clear pending marker; it will be retried",
                            )
                        }
                    } else {
                        Log.w(
                            TAG,
                            "manual FTS rebuild incomplete: skipped ${outcome.skippedConversationIds.size} " +
                                "conversation(s); keeping pending marker for retry",
                        )
                    }
                    outcome.processedCount
                }

                is FtsIntegrityState.Unsafe -> {
                    Log.e(TAG, "manual FTS rebuild refused: non-FTS corruption: ${state.problems}")
                    throw IllegalStateException(
                        "Refusing to rebuild search index: database integrity check reported non-FTS problems: " +
                            state.problems.take(5).joinToString("; "),
                    )
                }

                is FtsIntegrityState.CheckFailed -> {
                    Log.e(TAG, "manual FTS rebuild refused: integrity_check failed", state.cause)
                    throw IllegalStateException(
                        "Refusing to rebuild search index: database integrity check failed",
                        state.cause,
                    )
                }
            }
        }
    }

    /**
     * Drops/recreates both FTS tables (one transaction) and rebuilds all rows. Each
     * conversation's authoritative read and its index write happen in one Room transaction so
     * a concurrent conversation save cannot be overwritten by a stale rebuild snapshot.
     *
     * A conversation whose metadata cannot be parsed is skipped for message indexing, but its
     * readable task/artifact projection is still rebuilt and the return value marks the rebuild
     * incomplete so callers keep the durable marker pending for a later retry. SQLite and other
     * unexpected failures abort the rebuild without clearing the marker.
     */
    private suspend fun rebuildAllRowsLocked(
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): RebuildOutcome {
        messageFtsManager.dropAndRecreate()
        // The destructive reset has committed; any stale FTS corruption observed against the
        // previous generation is now repairable even if the row loop fails partway through.
        resetEpoch.incrementAndGet()
        val allIds = conversationDAO.getAllIds()
        val indexedIds = HashSet<String>(allIds.size)
        val skippedIds = ArrayList<String>()
        val total = allIds.size + 1
        allIds.forEachIndexed { index, id ->
            try {
                database.withTransaction {
                    val entity = conversationDAO.getConversationById(id) ?: return@withTransaction
                    val nodes = loadMessageNodesLocked(id, messageNodeDAO, favoriteDAO)
                    val conversation = conversationEntityToConversationModel(entity, nodes)
                    // Transaction-inner write: do not switch dispatchers (see MessageFtsManager).
                    messageFtsManager.indexConversationLocked(conversation)
                    indexedIds += entity.id
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SQLiteException) {
                // SQLite/disk failures abort the rebuild and retain the pending marker.
                throw e
            } catch (e: SerializationException) {
                // A single row with malformed JSON metadata must not permanently poison the whole
                // rebuild. Authoritative data stays untouched and its task/artifact projection is
                // rebuilt below; the marker stays pending for retry.
                skippedIds += id
                Log.e(TAG, "rebuildAllRowsLocked: skipping unreadable conversation id=$id", e)
            } catch (e: IllegalArgumentException) {
                // Malformed UUID/other row metadata has the same isolated-skip policy.
                skippedIds += id
                Log.e(TAG, "rebuildAllRowsLocked: skipping malformed conversation id=$id", e)
            }
            onProgress(index + 1, total)
        }
        val handledIds = HashSet<String>(indexedIds.size + skippedIds.size)
        handledIds.addAll(indexedIds)
        skippedIds.forEach { id ->
            // Rebuild task/artifact rows without decoding Conversation JSON; the conversation's
            // message rows remain missing until the row becomes readable and the retry succeeds.
            messageFtsManager.rebuildTaskSearchRowsForConversation(id)
            handledIds.add(id)
        }
        messageFtsManager.syncOrphanTaskSessions(handledIds)
        messageFtsManager.syncAllMemories()
        onProgress(total, total)
        if (skippedIds.isNotEmpty()) {
            Log.w(TAG, "rebuildAllRowsLocked: skipped ${skippedIds.size} unreadable conversation(s)")
        }
        return RebuildOutcome(processedCount = allIds.size, skippedConversationIds = skippedIds)
    }

    private data class RebuildOutcome(
        val processedCount: Int,
        val skippedConversationIds: List<String>,
    ) {
        val isComplete: Boolean get() = skippedConversationIds.isEmpty()
    }
}
