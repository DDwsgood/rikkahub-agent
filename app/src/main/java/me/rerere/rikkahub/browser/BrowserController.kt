package me.rerere.rikkahub.browser

import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.ref.WeakReference

/**
 * Kind of AI-driven browser action recorded in the trail. Each value has a paired
 * localized template (`browser_ai_action_<kind lowercase>`) that `BrowserAiStripe`
 * resolves at render time from [BrowserAiAction.kind] + [BrowserAiAction.detail] — the
 * human-readable sentence is built only in the UI layer so it localizes, and (for
 * [BrowserAiActionOutcome.FAILED] entries) can be wrapped in the `browser_ai_action_failed`
 * prefix template.
 */
enum class BrowserAiActionKind {
    OPEN, CLICK, TYPE, SCROLL, SUBMIT, SELECT, KEY, JS, SCREENSHOT, READ, BACK, FORWARD, DONE, STOPPED
}

/** Lifecycle state of a [BrowserAiAction]. */
enum class BrowserAiActionOutcome { RUNNING, OK, FAILED }

/**
 * One entry in the AI action trail (newest first in [BrowserController.recentActionsFlow]).
 * [detail] carries only what's safe to render verbatim — a URL or CSS selector, never typed
 * text or select values (see the call sites in `BrowserTools.kt` for the per-kind rule); the
 * localized sentence is composed at render time from [kind] + [detail].
 */
data class BrowserAiAction(
    val id: Long,
    val kind: BrowserAiActionKind,
    val detail: String?,
    val outcome: BrowserAiActionOutcome,
    val atMs: Long,
    val step: Int,
)

/**
 * Singleton bridge between the LLM browser tools and the live WebView.
 * Mirrors the [me.rerere.rikkahub.service.RikkaAccessibilityService.instance] pattern: the
 * Activity (or headless session host) publishes itself in on bind and clears on unbind.
 *
 * The controller uses a [Mode] sealed class so it can serve two use cases without forking
 * the tool dispatcher:
 *  - [Mode.Foreground]: the on-screen [BrowserActivity] hosts the WebView. Used for
 *    user-initiated browser sessions (Settings → Open Browser, skill webview cards).
 *  - [Mode.Headless]: a [HeadlessBrowserSession] hosts the WebView in the application
 *    process, parented to an unattached layout. Used by all LLM-driven browser tools.
 *
 * The legacy [bind]/[unbind] entry points still work — they delegate to the foreground
 * bind so existing call sites in [BrowserActivity] compile unchanged. The
 * [WeakReference] reaches into [Mode.Foreground.activityRef]; [Mode.Headless] holds a
 * hard reference (the headless session is the WebView's only owner — letting it GC
 * mid-task would lose the session).
 */
object BrowserController {

    private const val MAX_RECENT_ACTIONS = 20

    /**
     * Idle timeout for an AI-driven headless browser task. User-configurable via
     * Settings → Browser (GitHub issue #4) — [BrowserPreferences] writes the persisted value
     * here at app start and on every edit. Defaults to 5 min until the first read settles.
     * Always holds a value clamped into [BrowserToolDefaults]'s supported range.
     *
     * A task has no total duration cap while it is active. This value bounds how long an
     * idle owning conversation keeps the single controller slot (and how long its pooled
     * headless session survives without activity).
     */
    @Volatile
    var singleTaskTimeoutMs: Long = BrowserToolDefaults.DEFAULT_SINGLE_TASK_TIMEOUT_MS

    /**
     * Per-tool timeout — the `withTimeoutOrNull` budget every browser tool wraps its dispatch
     * in. User-configurable via Settings → Browser (GitHub issue #4); kept in sync by
     * [BrowserPreferences]. Defaults to 30 s until the first read settles. Always clamped.
     */
    @Volatile
    var perToolTimeoutMs: Long = BrowserToolDefaults.DEFAULT_PER_TOOL_TIMEOUT_MS

    private const val TAG = "BrowserController"

    /**
     * Execution mode for the controller. Exactly one is active at a time; the [Mode.Idle]
     * case lets `isBound()` return false uniformly without a null check.
     */
    sealed class Mode {
        data object Idle : Mode()

        /** A visible [BrowserActivity] hosts the WebView. */
        data class Foreground(val activityRef: WeakReference<WebView>) : Mode()

        /**
         * A headless WebView lives in the application process, parented to an unattached
         * layout owned by [HeadlessBrowserSession]. [webView] is nullable only for the JVM
         * test seam [bindHeadlessForTest]; production binds always pass a live WebView.
         */
        data class Headless(val callerConvId: String, val webView: WebView?) : Mode()
    }

    @Volatile
    private var mode: Mode = Mode.Idle

    /**
     * Serialises every read-modify-write of [mode]. The bind/unbind entry points mutate
     * shared state from multiple coroutines (Telegram polling loop, cron worker, sub-agent),
     * so a plain `@Volatile` on [mode] is not enough to make "check the current binding,
     * then replace it" atomic. Without it, two concurrent headless conversations can both
     * pass [bindHeadless]'s clobber check and the second silently overwrites the first.
     */
    private val bindLock = Any()

