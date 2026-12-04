package me.rerere.rikkahub.service

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import me.rerere.rikkahub.CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.utils.cancelNotification
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationHandler
import me.rerere.rikkahub.data.ai.approval.ToolReviewAction
import me.rerere.rikkahub.data.ai.reviewForPermissionMode
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.buildMcpToolName
import me.rerere.rikkahub.data.ai.tools.CODE_MODE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.DEFAULT_INITIAL_EXPOSED_TOOLS
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.ToolRegistry
import me.rerere.rikkahub.data.ai.tools.createCodeModeTool
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.ai.tools.isCodeModeTool
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.applyPlaceholders
import me.rerere.workspace.WorkspaceShellStatus
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

/** A one-shot marker for the synchronous in-app composer callback, never for stored messages. */
internal object ChatComposerSubmission {
    private val active = ThreadLocal<Boolean>()

    fun dispatch(send: () -> Unit) {
        active.set(true)
        try {
            send()
        } finally {
            active.remove()
        }
    }

    fun takeUserIntent(content: List<UIMessagePart>): String {
        if (active.get() != true) return ""
        active.remove()
        return content.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    }
}

internal val DIRECT_LOCAL_TOOL_OPTIONS = setOf(
    LocalToolOption.AskUser,
    LocalToolOption.Termux,
)

/**
 * Tools that are always injected regardless of assistant tool config, so sub-agents
 * (which inherit the parent's tool set) don't use bash workarounds for basic needs.
 */
internal val ESSENTIAL_TOOL_NAMES = setOf("get_time_info")

/** Max length of an MCP tool description injected into prompts/search results. */
private const val MAX_MCP_TOOL_DESC_CHARS = 500

/**
 * Outcome of a single [ChatService.sendMessage] turn, delivered via the returned
 * [CompletableDeferred] handle. Headless consumers (CronJobWorker) await this to observe
 * the REAL success/failure — including provider/network/model exceptions that sendMessage
 * catches internally and surfaces through [ChatService.addError] for the UI.
 */
data class SendMessageResult(
    val success: Boolean,
    val errorMessage: String? = null,
)

internal data class SendMessageTurn(val result: CompletableDeferred<SendMessageResult>, val job: Job?)

/**
 * Production mapping from an internal send/generation exception to a failed
 * [SendMessageResult]. The error message includes the exception type so cron history and
 * failure notifications are diagnosable. Used by [ChatService.sendMessage]'s catch block;
 * exposed for JVM tests so the contract is pinned against the real helper.
 */
internal fun sendFailureResult(t: Throwable): SendMessageResult = SendMessageResult(
    success = false,
    errorMessage = "${t::class.simpleName}: ${t.message.orEmpty()}",
)

/**
 * Identity-safe completion guard for a [SendMessageResult] handle: if the handle has not
 * been completed by the generation body (e.g. the app scope was cancelled right after
 * [ChatService.sendMessage] launched, so the body never ran), complete it with a failure
 * derived from [cause] so awaiters (cron) never hang. No-op when the body already
 * completed the handle.
 */
internal fun ensureSendMessageResultCompleted(
    handle: CompletableDeferred<SendMessageResult>,
    cause: Throwable?,
) {
    if (handle.isCompleted) return
    val detail = when {
        cause == null -> "generation ended without a result"
        else -> "generation cancelled: ${cause::class.simpleName}: ${cause.message}"
    }
    handle.complete(SendMessageResult(success = false, errorMessage = detail))
}

internal fun selectDirectLocalToolNames(
    enabledOptions: Set<LocalToolOption>,
    directOptionToolNames: Set<String>,
    availableToolNames: Set<String>,
    initialExposedToolNames: Set<String> = DEFAULT_INITIAL_EXPOSED_TOOLS,
): Set<String> = availableToolNames.filterTo(linkedSetOf()) {
    !isCodeModeTool(it) && it != "eval_javascript"
}

internal fun backgroundTextGenerationParams(
    model: Model,
    reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
)

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

enum class ChatErrorSolution {
    CheckTitleModelSettings,
}

/**
 * The tools the assistant may actually use for one generation, keyed by name: every
 * enabled local tool (with essentials injected), workspace tools, and currently available MCP tools.
 *
 * This map is the single source of truth for the dynamic tools provider. It derives only
 * from the assistant's configuration and MCP availability — never from message history —
 * so every usable tool stays declared and resolvable across user turns and regardless of
 * whether search_tools was ever called. search_tools is a discovery aid only; it never
 * gates declaration or execution.
 */
internal fun buildDiscoverableToolMap(
    localTools: List<Tool>,
    mcpTools: List<Tool>,
    workspaceTools: List<Tool> = emptyList(),
): Map<String, Tool> = (localTools + workspaceTools + mcpTools).associateBy { it.name }

