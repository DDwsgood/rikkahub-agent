package me.rerere.rikkahub.data.agentrun

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Rate-limits progress-driven liveness heartbeats so a burst of tool steps cannot flood Room
 * with redundant `touchHeartbeat` writes, while still refreshing the ledger at least every
 * [minIntervalMs].
 */
internal class HeartbeatThrottle(
    private val minIntervalMs: Long = 30_000L,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private var lastBeatAtMs: Long? = null

    @Synchronized
    fun shouldBeat(nowMs: Long = clockMs()): Boolean {
        val last = lastBeatAtMs
        if (last != null && nowMs - last < minIntervalMs) return false
        lastBeatAtMs = nowMs
        return true
    }

    @Synchronized
    fun reset() {
        lastBeatAtMs = null
    }
}

/**
 * Periodically invokes [beat] for the current ledger id until the calling coroutine is
 * cancelled. [beat] failures are swallowed so a transient ledger write error never tears down
 * the long-running task/workflow that it is observing. [intervalMs] is injectable for tests.
 */
internal suspend fun runPeriodicHeartbeat(
    intervalMs: Long,
    ledgerIdProvider: () -> String?,
    beat: suspend (String) -> Unit,
) {
    require(intervalMs > 0L) { "intervalMs must be positive" }
    while (currentCoroutineContext().isActive) {
        delay(intervalMs)
        val ledgerId = ledgerIdProvider() ?: continue
        runCatching { beat(ledgerId) }
    }
}