    /**
     * Pass 2 publishes a fresh deferred each time the binding is cleared, so a tool that
     * fires `browser_open` can `awaitBind` after starting the Activity. The Volatile lets
     * the awaiting coroutine see the new instance the moment unbind() swaps it in.
     */
    @Volatile
    private var bindDeferred: CompletableDeferred<Unit> = CompletableDeferred()

    /** Set on the first browser_open of a task. null = no task window in flight. */
    @Volatile
    var currentTaskStartedAt: Long? = null

    /**
     * Tracks headless tool dispatches currently executing on the main thread. A dispatch
     * counts as owner activity even if it lasts longer than [singleTaskTimeoutMs], so an
     * active browser action cannot be preempted by another conversation mid-call.
     */
    private val headlessDispatches = HeadlessDispatchTracker()

    /**
     * Pass 2: the in-flight tool dispatch coroutine, stored so the user-facing "Stop AI"
     * UI button can cancel a run mid-action (the visible Activity calls [stopCurrentTask]
     * which cancels this Job). Tool factories register their dispatch into here on entry
     * and clear on completion.
     */
    @Volatile
    var pendingTaskJob: Job? = null

    private val pendingTaskJobLock = Any()

    /**
     * Runs a browser tool dispatch while exposing its coroutine [Job] as [pendingTaskJob],
     * so [stopCurrentTask] can cancel an in-flight action (including a hanging WebView call).
     * Always clears only the job it registered, so a late completion cannot clobber a newer one.
     */
    suspend fun <T> withPendingTaskJob(block: suspend () -> T): T {
        val job = currentCoroutineContext()[Job]
        synchronized(pendingTaskJobLock) { pendingTaskJob = job }
        try {
            return block()
        } finally {
            synchronized(pendingTaskJobLock) {
                if (pendingTaskJob === job) pendingTaskJob = null
            }
        }
    }

    /** Lock-free read used by the pooled-session idle sweeper to avoid evicting an active dispatch. */
    internal fun isHeadlessDispatchInFlight(callerConvId: String): Boolean =
        headlessDispatches.isInFlight(callerConvId)

    /**
     * De-dupe state for [streamScreenshotIfHeadless], keyed by [Mode.Headless.callerConvId].
     * When the LLM bounces between the same/very-similar URL (e.g. minimax-m2.7 occasionally
     * calls browser_open 5x in a row trying to find a page) every state-changing tool fires
     * the streamer, flooding the user's Telegram chat with near-identical PNGs. Skip the send
     * when the URL is the same as that conversation's last stream AND the last stream was
     * within [STREAM_DEDUPE_WINDOW_MS]. A click that didn't change the URL is also caught by
     * this rule (URL stays equal).
     *
     * **Why keyed per conv.** A single global last-URL/last-time pair let two concurrent
     * headless conversations clobber each other's de-dupe memory: conv A streams page X, conv
     * B then streams the same X within the window and gets wrongly suppressed (or vice-versa,
     * A's stale mark suppresses B's legitimate first frame). Keying on the caller conv id
     * isolates the windows. Entries are dropped on [unbindHeadless] so a finished conversation
     * doesn't retain memory. Guarded by [bindLock] for the same reason [mode] is.
     */
    private data class StreamMark(val url: String?, val atMs: Long)

    private val streamDedupe = mutableMapOf<String, StreamMark>()

    private val _recentActions = MutableStateFlow<List<BrowserAiAction>>(emptyList())

    /** Compose-friendly observable of the last [MAX_RECENT_ACTIONS] AI actions, newest first. */
    fun recentActionsFlow(): StateFlow<List<BrowserAiAction>> = _recentActions.asStateFlow()

    /**
     * True while an AI-driven task is in flight (from [startTaskWindow] to [clearTaskWindow]
     * / [stopCurrentTask]). UI-only signal for [BrowserAiStripe]'s spinner + Stop button —
     * [currentTaskStartedAt] stays the authoritative source for whether a task window is active.
     */
    private val _taskActive = MutableStateFlow(false)
    fun taskActiveFlow(): StateFlow<Boolean> = _taskActive.asStateFlow()

    /**
     * Keyed by conversation: pooled tabs of a session that no longer has control keep emitting
     * page callbacks, which must not replace the state another conversation's viewer shows.
     */
    private val _sessionUiStates = MutableStateFlow<Map<String, BrowserSessionUiState>>(emptyMap())
    fun sessionUiStatesFlow(): StateFlow<Map<String, BrowserSessionUiState>> = _sessionUiStates.asStateFlow()

    internal fun publishSessionState(state: BrowserSessionUiState) {
        val conversationId = state.conversationId ?: return
        _sessionUiStates.update { it + (conversationId to state) }
    }

    internal fun clearSessionState(conversationId: String) {
        _sessionUiStates.update { it - conversationId }
    }