private val inputTransformers by lazy {
    listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
    )
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val generationHandler: GenerationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val localTools: LocalTools,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val toolApprovalPreferences: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences,
    private val autoApprovalPolicy: me.rerere.rikkahub.data.ai.approval.AutoApprovalPolicy,
    private val workspaceRepository: WorkspaceRepository,
    private val folderRepository: FolderRepository,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val _sessionsVersion = MutableStateFlow(0L)
    private val prefixCache = me.rerere.rikkahub.data.ai.ConversationPrefixCache()

    /**
     * Per-conversation mutex serialising state-mutating operations: handleToolApproval,
     * stopGeneration, the chunk-handling save path, and explicit DB writes. Without this
     * the audit reports identified multiple write races where a fresh approval mutation
     * gets clobbered by a concurrent write from a stale snapshot. Generation chunks
     * themselves are NOT held under this mutex — only the persist boundaries.
     */
    private val sessionMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private fun mutexFor(conversationId: Uuid): Mutex =
        sessionMutexes.getOrPut(conversationId) { Mutex() }

    /**
     * Per-conversation notification id / PendingIntent request-code allocator.
     *
     * conversationId.hashCode() (the previous scheme) can collide across different
     * conversationIds, which would let one conversation's live-update notification refresh
     * clobber another's, or let a stale PendingIntent's FLAG_UPDATE_CURRENT silently repoint
     * at the wrong conversation. This registry hands out a distinct, stable sequence number
     * per conversationId instead: stable so repeated calls keep landing on the same
     * notification/PendingIntent (update-in-place, no stacking), collision-free since two
     * different conversationIds can never share a slot.
     */
    private val conversationNotificationSequence = ConcurrentHashMap<Uuid, Int>()
    private val nextConversationNotificationSequence = AtomicInteger(0)

    private fun notificationSequenceFor(conversationId: Uuid): Int =
        conversationNotificationSequence.computeIfAbsent(conversationId) {
            nextConversationNotificationSequence.incrementAndGet()
        }

    /**
     * Hydrate the in-memory session for [conversationId] from disk if it's currently
     * blank. Used by entry points (callback handlers, approval handlers) that may be hit
     * after a process restart with an empty session map — without this they read an
     * empty Conversation, mutate it, and `saveConversation` then OVERWRITES the persisted
     * state with empty content (silent data loss). Idempotent and cheap when the session
     * is already populated.
     */
    suspend fun ensureHydrated(conversationId: Uuid) {
        val session = getOrCreateSession(conversationId)
        if (session.state.value.messageNodes.isEmpty()) {
            val fromDb = conversationRepo.getConversationById(conversationId) ?: return
            if (fromDb.messageNodes.isNotEmpty()) {
                session.state.value = fromDb
            }
        }
    }

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        _errors.update { it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution) }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> _isForeground.value = true
            Lifecycle.Event.ON_STOP -> _isForeground.value = false
            else -> {}
        }
    }

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
    }

    fun cleanup() = runCatching {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
        sessionMutexes.clear()
    }.onFailure {
        // Don't let a teardown hiccup escape, but don't swallow it silently either —
        // a failure here can leave the lifecycle observer registered (slow leak).
        Log.w(TAG, "cleanup failed", it)
    }

    // ---- Session 管理 ----

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        return sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            ConversationSession(
                id = id,
                initial = Conversation.ofId(
                    id = id,
                    assistantId = settings.getCurrentAssistant().id
                ),
                scope = appScope,
                onIdle = { removeSession(it) }
            ).also {
                _sessionsVersion.value++
                Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            }
        }
    }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        if (session.isInUse) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            session.cleanup()
            // Evict the per-conversation mutex so it doesn't accumulate forever.
            // dropSession() already removes it; removeSession() (idle eviction path)
            // was previously missing this cleanup, causing a slow leak on heavy-use
            // sessions where many conversations cycle in and out of memory.
            sessionMutexes.remove(conversationId)
            _sessionsVersion.value++
            Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
        }
    }

    /**
     * Force-drop the in-memory session for [conversationId] regardless of refcount /
     * generation status. Used by /new in TelegramBotService to make sure a straggler
     * coroutine writing back to the session can't resurrect the conversation after the
     * user reset it. Safe to call when no session exists — no-op.
     */
    fun dropSession(conversationId: Uuid) {
        val session = sessions.remove(conversationId) ?: return
        session.cleanup()
        sessionMutexes.remove(conversationId)
        _sessionsVersion.value++
        Log.i(TAG, "dropSession: $conversationId (remaining: ${sessions.size})")
    }

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        getOrCreateSession(conversationId).acquire()
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch {
        addConversationReference(conversationId)
        try {
            block()
        } finally {
            removeConversationReference(conversationId)
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).state
    }

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> {
        val session = sessions[conversationId] ?: return flowOf(null)
        return session.generationJob
    }

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        val session = sessions[conversationId] ?: return MutableStateFlow(null)
        return session.processingStatus
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> {
        return _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(currentSessions.map { s ->
                    s.generationJob.map { job -> s.id to job }
                }) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }
    }

    // ---- 初始化对话 ----

    /**
     * @param updateGlobalAssistant when true (interactive entry points), opening an existing
     *  conversation also switches the app's current assistant to that conversation's
     *  assistant. Headless callers (cron / sub-agent) pass false so a background run can't
     *  change the user's globally selected assistant.
     */
    suspend fun initializeConversation(
        conversationId: Uuid,
        updateGlobalAssistant: Boolean = true,
    ) {
        val session = getOrCreateSession(conversationId) // 确保 session 存在
        val assistantToSelect: Uuid? = mutexFor(conversationId).withLock {
            if (session.hydrated) {
                // Already hydrated by a concurrent send/init under this session mutex — never
                // overwrite live in-memory state with an older DB read.
                return@withLock if (updateGlobalAssistant) session.state.value.assistantId else null
            }
            val conversation = conversationRepo.getConversationById(conversationId)
            if (conversation != null) {
                session.state.value = conversation
                session.hydrated = true
                if (updateGlobalAssistant) conversation.assistantId else null
            } else {
                // 新建对话, 并添加预设消息
                val currentSettings = settingsStore.awaitLoadedSettings()
                val assistant = currentSettings.getCurrentAssistant()
                val newConversation = Conversation.ofId(
                    id = conversationId,
                    assistantId = assistant.id,
                    newConversation = true
                ).updateCurrentMessages(assistant.presetMessages)
                session.state.value = newConversation
                session.hydrated = true
                null
            }
        }
        if (assistantToSelect != null) {
            settingsStore.updateAssistant(assistantToSelect)
        }
    }

    // ---- 发送消息 ----

    /**
     * Send a message and kick off the generation. Returns a [CompletableDeferred] handle
     * that completes with the real [SendMessageResult] when the generation terminates —
     * including failures that ChatService catches internally (provider/network/model
     * exceptions are surfaced via [addError] for the UI AND reflected in the handle). This
     * lets headless consumers such as [CronJobWorker] observe the true outcome instead of
     * inferring success from the generation flow going null.
     *
     * Existing UI callers may ignore the returned handle: the error banner behavior is
     * unchanged, and a failure never crashes the app scope.
     */
    fun sendMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
    ): CompletableDeferred<SendMessageResult> = startMessageTurn(
        conversationId, content, answer, trustedUserIntent = ChatComposerSubmission.takeUserIntent(content),
    ).result

    /** Lets a scheduled worker stop and join only the generation it started. */
    internal fun startMessageTurn(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        trustedUserIntent: String = "",
    ): SendMessageTurn {
        val result = CompletableDeferred<SendMessageResult>()
        if (content.isEmptyInputMessage()) {
            // Nothing was launched — surface the empty input as a failure so awaiters
            // (cron) don't treat a no-op as a silent success.
            result.complete(SendMessageResult(success = false, errorMessage = "empty input message"))
            return SendMessageTurn(result, job = null)
        }

        val session = getOrCreateSession(conversationId)
        var previousJob: Job? = null

        val job = appScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                // Join the displaced predecessor AND acquire the per-session sendExecutionMutex
                // so even 3+ rapid sends (where an unstarted middle job cancels instantly) can
                // never overlap with an earlier turn still unwinding its cancellation.
                runCatching { previousJob?.join() }
                session.sendExecutionMutex.withLock {
                    finishInterruptedPendingTools(conversationId)

                    val currentConversation = mutexFor(conversationId).withLock {
                        if (!session.hydrated) {
                            val stored = conversationRepo.getConversationById(conversationId)
                            if (stored != null) {
                                // Hydrate even an empty persisted row so assistantId/title/metadata match DB.
                                session.state.value = stored
                            }
                            session.hydrated = true
                        }
                        session.state.value
                    }
                    // Resolve the assistant from the conversation's own assistantId, not the
                    // global current-assistant pointer — otherwise switching assistants mid-
                    // generation makes one conversation preprocess input with another's config.
                    val settings = settingsStore.awaitLoadedSettings()
                    val assistant = settings.getAssistantById(currentConversation.assistantId)
                        ?: settings.getCurrentAssistant()
                    val processedContent = preprocessUserInputParts(content, assistant)

                    // 添加消息到列表
                    val withUser = mutexFor(conversationId).withLock {
                        val base = session.state.value
                        val updated = base.copy(
                            messageNodes = base.messageNodes + UIMessage(
                                role = MessageRole.USER,
                                parts = processedContent,
                            ).toMessageNode(),
                        )
                        saveConversation(conversationId, updated)
                        updated
                    }

                    // Phase 16 — fast-path router. If the assistant has it enabled and the user's
                    // message matches a deterministic intent, run the matching tool and inject the
                    // result as a synthetic assistant message — skipping the LLM entirely.
                    // Conservative: any match failure (tool throws, no result) falls back to the
                    // normal LLM path. Headless conversations and non-text messages are skipped.
                    val routedHandled = if (answer)
                        tryFastPathRoute(conversationId, processedContent, withUser, assistant, trustedUserIntent)
                    else false

                    // 开始补全 — only if router didn't handle the turn
                    val generationError = if (answer && !routedHandled) {
                        handleMessageComplete(conversationId, trustedUserIntent = trustedUserIntent)
                    } else null

                    _generationDoneFlow.emit(conversationId)
                    if (generationError != null) {
                        result.complete(sendFailureResult(generationError))
                    } else {
                        result.complete(SendMessageResult(success = true))
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                if (e is CancellationException) {
                    // A newer sendMessage (or app teardown) cancelled this generation. The
                    // UI already treats cancellation as a non-error (addError ignores it);
                    // surface it on the handle so cron awaiters observe a failure instead
                    // of hanging on a handle that would otherwise never complete.
                    result.complete(SendMessageResult(success = false, errorMessage = "cancelled: ${e.message}"))
                } else {
                    addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
                    result.complete(sendFailureResult(e))
                }
            }
        }
        // Identity-safe fallback: if the coroutine is cancelled before its body ever runs
        // (e.g. appScope is torn down right after launch), neither the try nor the catch
        // executes and the handle would never complete. This guard completes it exactly
        // once, with the failure cause (or an Error that escaped the `catch (e: Exception)`).
        job.invokeOnCompletion { cause -> ensureSendMessageResultCompleted(result, cause) }
        // Atomic swap: each concurrent sendMessage gets its exact predecessor Job and cancels it
        // BEFORE starting, eliminating duplicate parallel launches.
        previousJob = session.replaceJob(job)
        job.start()
        return SendMessageTurn(result, job)
    }

    // ---- Steer（生成中注入用户消息） ----

    /**
     * Steer path for "send while generating": instead of interrupting the running turn,
     * append the user message to the transcript and enqueue it on the session's steer
     * queue. GenerationHandler drains that queue at the next model-call boundary, so the
     * model sees the message and adjusts — in-flight tool calls are never interrupted.
     *
     * Race: if the turn ends before the next boundary (or between our checks), the
     * leftover is turned into a normal follow-up generation instead — never dropped.
     * Delivery is claimed by whichever side drains the queue first (drainSteer is
     * atomic), and any enqueue made after the last drain is caught by the job's
     * completion hook, which drains again when the generation job finishes.
     *
     * Falls back to a plain [sendMessage] when no generation is running.
     */
    fun steerMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
    ): CompletableDeferred<SendMessageResult> {
        val session = getOrCreateSession(conversationId)
        val job = session.getJob()
        if (job == null || !job.isActive || content.isEmptyInputMessage()) {
            // Not generating (or nothing to send): identical semantics to sendMessage.
            return sendMessage(conversationId, content)
        }

        val result = CompletableDeferred<SendMessageResult>()

        // Completion hook registered BEFORE the message is enqueued: guarantees that a
        // steer which misses every in-loop drain (e.g. enqueued during the very last
        // model call) is still picked up when the job finishes, because
        // invokeOnCompletion also fires immediately for an already-completed job.
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException || sessions[conversationId]?.isGenerating == true) {
                // Cancelled turn: no follow-up — the message stays in the transcript and
                // will be part of the next turn's context. New generation already
                // running: it owns any leftovers via its own boundary drains.
                return@invokeOnCompletion
            }
            launchSteerContinuation(conversationId)
        }

        appScope.launch {
            runCatching {
                val settings = settingsStore.awaitLoadedSettings()
                val conversation = getConversationFlow(conversationId).value
                val assistant = settings.getAssistantById(conversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val processedContent = preprocessUserInputParts(content, assistant)
                val message = UIMessage(role = MessageRole.USER, parts = processedContent)

                // Transcript first: the user sees their bubble immediately, and the
                // queue entry is only a delivery hint for the in-flight generation.
                updateConversationState(conversationId) { current ->
                    current.copy(
                        messageNodes = current.messageNodes + message.toMessageNode()
                    )
                }
                sessions[conversationId]?.enqueueSteer(message)
                // Persist right away: generation chunks only write to disk at specific
                // points, and a process kill shouldn't eat a message the user saw sent.
                saveConversation(conversationId, getConversationFlow(conversationId).value)
                // The steer is delivered (transcript + queue) — the handle completes now;
                // the follow-up-generation outcome is observed through the normal turn
                // machinery (errors surface via addError like any other generation).
                result.complete(SendMessageResult(success = true))

                // Post-enqueue race check: if the generation already ended, claim the
                // leftover and run it as a follow-up ourselves. (If the job is still
                // alive, either a future boundary drain picks it up or — if the job is
                // in its final step — the completion hook above does.)
                if (sessions[conversationId]?.isGenerating != true) {
                    launchSteerContinuation(conversationId)
                }
            }.onFailure {
                if (it is CancellationException) {
                    result.complete(SendMessageResult(false, "cancelled: ${it.message}"))
                } else {
                    addError(it, conversationId, title = context.getString(R.string.error_title_send_message))
                    result.complete(sendFailureResult(it))
                }
            }
        }
        return result
    }

    /**
     * Turn leftover steered messages (transcript already contains them) into a normal
     * follow-up generation on a TRACKED session job, so stopGeneration and the loading
     * indicator behave exactly like a regular send. Drain-first is the claim: only the
     * side that observes leftovers runs the continuation, so concurrent claimers
     * (completion hook vs post-enqueue check vs a second enqueue) can't double-run.
     * Entries claimed while ANOTHER generation is active are requeued — that generation
     * will consume them at its own boundary drains.
     */
    private fun launchSteerContinuation(conversationId: Uuid) {
        val pending = sessions[conversationId]?.drainSteer().orEmpty()
        if (pending.isEmpty()) return
        if (sessions[conversationId]?.isGenerating == true) {
            pending.forEach { sessions[conversationId]?.enqueueSteer(it) }
            return
        }
        val job = appScope.launch {
            try {
                handleMessageComplete(conversationId)
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    addError(e, conversationId, title = context.getString(R.string.error_title_generation))
                }
            }
        }
        sessions[conversationId]?.setJob(job)
    }

    /**
     * Phase 16 — fast-path router entry. Returns `true` if the router successfully handled
     * the turn (synthesised an assistant message and stored it) so the caller knows to skip
     * the normal LLM dispatch. Returns `false` to fall through.
     */
    private suspend fun tryFastPathRoute(
        conversationId: Uuid,
        userParts: List<UIMessagePart>,
        afterUserSave: me.rerere.rikkahub.data.model.Conversation,
        assistant: Assistant,
        trustedUserIntent: String,
    ): Boolean {
        // Headless paths (cron / sub-agent / external-automation / workflow) must always go
        // through the LLM — the fast-path is a per-user-turn optimisation, not a system-flow.
        if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId)) return false

        // assistant is resolved from the conversation's own assistantId by the caller — do NOT
        // re-read the global getCurrentAssistant() here or a mid-turn assistant switch makes the
        // router read fastPathRouterEnabled / localTools off the wrong assistant.
        if (!assistant.fastPathRouterEnabled) return false

        val userText = userParts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }.trim()
        if (userText.isBlank()) return false

        val match = me.rerere.rikkahub.skills.FastPathRouter.route(userText) ?: return false

        // Tool list construction is non-trivial on assistants with many enabled categories
        // (allocates a fresh List<Tool> each call). Defer until AFTER a router match so the
        // common no-match path stays at a single regex scan + an early return.
        // Fast-path is gated on !isHeadless above; pass the caller context so any tools the
        // router fires inherit the right assistant id (workflows / sub-agents / etc).
        val tools = localTools.getTools(
            assistant.localTools,
            me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
                callerAssistantId = assistant.id.toString(),
                callerConversationId = conversationId.toString(),
                callerWorkspaceId = assistant.workspaceId?.toString(),
                isHeadless = false,  // gated above
            ),
        )
        val tool = tools.firstOrNull { it.name == match.toolName } ?: run {
            android.util.Log.d("FastPathRouter", "matched intent=${match.intent} but tool=${match.toolName} not registered for assistant; falling through")
            return false
        }

        // Defence-in-depth — even though v1's intent set is read-only, run HARDLINE here so
        // that adding a side-effecting intent later (e.g. "set brightness 50%") can't bypass
        // the floor by routing around the LLM-tool-call path that normally enforces it.
        val hardlineReason = me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
            .checkTool(match.toolName, match.args.toString())
        if (hardlineReason != null) {
            android.util.Log.w("FastPathRouter", "hardline-blocked intent=${match.intent} tool=${match.toolName}: $hardlineReason; falling through to LLM")
            return false
        }
        val mode = toolApprovalPreferences.currentPermissionMode()
        val review = reviewForPermissionMode(mode, toolApprovalPreferences::currentPermissionMode) {
            autoApprovalPolicy.review(
                toolName = match.toolName,
                args = match.args,
                needsApproval = tool.needsApproval(match.args),
                userIntent = trustedUserIntent,
            )
        }
        if (review?.action == ToolReviewAction.ASK_USER ||
            (review == null && tool.needsApproval(match.args)) ||
            toolApprovalPreferences.currentPermissionMode() != mode
        ) return false

        val rendered: String = try {
            val out = tool.execute(match.args)
            val rawText = out.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            val parsed = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(rawText).jsonObject
            }.getOrNull()
            val formatted = if (match.format != null && parsed != null) {
                runCatching { match.format.invoke(parsed) }
                    .onFailure { Log.w("FastPathRouter", "formatter for intent=${match.intent} threw; falling back to raw text", it) }
                    .getOrNull()
            } else null
            // Fall back to raw text if formatter throws or produces nothing.
            formatted?.takeIf { it.isNotBlank() } ?: rawText
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            android.util.Log.w("FastPathRouter", "tool ${match.toolName} threw, falling back to LLM", t)
            me.rerere.rikkahub.skills.FastPathRouterLog.record(
                me.rerere.rikkahub.skills.FastPathRouterLog.Entry(
                    whenMs = System.currentTimeMillis(),
                    intent = match.intent,
                    toolName = match.toolName,
                    userText = userText.take(120),
                    resultPreview = "tool threw: ${t.message?.take(80)}",
                    skippedLlm = false,
                )
            )
            return false
        }

        // Inject synthetic assistant message into the conversation.
        val withAssistant = afterUserSave.copy(
            messageNodes = afterUserSave.messageNodes + UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(rendered)),
            ).toMessageNode(),
        )
        saveConversation(conversationId, withAssistant)
        me.rerere.rikkahub.skills.FastPathRouterLog.record(
            me.rerere.rikkahub.skills.FastPathRouterLog.Entry(
                whenMs = System.currentTimeMillis(),
                intent = match.intent,
                toolName = match.toolName,
                userText = userText.take(120),
                resultPreview = rendered.take(200),
                skippedLlm = true,
            )
        )
        return true
    }

    private fun preprocessUserInputParts(
        parts: List<UIMessagePart>,
        assistant: Assistant,
    ): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) {
        val session = getOrCreateSession(conversationId)
        session.getJob()?.cancel()

        val job = appScope.launch {
            try {
                val conversation = session.state.value

                // Locate the message's node up front. indexOf returns -1 when the node is no
                // longer in the conversation (e.g. it was edited or removed between the tap and
                // here). Both branches index off this: the USER branch would subList(0, 0) and
                // silently wipe the conversation, and the regenerate branch builds `0..<-1`,
                // whose endInclusive is -2, which handleMessageComplete turns into
                // subList(0, -1) and crashes ("fromIndex(0) > toIndex(-1)"). Bail on not-found.
                val node = conversation.getMessageNodeByMessage(message)
                val indexAt = conversation.messageNodes.indexOf(node)
                if (indexAt < 0) {
                    Log.w(TAG, "regenerateAtMessage: node for message ${message.id} not in conversation; skipping")
                    return@launch
                }
                if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息
                    val newConversation = conversation.copy(
                        messageNodes = conversation.messageNodes.subList(0, indexAt + 1)
                    )
                    saveConversation(conversationId, newConversation)
                    handleMessageComplete(conversationId)
                } else {
                    if (regenerateAssistantMsg) {
                        handleMessageComplete(conversationId, messageRange = 0..<indexAt)
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        session.setJob(job)
    }

    // ---- 处理工具调用审批 ----

    /** Scope of an "approve" decision. Once = this single tool call only. ChatScope =
     *  every future call of the same tool name in this conversation (until /new). Always =
     *  every future call of this tool name across the whole app, persisted to disk. */
    enum class ApprovalScope { Once, ChatScope, Always }

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        scope: ApprovalScope = ApprovalScope.Once,
        toolName: String? = null,
    ) {
        val session = getOrCreateSession(conversationId)
        val convMutex = mutexFor(conversationId)

        // Snapshot the prior generation job BEFORE the appScope.launch below replaces it
        // via setJob. session.setJob runs synchronously after launch returns; the launched
        // body is dispatched and runs LATER (Dispatchers.Main posts to the looper). So
        // calling session.getJob() inside the body would return THIS very job — and
        // cancelAndJoin would self-cancel the resume coroutine: saveConversation's first
        // suspend then throws CancellationException, the tool stays Pending, and the
        // generation never resumes. The YOLO toggle masked this because auto-approval
        // skips the Pending → handleToolApproval path entirely.
        val priorGenerationJob = session.getJob()

        // Commit the broader-scope grant on a NonCancellable scope BEFORE the cancellable
        // mutation block. Previous design ran grantAlways() inside the cancellable
        // appScope.launch — a rapid second tap would cancel the first job and silently
        // drop the persisted Always-Allow grant; the user thinks they granted it, the next
        // prompt reappears. NonCancellable + before-launch-completion guarantees the write.
        if (approved && toolName != null && scope != ApprovalScope.Once) {
            appScope.launch(NonCancellable) {
                runCatching {
                    // Smart-cast on the surrounding `if` excluded Once already, so only
                    // ChatScope and Always remain — the when is exhaustive without else.
                    when (scope) {
                        ApprovalScope.ChatScope -> me.rerere.rikkahub.data.ai.tools
                            .ToolApprovalAllowList.grantForChat(conversationId, toolName)
                        ApprovalScope.Always -> toolApprovalPreferences.grantAlways(toolName)
                        ApprovalScope.Once -> Unit
                    }
                }.onFailure { Log.w(TAG, "approval grant write failed", it) }
            }
        }

        val job = appScope.launch {
            try {
                convMutex.withLock {
                    // Hydrate from disk if the in-memory session is empty (post-restart
                    // path). Without this, the snapshot read below sees an empty
                    // Conversation and the saveConversation downstream OVERWRITES the
                    // persisted Pending tool with empty content — silent data loss.
                    ensureHydrated(conversationId)

                    // Wait for any prior generation job to actually finish writing before
                    // we read state. cancelAndJoin (vs bare cancel) closes the race where
                    // the prior coroutine emits one last chunk into `messages` between
                    // our cancel call and our state.value read. Use the SNAPSHOT taken
                    // before launch — see the comment on priorGenerationJob above.
                    priorGenerationJob?.let { runCatching { it.cancelAndJoin() } }

                    val conversation = session.state.value
                    val newApprovalState = when {
                        answer != null -> ToolApprovalState.Answered(answer)
                        approved -> ToolApprovalState.Approved
                        else -> ToolApprovalState.Denied(reason)
                    }

                    // Update the tool approval state, but only on the SPECIFIC tool that
                    // was approved AND only if it's still actually Pending. A racing
                    // /stop or a concurrent decision could have already flipped it to
                    // Denied(cancelled); we don't want to overwrite that with Approved.
                    var foundActivePending = false
                    val updatedNodes = conversation.messageNodes.map { node ->
                        node.copy(
                            messages = node.messages.map { msg ->
                                msg.copy(
                                    parts = msg.parts.map { part ->
                                        if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                                            if (part.isPending) {
                                                foundActivePending = true
                                                part.copy(approvalState = newApprovalState)
                                            } else part
                                        } else part
                                    }
                                )
                            }
                        )
                    }
                    if (!foundActivePending) {
                        // Tool was already resolved (concurrent stop / dual-surface tap /
                        // restart that hydrated a non-pending state). No-op the mutation.
                        return@withLock
                    }
                    val updatedConversation = conversation.copy(messageNodes = updatedNodes)
                    saveConversation(conversationId, updatedConversation)

                    // Check if there are still pending tools across the conversation
                    val hasPendingTools = updatedNodes.any { node ->
                        node.currentMessage.parts.any { part ->
                            part is UIMessagePart.Tool && part.isPending
                        }
                    }

                    // Only continue generation when all pending tools are handled. Run
                    // OUTSIDE the mutex (handleMessageComplete is a long-running flow
                    // collect; holding the mutex through generation would block every
                    // subsequent state mutation for the whole turn).
                    if (!hasPendingTools) {
                        // Release the mutex via early-returning from the withLock block,
                        // then start generation. We can't `return@withLock` and then call
                        // handleMessageComplete in the same coroutine without losing the
                        // try/catch, so use a flag.
                    }
                }
                // Outside the mutex: kick off the resume generation if no tools remain pending.
                val pendingNow = session.state.value.messageNodes.any { node ->
                    node.currentMessage.parts.any { part ->
                        part is UIMessagePart.Tool && part.isPending
                    }
                }
                if (!pendingNow) {
                    handleMessageComplete(conversationId)
                }
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }

        session.setJob(job)
    }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        trustedUserIntent: String = "",
    ): Throwable? {
        val settings = settingsStore.awaitLoadedSettings()
        // Resolve the assistant from this conversation's own assistantId — the global
        // current-assistant pointer can have moved if the user switched assistants while
        // this generation was queued (multi-assistant crosstalk). Everything downstream
        // (model, memories, tools, sender name) keys off this resolved assistant.
        val initialConversation = getConversationFlow(conversationId).value
        val assistant = settings.getAssistantById(initialConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            ?: throw IllegalStateException(
                "No chat model selected. Pick one in Settings → Default models, or send /model in Telegram."
            )
        // Defence against an upstream-Settings bug where disabling all providers can leave
        // the assistant's chatModelId pointing at a model whose provider has enabled=false:
        // the model lookup walks every provider regardless of state, so without this gate
        // inference fires (and bills) against the "disabled" provider's API key. Surface
        // the disabled state clearly instead of silently spending tokens.
        val resolvedProvider = model.findProvider(settings.providers)
        if (resolvedProvider == null) {
            throw IllegalStateException(
                "Selected model '${model.displayName.ifBlank { model.modelId }}' has no matching provider. " +
                    "Pick a different model in Settings or with /model."
            )
        }
        if (!resolvedProvider.enabled) {
            throw IllegalStateException(
                "Provider '${resolvedProvider.name}' is disabled — refusing to send. " +
                    "Re-enable it in Settings → Providers, or pick a different model with /model."
            )
        }

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }

        runCatching {
            // reset suggestions
            updateConversation(conversationId, initialConversation.copy(chatSuggestions = emptyList()))

            // memory tool
            if (!model.abilities.contains(ModelAbility.TOOL)) {
                if (assistant.enableWebSearch || mcpManager.getAllAvailableTools(assistant.id).isNotEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable)
                    )
                }
            }

            // A new generation snapshot is about to be read from the transcript, which
            // already contains every steered message — any queue entries stranded by a
            // cancelled turn would otherwise be injected AGAIN at a drain boundary.
            // Entries enqueued in the gap between this clear and the snapshot below are
            // deduplicated by id inside mergeSteeredMessages.
            getOrCreateSession(conversationId).clearSteerQueue()

            // check invalid messages
            checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value

            // start generating
            val session = getOrCreateSession(conversationId)
            val generationMessages = conversation.currentMessages.let {
                if (messageRange != null) {
                    it.subList(messageRange.start, messageRange.endInclusive + 1)
                } else {
                    it
                }
            }

            // discoveredToolNames 是会话内存态，空闲 5s 后随 session 一起被回收（进程
            // 重启同理）。这里从本轮要发送的消息历史按时间顺序重建：既包含调用过的工具名，
            // 也包含 search_tools 返回结果中发现过的工具名，保持确定性追加顺序以维持前缀缓存。
            generationMessages.forEach { msg ->
                msg.parts.forEach { part ->
                    if (part is UIMessagePart.Tool) {
                        session.discoveredToolNames.add(part.toolName)
                        if (part.toolName == "search_tools" && part.isExecuted) {
                            extractDiscoveredToolNamesFromSearchResult(part).forEach { discovered ->
                                session.discoveredToolNames.add(discovered)
                            }
                        }
                    }
                }
            }

            val baseInvocationCtx = ToolInvocationContext(
                callerAssistantId = assistant.id.toString(),
                callerConversationId = conversationId.toString(),
                callerWorkspaceId = assistant.workspaceId?.toString(),
                isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                    .isHeadless(conversationId),
                modelCanSeeImages = Modality.IMAGE in model.inputModalities,
            )
            val effectiveInitialTools = me.rerere.rikkahub.data.ai.tools
                .effectiveInitialExposedTools(settings.initialExposedTools)

            val allLocalTools = localTools.getTools(assistant.localTools, baseInvocationCtx).toMutableList()

            // Ensure get_time_info is always available inside code_mode, even if the assistant
            // doesn't have it explicitly enabled.
            if (allLocalTools.none { it.name == "get_time_info" }) {
                allLocalTools.add(localTools.timeTool)
                ToolRegistry.register(
                    ToolRegistry.ToolEntry(
                        name = localTools.timeTool.name,
                        description = localTools.timeTool.description,
                        category = "misc",
                        schema = runCatching { localTools.timeTool.parameters() }.getOrNull(),
                        needsApproval = false,
                        source = ToolRegistry.ToolSource.LOCAL,
                    )
                )
            }
            // Embedded Termux is excluded from code_mode and always directly exposed whenever
            // installed, even if not explicitly toggled per assistant.
            if (allLocalTools.none { it.name == "termux_run_command" } &&
                localTools.isEmbeddedTermuxInstalled()
            ) {
                val termuxTool = localTools.embeddedTermuxTool
                allLocalTools.add(termuxTool)
                ToolRegistry.register(
                    ToolRegistry.ToolEntry(
                        name = termuxTool.name,
                        description = termuxTool.description,
                        category = "shell",
                        schema = runCatching { termuxTool.parameters() }.getOrNull(),
                        needsApproval = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
                            .requiresApproval(termuxTool.name),
                        source = ToolRegistry.ToolSource.LOCAL,
                    )
                )
            }

            val workspaceTools = createWorkspaceToolsIfReady(
                assistant.workspaceId?.toString(),
                conversation.workspaceCwd,
            )
            workspaceTools.forEach { wsTool ->
                ToolRegistry.register(
                    ToolRegistry.ToolEntry(
                        name = wsTool.name,
                        description = wsTool.description,
                        category = "workspace",
                        schema = runCatching { wsTool.parameters() }.getOrNull(),
                        needsApproval = me.rerere.rikkahub.data.ai.tools.WorkspaceToolDefaultApprovals[wsTool.name]
                            ?: false,
                        source = ToolRegistry.ToolSource.WORKSPACE,
                    )
                )
            }

            val availableMcpTools = mcpManager.getAllAvailableTools(assistant.id)
            val invalidMcpNames = availableMcpTools
                .map { it.second }
                .distinct()
                .filter { name ->
                    name.isEmpty() || !name.all {
                        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9'
                    }
                }
            if (invalidMcpNames.isNotEmpty()) {
                val err = IllegalStateException(
                    context.getString(
                        R.string.error_mcp_invalid_server_name,
                        invalidMcpNames.joinToString(", ")
                    )
                )
                addError(
                    error = err,
                    conversationId = conversationId,
                )
                return err
            }

            val mcpToolDefinitions = availableMcpTools.map { (serverId, serverName, tool) ->
                val mcpToolName = buildMcpToolName(serverId, serverName, tool.name)
                // Cap MCP-provided descriptions: servers can ship multi-KB docs that
                // would dominate search results and the declared schema once discovered.
                val effectiveDesc = (tool.description?.takeIf { it.isNotBlank() }
                    ?: "MCP tool: ${tool.name} from $serverName").take(MAX_MCP_TOOL_DESC_CHARS)
                ToolRegistry.register(
                    ToolRegistry.ToolEntry(
                        name = mcpToolName,
                        description = effectiveDesc,
                        category = "mcp",
                        schema = tool.inputSchema,
                        needsApproval = true,
                        source = ToolRegistry.ToolSource.MCP,
                    )
                )
                Tool(
                    name = mcpToolName,
                    description = effectiveDesc,
                    parameters = { tool.inputSchema },
                    needsApproval = {
                        me.rerere.rikkahub.data.ai.tools
                            .ToolApprovalDefaults.requiresApproval(mcpToolName) ||
                            tool.needsApproval
                    },
                    execute = { args -> mcpManager.callTool(assistant.id, serverId, tool.name, args.jsonObject) },
                )
            }

            // Partition tools into:
            // 1. Direct tools (NOT in code_mode): workspace tools, memory_tool (injected by
            //    GenerationHandler), Termux tools, ask_user, web search, skills, code_mode, batch.
            //    These are always directly exposed to the agent on turn 1.
            // 2. Codemode tools: all MCP tools + all Android-side local tools + search_tools.
            //    These execute inside the restricted QuickJS `code_mode` runtime (with
            //    search_tools and configured initialExposedTools fully documented, and all
            //    other codemode tools listed by name only).
            val discoveredToolNames = session.discoveredToolNames
            val directLocalTools = allLocalTools.filter {
                !isCodeModeTool(it.name) && it.name != "eval_javascript"
            }
            val codemodeLocalTools = allLocalTools.filter { isCodeModeTool(it.name) }
            val codemodeTools = codemodeLocalTools + mcpToolDefinitions

            val discoverableTools = buildDiscoverableToolMap(allLocalTools, mcpToolDefinitions, workspaceTools)
                .mapValues { (_, tool) ->
                    tool.copy(execute = { input ->
                        discoveredToolNames.add(tool.name)
                        tool.execute(input)
                    })
                }
            val invocationCtx = baseInvocationCtx.copy(
                // Codemode tools stay inside `code_mode` rather than being re-declared as
                // individual top-level LLM tools. Keep `resolvableToolsProvider` complete so
                // `batch` and legacy history tool calls resolve cleanly.
                dynamicToolsProvider = { emptyList() },
                resolvableToolsProvider = {
                    discoverableTools.values.toList()
                },
            )

            // Snapshot & pin volatile-across-turns inputs (date, battery, memory, recent chats)
            // so consecutive turns in the same conversation preserve a byte-identical prefix.
            val workspaceEntity = assistant.workspaceId?.toString()?.let { workspaceRepository.getById(it) }
            val workspaceSdcardMode = workspaceEntity?.let { workspaceRepository.effectiveSdcardMode(it).name }
            val sharedDirMounted = workspaceEntity != null && workspaceRepository.isSharedDirMounted(workspaceEntity.id)
            val effectiveSystemPrompt =
                if (assistant.allowConversationSystemPrompt && !conversation.customSystemPrompt.isNullOrBlank()) {
                    conversation.customSystemPrompt
                } else {
                    assistant.systemPrompt
                }
            val initialToolNamesSnapshot = buildList {
                directLocalTools.forEach { add(it.name) }
                workspaceTools.forEach { add(it.name) }
                add(CODE_MODE_TOOL_NAME)
                effectiveInitialTools.sorted().forEach { add("cm:$it") }
            }
            val prefixConfigKey = me.rerere.rikkahub.data.ai.ConversationPrefixCache.PrefixConfigKey(
                modelId = model.modelId,
                reasoningLevel = assistant.reasoningLevel,
                assistantId = assistant.id,
                effectiveSystemPrompt = effectiveSystemPrompt,
                enableWebSearch = assistant.enableWebSearch,
                enableMemory = assistant.enableMemory,
                enableRecentChatsReference = assistant.enableRecentChatsReference,
                workspaceId = workspaceEntity?.id,
                workspaceSdcardMode = workspaceSdcardMode,
                workspaceShellStatus = workspaceEntity?.shellStatus,
                sharedDirMounted = sharedDirMounted,
                workspaceCwd = conversation.workspaceCwd,
                initialToolNames = initialToolNamesSnapshot,
                enabledSkillsSorted = assistant.enabledSkills.sorted(),
                localeTag = Locale.getDefault().toLanguageTag(),
            )
            val isFreshTurn = generationMessages.none { it.role == MessageRole.ASSISTANT }
            val prefixSnapshot = prefixCache.getOrCreate(
                conversationId = conversationId,
                configKey = prefixConfigKey,
                isFreshTurn = isFreshTurn,
                batteryProvider = {
                    val bm = context.getSystemService(android.content.Context.BATTERY_SERVICE)
                        as? android.os.BatteryManager
                    bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
                },
            )

            val yoloSnapshot = toolApprovalPreferences.currentYolo()
            val alwaysAllowedSnapshot = toolApprovalPreferences.current()
            val isToolAutoApprovedSync: (String) -> Boolean = { toolName ->
                if (toolName == "ask_user") {
                    me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                        .shouldAutoApprove(conversationId)
                } else {
                    (baseInvocationCtx.isHeadless && yoloSnapshot) ||
                        me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                            .shouldAutoApprove(conversationId) ||
                        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
                            .isAllowedForChat(conversationId, toolName) ||
                        alwaysAllowedSnapshot.contains(toolName)
                }
            }

            val webSearchTools = if (assistant.enableWebSearch) {
                createSearchTools(settings, today = prefixSnapshot.pinnedDate)
            } else {
                emptyList()
            }
            val skillTools = if (assistant.enabledSkills.isNotEmpty()) {
                createSkillTools(
                    enabledSkills = assistant.enabledSkills,
                    allSkills = skillManager.listSkills(),
                    skillManager = skillManager,
                )
            } else {
                emptyList()
            }

            val codeModeTool = createCodeModeTool(
                codemodeTools = codemodeTools,
                initialExposedToolNames = effectiveInitialTools,
                onDiscovered = { names -> discoveredToolNames.addAll(names) },
                isInnerToolAutoApproved = isToolAutoApprovedSync,
                isHeadless = baseInvocationCtx.isHeadless,
            )

            // Top-level tools declared up front:
            // - Direct non-codemode tools (workspace, termux, ask_user, web search, skills)
            //   with native multi-item batch support on read/write/edit/export/search/memory
            // - `code_mode` (restricted JS runtime hosting MCP + Android tools + search_tools)
            // - `memory_tool` (injected directly by GenerationHandler when enableMemory is on)
            val tools = buildList {
                addAll(directLocalTools)
                addAll(workspaceTools)
                addAll(webSearchTools)
                addAll(skillTools)
                add(codeModeTool)
            }

            generationHandler.generateText(
                settings = settings,
                model = model,
                processingStatus = session.processingStatus,
                // Read once per call so the surface that wrote the addendum (Telegram bot,
                // anything else) gets its runtime context into the system prompt without
                // having to plumb a parameter all the way through sendMessage. Returns null
                // for in-app conversations that didn't register one.
                systemAddendum = me.rerere.rikkahub.data.ai.tools
                    .ConversationSystemAddendum.get(conversationId)
                    ?: me.rerere.rikkahub.data.ai.IntelligentUi
                        .buildPrompt(webSearchEnabled = assistant.enableWebSearch)
                        .takeUnless { baseInvocationCtx.isHeadless },
                isToolAutoApproved = { toolName ->
                    if (toolName == "ask_user") {
                        me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                            .shouldAutoApprove(conversationId)
                    } else {
                        (baseInvocationCtx.isHeadless && toolApprovalPreferences.currentYolo()) ||
                            me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                                .shouldAutoApprove(conversationId) ||
                            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
                                .isAllowedForChat(conversationId, toolName) ||
                            toolApprovalPreferences.current().contains(toolName)
                    }
                },
                reviewToolForAutoApproval = autoApprovalPolicy::review,
                currentPermissionMode = {
                    if (baseInvocationCtx.isHeadless) null else toolApprovalPreferences.currentPermissionMode()
                },
                trustedUserIntent = trustedUserIntent,
                persistToolState = true,
                messages = generationMessages,
                assistant = assistant,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                prefixSnapshot = prefixSnapshot,
                memories = if (assistant.useGlobalMemory) {
                    memoryRepository.getGlobalMemories()
                } else {
                    memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                },
                inputTransformers = buildList {
                    addAll(inputTransformers)
                    add(templateTransformer)
                    add(workspaceReminderTransformer)
                },
                outputTransformers = outputTransformers,
                tools = tools,
                invocationContext = invocationCtx,
                // Steer drain: claimed entries are injected into the running turn at the
                // next model-call boundary (see GenerationHandler / session queue docs).
                pendingSteerProvider = session::drainSteer,
            ).onCompletion {
                // 取消 Live Update 通知
                cancelLiveUpdateNotification(conversationId)

                // 可能被取消了，或者意外结束，兜底更新
                val updatedConversation = getConversationFlow(conversationId).value.copy(
                    messageNodes = getConversationFlow(conversationId).value.messageNodes.map { node ->
                        node.copy(messages = node.messages.map { it.finishReasoning() })
                    },
                    updateAt = Instant.now()
                )
                updateConversation(conversationId, updatedConversation)

                // Show notification if app is not in foreground
                if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration) {
                    sendGenerationDoneNotification(conversationId, senderName)
                }
            }.collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        val updatedConversation = getConversationFlow(conversationId).value
                            .updateCurrentMessages(chunk.messages)
                        updateConversation(conversationId, updatedConversation)

                        chunk.toolExecutionPersistenceAck?.let { acknowledgement ->
                            saveConversation(conversationId, updatedConversation)
                            acknowledgement.complete(Unit)
                        }

                        // 如果应用不在前台，发送 Live Update 通知
                        if (!isForeground.value && settings.displaySetting.enableNotificationOnMessageGeneration && settings.displaySetting.enableLiveUpdateNotification) {
                            sendLiveUpdateNotification(conversationId, chunk.messages, senderName)
                        }
                    }
                }
            }
        }.onFailure {
            // 取消 Live Update 通知
            cancelLiveUpdateNotification(conversationId)

            // Persist the in-memory snapshot so the Auto/Pending → Denied transitions
            // GenerationHandler did inside its try/catch (the "generation_failed" recovery
            // path) survive a process restart. Without this, the failure path only
            // updates memory and the persisted DB row keeps the stale Pending state
            // forever — replay would re-run the loop against unrecoverable shape.
            runCatching {
                val final = getConversationFlow(conversationId).value
                saveConversation(conversationId, final)
            }.onFailure { saveErr ->
                Log.w(TAG, "handleMessageComplete: failure-path save failed", saveErr)
            }

            it.printStackTrace()
            addError(it, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "handleMessageComplete: $it")
            Logging.log(TAG, it.stackTraceToString())
        }.onSuccess {
            val finalConversation = getConversationFlow(conversationId).value
            saveConversation(conversationId, finalConversation)

            launchWithConversationReference(conversationId) {
                generateTitle(conversationId, finalConversation)
            }
            launchWithConversationReference(conversationId) {
                generateSuggestion(conversationId, finalConversation)
            }
        }.exceptionOrNull()?.let { failure ->
            if (failure is CancellationException) throw failure
            return failure
        }
        return null
    }

    private suspend fun createWorkspaceToolsIfReady(workspaceId: String?, cwd: String? = null): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd)
    }

    // ---- 检查无效消息 ----

    private fun checkInvalidMessages(conversationId: Uuid) {
        val conversation = getConversationFlow(conversationId).value
        var messagesNodes = conversation.messageNodes

        // 移除无效 tool (未执行的 Tool)
        messagesNodes = messagesNodes.mapIndexed { _, node ->
            // Check for Tool type with non-executed tools
            val hasPendingTools = node.currentMessage.getTools().any { !it.isExecuted }

            if (hasPendingTools) {
                // Keep messages that are ready to resume, such as approved/denied/answered tools.
                val hasResumableTool = node.currentMessage.getTools().any {
                    !it.isExecuted && it.approvalState.canResumeToolExecution()
                }
                if (hasResumableTool) {
                    return@mapIndexed node
                }

                // If all tools are executed, it's valid
                val allToolsExecuted = node.currentMessage.getTools().all { it.isExecuted }
                if (allToolsExecuted && node.currentMessage.getTools().isNotEmpty()) {
                    return@mapIndexed node
                }

                // Remove messages that still have unresolved tool approvals.
                return@mapIndexed node.copy(
                    messages = node.messages.filter { it.id != node.currentMessage.id },
                    selectIndex = node.selectIndex - 1
                )
            }
            node
        }

        // 更新index
        messagesNodes = messagesNodes.map { node ->
            if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                node.copy(selectIndex = 0)
            } else {
                node
            }
        }

        // 移除无效消息
        messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

        updateConversation(conversationId, conversation.copy(messageNodes = messagesNodes))
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
                )
            ),
            approvalState = ToolApprovalState.Denied("Generation cancelled by user")
        )
    }

    private suspend fun finishInterruptedPendingTools(conversationId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return
        val lastMessage = lastNode.currentMessage
        val updatedMessage = lastMessage.finishPendingTools(::cancelToolByUser)
        if (updatedMessage == lastMessage) {
            return
        }

        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        saveConversation(conversationId, updatedConversation)
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) {
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return

        runCatching {
            val settings = settingsStore.awaitLoadedSettings()
            val model = settings.findModelById(settings.titleModelId, fallback = settings.fastModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) return

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText(maxLength = 500) })
                    ),
                ),
                params = backgroundTextGenerationParams(model),
            )

            // Single-column conditional SQL UPDATE: never resurrects a deleted conversation,
            // never overwrites concurrent message nodes or attachments, and when force == false
            // only fills a still-blank title. Memory state merges ONLY the title field.
            val newTitle = result.choices.firstOrNull()?.message?.toText()?.trim() ?: ""
            if (newTitle.isBlank()) return
            updateConversationTitle(conversation.id, newTitle, onlyIfBlank = !force)
        }.onFailure {
            // Title generation is auxiliary — a failure here doesn't block the chat
            // and surfaces visibly as a blank conversation title in the list. Don't
            // push it onto the user-facing error stream: when the title model 429s,
            // the next message sees title.isBlank()==true, tries again, 429s again,
            // and the user gets a popup per message until they switch models. Match
            // the generateSuggestion pattern (log only) to keep the surface quiet.
            Log.w(TAG, "generateTitle failed", it)
        }
    }

    suspend fun updateConversationTitle(
        conversationId: Uuid,
        title: String,
        onlyIfBlank: Boolean = false,
    ): Boolean = mutexFor(conversationId).withLock {
        if (!conversationRepo.updateConversationTitle(conversationId, title, onlyIfBlank)) return@withLock false
        sessions[conversationId]?.state?.update { it.copy(title = title) }
        true
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(conversationId: Uuid, conversation: Conversation) {
        runCatching {
            val settings = settingsStore.awaitLoadedSettings()
            if (!settings.enableSuggestion) return
            val model = settings.findModelById(settings.suggestionModelId, fallback = settings.fastModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) return

            sessions[conversationId]?.let { session ->
                updateConversation(
                    conversationId,
                    session.state.value.copy(chatSuggestions = emptyList())
                )
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText(maxLength = 500) }),
                    )
                ),
                params = backgroundTextGenerationParams(model),
            )
            val suggestions =
                result.choices[0].message?.toText()?.split("\n")?.map { it.trim() }
                    ?.filter { it.isNotBlank() } ?: emptyList()

            val latestConversation = conversationRepo.getConversationById(conversationId)
                ?: sessions[conversationId]?.state?.value
                ?: conversation
            saveConversation(
                conversationId,
                latestConversation.copy(
                    chatSuggestions = suggestions.take(
                        10
                    )
                )
            )
        }.onFailure {
            // Suggestion generation is auxiliary — log only, don't push onto the
            // user-facing error stream (mirrors the generateTitle failure handling).
            Log.w(TAG, "generateSuggestion failed", it)
        }
    }

    // ---- 压缩对话历史 ----

    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32
    ): Result<Unit> = runCatching {
        val settings = settingsStore.awaitLoadedSettings()
        val model = settings.findModelById(settings.compressModelId)
            ?: settings.getCurrentChatModel()
            ?: throw IllegalStateException("No model available for compression")
        val provider = model.findProvider(settings.providers)
            ?: throw IllegalStateException("Provider not found")
        // Same defence as handleLlmTurn — refuse to compress against a disabled provider.
        if (!provider.enabled) {
            throw IllegalStateException(
                "Provider '${provider.name}' is disabled — cannot compress. " +
                    "Re-enable it in Settings → Providers, or set a different compression model."
            )
        }

        val providerHandler = providerManager.getProviderByType(provider)

        val maxMessagesPerChunk = 256
        val allMessages = conversation.currentMessages

        // Split messages into those to compress and those to keep
        val messagesToCompress: List<UIMessage>
        val messagesToKeep: List<UIMessage>

        if (keepRecentMessages > 0 && allMessages.size > keepRecentMessages) {
            messagesToCompress = allMessages.dropLast(keepRecentMessages)
            messagesToKeep = allMessages.takeLast(keepRecentMessages)
        } else if (keepRecentMessages > 0) {
            // Not enough messages to compress while keeping recent ones
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        } else {
            messagesToCompress = allMessages
            messagesToKeep = emptyList()
        }

        fun splitMessages(messages: List<UIMessage>): List<List<UIMessage>> {
            if (messages.size <= maxMessagesPerChunk) return listOf(messages)
            val mid = messages.size / 2
            val left = splitMessages(messages.subList(0, mid))
            val right = splitMessages(messages.subList(mid, messages.size))
            return left + right
        }

        suspend fun compressMessages(messages: List<UIMessage>): String {
            val contentToCompress = messages.joinToString("\n\n") { it.summaryAsText(maxLength = 2000) }
            val prompt = settings.compressPrompt.applyPlaceholders(
                "content" to contentToCompress,
                "target_tokens" to targetTokens.toString(),
                "additional_context" to if (additionalPrompt.isNotBlank()) {
                    "Additional instructions from user: $additionalPrompt"
                } else "",
                "locale" to Locale.getDefault().displayName
            )

            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(UIMessage.user(prompt)),
                params = backgroundTextGenerationParams(model),
            )

            return result.choices[0].message?.toText()?.trim()
                ?: throw IllegalStateException("Failed to generate compressed summary")
        }

        val compressedSummaries = coroutineScope {
            splitMessages(messagesToCompress)
                .map { chunk -> async { compressMessages(chunk) } }
                .awaitAll()
        }

        // Create new conversation with compressed history as multiple user messages + kept messages
        val newMessageNodes = buildList {
            compressedSummaries.forEach { summary ->
                add(UIMessage.user(summary).toMessageNode())
            }
            addAll(messagesToKeep.map { it.toMessageNode() })
        }
        val newConversation = conversation.copy(
            messageNodes = newMessageNodes,
            chatSuggestions = emptyList(),
        )

        saveConversation(conversationId, newConversation)
    }

    // ---- 通知 ----

    private fun sendGenerationDoneNotification(conversationId: Uuid, senderName: String) {
        // 先取消 Live Update 通知
        cancelLiveUpdateNotification(conversationId)

        val conversation = getConversationFlow(conversationId).value
        context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            notificationId = 1
        ) {
            title = senderName
            content = conversation.currentMessages.lastOrNull()?.toText()?.take(50)?.trim() ?: ""
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(context, conversationId)
        }
    }

    private fun getLiveUpdateNotificationId(conversationId: Uuid): Int {
        // +10000 keeps this space clear of the other fixed notification ids this app uses
        // (generation-done = 1; WebServerService FGS = 2001; MediaPlaybackService FGS = 7001;
        // TelegramBotService FGS = 0xA1B2 = 41394): the sequence would need >31,394 concurrently
        // tracked conversations to reach the nearest of those, which never happens in practice.
        return notificationSequenceFor(conversationId) + 10000
    }

    private fun sendLiveUpdateNotification(
        conversationId: Uuid,
        messages: List<UIMessage>,
        senderName: String
    ) {
        val lastMessage = messages.lastOrNull() ?: return
        val parts = lastMessage.parts

        // 确定当前状态
        val (chipText, statusText, contentText) = determineNotificationContent(parts)

        context.sendNotification(
            channelId = CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
            notificationId = getLiveUpdateNotificationId(conversationId)
        ) {
            title = senderName
            content = contentText
            subText = statusText
            ongoing = true
            onlyAlertOnce = true
            category = NotificationCompat.CATEGORY_PROGRESS
            useBigTextStyle = true
            contentIntent = getPendingIntent(context, conversationId)
            requestPromotedOngoing = true
            shortCriticalText = chipText
        }
    }

    private fun determineNotificationContent(parts: List<UIMessagePart>): Triple<String, String, String> {
        // 检查最近的 part 来确定状态
        val lastReasoning = parts.filterIsInstance<UIMessagePart.Reasoning>().lastOrNull()
        val lastTool = parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull()
        val lastText = parts.filterIsInstance<UIMessagePart.Text>().lastOrNull()

        return when {
            // 正在执行工具
            lastTool != null && !lastTool.isExecuted -> {
                // MCP tools are exposed as `mcp__<serverSlug>_<serverName>__<toolName>`; strip
                // both the prefix and the server segment so the notification shows the bare tool
                // name. Non-MCP tool names (no `mcp__` prefix) fall through unchanged via the
                // missingDelimiterValue, instead of being truncated at an embedded `__`.
                val toolName = lastTool.toolName
                    .removePrefix("mcp__")
                    .substringAfter("__", missingDelimiterValue = lastTool.toolName.removePrefix("mcp__"))
                Triple(
                    context.getString(R.string.notification_live_update_chip_tool),
                    context.getString(R.string.notification_live_update_tool, toolName),
                    lastTool.input.take(100)
                )
            }
            // 正在思考（Reasoning 未结束）
            lastReasoning != null && lastReasoning.finishedAt == null -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_thinking),
                    context.getString(R.string.notification_live_update_thinking),
                    lastReasoning.reasoning.takeLast(200)
                )
            }
            // 正在写回复
            lastText != null -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_writing),
                    context.getString(R.string.notification_live_update_writing),
                    lastText.text.takeLast(200)
                )
            }
            // 默认状态
            else -> {
                Triple(
                    context.getString(R.string.notification_live_update_chip_writing),
                    context.getString(R.string.notification_live_update_title),
                    ""
                )
            }
        }
    }

    private fun cancelLiveUpdateNotification(conversationId: Uuid) {
        context.cancelNotification(getLiveUpdateNotificationId(conversationId))
    }

    private fun getPendingIntent(context: Context, conversationId: Uuid): PendingIntent {
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId.toString())
        }
        return PendingIntent.getActivity(
            context,
            // +1_000_000 keeps this request-code space clear of NotificationTool.kt's own
            // per-conversation sequence (also small ints starting at 1): both target the same
            // RouteActivity with no action/data/categories set, so those intents are
            // Intent.filterEquals-equal aside from extras, meaning the request code is the only
            // thing that tells two PendingIntents apart. Sharing a small-int range would risk a
            // notification-tool PendingIntent for one conversation overwriting a chat
            // PendingIntent for a different one via FLAG_UPDATE_CURRENT.
            notificationSequenceFor(conversationId) + 1_000_000,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    // ---- 对话状态更新 ----

    private fun updateConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversation.id != conversationId) return
        val session = getOrCreateSession(conversationId)
        checkFilesDelete(conversation, session.state.value)
        session.state.value = conversation
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        // Atomic compare-and-set via StateFlow.update so two concurrent writers can't
        // race on read-modify-write (each reading the SAME pre-state and overwriting
        // each other). Also routes through checkFilesDelete so attached files keep
        // being garbage-collected when removed from the conversation.
        val session = getOrCreateSession(conversationId)
        session.state.update { current ->
            val next = update(current)
            if (next.id != conversationId) current
            else {
                checkFilesDelete(next, current)
                next
            }
        }
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * 若该会话当前有活跃 session（正在查看或后台生成），先同步内存态再落库：
     * 否则仅改数据库 folder_id，而内存里那份 Conversation 仍是旧 folderId，
     * 后续任意 saveConversation(id, state.value) 会用整对象把 folder_id 覆盖回旧值，导致移动丢失。
     * 先改内存可确保这段窗口内的整对象保存也带上新 folderId。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        if (sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(folderId = folderId) }
        }
        conversationRepo.updateConversationFolderId(conversationId, folderId)
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessions.values.any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 先把内存中归属该文件夹的活跃 session folderId 置空，再删库：
     * 否则 clearFolder 只改了数据库，而活跃 session 内存态仍指向该文件夹，
     * 后续整对象保存会写回一个已被删除的 folder_id，导致会话在列表中悬空。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessions.values
            .filter { it.state.value.folderId == folderId }
            .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
        folderRepository.deleteFolder(folderId)
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        val newFiles = newConversation.files
        val oldFiles = oldConversation.files
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.w(TAG, "checkFilesDelete: $deletedFiles")
        }
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return // 新会话且为空时不保存
        }
        // Refuse to overwrite a non-empty stored row with an empty in-memory snapshot.
        // This is the silent-data-loss guard: handleToolApproval / stopGeneration / etc.
        // could be called against an unhydrated session (post-restart), build an empty
        // updatedConversation, and call saveConversation. Without this guard we'd wipe
        // the Pending tool the user was trying to approve.
        if (exists && conversation.messageNodes.isEmpty()) {
            val storedHasContent = runCatching {
                conversationRepo.getConversationById(conversation.id)?.messageNodes?.isNotEmpty() == true
            }.getOrDefault(false)
            if (storedHasContent) {
                Log.w(TAG, "saveConversation: refusing to overwrite non-empty $conversationId with empty snapshot — likely an unhydrated session")
                return
            }
        }

        val updatedConversation = conversation.copy()
        updateConversation(conversationId, updatedConversation)
        sessions[conversationId]?.hydrated = true

        if (!exists) {
            conversationRepo.insertConversation(updatedConversation)
        } else {
            conversationRepo.updateConversation(updatedConversation)
        }
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsStore.awaitLoadedSettings()

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = context.getString(R.string.translating)
                updateTranslationField(conversationId, message.id, loadingText)

                generationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ) { translatedText ->
                    // Update translation field in real-time
                    updateTranslationField(conversationId, message.id, translatedText)
                }.collect { /* Final translation already handled in onStreamUpdate */ }

                // Save the conversation after translation is complete
                saveConversation(conversationId, getConversationFlow(conversationId).value)
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(
        conversationId: Uuid,
        messageId: Uuid,
        translationText: String
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = translationText)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.awaitLoadedSettings()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val processedParts = preprocessUserInputParts(parts, assistant)
        var edited = false

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (!node.messages.any { it.id == messageId }) {
                return@map node
            }
            edited = true

            node.copy(
                messages = node.messages + UIMessage(
                    role = node.role,
                    parts = processedParts,
                ),
                selectIndex = node.messages.size
            )
        }

        if (!edited) return

        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NotFoundException("Message not found")
        }

        val copiedNodes = currentConversation.messageNodes
            .subList(0, targetNodeIndex + 1)
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            parts = message.parts.map { part ->
                                part.copyWithForkedFileUrl()
                            }
                        )
                    }
                )
            }

        val forkConversation = Conversation(
            id = Uuid.random(),
            assistantId = currentConversation.assistantId,
            messageNodes = copiedNodes,
            customSystemPrompt = currentConversation.customSystemPrompt,
            modeInjectionIds = currentConversation.modeInjectionIds,
            lorebookIds = currentConversation.lorebookIds,
        )

        saveConversation(forkConversation.id, forkConversation)
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NotFoundException("Message node not found")

        if (selectIndex !in targetNode.messages.indices) {
            throw BadRequestException("Invalid selectIndex")
        }

        if (targetNode.selectIndex == selectIndex) {
            return
        }

        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.id == nodeId) {
                node.copy(selectIndex = selectIndex)
            } else {
                node
            }
        }

        saveConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedConversation = buildConversationAfterMessageDelete(currentConversation, messageId)

        if (updatedConversation == null) {
            if (failIfMissing) {
                throw NotFoundException("Message not found")
            }
            return
        }

        saveConversation(conversationId, updatedConversation)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            return null
        }

        val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
            if (index != targetNodeIndex) {
                return@mapIndexedNotNull node
            }

            val nextMessages = node.messages.filterNot { it.id == messageId }
            if (nextMessages.isEmpty()) {
                return@mapIndexedNotNull null
            }

            val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
            node.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
        }

        return conversation.copy(messageNodes = updatedNodes)
    }

    private fun UIMessagePart.copyWithForkedFileUrl(): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:")) return url
            val copied = filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()
            return copied?.toString() ?: url
        }

        return when (this) {
            is UIMessagePart.Image -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Document -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Video -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Audio -> copy(url = copyLocalFileIfNeeded(url))
            else -> this
        }
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        val currentConversation = getConversationFlow(conversationId).value
        val updatedNodes = currentConversation.messageNodes.map { node ->
            if (node.messages.any { it.id == messageId }) {
                val updatedMessages = node.messages.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(translation = null)
                    } else {
                        msg
                    }
                }
                node.copy(messages = updatedMessages)
            } else {
                node
            }
        }

        updateConversation(conversationId, currentConversation.copy(messageNodes = updatedNodes))
    }

    // 停止当前会话生成任务（不清理会话缓存）
    suspend fun stopGeneration(conversationId: Uuid) {
        val convMutex = mutexFor(conversationId)
        // cancelAndJoin BEFORE the mutex so the cancelled coroutine can drain its own
        // writes (which may try to acquire the same mutex via their save path).
        sessions[conversationId]?.getJob()?.let { runCatching { it.cancelAndJoin() } }

        convMutex.withLock {
            // Hydrate from disk so we mark Pending tools cancelled even when the user
            // hits /stop after a process restart (sessions map is empty post-restart;
            // the old code returned early on the !sessions[id]?.getJob() check, leaving
            // the persisted Pending tool stranded forever).
            ensureHydrated(conversationId)

            val currentConversation = getConversationFlow(conversationId).value
            // Walk EVERY node, not just the last — Pending tools can appear on a non-last
            // node after branching / regenerate. finishPendingTools is now scoped to
            // tools that are NOT already in a terminal state, so a hardline-blocked
            // Denied tool keeps its original reason rather than being relabeled as
            // "cancelled by user".
            var changed = false
            val updatedNodes = currentConversation.messageNodes.map { node ->
                node.copy(
                    messages = node.messages.map { msg ->
                        val updated = msg.finishPendingTools(::cancelToolByUser)
                        if (updated !== msg) changed = true
                        updated
                    }
                )
            }
            if (!changed) return@withLock

            val updatedConversation = currentConversation.copy(messageNodes = updatedNodes)
            saveConversation(conversationId, updatedConversation)
        }
    }
}

internal fun extractDiscoveredToolNamesFromSearchResult(part: UIMessagePart.Tool): List<String> {
    if (part.output.isEmpty()) return emptyList()
    return buildList {
        part.output.filterIsInstance<UIMessagePart.Text>().forEach { textPart ->
            val root = runCatching { JsonInstant.parseToJsonElement(textPart.text).jsonObject }
                .getOrNull() ?: return@forEach
            val toolsArray = root["tools"]?.runCatching { jsonArray }?.getOrNull() ?: return@forEach
            toolsArray.forEach { element ->
                val name = element.runCatching { jsonObject["name"]?.jsonPrimitive?.contentOrNull }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                if (name != null) add(name)
            }
        }
    }
}
