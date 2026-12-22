package me.rerere.rikkahub.workflow.trigger

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.transformers.SafeRegex
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition

private const val DEFAULT_NOTIFICATION_REGEX_TIMEOUT_MS = 200L

/**
 * Phase 12 — `notification_received` trigger. Hooks into the existing
 * [me.rerere.rikkahub.service.RikkaNotificationListenerService] via
 * [NotificationTriggerDispatcher]. We don't register a second listener; the existing
 * one calls our dispatcher on every posted notification, and the family decides whether
 * any workflow matches.
 *
 * Filter logic (AND across non-null fields):
 *   - package_name (exact match)
 *   - title_contains / text_contains (case-insensitive substring)
 *   - title_matches / text_matches (Java regex, tested with find())
 * If both a `*_contains` and a `*_matches` are set for the same field, BOTH must pass.
 * An uncompilable regex fails safe — treated as "no match" — so a bad pattern can never
 * crash notification evaluation. workflow_create validates patterns at authoring time.
 * Validator already rejected workflows with no filters (would fire on every notification).
 *
 * Notification callbacks arrive on the listener/broadcast thread. Matching is therefore
 * offloaded to the family scope and regex filters run through [SafeRegex] (bounded input,
 * bounded timeout, fixed daemon worker pool, circuit-break on timeout) so a pathological
 * user regex or an oversized notification payload can never block the main thread.
 */
internal class NotificationTriggerFamily(
    private val scope: CoroutineScope,
    private val regexTimeoutMs: Long = DEFAULT_NOTIFICATION_REGEX_TIMEOUT_MS,
) : WorkflowTriggerFamily {

    private data class CompiledWorkflow(
        val definition: WorkflowDefinition,
        val trigger: TriggerSpec.NotificationReceived,
    )

    override val name = "notification"

    @Volatile private var matching: List<CompiledWorkflow> = emptyList()
    @Volatile private var fireCallback: TriggerFireCallback? = null

    override fun handles(spec: TriggerSpec): Boolean = spec is TriggerSpec.NotificationReceived

    override suspend fun sync(matching: List<WorkflowDefinition>, callback: TriggerFireCallback) {
        this.matching = matching.mapNotNull { wf ->
            val t = wf.trigger as? TriggerSpec.NotificationReceived ?: return@mapNotNull null
            CompiledWorkflow(
                definition = wf,
                trigger = t,
            )
        }
        this.fireCallback = callback
        NotificationTriggerDispatcher.bind(this)
    }

    override suspend fun shutdown() {
        matching = emptyList()
        fireCallback = null
    }

    /**
     * Called by [NotificationTriggerDispatcher.onPosted] from the existing notification
     * listener service. All three fields are nullable / sanitised on the listener side.
     * This function only snapshots state and dispatches; matching and workflow firing run
     * asynchronously so callers are never blocked by regex evaluation or workflow launch.
     */
    fun onPosted(packageName: String?, title: String?, text: String?) {
        val cb = fireCallback ?: return
        val snap = matching
        if (snap.isEmpty()) return
        val boundedPackage = packageName?.take(MAX_NOTIFICATION_FIELD_CHARS)
        val boundedTitle = title?.take(MAX_NOTIFICATION_FIELD_CHARS)
        val boundedText = text?.take(MAX_NOTIFICATION_FIELD_CHARS)
        scope.launch(Dispatchers.IO) {
            val fires = mutableListOf<Pair<String, TriggerSpec>>()
            for (compiled in snap) {
                if (matches(compiled, boundedPackage, boundedTitle, boundedText)) {
                    fires += compiled.definition.id to compiled.trigger
                }
            }
            if (fires.isEmpty()) return@launch
            for ((wfId, spec) in fires) {
                runCatching { cb.onFire(wfId, spec) }.onFailure {
                    runCatching { Log.w(TAG, "notification: fire failed for wf=$wfId", it) }
                }
            }
        }
    }

    private fun matches(compiled: CompiledWorkflow, pkg: String?, title: String?, text: String?): Boolean {
        val t = compiled.trigger
        if (!t.packageName.isNullOrBlank() && !t.packageName.equals(pkg, ignoreCase = false)) return false
        if (!t.titleContains.isNullOrBlank()) {
            if (title.isNullOrBlank()) return false
            if (!title.contains(t.titleContains, ignoreCase = true)) return false
        }
        if (!t.textContains.isNullOrBlank()) {
            if (text.isNullOrBlank()) return false
            if (!text.contains(t.textContains, ignoreCase = true)) return false
        }
        if (!t.titleMatches.isNullOrBlank()) {
            if (title.isNullOrBlank()) return false
            if (!regexFind(t.titleMatches, title, regexTimeoutMs)) return false
        }
        if (!t.textMatches.isNullOrBlank()) {
            if (text.isNullOrBlank()) return false
            if (!regexFind(t.textMatches, text, regexTimeoutMs)) return false
        }
        return true
    }

    companion object {
        private const val TAG = "WorkflowTrigger"
        internal const val MAX_NOTIFICATION_FIELD_CHARS = 16_000
        internal const val DEFAULT_REGEX_TIMEOUT_MS = DEFAULT_NOTIFICATION_REGEX_TIMEOUT_MS

        /**
         * True if [pattern] (Java regex) finds a match in [input]. Input is bounded before
         * matching and evaluation runs on [SafeRegex]'s fixed daemon pool with a hard timeout
         * and circuit breaker, so catastrophic backtracking cannot hang notification dispatch.
         * A pattern that fails to compile is treated as "no match" rather than throwing — a
         * bad pattern must never crash notification dispatch for unrelated workflows.
         * (workflow_create already rejects uncompilable patterns at authoring time via
         * WorkflowJson.isValidRegex; this guard only covers stored rows authored before
         * validation tightened.)
         */
        internal fun regexFind(
            pattern: String,
            input: String,
            timeoutMs: Long = DEFAULT_REGEX_TIMEOUT_MS,
        ): Boolean = SafeRegex.contains(
            pattern = pattern,
            input = input.take(MAX_NOTIFICATION_FIELD_CHARS),
            ignoreCase = false,
            timeoutMs = timeoutMs,
        )
    }
}

/** Bridge from RikkaNotificationListenerService.onNotificationPosted to the family. */
object NotificationTriggerDispatcher {
    @Volatile private var family: NotificationTriggerFamily? = null
    internal fun bind(f: NotificationTriggerFamily) { family = f }
    fun onPosted(packageName: String?, title: String?, text: String?) {
        family?.onPosted(packageName, title, text)
    }
}
