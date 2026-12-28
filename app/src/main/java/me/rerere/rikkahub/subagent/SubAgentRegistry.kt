package me.rerere.rikkahub.subagent

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Phase 11 — in-memory store of sub-agent runs + their associated coroutine [Job]s.
 *
 * The map of runs is a [StateFlow] so the chat UI's chip row can collect it; the map of
 * jobs is private since callers shouldn't be cancelling Jobs through random handles.
 * Capped at [SubAgentDefaults.REGISTRY_LRU_CAP] entries — when the cap is reached, the
 * oldest TERMINAL run gets evicted (running runs are never evicted).
 *
 * The registry intentionally does NOT enforce concurrency caps on its own — that's the
 * engine's job, since the engine has access to per-assistant configuration. This object
 * is just a typed mutable map with cancel hooks.
 *
 * Terminal states are frozen: [markTerminal] atomically claims the first terminal outcome
 * and every later update/cancel attempt is a no-op, so a late result or `subagent_cancel`
 * can never overwrite an already-finished run.
 */
class SubAgentRegistry {

    private val _runs = MutableStateFlow<Map<String, SubAgentRun>>(emptyMap())
    val runs: StateFlow<Map<String, SubAgentRun>> = _runs

    /**
     * Side-table of cancellable Jobs for currently RUNNING runs. Removed once the run
     * reaches a terminal status. Kept separate from the StateFlow because [Job] is not
     * serialisable and we don't want UI consumers re-collecting on Job-pointer churn.
     */
    private val activeJobs: ConcurrentHashMap<String, Job> = ConcurrentHashMap()
    private val lock = Any()

    fun addPending(run: SubAgentRun, job: Job? = null) {
        synchronized(lock) {
            val current = _runs.value
            val pruned = pruneIfNeeded(current)
            _runs.value = pruned + (run.id to run)
            if (job != null && !run.status.isTerminal) activeJobs[run.id] = job
        }
    }

    /**
     * Transforms a non-terminal run. Terminal runs are frozen: an update targeting one is a
     * no-op, preserving the first terminal status/result/error/timestamp.
     */
    fun update(id: String, transform: (SubAgentRun) -> SubAgentRun) {
        synchronized(lock) {
            val current = _runs.value
            val existing = current[id] ?: return
            if (existing.status.isTerminal) return
            val updated = transform(existing)
            if (updated.status.isTerminal) activeJobs.remove(id)
            _runs.value = current + (id to updated)
        }
    }

    /**
     * Atomically claims the first terminal transition for [id]. Returns true only for the
     * caller that won; false when the run is unknown or already terminal. The winning
     * transition also drops the cancellable job handle so a late cancel cannot touch it.
     */
    fun markTerminal(
        id: String,
        status: SubAgentStatus,
        result: String? = null,
        error: String? = null,
    ): Boolean {
        if (!status.isTerminal) return false
        synchronized(lock) {
            val current = _runs.value
            val existing = current[id] ?: return false
            if (existing.status.isTerminal) return false
            _runs.value = current + (id to existing.copy(
                status = status,
                result = result ?: existing.result,
                error = error,
                finishedAtMs = System.currentTimeMillis(),
            ))
            activeJobs.remove(id)
            return true
        }
    }

    fun setJob(id: String, job: Job) {
        synchronized(lock) {
            val existing = _runs.value[id] ?: return
            if (existing.status.isTerminal) return
            activeJobs[id] = job
        }
    }

    fun get(id: String): SubAgentRun? = _runs.value[id]

    fun list(activeOnly: Boolean): List<SubAgentRun> {
        val all = _runs.value.values
        return if (activeOnly) all.filter { !it.status.isTerminal }
        else all.toList()
    }

    fun activeCountForAssistant(parentAssistantId: String): Int =
        _runs.value.values.count {
            it.parentAssistantId == parentAssistantId && !it.status.isTerminal
        }

    fun globalActiveCount(): Int =
        _runs.value.values.count { !it.status.isTerminal }

    /**
     * Request cancellation of a single non-terminal run by id. Cancels its execution job
     * (whose cancellation handler stops the underlying generation and records the terminal
     * state) but does not itself mutate the run status. Returns true only if an active
     * cancellable job existed; false for terminal/unknown runs or missing jobs.
     */
    fun requestCancel(id: String): Boolean {
        val job = synchronized(lock) {
            val run = _runs.value[id] ?: return false
            if (run.status.isTerminal) return false
            val candidate = activeJobs[id] ?: return false
            if (!candidate.isActive) {
                activeJobs.remove(id, candidate)
                return false
            }
            activeJobs.remove(id, candidate)
            candidate
        }
        job.cancel()
        return true
    }

    /**
     * User-facing cancel (subagent_cancel): atomically freezes the run as CANCELLED and
     * cancels its active execution job. Returns false for already-terminal runs, preserving
     * the first terminal outcome. The engine still observes the cancellation, stops the
     * underlying generation, and writes the matching ledger terminal under NonCancellable.
     */
    fun cancelRun(id: String, error: String? = null): Boolean {
        var job: Job? = null
        synchronized(lock) {
            val current = _runs.value
            val existing = current[id] ?: return false
            if (existing.status.isTerminal) return false
            val candidate = activeJobs[id] ?: return false
            if (!candidate.isActive) {
                activeJobs.remove(id, candidate)
                return false
            }
            activeJobs.remove(id, candidate)
            _runs.value = current + (id to existing.copy(
                status = SubAgentStatus.CANCELLED,
                error = error,
                finishedAtMs = System.currentTimeMillis(),
            ))
            job = candidate
        }
        job?.cancel()
        return true
    }

    /**
     * Cancel every currently-active run dispatched from [parentChatId]. Hooked into the
     * Telegram /stop handler and the in-app stop button so a single tick takes down the
     * parent generation AND all of its sub-agents. Returns the count cancelled.
     */
    fun cancelAllForParent(parentChatId: String): Int {
        var count = 0
        val toCancel = _runs.value.values
            .filter { it.parentChatId == parentChatId && !it.status.isTerminal }
            .map { it.id }
        for (runId in toCancel) {
            if (requestCancel(runId)) count++
        }
        return count
    }

    fun clearJob(id: String) {
        activeJobs.remove(id)
    }

    private fun pruneIfNeeded(current: Map<String, SubAgentRun>): Map<String, SubAgentRun> {
        if (current.size < SubAgentDefaults.REGISTRY_LRU_CAP) return current
        // Evict the oldest TERMINAL run; never evict a running one. If every run is
        // running, the cap would be exceeded — we accept this since it should be rare
        // (50 concurrent sub-agents would already have been blocked by the global cap of 30).
        val terminalSorted = current.values
            .filter { it.status.isTerminal }
            .sortedBy { it.finishedAtMs ?: it.startedAtMs }
        val toEvictId = terminalSorted.firstOrNull()?.id
        return if (toEvictId != null) current - toEvictId else current
    }
}