    /** Returns the conversation id that currently owns the live headless session, if any. */
    fun activeConversationId(): String? = synchronized(bindLock) {
        (mode as? Mode.Headless)?.callerConvId
    }

    /** Update the bound headless WebView when switching tabs inside the same session. */
    fun switchActiveHeadlessWebView(callerConvId: String, webView: WebView) {
        synchronized(bindLock) {
            val current = mode
            if (current is Mode.Headless && current.callerConvId == callerConvId) {
                mode = Mode.Headless(callerConvId, webView)
            }
        }
    }

    /** Guards [nextActionId] / [nextActionStep] and the read-modify-write of [_recentActions]. */
    private val actionLock = Any()
    private var nextActionId = 0L
    private var nextActionStep = 0

    /**
     * Append a RUNNING [BrowserAiAction] to the trail and return its id. Pair with
     * [completeAction] — ideally in a `try/finally` — so a thrown exception or a
     * `withTimeoutOrNull` cancellation can't leave the entry RUNNING forever.
     */
    fun beginAction(kind: BrowserAiActionKind, detail: String? = null): Long {
        val trimmedDetail = detail?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(actionLock) {
            val id = ++nextActionId
            val step = ++nextActionStep
            val action = BrowserAiAction(
                id = id,
                kind = kind,
                detail = trimmedDetail,
                outcome = BrowserAiActionOutcome.RUNNING,
                atMs = System.currentTimeMillis(),
                step = step,
            )
            _recentActions.value = (listOf(action) + _recentActions.value).take(MAX_RECENT_ACTIONS)
            return id
        }
    }

    /** Flip the [id] entry to OK/FAILED. A no-op if [id] isn't in the current trail (e.g. it aged out). */
    fun completeAction(id: Long, ok: Boolean) {
        synchronized(actionLock) {
            val current = _recentActions.value
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return
            val outcome = if (ok) BrowserAiActionOutcome.OK else BrowserAiActionOutcome.FAILED
            _recentActions.value = current.toMutableList().also { it[idx] = it[idx].copy(outcome = outcome) }
        }
    }

    /** One-shot convenience for actions that don't have a meaningful RUNNING phase (DONE, STOPPED). */
    fun recordAction(kind: BrowserAiActionKind, detail: String? = null, ok: Boolean = true) {
        completeAction(beginAction(kind, detail), ok)
    }

    /** Clears the action trail and resets the per-task step counter (NOT the monotonic id counter). */
    private fun resetActionTrail() {
        synchronized(actionLock) {
            _recentActions.value = emptyList()
            nextActionStep = 0
        }
    }

    /** Returns the current execution mode. */
    fun currentMode(): Mode = mode

    // --- Foreground bindings ----------------------------------------------------------

    /**
     * Activity calls this in onCreate. Replaces any prior binding (only one BrowserActivity
     * at a time). Also routes around an existing [Mode.Headless] — installing a
     * foreground binding while a headless session is live is undefined; the headless session
     * MUST `unbindHeadless` before the foreground Activity binds.
     */
    fun bindForeground(webView: WebView) {
        synchronized(bindLock) {
            mode = Mode.Foreground(WeakReference(webView))
        }
        if (!bindDeferred.isCompleted) {
            bindDeferred.complete(Unit)
        }
    }

    /**
     * Activity calls this in onDestroy. Only clears if [mode] is still [Mode.Foreground] AND
     * the live ref still points at the same WebView (or has already been GC'd).
     *
     * **Bug fix.** The previous check was `(mode as? Mode.Foreground)?.activityRef?.get()`
     * then `current === webView || current == null`. That collapses two very different
     * cases into the same `current == null` branch: a genuinely GC'd Foreground ref, AND
     * `mode` not being [Mode.Foreground] at all (e.g. a live [Mode.Headless] session, or an
     * already-[Mode.Idle] controller). A stray/late `onDestroy` call — the Activity is
     * recreated then immediately torn down, or races a headless session taking over the
     * slot — would silently reset an unrelated live binding to Idle, handing every
     * subsequent tool call a false `browser_not_open` until the next `browser_open`. Guard
     * on `mode is Mode.Foreground` explicitly so this can only ever clear a foreground
     * binding it actually owns (or one that's already gone).
     */
    fun unbindForeground(webView: WebView) {
        synchronized(bindLock) {
            val m = mode
            if (m !is Mode.Foreground) return
            val current = m.activityRef.get()
            if (current === webView || current == null) {
                mode = Mode.Idle
                // Reset task timer + action log when the visible Activity is torn down. Headless
                // mode has its own teardown via [unbindHeadless]; this branch is foreground-only.
                currentTaskStartedAt = null
                _taskActive.value = false
                headlessDispatches.clearAll()
                resetActionTrail()
                // Swap in a fresh deferred so the NEXT browser_open's awaitBind blocks correctly
                // until the next bind() — without this, a stale "completed" deferred from the
                // prior session would let awaitBind return immediately on a dead WebView.
                bindDeferred = CompletableDeferred()
            }
        }
    }

