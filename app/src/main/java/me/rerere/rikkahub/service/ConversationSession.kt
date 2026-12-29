package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

private const val TAG = "ConversationSession"
private const val IDLE_TIMEOUT_MS = 5_000L

class ConversationSession(
    val id: Uuid,
    initial: Conversation,
    private val scope: CoroutineScope,
    private val onIdle: (Uuid) -> Unit,
    private val onGenerationFinished: (Uuid, Throwable?) -> Unit = { _, _ -> },
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
) {
    // 会话状态
    val state = MutableStateFlow(initial)
    val messageQueue = MessageQueue()
    private val removedAttachments = mutableMapOf<String, Long>()

    internal fun trackRemovedFiles(before: Conversation, after: Conversation) {
        val removed = removedAttachmentUrls(before, after)
        if (removed.isEmpty()) return
        synchronized(removedAttachments) {
            removed.forEach { url ->
                removedAttachments[url] = maxOf(removedAttachments[url] ?: Long.MIN_VALUE, after.revision)
            }
        }
    }

    internal fun takeCommittedRemovals(revision: Long): Set<String> = synchronized(removedAttachments) {
        val ready = removedAttachments.filterValues { it <= revision }.keys
        removedAttachments.keys.removeAll(ready)
        ready
    }

    // 从队列取出到写入会话历史之间，附件仍需作为有效引用保留。
    @Volatile
    var submittingMessage: QueuedMessage? = null
        internal set

    /** Per-turn channel context & system addendum (scoped to the active turn, never leaked across turns). */
    @Volatile
    var activeTurnOrigin: ChatService.TurnOrigin = ChatService.TurnOrigin.APP
        internal set

    @Volatile
    var activeTurnTelegramChatId: Long? = null
        internal set

    @Volatile
    var activeTurnReplyToMessageId: Long? = null
        internal set

    @Volatile
    var activeTurnAddendum: String? = null
        internal set

    /**
     * Ownership token for the task turn that started the current main generation. Stamped
     * synchronously when a task turn launches via `startMessageTurn`, preserved across
     * approval-resume jobs, and replaced by the next task turn. An owner-scoped stop only
     * cancels when this token still matches, so a late cancellation of an old task turn can
     * never kill an immediately resumed turn.
     */
    @Volatile
    var activeTurnOwnerToken: String? = null
        internal set

    /** Outcomes of approval resumes belonging to the active turn; null when no caller tracks it. */
    @Volatile
    internal var activeTurnResumes: TurnResumes? = null

    @Volatile
    var pendingDelivery: ChatService.GenerationCompletionEvent? = null
        internal set

    /**
     * Explicit hydration marker: `false` until this session has been loaded from Room or
     * explicitly created via `initializeConversation`/`saveConversation`. Prevents cold-session
     * writes from assuming an empty persisted conversation uses the wrong global assistant.
     */
    @Volatile
    var hydrated: Boolean = false

    /**
     * Serializes active `sendMessage` turn execution per conversation so even 3+ rapid sends
     * (where an intermediate LAZY job is cancelled before starting and completes immediately)
     * can never overlap with an earlier still-unwinding generation turn.
     */
    val sendExecutionMutex: Mutex = Mutex()

    // 原子引用计数
    private val refCount = AtomicInteger(0)

    // 处理状态（如 OCR 识别中）
    val processingStatus = MutableStateFlow<String?>(null)

    /**
     * Non-core tools this conversation has already discovered (via search_tools hits)
     * or executed. Backed by a synchronized LinkedHashSet so declaration order stays
     * strictly append-only across turns (preserving provider prompt cache prefixes).
     */
    val discoveredToolNames: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    /**
     * Steer queue: user messages sent while a generation is in flight. The sender
     * (ChatService.steerMessage) appends the message to the transcript FIRST and then
     * enqueues it here, so every queued entry is already persisted/visible — this queue
     * is only a delivery hint, not the source of truth. GenerationHandler drains it at
     * the next model-call boundary and injects the message into the running turn;
     * whoever drains leftovers after a turn ends (atomic drainAll = claim) owns the
     * follow-up generation. Entries stranded by a cancelled turn are cleared at the
     * start of the next generation — the transcript already contains them.
     */
    private val pendingSteerMessages = ConcurrentLinkedQueue<UIMessage>()

    fun enqueueSteer(message: UIMessage) {
        pendingSteerMessages.add(message)
    }

    fun hasPendingSteer(): Boolean = pendingSteerMessages.isNotEmpty()

    /** Atomic drain: returns all queued messages in FIFO order and empties the queue. */
    fun drainSteer(): List<UIMessage> {
        val drained = mutableListOf<UIMessage>()
        while (true) {
            drained += pendingSteerMessages.poll() ?: break
        }
        return drained
    }

    fun clearSteerQueue() {
        pendingSteerMessages.clear()
    }

    // 生成任务（内聚在 session 中）
    private val _generationJob = MutableStateFlow<Job?>(null)
    private val activeJobs = mutableSetOf<Job>()
    val generationJob: StateFlow<Job?> = _generationJob.asStateFlow()
    // The UI can stop immediately while the tracked job still owns its final database write.
    private val _visibleJob = MutableStateFlow<Job?>(null)
    val visibleJob = _visibleJob.asStateFlow()
    @Volatile
    var generationNumber = 0L
        private set

    /** Stop may cancel the collector while a background snapshot still owns the write lock. */
    internal suspend fun finishStreamWrite(
        mutex: Mutex,
        expectedGeneration: Long,
        currentSession: () -> ConversationSession?,
        write: suspend () -> Conversation,
    ): Conversation? = withContext(NonCancellable) {
        mutex.withLock {
            if (currentSession() !== this@ConversationSession || generationNumber != expectedGeneration) {
                return@withLock null
            }
            write()
        }
    }

    val isGenerating: Boolean get() = _generationJob.value?.isActive == true
    val isInUse: Boolean
        get() = synchronized(this) {
            refCount.get() > 0 || _generationJob.value != null ||
                activeJobs.isNotEmpty() || submittingMessage != null ||
                sendExecutionMutex.isLocked || messageQueue.state.value.messages.isNotEmpty() ||
                hasPendingToolApproval()
        }

    /** A Pending tool call keeps its turn alive across the approval wait/resume boundary. */
    private fun hasPendingToolApproval(): Boolean =
        state.value.currentMessages.any { message ->
            message.parts.any { it is UIMessagePart.Tool && it.isPending }
        }

    // 空闲检查任务
    private var idleCheckJob: Job? = null

    fun acquire(): Int = refCount.incrementAndGet().also {
        cancelIdleCheck()
        runCatching { Log.d(TAG, "acquire $id (refs=$it)") }
    }

    fun release(): Int = refCount.decrementAndGet().also {
        runCatching { Log.d(TAG, "release $id (refs=$it)") }
        if (it <= 0) scheduleIdleCheck()
    }

    // 作用域 API - 短请求（REST）
    inline fun <T> withRef(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    // 作用域 API - 长连接（SSE、挂起函数）
    suspend inline fun <T> withRefSuspend(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    @Synchronized
    fun setJob(job: Job?, cancelPrevious: Boolean = true) {
        val previous = _generationJob.value
        generationNumber++
        _generationJob.value = job
        _visibleJob.value = job
        if (cancelPrevious) previous?.cancel()
        if (job != null) activeJobs.add(job)
        job?.invokeOnCompletion { cause ->
            synchronized(this) {
                activeJobs.remove(job)
                _visibleJob.compareAndSet(job, null)
                // Also propagate cancellation when a queued coroutine never entered its body.
                if (!cancelPrevious && cause is CancellationException) previous?.cancel()
                // A replaced job must not clear or advance its successor.
                if (_generationJob.compareAndSet(job, null)) {
                    onGenerationFinished(id, cause)
                    if (refCount.get() <= 0) scheduleIdleCheck()
                }
            }
        }
        job?.start()
    }

    fun getJob(): Job? = _generationJob.value

    /** Snapshot of all tracked generation/approval-resume jobs for this conversation. */
    fun activeGenerationJobs(): List<Job> = synchronized(this) { activeJobs.toList() }

    @Synchronized
    fun cancelJobs(): List<Job> = activeJobs.toList().also { jobs ->
        _visibleJob.value = null
        processingStatus.value = null
        // Cancel waiters first so a predecessor finishing cannot start the next approval.
        jobs.asReversed().forEach { it.cancel() }
    }

    private fun scheduleIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = scope.launch {
            delay(idleTimeoutMs)
            if (!isInUse) {
                onIdle(id)
            }
        }
    }

    private fun cancelIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = null
    }

    @Synchronized
    fun cleanup() {
        _visibleJob.value = null
        _generationJob.value = null
        cancelJobs()
        idleCheckJob?.cancel()
        idleCheckJob = null
    }
}

/** Serialize approval saves without cancelling earlier decisions; stopping cancels the whole chain. */
internal suspend fun afterPreviousGeneration(previous: Job?, block: suspend () -> Unit) {
    try {
        previous?.join()
        block()
    } catch (e: CancellationException) {
        previous?.cancel()
        withContext(NonCancellable) { previous?.join() }
        throw e
    }
}
