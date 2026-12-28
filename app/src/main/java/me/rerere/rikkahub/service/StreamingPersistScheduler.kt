package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Runs throttled streaming-snapshot persistence off the generation collector path.
 *
 * A stream frame only marks its conversation dirty and calls [schedule]; the actual Room write
 * runs on [dispatcher]. Repeated schedules while a write is in flight are coalesced (the write
 * always snapshots the newest in-memory state when it starts), and successful writes are throttled
 * to at most one per [intervalMs]. A failed write leaves the throttle untouched and clears the
 * in-flight slot so the next stream frame or the completion flush retries.
 */
internal class StreamingPersistScheduler(
    private val scope: CoroutineScope,
    private val intervalMs: Long,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val persist: suspend (Uuid) -> Boolean,
) {
    private val inFlight = ConcurrentHashMap.newKeySet<Uuid>()
    private val lastPersistedAt = ConcurrentHashMap<Uuid, Long>()

    fun schedule(conversationId: Uuid) {
        val now = nowMs()
        val last = lastPersistedAt[conversationId]
        if (last != null && now - last < intervalMs) return
        if (!inFlight.add(conversationId)) return
        scope.launch(dispatcher) {
            try {
                val persisted = runCatching { persist(conversationId) }.getOrDefault(false)
                if (persisted) {
                    lastPersistedAt[conversationId] = nowMs()
                }
            } finally {
                inFlight.remove(conversationId)
            }
        }
    }

    fun markPersisted(conversationId: Uuid, atMs: Long = nowMs()) {
        lastPersistedAt[conversationId] = atMs
    }

    fun forget(conversationId: Uuid) {
        lastPersistedAt.remove(conversationId)
        inFlight.remove(conversationId)
    }

    fun clear() {
        lastPersistedAt.clear()
        inFlight.clear()
    }
}