    /** Pass 1/2 API surface — kept as a thin wrapper over [bindForeground] so call sites compile. */
    fun bind(webView: WebView) = bindForeground(webView)

    /** Pass 1/2 API surface — kept as a thin wrapper over [unbindForeground]. */
    fun unbind(webView: WebView) = unbindForeground(webView)

    // --- Headless bindings ------------------------------------------------------------

    /**
     * Bind a headless WebView for the conversation identified by [callerConvId].
     * The WebView is held by hard reference because the [HeadlessBrowserSession] is its
     * only owner — losing it to GC mid-task would silently lose the session.
     *
     * Sets the Mode to [Mode.Headless] and completes the bind deferred, mirroring the
     * foreground path so [awaitBind] can be reused if needed.
     *
     * Returns false WITHOUT mutating state while a DIFFERENT conversation still actively
     * holds the single controller slot. The owner keeps the slot as long as its task window
     * is active, its pooled session exists, and it has had browser activity within
     * [singleTaskTimeoutMs] (or has an in-flight tool dispatch). The slot is handed off once
     * the owner calls browser_done / stops, its session is released/evicted, or it has been
     * idle longer than [singleTaskTimeoutMs] — so a model that forgets browser_done cannot
     * block every other conversation forever. Re-binding the SAME conv id is always allowed
     * (the normal per-task reuse where browser_open fires again on a session already bound).
     */
    fun bindHeadless(callerConvId: String, webView: WebView): Boolean =
        bindHeadlessInternal(callerConvId, webView)

    private fun bindHeadlessInternal(callerConvId: String, webView: WebView?): Boolean {
        val now = System.currentTimeMillis()
        synchronized(bindLock) {
            var handoffFrom: String? = null
            var replacingDifferentBinding = false
            when (val current = mode) {
                is Mode.Headless -> {
                    if (isSlotBlockedLocked(callerConvId, current, now)) return false
                    if (current.callerConvId != callerConvId) {
                        handoffFrom = current.callerConvId
                        replacingDifferentBinding = true
                    }
                }
                is Mode.Foreground -> {
                    // The visible Activity is using the controller; don't steal it from under
                    // the user. (bindForeground itself routes around an existing headless bind
                    // per its own contract.) Reject only if the foreground WebView is still live.
                    if (current.activityRef.get() != null) return false
                    replacingDifferentBinding = true
                }
                Mode.Idle -> Unit
            }
            if (replacingDifferentBinding) {
                // The new owner must start with a clean task window/action trail; otherwise
                // browser_open's startTaskWindow would treat the stale task as a mid-task re-arm.
                handoffFrom?.let { clearSessionState(it) }
                currentTaskStartedAt = null
                _taskActive.value = false
                resetActionTrail()
            }
            mode = Mode.Headless(callerConvId, webView)
            HeadlessBrowserSessionPool.markUsed(callerConvId)
        }
        if (!bindDeferred.isCompleted) {
            bindDeferred.complete(Unit)
        }
        return true
    }

    /** Must be called while holding [bindLock]. */
    private fun isSlotBlockedLocked(
        callerConvId: String,
        current: Mode.Headless,
        nowMs: Long,
    ): Boolean {
        val owner = current.callerConvId
        return isHeadlessSlotBlockedByOwner(
            ownerConvId = owner,
            callerConvId = callerConvId,
            ownerTaskStartedAtMs = currentTaskStartedAt,
            ownerLastActivityAtMs = HeadlessBrowserSessionPool.lastUsedAtMs(owner),
            ownerSessionExists = HeadlessBrowserSessionPool.hasSession(owner),
            ownerDispatchInFlight = headlessDispatches.isInFlight(owner),
            nowMs = nowMs,
            idleTimeoutMs = singleTaskTimeoutMs,
        )
    }

    /**
     * Non-mutating peek: would [bindHeadless] for [callerConvId] currently succeed?
     * Mirrors [bindHeadless]'s reject rule EXACTLY (a different live headless owner that is
     * still active, or a live foreground binding) so browser_open can avoid allocating a
     * ~30 MB WebView session it would only have to discard on rejection.
     *
     * This is advisory: [bindHeadless] stays authoritative and re-checks under [bindLock],
     * so a race between the peek and the bind can only cost the (now closed) allocation, not
     * a wrong binding. Reads the owner's presence/activity from the lock-free pool snapshot.
     */
    fun canBindHeadless(callerConvId: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(bindLock) {
            return when (val current = mode) {
                is Mode.Headless -> !isSlotBlockedLocked(callerConvId, current, now)
                is Mode.Foreground -> current.activityRef.get() == null
                Mode.Idle -> true
            }
        }
    }

    /**
     * Records browser activity for [callerConvId] when it currently owns the headless slot.
     * Direct-session tool helpers (list tabs / screenshot / console / network) call this in
     * addition to [BrowserControllerHandle.withController]'s dispatch tracking.
     */
    internal fun markHeadlessActivity(callerConvId: String) {
        synchronized(bindLock) {
            val current = mode
            if (current is Mode.Headless && current.callerConvId == callerConvId) {
                HeadlessBrowserSessionPool.markUsed(callerConvId)
            }
        }
    }

    /** Must be called under [bindLock] after verifying the caller still owns [webView]. */
    internal fun beginHeadlessDispatch(callerConvId: String, webView: WebView): Boolean {
        synchronized(bindLock) {
            val current = mode
            if (current !is Mode.Headless ||
                current.callerConvId != callerConvId ||
                current.webView !== webView
            ) {
                return false
            }
            headlessDispatches.begin(callerConvId)
            HeadlessBrowserSessionPool.markUsed(callerConvId)
            return true
        }
    }

    internal fun endHeadlessDispatch(callerConvId: String) {
        synchronized(bindLock) {
            headlessDispatches.end(callerConvId)
            val current = mode
            if (current is Mode.Headless && current.callerConvId == callerConvId) {
                HeadlessBrowserSessionPool.markUsed(callerConvId)
            }
        }
    }

    /**
     * Tear down the headless binding for [callerConvId]. Idempotent: if the current mode
     * isn't headless or doesn't match the conv id, this is a no-op (someone else already
     * tore it down or we're racing a foreground bind).
     */
    fun unbindHeadless(callerConvId: String) {
        synchronized(bindLock) {
            val m = mode
            if (m is Mode.Headless && m.callerConvId == callerConvId) {
                mode = Mode.Idle
                currentTaskStartedAt = null
                _taskActive.value = false
                headlessDispatches.clear(callerConvId)
                resetActionTrail()
                bindDeferred = CompletableDeferred()
            }
        }
        clearSessionState(callerConvId)
    }

    /**
     * Reset [mode] to [Mode.Idle] iff it is currently [Mode.Headless] for [callerConvId].
     * Called by [HeadlessBrowserSessionPool]'s idle sweep when it evicts (and destroys) a
     * session: without this the controller's [mode] keeps pointing at the now-destroyed
     * WebView, so the next tool call would dispatch onto a dead view (evaluateJavascript
     * throws) instead of cleanly returning `browser_session_lost`.
     *
     * Mirrors [unbindHeadless]'s teardown (task timer, action log, fresh bind deferred)
     * but ONLY when this conv still owns the slot — a different live owner or a
     * foreground binding is left untouched. Guarded by [bindLock] so it composes safely with
     * concurrent bind/unbind; the pool calls it while holding its OWN (separate) pool lock, and
     * this method never reaches back into the pool, so the two locks never nest in conflicting
     * order.
     */
    fun clearModeIfHeadless(callerConvId: String) {
        synchronized(bindLock) {
            val m = mode
            if (m is Mode.Headless && m.callerConvId == callerConvId) {
                mode = Mode.Idle
                currentTaskStartedAt = null
                _taskActive.value = false
                headlessDispatches.clear(callerConvId)
                resetActionTrail()
                bindDeferred = CompletableDeferred()
            }
        }
        clearSessionState(callerConvId)
    }

    // --- Status reads -----------------------------------------------------------------

    /** True iff a WebView is currently bound (foreground or headless) and not GC'd. */
    fun isBound(): Boolean = activeWebView() != null

    /** Cheap read for tools / UI status — null when no WebView is bound. */
    fun currentUrl(): String? = activeWebView()?.url

    /** Cheap read for tools / UI status — null when no WebView is bound. */
    fun currentTitle(): String? = activeWebView()?.title

    /**
     * Cancel the in-flight tool dispatch (if any) and clear the active task window. Wired
     * to the Activity's "Stop AI" kebab item; the cancelled coroutine surfaces as a normal
     * CancellationException inside the tool's withTimeoutOrNull and the LLM gets a clean
     * envelope instead of a stack trace.
     */
    fun stopCurrentTask() {
        val jobToCancel = synchronized(pendingTaskJobLock) {
            pendingTaskJob.also { pendingTaskJob = null }
        }
        jobToCancel?.cancel()
        currentTaskStartedAt = null
        _taskActive.value = false
        recordAction(BrowserAiActionKind.STOPPED)
    }

    /**
     * Start (or refresh) the active task window. browser_open / browser_new_tab call this on
     * every successful navigation, which also refreshes the owner's activity timestamp.
     * browser_done clears the window so another conversation can take over immediately.
     *
     * Tasks have no total duration cap while active: the configured [singleTaskTimeoutMs]
     * only bounds how long an idle owner keeps the slot / pooled session.
     *
     * **Task scoping.** Only a genuinely NEW task (no window currently in flight) clears the
     * action trail + step counter — a mid-task re-arm (e.g. the model calling browser_open
     * again to navigate elsewhere in the same task) must not wipe the trail the user is
     * watching.
     */
    fun startTaskWindow() {
        synchronized(bindLock) {
            if (currentTaskStartedAt == null) {
                resetActionTrail()
            }
            currentTaskStartedAt = System.currentTimeMillis()
            _taskActive.value = true
            (mode as? Mode.Headless)?.callerConvId?.let {
                HeadlessBrowserSessionPool.markUsed(it)
            }
        }
    }

    /** browser_done clears the task window (and stops the in-flight job log). The action trail is left intact — the DONE entry [recordAction] adds stays visible as the stripe's headline. */
    fun clearTaskWindow() {
        synchronized(bindLock) {
            clearTaskWindowLocked()
        }
    }

    private fun clearTaskWindowLocked() {
        currentTaskStartedAt = null
        _taskActive.value = false
        // Anchor the idle-reuse window at task completion; the browser session remains usable
        // for follow-up turns until the configured timeout and is then released by the pool sweeper.
        (mode as? Mode.Headless)?.callerConvId?.let { HeadlessBrowserSessionPool.markUsed(it) }
    }

    /**
     * Atomically records a DONE action and clears the task window only if [callerConvId] is
     * allowed to finish the active browser task: the exact headless owner, or a
     * foreground/idle controller (legacy / visual browser paths with no headless owner).
     * Returns false (and mutates nothing) for a non-owner or an unknown caller while a
     * headless owner is bound, preventing one conversation from ending another's task,
     * polluting its action trail, or freeing its exclusive headless slot.
     */
    fun finishTaskForConversation(callerConvId: String?, summary: String?): Boolean {
        synchronized(bindLock) {
            val current = mode
            if (current is Mode.Headless && (callerConvId == null || callerConvId != current.callerConvId)) {
                return false
            }
            recordAction(BrowserAiActionKind.DONE, summary)
            clearTaskWindowLocked()
            return true
        }
    }

    /**
     * Tasks have no artificial total duration cap; individual browser tool calls retain their
     * per-tool timeout to avoid hung WebView operations. Idle takeover is enforced separately
     * by the headless slot arbitration in [bindHeadless] / [canBindHeadless].
     */
    fun isWithinTaskWindow(): Boolean = true

    /**
     * Suspend until a bind happens or [timeoutMs] elapses. browser_open uses this after
     * firing the BrowserActivity launch intent — the Activity's onCreate publishes its
     * WebView, the deferred completes, and the tool can then call loadUrl. 5 s is the
     * spec-mandated cap; on a slow device the user's click on Settings → Open Browser
     * also takes about that long.
     */
    suspend fun awaitBind(timeoutMs: Long = 5_000L): Boolean {
        if (isBound()) return true
        return withTimeoutOrNull(timeoutMs) { bindDeferred.await(); true } ?: false
    }

    /**
     * Internal accessor used by [BrowserControllerHandle]. Returns the live WebView or null
     * (the WeakReference has been GC'd, no Activity, or no headless session).
     */
    internal fun activeWebView(): WebView? = when (val m = mode) {
        is Mode.Foreground -> m.activityRef.get()
        is Mode.Headless -> m.webView
        Mode.Idle -> null
    }

    /**
     * JVM-test seam: binds a headless owner without constructing a real WebView. Production
     * binds use [bindHeadless] and always carry a live WebView.
     */
    internal fun bindHeadlessForTest(callerConvId: String): Boolean =
        bindHeadlessInternal(callerConvId, null)

    /** JVM-test seam: installs a foreground binding without constructing a real WebView. */
    internal fun bindForegroundForTest() {
        synchronized(bindLock) {
            mode = Mode.Foreground(WeakReference<WebView>(null))
        }
    }

    /** JVM-test seam: clears mode, task window and action trail. */
    internal fun resetForTest() {
        synchronized(bindLock) {
            mode = Mode.Idle
            currentTaskStartedAt = null
            _taskActive.value = false
            headlessDispatches.clearAll()
            resetActionTrail()
            bindDeferred = CompletableDeferred()
        }
    }

    fun notOpenEnvelope(): JsonObject = buildJsonObject {
        put("error", "browser_not_open")
        put("recovery", "Call browser_open with a URL to launch the browser before invoking this tool.")
    }

    /**
     * Returned when a browser tool is invoked after its task/session is no longer active.
     * Tasks themselves have no fixed duration cap; the recovery points the model at starting
     * a fresh task rather than claiming a hard 5-minute limit.
     */
    fun taskTimeoutEnvelope(): JsonObject = buildJsonObject {
        put("error", "browser_task_timeout")
        put("recovery", "Call browser_done with a summary, then browser_open to start a new browser task.")
    }

    /**
     * Returned when a headless session was torn down mid-task (the calling FGS died) and a
     * subsequent tool call lands on an Idle controller. Distinct from `browser_not_open`
     * so the LLM can tell the user "your remote session ended" rather than retry forever.
     */
    fun sessionLostEnvelope(): JsonObject = buildJsonObject {
        put("error", "browser_session_lost")
        put("recovery", "The headless browser session ended (the calling foreground service was killed). Ask the user to retry.")
    }

    /**
     * Returned when a headless browser_open lands while a DIFFERENT conversation is still
     * actively using the (single, global) controller binding. The controller can drive one
     * WebView at a time; binding a second concurrently would clobber the first conversation's
     * session, so the second is rejected here instead. The slot frees when the owner calls
     * browser_done, releases its session, or stays idle longer than the configured timeout.
     */
    fun bindBusyEnvelope(): JsonObject = buildJsonObject {
        put("error", "browser_busy")
        put(
            "recovery",
            "Another conversation is actively using the browser. Wait for it to call browser_done " +
                "or become idle for the configured task timeout, then retry browser_open.",
        )
    }

    /**
     * Returned when a tool call names a conversation that has a live headless session but the
     * controller is currently bound to a different conversation (or a different active tab).
     * Refusing here prevents cross-conversation browsing / cookie reads.
     */
    fun sessionMismatchEnvelope(): JsonObject = buildJsonObject {
        put("error", "browser_session_mismatch")
        put(
            "recovery",
            "This conversation does not currently own the active browser session. " +
                "Call browser_open to re-bind the browser for this conversation.",
        )
    }
}

data class BrowserSessionUiState(
    val conversationId: String? = null,
    val tabs: List<BrowserTabInfo> = emptyList(),
    val activeTabId: String? = null,
    val currentUrl: String = "",
    val currentTitle: String = "",
    val loadProgress: Int = 100,
    val isDesktopUa: Boolean = false,
) {
    val hasLiveTabs: Boolean get() = tabs.isNotEmpty() && conversationId != null

    fun isVisibleForConversation(convId: String): Boolean =
        hasLiveTabs && conversationId == convId

    companion object {
        val EMPTY = BrowserSessionUiState()
    }
}

/**
 * Handle / dispatch helper for the browser tools. Mirrors
 * [me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle.withService] in
 * shape: tools wrap their entire execute body in [withController], get the WebView if
 * one is bound, and uniformly fall back to the [BrowserController.notOpenEnvelope] error
 * shape if not.
 *
 * Pass 2 also exposes [WithControllerScope] so the per-tool helpers in BrowserTools can
 * round-trip JS via `webView.evaluateJavascript` on the main thread without each tool
 * re-implementing the bridge.
 */
object BrowserControllerHandle {

    /**
     * Scope passed into [withController]'s block. Carries the controller (for
     * beginAction/completeAction / startTaskWindow) and the live WebView. Helpers that need the main
     * thread should use [me.rerere.rikkahub.browser.evaluateJavascriptAsync] which posts
     * onto the WebView's looper directly.
     */
    data class WithControllerScope(
        val controller: BrowserController,
        val webView: WebView,
    )

    /**
     * Runs [block] with a [WithControllerScope] if a WebView is bound; otherwise returns
     * the standard browser_not_open envelope. Headless tasks have no fixed total duration
     * cap (individual tool calls still enforce per-tool timeouts); each dispatch marks the
     * owning conversation active so another conversation cannot take over mid-call.
     *
     * The block runs on [Dispatchers.Main]. WebView APIs are main-thread-only and will
     * throw `WebViewMethodCalledOnWrongThreadViolation` from any other dispatcher, so
     * baking the bridge in here means every tool author gets safe direct access to
     * `webView.url`, `webView.title`, `webView.canGoBack()`, etc. without re-wrapping.
     * For network or heavy CPU work that must run off-main, suspend out of [block] via
     * `withContext(Dispatchers.IO)` explicitly. The async JS helpers
     * ([evaluateJavascriptAsync], [awaitReadyState]) post via the WebView's looper and
     * suspend on a `CompletableDeferred`, so they stay non-blocking even from main.
     */
    suspend fun withController(
        callerConvId: String? = null,
        block: suspend WithControllerScope.() -> JsonObject,
    ): JsonObject {
        if (callerConvId != null) {
            // Strict multi-session isolation: a tool may only drive the exact headless
            // session belonging to its caller conversation, and only while the controller
            // slot is actually bound to that conversation + active tab WebView.
            val session = HeadlessBrowserSessionPool.getIfPresent(callerConvId)
                ?: return BrowserController.notOpenEnvelope()
            val sessionWebView = session.activeWebView()
                ?: return BrowserController.notOpenEnvelope()
            if (!BrowserController.beginHeadlessDispatch(callerConvId, sessionWebView)) {
                return BrowserController.sessionMismatchEnvelope()
            }
            try {
                if (!BrowserController.isWithinTaskWindow()) {
                    return BrowserController.taskTimeoutEnvelope()
                }
                return withContext(Dispatchers.Main) {
                    WithControllerScope(BrowserController, sessionWebView).block()
                }
            } finally {
                BrowserController.endHeadlessDispatch(callerConvId)
            }
        }
        // Legacy / foreground path (tests and tools invoked without a conversation
        // context): operate the global active WebView.
        val wv = BrowserController.activeWebView() ?: return BrowserController.notOpenEnvelope()
        if (!BrowserController.isWithinTaskWindow()) {
            return BrowserController.taskTimeoutEnvelope()
        }
        return withContext(Dispatchers.Main) {
            WithControllerScope(BrowserController, wv).block()
        }
    }
}

/**
 * Pure decision rule for the single headless controller slot. Returns true when a bind from
 * [callerConvId] must be rejected because a different conversation still actively owns it.
 *
 * The owner is considered active while:
 *  - its pooled session still exists, and
 *  - a tool dispatch is in flight, OR its task window has not been cleared
 *    (`browser_done` / stop) and its last activity is within [idleTimeoutMs].
 *
 * A task has no total duration cap: an owner that started long ago but is still active keeps
 * the slot. An idle owner, released/evicted session, or finished task frees it for takeover.
 */
internal fun isHeadlessSlotBlockedByOwner(
    ownerConvId: String,
    callerConvId: String,
    ownerTaskStartedAtMs: Long?,
    ownerLastActivityAtMs: Long?,
    ownerSessionExists: Boolean,
    ownerDispatchInFlight: Boolean,
    nowMs: Long,
    idleTimeoutMs: Long,
): Boolean {
    if (ownerConvId == callerConvId) return false
    if (!ownerSessionExists) return false
    if (ownerDispatchInFlight) return true
    if (ownerTaskStartedAtMs == null) return false
    val lastActivity = ownerLastActivityAtMs ?: ownerTaskStartedAtMs
    return (nowMs - lastActivity) <= idleTimeoutMs
}

/** Thread-safe in-flight dispatch counter keyed by owning conversation id. */
internal class HeadlessDispatchTracker {
    private val lock = Any()
    private val counts = mutableMapOf<String, Int>()

    fun begin(convId: String) {
        synchronized(lock) {
            counts[convId] = (counts[convId] ?: 0) + 1
        }
    }

    fun end(convId: String) {
        synchronized(lock) {
            val current = counts[convId] ?: return
            if (current <= 1) counts.remove(convId) else counts[convId] = current - 1
        }
    }

    fun isInFlight(convId: String): Boolean = synchronized(lock) {
        (counts[convId] ?: 0) > 0
    }

    fun clear(convId: String) {
        synchronized(lock) {
            counts.remove(convId)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            counts.clear()
        }
    }
}

/**
 * Run [code] on the WebView's required main thread and return the JSON-encoded result
 * string the page produced (or "null" on any error / timeout). `evaluateJavascript`
 * itself is documented as main-thread only and routes its result callback onto the UI
 * thread; the [withContext] gets us there and the [CompletableDeferred] bridges the
 * callback back into a coroutine.
 *
 * **Why no `webView.post { ... }` wrapper.** The earlier version posted into the
 * WebView's run-queue. For an unattached WebView (the headless `HeadlessBrowserSession`
 * parent LinearLayout never reaches a Window), `View.post` queues the runnable until
 * attach — which never happens, so `evaluateJavascript` was never called and the
 * deferred timed out at 8 s on every call. Calling `evaluateJavascript` directly from
 * the main-thread context fixes both attached and unattached cases.
 *
 * The result is the raw string evaluateJavascript returns: a valid JSON value (number,
 * "string", true, null, [...], {...}). Callers parse it themselves, since JSON shape
 * varies per tool.
 */
suspend fun WebView.evaluateJavascriptAsync(code: String, timeoutMs: Long = 8_000L): String? {
    val deferred = CompletableDeferred<String?>()
    withContext(Dispatchers.Main) {
        try {
            evaluateJavascript(code) { result -> deferred.complete(result) }
        } catch (e: Exception) {
            // evaluateJavascript can throw if the WebView has been destroyed underneath
            // us (Activity finished, headless session stopped). Log so the cause is
            // visible — the caller still gets a clean null and falls back. Narrowed from
            // Throwable so JVM Errors (OOM etc.) still propagate.
            android.util.Log.w("BrowserController", "evaluateJavascriptAsync: evaluateJavascript threw", e)
            deferred.complete(null)
        }
    }
    return withTimeoutOrNull(timeoutMs) { deferred.await() }
}

/**
 * Wait for `document.readyState === "complete"` for up to [timeoutMs] ms. Used after
 * state-changing tools (click, type, submit) so the next read tool sees the post-action
 * page rather than a half-rendered intermediate state. Polls every 200 ms, exits early
 * on first complete reading.
 */
suspend fun WebView.awaitReadyState(timeoutMs: Long = 8_000L): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        val raw = evaluateJavascriptAsync("(function(){return document.readyState;})()", 1_500L)
        // evaluateJavascript wraps string returns in JSON quotes — `"complete"` comes
        // back as the 10-char literal `"\"complete\""`. Match the exact form so a page
        // that overrides document.readyState to a string merely containing "complete"
        // (e.g. "incomplete", or some adversarial value) doesn't trip the early-exit.
        if (raw != null && raw.trim() == "\"complete\"") return true
        kotlinx.coroutines.delay(200)
    }
    return false
}
