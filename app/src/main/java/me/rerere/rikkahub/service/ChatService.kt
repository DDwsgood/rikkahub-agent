package me.rerere.rikkahub.service

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.generateTextFromStream
import me.rerere.ai.provider.withoutBuiltInTools
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.ai.ui.limitContext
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
import me.rerere.rikkahub.data.ai.localizedGenerationFailure
import me.rerere.rikkahub.data.ai.approval.ToolApprovalDecision
import me.rerere.rikkahub.data.ai.approval.ToolReviewAction
import me.rerere.rikkahub.data.ai.reviewForPermissionMode
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.buildMcpToolName
import me.rerere.rikkahub.data.ai.tools.CODE_MODE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.DEFAULT_INITIAL_EXPOSED_TOOLS
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.ArchivePlan
import me.rerere.rikkahub.data.ai.ArchiveTask
import me.rerere.rikkahub.data.ai.ContextArchiver
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.ContextBudgetPlanner
import me.rerere.rikkahub.data.ai.ContextCompactionPlanner
import me.rerere.rikkahub.data.ai.ContextCompactionPresentation
import me.rerere.rikkahub.data.ai.CompactedMessageView
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.ToolRegistry
import me.rerere.rikkahub.data.ai.tools.createCodeModeTool
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.ai.tools.SCRATCH_SHELL
import me.rerere.rikkahub.data.ai.tools.TaskScratchShell
import me.rerere.rikkahub.data.ai.tools.isCodeModeTool
import me.rerere.rikkahub.data.ai.tools.resolveEffectiveBuiltInTools
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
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
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.taskReasoning
import me.rerere.rikkahub.data.datastore.rememberChatModel
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.DEFAULT_AUTO_MODEL_ID
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCompactionContextLength
import me.rerere.rikkahub.data.datastore.getContextCompactionTargetTokens
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.bot.ArchiveTransition
import me.rerere.rikkahub.data.bot.ArchiveUndoRecord
import me.rerere.rikkahub.data.bot.ContextArchiveStore
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.NetworkChangeMonitor
import me.rerere.rikkahub.utils.applyPlaceholders
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

/** Bounded wait for cancelled generation jobs to unwind before the stop proceeds to cleanup. */
internal const val DEFAULT_STOP_GENERATION_TIMEOUT_MS = 2_000L
private const val COMPACTION_REQUEST_TIMEOUT_MS = 3 * 60_000L
private const val COMPACTION_TOTAL_TIMEOUT_MS = 8 * 60_000L
private const val COMPACTION_MAX_REQUEST_OUTPUT_TOKENS = 16_384
private const val MAX_PARALLEL_COMPACTION_REQUESTS = 4
private const val MAX_FULL_CONTEXT_MAP_GROUPS = 8
/**
 * Cap the automatic-compaction raw tail at half of the trigger threshold (after reserving room
 * for the summary itself). Landing right at the trigger means the very next tool result crosses
 * it again, forcing a brand-new summary - a new request prefix and therefore a full cache miss -
 * on almost every turn. Leaving this much headroom lets several turns reuse the same cached
 * prefix before compaction has to fire again.
 */
private const val COMPACTION_TAIL_BUDGET_PERCENT = 50
private const val MIN_AUTOMATIC_TAIL_BUDGET_TOKENS = 512
/**
 * Streaming chunks can arrive once per token. Persisting every chunk rewrites all message nodes
 * and can throttle the provider, while persisting only at the end loses the visible response when
 * the user changes screens or the process is killed. Keep the durable snapshot reasonably fresh
 * without turning Room into the stream's bottleneck.
 */
private const val STREAMING_PERSIST_INTERVAL_MS = 500L
/** After this idle gap between model rounds, evict stale idle OkHttp connections before the next request. */
private const val STALE_CONNECTION_IDLE_GAP_MS = 20_000L

private fun Throwable.isContextLimitError(): Boolean {
    val markers = listOf(
        "context length",
        "context window",
        "maximum context",
        "max context",
        "context length exceeded",
        "maximum tokens",
        "prompt is too long",
        "prompt too long",
        "too many tokens",
        "token limit",
        "input is too long",
        "exceeds the model",
        "exceed.*context",
    )
    return generateSequence(this) { it.cause }
        .take(8)
        .any { cause ->
            val text = (cause.message.orEmpty() + " " + cause.toString())
                .lowercase()
                .replace('_', ' ')
            markers.any { marker ->
                if (marker.contains(".*")) Regex(marker).containsMatchIn(text) else marker in text
            }
        }
}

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
    /** True when the turn was stopped/cancelled rather than failing on its own. */
    val cancelled: Boolean = false,
)

internal data class SendMessageTurn(
    val result: CompletableDeferred<SendMessageResult>,
    val job: Job?,
    val userNodeId: Uuid? = null,
    val resumes: TurnResumes = TurnResumes(),
)

/**
 * Production mapping from an internal send/generation exception to a failed
 * [SendMessageResult]. The error message includes the exception type so cron history and
 * failure notifications are diagnosable. Used by [ChatService.sendMessage]'s catch block;
 * exposed for JVM tests so the contract is pinned against the real helper.
 */
internal fun sendFailureResult(t: Throwable): SendMessageResult = SendMessageResult(
    success = false,
    errorMessage = "${t::class.simpleName}: ${t.message.orEmpty()}",
    cancelled = t is CancellationException,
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
    handle.complete(
        SendMessageResult(
            success = false,
            errorMessage = detail,
            cancelled = cause is CancellationException,
        )
    )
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
    // Background/auxiliary calls are not tool turns: never attach provider server-side
    // built-in tools (search/urlContext/image generation) to title, suggestion, compaction,
    // memory or translation requests.
    model = model.withoutBuiltInTools(),
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
)

/**
 * Resolve the compression model's usable context ceiling. The token-threshold setting is an
 * explicit user-controlled limit when that mode is selected, which also covers providers such
 * as Codex whose model list does not publish context metadata.
 */
internal fun compactionContextLength(settings: Settings, model: Model): Int? =
    settings.getCompactionContextLength(model)

/**
 * Resolve the model to compress against. `settings.compressModelId` defaults to (and is
 * user-selectable as) the "Auto" placeholder, a literal [Model] owned by the built-in
 * "RikkaHub" provider, which ships disabled — so resolving it as a real model and then
 * discovering its provider is disabled used to surface as an opaque failure. Falls through, in
 * order: the configured model (unless it's the Auto placeholder or its provider is disabled),
 * the current chat model (same guard), then the first model belonging to any enabled provider.
 * Returns null only when none of those is usable.
 */
internal fun resolveCompressionModel(settings: Settings): Model? {
    fun Model.takeIfUsable(): Model? {
        if (id == DEFAULT_AUTO_MODEL_ID) return null
        val provider = findProvider(settings.providers) ?: return null
        return if (provider.enabled) this else null
    }

    settings.findModelById(settings.compressModelId)?.takeIfUsable()?.let { return it }
    settings.getCurrentChatModel()?.takeIfUsable()?.let { return it }
    return settings.providers
        .filter { it.enabled }
        .flatMap { it.models }
        .firstNotNullOfOrNull { it.takeIfUsable() }
}

/** Message for the compression failure thrown when [resolveCompressionModel] finds nothing
 *  usable, naming the setting so the resulting error card is actionable. */
internal fun compressionModelUnavailableMessage(): String =
    "No enabled provider is available for compression. Set a different model under " +
        "\"Compress Model\" in Settings."

/**
 * Locates the [UIMessagePart.Tool] with [toolCallId] anywhere in [conversation]'s message
 * nodes, across every message version in each node (not just the currently-selected
 * branch) - the same scope [ChatService.handleToolApproval] mutates. Returns null if no
 * such part exists.
 */
internal fun findToolCallPart(conversation: Conversation, toolCallId: String): UIMessagePart.Tool? =
    conversation.messageNodes.asSequence()
        .flatMap { it.messages.asSequence() }
        .flatMap { it.parts.asSequence() }
        .filterIsInstance<UIMessagePart.Tool>()
        .firstOrNull { it.toolCallId == toolCallId }

/**
 * Returns [conversation] with the [UIMessagePart.Tool] matching [toolCallId] replaced by
 * [transform]'s result, wherever it appears (see [findToolCallPart]). Returns [conversation]
 * unchanged if no matching part exists.
 */
internal fun replaceToolCallPart(
    conversation: Conversation,
    toolCallId: String,
    transform: (UIMessagePart.Tool) -> UIMessagePart.Tool,
): Conversation {
    var found = false
    val updatedNodes = conversation.messageNodes.map { node ->
        node.copy(
            messages = node.messages.map { msg ->
                msg.copy(
                    parts = msg.parts.map { part ->
                        if (part is UIMessagePart.Tool && part.toolCallId == toolCallId) {
                            found = true
                            transform(part)
                        } else part
                    }
                )
            }
        )
    }
    return if (found) conversation.copy(messageNodes = updatedNodes) else conversation
}

/**
 * Result for a non-advancing automatic-compaction boundary (see
 * [ChatService.createAutomaticCompaction]): keep the existing compaction as a no-op rather
 * than aborting the turn, unless there is none to fall back to. Pure so the no-op-vs-throw
 * split is unit-testable without constructing a [ChatService].
 */
internal fun automaticCompactionNoOpResult(existingCompaction: ConversationCompaction?): ConversationCompaction =
    existingCompaction
        ?: throw IllegalStateException("No new messages available for automatic compaction")

/** A restore can change the active summary without changing any of the source messages. */
internal suspend fun commitShadowIfUnchanged(
    mutex: Mutex,
    expected: ConversationCompaction?,
    readCurrent: suspend () -> ConversationCompaction?,
    writePending: suspend (ConversationCompaction?) -> Unit,
): Boolean = mutex.withLock {
    val current = readCurrent()
    if (current != expected) return@withLock false
    writePending(current)
    true
}

/**
 * Records [compaction] via [onCreated] only when it is non-null, then returns it unchanged.
 * [ChatService.createAutomaticCompaction] returns null for a no-op boundary rather than the
 * pre-existing compaction (see its kdoc), specifically so its callers can tell a no-op apart
 * from a freshly created compaction when populating
 * [me.rerere.rikkahub.data.ai.CompactedMessageView.newlyCreatedAutoCompaction] -- recording a
 * no-op there would attach a "context compacted" tool card announcing a compaction that never
 * happened. Pure so the capture rule is unit-testable without constructing a [ChatService].
 */
internal fun recordAutoCompactionIfCreated(
    compaction: ConversationCompaction?,
    onCreated: (ConversationCompaction) -> Unit,
): ConversationCompaction? {
    compaction?.let(onCreated)
    return compaction
}

/**
 * A turn "stalled" when it ended without producing text the user can read: a hard failure
 * (any error, including retry exhaustion), or a success whose final assistant message carries
 * only reasoning/tool parts (or a blank text part) with no non-blank [UIMessagePart.Text].
 * Deliberate non-goal: detecting mid-sentence truncation of a turn that DID produce text -
 * there is no reliable signal for that, so it is treated as not stalled.
 */
internal fun isStalledTurn(succeeded: Boolean, lastMessage: UIMessage?): Boolean {
    if (!succeeded) return true
    if (lastMessage == null || lastMessage.role != MessageRole.ASSISTANT) return false
    return lastMessage.parts.filterIsInstance<UIMessagePart.Text>().none { it.text.isNotBlank() }
}

/**
 * Resolves the assistant profile for a conversation. In Bot mode every conversation (Main Bot,
 * Task Sessions, scratchpad, and restored legacy history) pins the DEFAULT_ASSISTANT_ID row when
 * present: a stale legacy `assistantId` must never silently swap workspaceId/enabledSkills/
 * memory/MCP configuration back to a retired assistant. Pre-migration installs keep their own
 * stored assistantId.
 */
internal fun resolveConversationAssistant(
    settings: Settings,
    conversationId: Uuid,
    conversationAssistantId: Uuid?,
): Assistant {
    if (settings.botModeMigrated || conversationId == MAIN_BOT_CONVERSATION_ID) {
        settings.getAssistantById(DEFAULT_ASSISTANT_ID)?.let { return it }
    }
    conversationAssistantId?.let { settings.getAssistantById(it) }?.let { return it }
    return settings.getCurrentAssistant()
}

/**
 * Observes the active generation job for [conversationId], switching to the replacement
 * session's [ConversationSession.generationJob] whenever the session map changes. A captured
 * StateFlow from an evicted session would stay permanently null and make approval-resume
 * waiters return early even though the replacement session is generating.
 */
internal fun conversationGenerationJobFlow(
    sessions: Map<Uuid, ConversationSession>,
    sessionsVersion: Flow<Long>,
    conversationId: Uuid,
): Flow<Job?> = sessionsVersion
    .flatMapLatest { sessions[conversationId]?.generationJob ?: flowOf(null) }
    .distinctUntilChanged()

/**
 * Resolves the Pending tool targeted by an approval request, rejecting stale/forged requests.
 * The pending tool is the source of truth for the approved tool name: when a caller supplies
 * [requestedToolName] (e.g. the Web route or UI card) it must match the actual pending tool.
 * Returns null unless a nonblank [toolCallId] identifies exactly one Pending tool on the
 * selected branch and the supplied name, if present, matches it.
 */
internal fun resolvePendingToolForApproval(
    conversation: Conversation,
    toolCallId: String,
    requestedToolName: String? = null,
): UIMessagePart.Tool? {
    if (toolCallId.isBlank()) return null
    val pendingTool = conversation.currentMessages
        .asSequence()
        .flatMap { it.parts.asSequence() }
        .filterIsInstance<UIMessagePart.Tool>()
        .singleOrNull { it.toolCallId == toolCallId && it.isPending }
        ?: return null
    if (pendingTool.toolName.isBlank()) return null
    if (requestedToolName != null && requestedToolName != pendingTool.toolName) return null
    return pendingTool
}

internal data class PendingToolApprovalUpdate(
    val updatedConversation: Conversation,
    val toolName: String,
)

/**
 * Applies an approval/denial/answer to the validated Pending tool and returns the mutated
 * conversation plus the actual tool name. Returns null when the request targets a tool that is
 * no longer Pending or supplies a mismatched tool name, so callers can skip both the state
 * mutation and any broader-scope grant.
 */
internal fun applyPendingToolApproval(
    conversation: Conversation,
    toolCallId: String,
    approved: Boolean,
    reason: String = "",
    answer: String? = null,
    requestedToolName: String? = null,
): PendingToolApprovalUpdate? {
    val pendingTool = resolvePendingToolForApproval(
        conversation = conversation,
        toolCallId = toolCallId,
        requestedToolName = requestedToolName,
    ) ?: return null
    val newApprovalState = when {
        answer != null -> ToolApprovalState.Answered(answer)
        approved -> ToolApprovalState.Approved
        else -> ToolApprovalState.Denied(reason)
    }
    // Providers can reuse call IDs across turns and alternative responses. Only mutate
    // the exact pending part resolved above, and only in the selected message.
    val updatedNodes = conversation.messageNodes.map { node ->
        val message = node.currentMessage
        if (message.parts.none { it === pendingTool }) return@map node
        val updated = message.copy(
            parts = message.parts.map { part ->
                if (part === pendingTool) pendingTool.copy(approvalState = newApprovalState) else part
            },
        )
        node.copy(messages = node.messages.toMutableList().apply { this[node.selectIndex] = updated })
    }
    return PendingToolApprovalUpdate(
        updatedConversation = conversation.copy(messageNodes = updatedNodes),
        toolName = pendingTool.toolName,
    )
}

/**
 * Marks every non-terminal pending tool in [conversation] as cancelled by the user. Shared by
 * stopGeneration and the interrupted-turn cleanup path so a stopped turn can never be resumed
 * by an old approval card/button.
 */
internal fun cancelPendingToolsByUser(conversation: Conversation): Conversation {
    var changed = false
    val updatedNodes = conversation.messageNodes.map { node ->
        node.copy(
            messages = node.messages.map { msg ->
                val updated = msg.finishPendingTools(::cancelToolByUser)
                if (updated !== msg) changed = true
                updated
            }
        )
    }
    return if (changed) conversation.copy(messageNodes = updatedNodes) else conversation
}

internal fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
    return tool.copy(
        output = listOf(
            UIMessagePart.Text(
                """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
            )
        )
    )
}

/**
 * Installs [key] via [ConcurrentHashMap.computeIfAbsent] and invokes [onInstalled] only after
 * the new value is visible in the map. Running observers must never be notified from inside the
 * mapping function: ConcurrentHashMap publishes the mapping only after the function returns, so
 * a StateFlow-based observer could read a stale map and permanently miss the new session.
 */
internal fun <K : Any, V : Any> ConcurrentHashMap<K, V>.computeIfAbsentInstalled(
    key: K,
    create: () -> V,
    onInstalled: (V) -> Unit,
): V {
    val existing = this[key]
    if (existing != null) return existing
    var createdValue: V? = null
    val value = computeIfAbsent(key) {
        create().also { createdValue = it }
    }
    if (createdValue === value) {
        onInstalled(value)
    }
    return value
}

/**
 * Owner-scoped generation stop: an untargeted stop (null expected token) stops whatever is
 * current, while a task turn stop only matches its own token. A newer resumed turn stamps a
 * new token, so a late cancellation from the previous turn must not cancel it.
 */
internal fun shouldStopGenerationForOwner(
    expectedTurnOwnerToken: String?,
    currentTurnOwnerToken: String?,
): Boolean = expectedTurnOwnerToken == null || expectedTurnOwnerToken == currentTurnOwnerToken

/**
 * True for a fresh, completely empty in-memory session that has not been hydrated from disk yet
 * (e.g. the first Telegram `/stop` after a process restart). Such a session cannot own a live
 * phone/task job, so MAIN_BOT owner-scoped stop may hydrate it just to cancel persisted Pending
 * tools. Once hydrated or once any job/token exists this returns false and the normal ownership
 * rules protect phone/other-chat turns.
 */
internal fun isUnhydratedRestartEmptySession(
    hydrated: Boolean,
    messageCount: Int,
    currentJob: Job?,
    activeJobCount: Int,
    activeTurnOwnerToken: String?,
): Boolean = !hydrated &&
    messageCount == 0 &&
    currentJob == null &&
    activeJobCount == 0 &&
    activeTurnOwnerToken == null

/**
 * Whether stopping [conversationId] on behalf of a Telegram chat owns the whole shared session.
 * For MAIN_BOT_CONVERSATION_ID, ownership is anchored on the per-turn Telegram owner token
 * (stamped synchronously with the job) so a phone/other-chat turn can never be mistaken for a
 * Telegram turn because `activeTurnOrigin`/`activeTurnTelegramChatId` are stale. An idle
 * Telegram-owned turn waiting for tool approval (no current job) still falls back to the
 * origin/chat id pair so pending tools get cleaned up.
 */
private const val TELEGRAM_TURN_OWNER_TOKEN_PREFIX = "telegram:"

/** Builds the per-turn ownership token stamped by Telegram turns on shared/isolated conversations. */
internal fun telegramTurnOwnerToken(chatId: Long): String =
    "$TELEGRAM_TURN_OWNER_TOKEN_PREFIX$chatId:${Uuid.random()}"

/** Extracts the originating Telegram chat id from a Telegram turn ownership token, if any. */
internal fun telegramTurnOwnerTokenChatId(token: String?): Long? {
    if (token == null || !token.startsWith(TELEGRAM_TURN_OWNER_TOKEN_PREFIX)) return null
    val rest = token.removePrefix(TELEGRAM_TURN_OWNER_TOKEN_PREFIX)
    val idPart = rest.substringBefore(':')
    return idPart.toLongOrNull()
}

internal fun isTelegramTurnOwnerTokenForChat(token: String?, chatId: Long): Boolean =
    telegramTurnOwnerTokenChatId(token) == chatId

data class TelegramOwnedTurnStopRequest(
    val requestingTelegramChatId: Long?,
    val ownedJob: Job?,
)

internal fun shouldStopOwnedConversation(
    conversationId: Uuid,
    ownedJob: Job?,
    currentJob: Job?,
    activeTurnOrigin: ChatService.TurnOrigin,
    activeTurnTelegramChatId: Long?,
    requestingTelegramChatId: Long?,
    activeTurnOwnerToken: String? = null,
    allowUnhydratedRestartPendingCleanup: Boolean = false,
): Boolean {
    if (conversationId != MAIN_BOT_CONVERSATION_ID) return true
    if (ownedJob != null && currentJob === ownedJob) return true
    // The Telegram ownership token is stamped synchronously when startMessageTurn launches the
    // turn, before the job body sets activeTurnOrigin=TELEGRAM. Recognizing it closes the
    // shutdown/revocation race window where the job exists but the origin is still the default
    // APP value. Phone turns have no Telegram token, so they remain protected.
    if (requestingTelegramChatId != null) {
        if (isTelegramTurnOwnerTokenForChat(activeTurnOwnerToken, requestingTelegramChatId)) {
            return true
        }
        if (activeTurnOwnerToken != null) return false
        // A live job with no Telegram owner token is a phone/task/foreign turn. Never trust a
        // possibly stale activeTurnOrigin/activeTurnTelegramChatId pair from an older Telegram
        // turn to cancel it.
        if (currentJob != null) return false
        if (allowUnhydratedRestartPendingCleanup) return true
        if (activeTurnOrigin != ChatService.TurnOrigin.TELEGRAM) return false
        return activeTurnTelegramChatId == null || activeTurnTelegramChatId == requestingTelegramChatId
    }
    // No requesting chat context (legacy untargeted call): only stop when the session is
    // genuinely Telegram-owned or idle on a Telegram origin.
    if (activeTurnOwnerToken != null) return telegramTurnOwnerTokenChatId(activeTurnOwnerToken) != null
    if (currentJob != null) return false
    return activeTurnOrigin == ChatService.TurnOrigin.TELEGRAM
}

/**
 * Testable core of owner-scoped generation stopping. Performs the initial snapshot + cancel,
 * joins snapshot jobs, then re-validates ownership under [convMutex] and cancels any jobs that
 * registered after the snapshot (e.g. an approval-resume job that called `session.setJob`
 * while the stop was joining/awaiting the mutex). [cleanupPendingTools] runs under [convMutex]
 * only while ownership still holds, so a phone/other-chat turn's pending tools are untouched.
 */
internal data class StopGenerationCoreOutcome(
    val ownershipDenied: Boolean,
    val allJoined: Boolean,
)

internal suspend fun stopGenerationCore(
    session: ConversationSession,
    conversationId: Uuid,
    convMutex: Mutex,
    expectedTurnOwnerToken: String? = null,
    telegramOwnedStop: TelegramOwnedTurnStopRequest? = null,
    timeoutMillis: Long = DEFAULT_STOP_GENERATION_TIMEOUT_MS,
    activeSession: () -> ConversationSession? = { session },
    onOwnershipDenied: () -> Unit = {},
    cleanupPendingTools: suspend (ConversationSession) -> Unit,
): StopGenerationCoreOutcome {
    val ownerScoped = expectedTurnOwnerToken != null || telegramOwnedStop != null
    val (stoppedGeneration, stoppedOwnerToken, jobs) = synchronized(session) {
        val unhydratedRestart = isUnhydratedRestartEmptySession(
            hydrated = session.hydrated,
            messageCount = session.state.value.messageNodes.size,
            currentJob = session.getJob(),
            activeJobCount = session.activeGenerationJobs().size,
            activeTurnOwnerToken = session.activeTurnOwnerToken,
        )
        if (!shouldStopGenerationForOwner(expectedTurnOwnerToken, session.activeTurnOwnerToken)) {
            return StopGenerationCoreOutcome(ownershipDenied = true, allJoined = true)
        }
        if (telegramOwnedStop != null && !shouldStopOwnedConversation(
                conversationId = conversationId,
                ownedJob = telegramOwnedStop.ownedJob,
                currentJob = session.getJob(),
                activeTurnOrigin = session.activeTurnOrigin,
                activeTurnTelegramChatId = session.activeTurnTelegramChatId,
                requestingTelegramChatId = telegramOwnedStop.requestingTelegramChatId,
                activeTurnOwnerToken = session.activeTurnOwnerToken,
                allowUnhydratedRestartPendingCleanup = unhydratedRestart,
            )
        ) {
            return StopGenerationCoreOutcome(ownershipDenied = true, allJoined = true)
        }
        session.messageQueue.pause()
        Triple(session.generationNumber, session.activeTurnOwnerToken, session.cancelJobs())
    }
    var allJoined = true
    if (jobs.isNotEmpty()) {
        allJoined = if (timeoutMillis > 0L) {
            withTimeoutOrNull(timeoutMillis) { jobs.joinAll() } != null
        } else {
            jobs.joinAll()
            true
        }
        if (!allJoined) {
            Log.w(
                TAG,
                "stopGeneration timed out after ${timeoutMillis}ms waiting for " +
                    "${jobs.count { !it.isCompleted }} generation job(s) in $conversationId",
            )
        }
    }

    var ownershipDenied = false
    var lateJobs: List<Job> = emptyList()
    convMutex.withLock {
        val active = activeSession() ?: return@withLock
        val ownedNow = synchronized(active) {
            val unhydratedRestartNow = isUnhydratedRestartEmptySession(
                hydrated = active.hydrated,
                messageCount = active.state.value.messageNodes.size,
                currentJob = active.getJob(),
                activeJobCount = active.activeGenerationJobs().size,
                activeTurnOwnerToken = active.activeTurnOwnerToken,
            )
            when {
                telegramOwnedStop != null -> shouldStopOwnedConversation(
                    conversationId = conversationId,
                    ownedJob = telegramOwnedStop.ownedJob,
                    currentJob = active.getJob(),
                    activeTurnOrigin = active.activeTurnOrigin,
                    activeTurnTelegramChatId = active.activeTurnTelegramChatId,
                    requestingTelegramChatId = telegramOwnedStop.requestingTelegramChatId,
                    activeTurnOwnerToken = active.activeTurnOwnerToken,
                    allowUnhydratedRestartPendingCleanup = unhydratedRestartNow,
                )
                expectedTurnOwnerToken != null ->
                    shouldStopGenerationForOwner(expectedTurnOwnerToken, active.activeTurnOwnerToken)
                else -> true
            }
        }
        if (!ownedNow) {
            ownershipDenied = true
            onOwnershipDenied()
            return@withLock
        }
        if (!ownerScoped && (active !== session || active.generationNumber != stoppedGeneration)) {
            // An untargeted stop must not cancel a brand-new turn started after Stop was tapped.
            return@withLock
        }
        if (ownerScoped) {
            if (active !== session || active.activeTurnOwnerToken != stoppedOwnerToken) {
                // A newer turn (even from the same chat, with a fresh per-turn owner token) was
                // started after the snapshot. Stop already cancelled the snapshot turn; never
                // let its late pass cancel or clean up the newer turn.
                return@withLock
            }
            val cancelledNow = synchronized(active) { active.cancelJobs() }
            lateJobs = cancelledNow.filter { it !in jobs && !it.isCompleted }
        }
        cleanupPendingTools(active)
    }
    if (lateJobs.isNotEmpty()) {
        val lateJoined = if (timeoutMillis > 0L) {
            withTimeoutOrNull(timeoutMillis) { lateJobs.joinAll() } != null
        } else {
            lateJobs.joinAll()
            true
        }
        if (!lateJoined) {
            Log.w(
                TAG,
                "stopGeneration timed out after ${timeoutMillis}ms waiting for late " +
                    "${lateJobs.count { !it.isCompleted }} generation job(s) in $conversationId",
            )
        }
        allJoined = allJoined && lateJoined
    }
    return StopGenerationCoreOutcome(ownershipDenied = ownershipDenied, allJoined = allJoined)
}

/**
 * Cancels a just-registered approval-resume job when the caller became disallowed (service
 * shutdown, revocation/epoch bump) between creating the job and publishing it via setJob.
 */
internal fun cancelResumeJobWhenDisallowed(
    job: Job,
    isResumeStillAllowed: () -> Boolean,
): Boolean {
    if (isResumeStillAllowed()) return false
    runCatching { job.cancel() }
    return true
}

internal enum class SteerMessageDecision {
    SteerActiveJob,
    FallbackSend,
    NotGenerating,
    PendingApproval,
}

/**
 * Decides how [ChatService.steerMessage] may deliver a mid-generation message. Steering is only
 * allowed into a genuinely active, non-paused generation job. A conversation paused on a pending
 * tool approval/escalation must NEVER fall through to a fresh `sendMessage` turn: that turn's
 * interrupted-pending-tool cleanup would cancel the Pending tool and orphan its escalation.
 */
internal fun decideSteerMessage(
    hasActiveGenerationJob: Boolean,
    hasPendingApproval: Boolean,
    fallbackToSend: Boolean,
): SteerMessageDecision = when {
    hasActiveGenerationJob && !hasPendingApproval -> SteerMessageDecision.SteerActiveJob
    hasPendingApproval -> SteerMessageDecision.PendingApproval
    fallbackToSend -> SteerMessageDecision.FallbackSend
    else -> SteerMessageDecision.NotGenerating
}

/**
 * Persists a ChatScope/Always approval grant on an independent NonCancellable coroutine so a
 * rapid second tap or stop cannot drop it. Callers that immediately resume generation must
 * join the returned job first: the resumed turn snapshots tool-approval state, and DataStore
 * writes are only guaranteed visible after completion.
 */
internal fun launchApprovalScopeGrant(
    scope: CoroutineScope,
    conversationId: Uuid,
    toolName: String,
    approvalScope: ChatService.ApprovalScope,
    preferences: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences,
): Job? {
    if (approvalScope == ChatService.ApprovalScope.Once) return null
    return scope.launch(NonCancellable) {
        runCatching {
            when (approvalScope) {
                ChatService.ApprovalScope.ChatScope ->
                    me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.grantForChat(conversationId, toolName)
                ChatService.ApprovalScope.Always -> preferences.grantAlways(toolName)
                ChatService.ApprovalScope.Once -> Unit
            }
        }.onFailure { Log.w(TAG, "approval grant write failed", it) }
    }
}

/**
 * Shared session classification for the normal generation path and `rerunTool`. Keeping both
 * paths on one policy prevents reruns from falling back to legacy per-assistant tools or
 * bypassing capability-pack/MCP gating when a conversation has no TaskSession row in Bot mode.
 */
internal data class SessionToolPolicy(
    val sessionKind: SessionKind?,
    val isMainBotSession: Boolean,
    val isScratchpadSession: Boolean,
    val isBotUnscopedSession: Boolean,
    val activeTaskSession: TaskSession?,
) {
    val usesPackTools: Boolean
        get() = activeTaskSession != null || isScratchpadSession || isBotUnscopedSession
}

internal fun resolveSessionToolPolicy(
    conversationId: Uuid,
    row: TaskSession?,
    botModeMigrated: Boolean,
): SessionToolPolicy {
    val sessionKind = row?.sessionKind
    // MAIN_BOT is not only the pinned phone/Telegram thread: explicit Web-created Main Bot
    // conversations also carry a MAIN_BOT session row so they keep the full Main Bot surface
    // (orchestration/memory/prompt) instead of falling into the strict-empty unscoped path.
    val isMainBotSession = conversationId == MAIN_BOT_CONVERSATION_ID ||
        sessionKind == SessionKind.MAIN_BOT
    val isScratchpadSession = sessionKind == SessionKind.SCRATCHPAD
    val activeTaskSession = row?.takeIf { it.sessionKind == SessionKind.TASK }
    val isBotUnscopedSession = botModeMigrated && sessionKind == null && !isMainBotSession
    return SessionToolPolicy(
        sessionKind = sessionKind,
        isMainBotSession = isMainBotSession,
        isScratchpadSession = isScratchpadSession,
        isBotUnscopedSession = isBotUnscopedSession,
        activeTaskSession = activeTaskSession,
    )
}

private val UNATTENDED_TASK_TRIGGERS = setOf(
    TaskTriggerSource.CRON,
    TaskTriggerSource.WORKFLOW,
    TaskTriggerSource.EXTERNAL,
)

/**
 * Whether the current LLM turn has no interactive approval/UI channel.
 *
 * `markBrowserHeadless` alone does NOT imply unattended: Telegram and user-dispatched Task
 * sessions keep an approval channel and must stay interactive for MCP egress/stdio policy.
 * `mark()` conversations (sub-agents, skill tests, memory curation) auto-approve and are
 * unattended; autonomous Task sessions triggered by Cron/Workflow/External automation are
 * unattended even when the worker only acquired the browser-headless token (Cron LLM runs use
 * `markBrowserHeadless` with `shouldAutoApprove=false`). MCP egress/stdio policy keys off this
 * flag.
 */
internal fun resolveSessionUnattended(
    conversationId: Uuid,
    activeTaskSession: TaskSession?,
): Boolean {
    if (me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId)) return true
    val trigger = activeTaskSession?.triggerSource ?: return false
    return trigger in UNATTENDED_TASK_TRIGGERS
}

/**
 * Resolves live effective capability packs for a session:
 * - scratchpad: global enabled packs;
 * - Bot-mode unscoped session (non-main, no TaskSession row): strict empty set;
 * - engine-tracked task: caller-supplied live authorized packs (already includes one-time
 *   exceptions and immediate global revocation);
 * - untracked task (e.g. after restart): `(grantedPacks ∩ liveGlobal) ∪ oneTimeExceptionPacks`.
 */
internal fun resolveEffectivePacksForSession(
    policy: SessionToolPolicy,
    liveGlobalEnabledPacks: Set<CapabilityPack>,
    liveTrackedAuthorizedPacks: Set<CapabilityPack>? = null,
): Set<CapabilityPack> {
    if (policy.isScratchpadSession) return liveGlobalEnabledPacks
    if (policy.isBotUnscopedSession) return emptySet()
    if (liveTrackedAuthorizedPacks != null) return liveTrackedAuthorizedPacks
    val task = policy.activeTaskSession ?: return emptySet()
    return (task.grantedPacks intersect liveGlobalEnabledPacks) union task.oneTimeExceptionPacks
}

internal fun allowsWorkspaceToolsForPolicy(policy: SessionToolPolicy, packs: Set<CapabilityPack>?): Boolean = when {
    policy.usesPackTools -> packs != null && CapabilityPack.WORKSPACE in packs
    policy.isMainBotSession -> false
    else -> true
}

internal fun allowsMcpToolsForPolicy(policy: SessionToolPolicy, packs: Set<CapabilityPack>?): Boolean = when {
    policy.usesPackTools -> packs != null && CapabilityPack.PRIVACY_EXTERNAL in packs
    policy.isMainBotSession -> false
    else -> true
}

internal data class DynamicTaskPackDelta(
    val addedPacks: Set<CapabilityPack>,
    val removedPacks: Set<CapabilityPack>,
)

internal fun resolveDynamicTaskPackDelta(
    initialPacks: Set<CapabilityPack>,
    currentPacks: Set<CapabilityPack>,
): DynamicTaskPackDelta = DynamicTaskPackDelta(
    addedPacks = currentPacks - initialPacks,
    removedPacks = initialPacks - currentPacks,
)

/**
 * Pure gate for the dynamic WORKSPACE-revocation fallback: only when the task just lost
 * WORKSPACE while the global pack remains enabled, the task is still active, and the bound
 * workspace is READY does the scratch shell become available. Global WORKSPACE off stays
 * fail-closed (see [CapabilityPackCatalog.scratchShellAvailable]).
 */
internal fun shouldProvideScratchFallbackAfterPackChange(
    delta: DynamicTaskPackDelta,
    isActiveTask: Boolean,
    globalEnabledPacks: Set<CapabilityPack>,
    currentPacks: Set<CapabilityPack>,
    boundWorkspaceReady: Boolean,
): Boolean = CapabilityPack.WORKSPACE in delta.removedPacks &&
    CapabilityPackCatalog.scratchShellAvailable(
        isActiveTask = isActiveTask,
        globalEnabledPacks = globalEnabledPacks,
        effectiveTaskPacks = currentPacks,
        boundWorkspaceReady = boundWorkspaceReady,
    )

internal fun createForkConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    workspaceCwd = source.workspaceCwd,
    folderId = source.folderId,
)

/**
 * Builds the TaskSession row that preserves a fork's source session kind:
 * - SCRATCHPAD: keep strict privacy isolation (empty capability packs, terminal row);
 * - MAIN_BOT (pinned fixed id or an existing MAIN_BOT row): new random-id Main Bot conversation
 *   must still resolve as Main Bot, not as a strict-empty unscoped Bot session. Mirrors
 *   `webConversationSessionRow` fields (global packs, BALANCED tier, resolved model, direct
 *   deliverable presentation, running status);
 * - any ordinary/legacy conversation without one of those kinds: no row (never mis-tag).
 */
internal fun createForkTaskSessionRow(
    sourceConversation: Conversation,
    sourceTaskSession: TaskSession?,
    forkConversation: Conversation,
    settings: Settings?,
    nowMs: Long = System.currentTimeMillis(),
): TaskSession? {
    val sourceKind = sourceTaskSession?.sessionKind
    val isMainBotSource = sourceConversation.id == MAIN_BOT_CONVERSATION_ID ||
        sourceKind == SessionKind.MAIN_BOT
    return when {
        sourceKind == SessionKind.SCRATCHPAD && sourceTaskSession != null -> TaskSession(
            conversationId = forkConversation.id,
            parentConversationId = sourceTaskSession.parentConversationId,
            agentRunId = null,
            sessionKind = SessionKind.SCRATCHPAD,
            triggerSource = TaskTriggerSource.USER_DISPATCH,
            title = forkConversation.title.ifBlank { sourceTaskSession.title },
            modelTier = sourceTaskSession.modelTier,
            resolvedModelId = sourceTaskSession.resolvedModelId,
            grantedPacks = emptySet(),
            presentationMode = sourceTaskSession.presentationMode,
            status = TaskSessionStatus.SUCCEEDED,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            finishedAtMs = nowMs,
        )
        isMainBotSource -> {
            val effectiveSettings = settings ?: return null
            TaskSession(
                conversationId = forkConversation.id,
                parentConversationId = null,
                agentRunId = null,
                sessionKind = SessionKind.MAIN_BOT,
                triggerSource = TaskTriggerSource.USER_DISPATCH,
                title = forkConversation.title.ifBlank {
                    sourceConversation.title.ifBlank { sourceTaskSession?.title.orEmpty() }
                },
                modelTier = ModelTier.BALANCED,
                resolvedModelId = CapabilityPackCatalog.resolveModelId(
                    settings = effectiveSettings,
                    tier = ModelTier.BALANCED,
                ),
                grantedPacks = effectiveSettings.enabledCapabilityPacks,
                oneTimeExceptionPacks = emptySet(),
                presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                status = TaskSessionStatus.RUNNING,
                workspaceCwd = forkConversation.workspaceCwd,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            )
        }
        else -> null
    }
}

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

enum class ChatErrorSolution {
    CheckFastModelSettings,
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

/** Aux-generation kind tracked by [AuxJobRegistry]. */
internal enum class AuxJobKind { TITLE, SUGGESTION }

/**
 * Tracks the in-flight title/suggestion job per (conversation, kind) so a burst of aux
 * generations can't pile up against the same llama.cpp server slot and evict the main
 * conversation's cached prompt prefix. [launch] cancels-and-replaces any previous job
 * registered for the same key; [cancelAll] cancels every job for one conversation without
 * touching another conversation's. Jobs deregister themselves on completion (success,
 * failure, or cancellation) so the map never accumulates entries for finished work.
 * Extracted as a small dependency-free class so this is unit-testable without an Android
 * runtime or a constructed [ChatService].
 */
internal class AuxJobRegistry {
    private val jobs = ConcurrentHashMap<Pair<Uuid, AuxJobKind>, Job>()

    fun launch(
        scope: CoroutineScope,
        conversationId: Uuid,
        kind: AuxJobKind,
        block: suspend () -> Unit,
    ): Job {
        val key = conversationId to kind
        jobs[key]?.cancel()
        // LAZY-start + register-before-start (mirrors ConversationSession.setJob) so the
        // completion handler below can never fire before the job is in the map.
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        job.invokeOnCompletion { jobs.remove(key, job) }
        jobs[key] = job
        job.start()
        return job
    }

    fun cancelAll(conversationId: Uuid) {
        jobs.keys
            .filter { it.first == conversationId }
            .forEach { key -> jobs[key]?.cancel() }
    }

    /** True while a job is registered for this key. Test-observability hook for the
     *  deregister-on-completion guarantee [launch] documents. */
    internal fun isTracked(conversationId: Uuid, kind: AuxJobKind): Boolean =
        jobs.containsKey(conversationId to kind)
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val generationLoop: GenerationLoop,
    private val translationHandler: TranslationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val localTools: LocalTools,
    private val chatToolFactory: ChatToolFactory,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val toolApprovalPreferences: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences,
    private val autoApprovalPolicy: me.rerere.rikkahub.data.ai.approval.AutoApprovalPolicy,
    private val workspaceRepository: WorkspaceRepository,
    private val folderRepository: FolderRepository,
    private val taskSessionRepository: me.rerere.rikkahub.data.repository.TaskSessionRepository? = null,
    private val taskArtifactRepository: me.rerere.rikkahub.data.repository.TaskArtifactRepository? = null,
    private val taskSessionEngine: me.rerere.rikkahub.data.bot.TaskSessionEngine? = null,
    private val taskEscalationCoordinator: me.rerere.rikkahub.data.bot.TaskEscalationCoordinator? = null,
    private val coreMemoryStore: me.rerere.rikkahub.data.bot.CoreMemoryStore? = null,
    private val contextArchiveStore: ContextArchiveStore? = null,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    // Tier 1 MicroCompact lightweight per-conversation metrics (NEVER retains UIMessage lists; bounded & evicted).
    private val _microCompactMetrics = MutableStateFlow<Map<Uuid, me.rerere.rikkahub.data.ai.MicroCompactMetrics>>(emptyMap())
    val microCompactMetrics: StateFlow<Map<Uuid, me.rerere.rikkahub.data.ai.MicroCompactMetrics>> = _microCompactMetrics.asStateFlow()
    private val microCompactWatermarks = ConcurrentHashMap<Uuid, Uuid>()
    private val shadowCompactionJobs = ConcurrentHashMap<Uuid, Job>()

    private fun recordMicroCompactMetrics(
        conversationId: Uuid,
        metrics: me.rerere.rikkahub.data.ai.MicroCompactMetrics,
    ) {
        val current = _microCompactMetrics.value
        val next = LinkedHashMap<Uuid, me.rerere.rikkahub.data.ai.MicroCompactMetrics>(current.size + 1)
        current.forEach { (k, v) -> if (k != conversationId) next[k] = v }
        next[conversationId] = metrics
        while (next.size > 32) {
            val oldest = next.keys.firstOrNull() ?: break
            next.remove(oldest)
        }
        _microCompactMetrics.value = next
    }

    private fun clearMicroCompactState(conversationId: Uuid) {
        microCompactWatermarks.remove(conversationId)
        if (_microCompactMetrics.value.containsKey(conversationId)) {
            _microCompactMetrics.value = _microCompactMetrics.value - conversationId
        }
    }

    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val scratchShells = ConcurrentHashMap<Uuid, TaskScratchShell>()
    private val scratchShellCloser = DeferredJobCloser<TaskScratchShell>(appScope) { shell ->
        withContext(Dispatchers.IO) {
            runCatching { shell.close() }.onFailure { Log.w(TAG, "Task shell cleanup failed", it) }
        }
    }

    internal suspend fun closeTaskScratchShell(
        id: Uuid,
        expectedTurnOwnerToken: String? = null,
        waitForJobs: List<Job> = emptyList(),
    ) {
        val session = sessions[id]
        if (expectedTurnOwnerToken != null) {
            // An old turn that timed out and later unwinds must not delete a newly resumed
            // turn's scratch shell; only close when the session still belongs to this turn.
            if (session != null && session.activeTurnOwnerToken != expectedTurnOwnerToken) return
        }
        // Detach from the per-conversation map immediately so an immediate resume creates a
        // fresh shell instead of racing tools against the retiring one.
        val shell = scratchShells.remove(id) ?: return
        val activeJobs = buildList {
            session?.activeGenerationJobs()?.filterTo(this) { !it.isCompleted }
            waitForJobs.filterTo(this) { !it.isCompleted && it !in this }
        }
        scratchShellCloser.closeNowOrAfter(shell, activeJobs)
    }

    private fun scratchTmpExporterFor(conversationId: Uuid): suspend (String, java.io.OutputStream) -> Unit =
        { rootfsPath, out ->
            val shell = scratchShells[conversationId]
                ?: error("No temporary scratch shell active for task: $conversationId")
            withContext(Dispatchers.IO) {
                shell.exportGuestTmpFile(rootfsPath, out)
            }
        }

    private suspend fun loadConversationLiveOrPersisted(targetId: Uuid): Conversation? {
        val live = runCatching { getConversationFlow(targetId).value }
            .getOrNull()
            ?.takeIf { it.messageNodes.isNotEmpty() }
        return live ?: conversationRepo.getConversationById(targetId)
    }
    private val _sessionsVersion = MutableStateFlow(0L)
    private val prefixCache = me.rerere.rikkahub.data.ai.ConversationPrefixCache()

    // Title/suggestion aux-generation jobs, keyed per conversation - see AuxJobRegistry.
    private val auxJobs = AuxJobRegistry()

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

    private val compactionMutexes = ConcurrentHashMap<Uuid, Mutex>()
    // The archive journal and shadow jobs outlive the in-memory chat session.
    private val mainCompactionMutex = Mutex()
    private fun compactionMutexFor(conversationId: Uuid): Mutex =
        if (ContextArchiver.ownsArchive(conversationId)) mainCompactionMutex
        else compactionMutexes.getOrPut(conversationId) { Mutex() }

    /** Serialises full conversation rewrites, including periodic streaming snapshots. */
    private val persistenceMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private fun persistenceMutexFor(conversationId: Uuid): Mutex =
        persistenceMutexes.getOrPut(conversationId) { Mutex() }

    /**
     * A monotonically increasing marker lets a flush tell whether a newer stream chunk arrived
     * while the Room transaction was in progress. Removing only the marker we observed avoids
     * dropping that newer dirty state.
     */
    private val streamingPersistenceSequence = AtomicLong(0L)
    private val pendingStreamingPersistence = ConcurrentHashMap<Uuid, Long>()
    private val streamingPersistScheduler = StreamingPersistScheduler(
        scope = appScope,
        intervalMs = STREAMING_PERSIST_INTERVAL_MS,
        persist = { conversationId ->
            persistStreamingStateNow(conversationId)
        },
    )

    // This starts before the chat coroutine is dispatched, so a user can background the app
    // immediately after pressing Send without racing the foreground-service promotion.
    private val foregroundWorkTracker = ForegroundWorkTracker(
        onFirstAcquire = { ChatGenerationForegroundService.start(context) },
        onLastRelease = { ChatGenerationForegroundService.stop(context) },
    )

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
    private data class LiveUpdate(val postedAt: Long, val status: String)
    private val liveUpdates = ConcurrentHashMap<Uuid, LiveUpdate>()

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
            session.hydrated = true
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

    enum class TurnOrigin { APP, TELEGRAM, CRON, TASK, EXTERNAL }

    data class GenerationCompletionEvent(
        val conversationId: Uuid,
        val origin: TurnOrigin = TurnOrigin.APP,
        val telegramChatId: Long? = null,
        val replyToMessageId: Long? = null,
        val assistantMessageId: Uuid? = null,
        val sourceTaskId: Uuid? = null,
        val deliveredArtifactIds: Set<String> = emptySet(),
    )

    /** Returns the active turn's Telegram routing (`telegramChatId` to `replyToMessageId`), or nulls for phone turns. */
    fun activeTurnRouting(conversationId: Uuid): Pair<Long?, Long?> {
        val session = sessions[conversationId] ?: return null to null
        return if (session.activeTurnOrigin == TurnOrigin.TELEGRAM) {
            session.activeTurnTelegramChatId to session.activeTurnReplyToMessageId
        } else {
            null to null
        }
    }

    /** Clears the per-turn system addendum on [conversationId] if it matches [expectedAddendum] (or unconditionally if null). */
    fun clearTurnAddendum(conversationId: Uuid, expectedAddendum: String? = null) {
        val session = sessions[conversationId] ?: return
        if (expectedAddendum == null || session.activeTurnAddendum == expectedAddendum) {
            session.activeTurnAddendum = null
        }
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    private val _generationCompletionEvents = MutableSharedFlow<GenerationCompletionEvent>(extraBufferCapacity = 32)
    val generationCompletionEvents: SharedFlow<GenerationCompletionEvent> = _generationCompletionEvents.asSharedFlow()

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> {
                _isForeground.value = true
                // Returning to the foreground is a good point to drop idle sockets that may
                // have gone stale while the process was backgrounded/dozing. OkHttp 5.x only
                // closes connections without active calls, so in-flight SSE streams are safe.
                NetworkChangeMonitor.evictIdleConnections("foreground_resume")
                liveUpdates.keys.toList().forEach(::cancelLiveUpdateNotification)
            }
            Lifecycle.Event.ON_STOP -> {
                _isForeground.value = false
                // A user leaving the app does not cancel AppScope generation. Flush the latest
                // in-memory stream state while the process is still alive so returning to the
                // conversation (or an imminent process kill) never falls behind the UI.
                appScope.launch(Dispatchers.IO) {
                    runCatching { flushStreamingPersistence() }
                        .onFailure { Log.w(TAG, "flushStreamingPersistence on stop failed", it) }
                }
            }
            else -> {}
        }
    }

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        // Per-chat slots are process-local. Remove only old ongoing previews, not completion,
        // approval, or foreground-service notifications, after an abrupt process death.
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return@launch
                val activeLiveIds = liveUpdates.keys.mapTo(HashSet()) { getLiveUpdateNotificationId(it) }
                manager.activeNotifications.forEach { entry ->
                    if (entry.isOngoing && entry.notification.channelId == CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID &&
                        entry.id > 10_000 && entry.id !in activeLiveIds
                    ) {
                        manager.cancel(entry.id)
                    }
                }
            }.onFailure { Log.w(TAG, "Unable to clear stale chat previews", it) }
        }
    }

    fun cleanup() = runCatching {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
        sessionMutexes.clear()
        compactionMutexes.clear()
        persistenceMutexes.clear()
        pendingStreamingPersistence.clear()
        streamingPersistScheduler.clear()
    }.onFailure {
        // Don't let a teardown hiccup escape, but don't swallow it silently either —
        // a failure here can leave the lifecycle observer registered (slow leak).
        Log.w(TAG, "cleanup failed", it)
    }

    // ---- Session 管理 ----

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        return sessions.computeIfAbsentInstalled(
            key = conversationId,
            create = {
                // Never initialize a session from the uninitialized dummy placeholder; use the
                // pinned default assistant until the persisted settings load/hydration arrives.
                val settings = settingsStore.settingsFlow.value.takeIf { !it.init }
                val initialAssistantId = settings
                    ?.let { resolveConversationAssistant(it, conversationId, null).id }
                    ?: DEFAULT_ASSISTANT_ID
                ConversationSession(
                    id = conversationId,
                    initial = Conversation.ofId(
                        id = conversationId,
                        assistantId = initialAssistantId
                    ),
                    scope = appScope,
                    onIdle = { removeSession(it) },
                    onGenerationFinished = { id, cause ->
                        val session = sessions[id]
                        if (cause != null) session?.messageQueue?.pause()
                        if (session?.state?.value?.currentMessages?.any { message ->
                                message.parts.any { it is UIMessagePart.Tool && it.isPending }
                            } == true) {
                            session.messageQueue.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
                        }
                        appScope.launch { dispatchNextQueuedMessage(id) }
                    },
                )
            },
            onInstalled = {
                _sessionsVersion.update { version -> version + 1 }
                Log.i(TAG, "createSession: $conversationId (total: ${sessions.size})")
            },
        )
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
            compactionMutexes.remove(conversationId)
            clearMicroCompactState(conversationId)
            if (!pendingStreamingPersistence.containsKey(conversationId)) {
                persistenceMutexes.remove(conversationId)
                streamingPersistScheduler.forget(conversationId)
            }
            _sessionsVersion.update { version -> version + 1 }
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
        compactionMutexes.remove(conversationId)
        clearMicroCompactState(conversationId)
        pendingStreamingPersistence.remove(conversationId)
        streamingPersistScheduler.forget(conversationId)
        persistenceMutexes.remove(conversationId)
        _sessionsVersion.update { version -> version + 1 }
        Log.i(TAG, "dropSession: $conversationId (remaining: ${sessions.size})")
    }

    /** Drain all writers before removing the row; otherwise the next streaming save inserts it again. */
    suspend fun deleteHistoryConversation(conversation: Conversation) {
        val id = conversation.id
        if (id == me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID) return
        sessions[id]?.messageQueue?.pause()
        if (taskSessionRepository?.getById(id)?.status?.isActive == true) taskSessionEngine?.cancelTask(id)
        auxJobs.cancelAll(id)
        sessions[id]?.cancelJobs()?.forEach { it.join() }
        shadowCompactionJobs.remove(id)?.cancelAndJoin()
        persistenceMutexFor(id).withLock {
            pendingStreamingPersistence.remove(id)
            streamingPersistScheduler.forget(id)
            conversationRepo.deleteConversation(conversation)
            dropSession(id)
        }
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

    /**
     * Like [launchWithConversationReference], but goes through [auxJobs] so launching this
     * [kind] for [conversationId] again cancels-and-replaces the previous one, and a new main
     * generation can cancel every aux job for that conversation via [AuxJobRegistry.cancelAll].
     */
    private fun launchAuxJob(
        conversationId: Uuid,
        kind: AuxJobKind,
        block: suspend () -> Unit,
    ): Job = auxJobs.launch(appScope, conversationId, kind) {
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

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        conversationGenerationJobFlow(sessions, _sessionsVersion, conversationId)

    fun visibleGenerationJobFlow(conversationId: Uuid): Flow<Job?> = _sessionsVersion
        .flatMapLatest { sessions[conversationId]?.visibleJob ?: flowOf(null) }
        .distinctUntilChanged()

    private val emptyWaitingTasksFlow =
        MutableStateFlow<me.rerere.rikkahub.data.bot.WaitingTasksState?>(null).asStateFlow()

    internal fun currentGenerationJob(conversationId: Uuid): Job? = sessions[conversationId]?.getJob()

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        return getOrCreateSession(conversationId).processingStatus
    }

    fun getWaitingForTasksFlow(conversationId: Uuid): StateFlow<me.rerere.rikkahub.data.bot.WaitingTasksState?> {
        return taskSessionEngine?.observeWaitingTasks(conversationId) ?: emptyWaitingTasksFlow
    }

    fun hasPendingSteer(conversationId: Uuid): Boolean =
        sessions[conversationId]?.hasPendingSteer() == true

    internal fun discardQueuedTaskCompletion(conversationId: Uuid, taskId: Uuid) {
        val queue = sessions[conversationId]?.messageQueue ?: return
        val toRemove = queue.state.value.messages
            .filter { it.sourceTaskId == taskId && it.origin == TurnOrigin.TASK }
            .map { it.id }
        toRemove.forEach { queue.remove(it) }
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

    private fun launchGenerationJob(
        keepAliveInBackground: Boolean = true,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        return foregroundWorkTracker.launchLazy(appScope) {
            awaitForegroundWorkReady()
            block()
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
                val assistant = resolveConversationAssistant(currentSettings, conversationId, null)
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
            val botMode = settingsStore.awaitLoadedSettings().botModeMigrated
            // In single-Main-Bot mode, opening a legacy conversation from History must NOT hijack
            // the global current assistant (otherwise Bot profile avatar, memory screen, and fallback
            // model silently point at the legacy assistant).
            if (!botMode || conversationId == me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID) {
                settingsStore.updateAssistant(assistantToSelect)
            }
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
        origin: TurnOrigin = TurnOrigin.APP,
        telegramChatId: Long? = null,
        replyToMessageId: Long? = null,
        sourceTaskId: Uuid? = null,
        deliveredArtifactIds: Set<String> = emptySet(),
        systemAddendum: String? = null,
        turnOwnerToken: String? = null,
    ): CompletableDeferred<SendMessageResult> = startMessageTurn(
        conversationId = conversationId,
        content = content,
        answer = answer,
        trustedUserIntent = ChatComposerSubmission.takeUserIntent(content),
        origin = origin,
        telegramChatId = telegramChatId,
        replyToMessageId = replyToMessageId,
        sourceTaskId = sourceTaskId,
        deliveredArtifactIds = deliveredArtifactIds,
        systemAddendum = systemAddendum,
        turnOwnerToken = turnOwnerToken,
    ).result

    /**
     * P1-13 & P0-03: Safely delivers a background task completion / escalation event to
     * [conversationId] without cancelling an active user turn, preserving exact routing metadata
     * (`origin`, `telegramChatId`, `replyToMessageId`, `sourceTaskId`, `deliveredArtifactIds`)
     * whether delivered immediately or queued behind an active turn.
     */
    fun enqueueTaskEvent(
        conversationId: Uuid,
        text: String,
        origin: TurnOrigin = TurnOrigin.TASK,
        telegramChatId: Long? = null,
        replyToMessageId: Long? = null,
        sourceTaskId: Uuid? = null,
        deliveredArtifactIds: Set<String> = emptySet(),
    ) {
        val parts = listOf(UIMessagePart.Text(text))
        val session = getOrCreateSession(conversationId)
        val hasPendingTool = session.state.value.messageNodes.any { node ->
            node.currentMessage.parts.any { it is UIMessagePart.Tool && it.isPending }
        }
        if (session.isGenerating || hasPendingTool) {
            session.messageQueue.enqueue(
                parts = parts,
                origin = origin,
                telegramChatId = telegramChatId,
                replyToMessageId = replyToMessageId,
                sourceTaskId = sourceTaskId,
                deliveredArtifactIds = deliveredArtifactIds,
            )
            dispatchNextQueuedMessage(conversationId)
        } else {
            startMessageTurn(
                conversationId = conversationId,
                content = parts,
                answer = true,
                origin = origin,
                telegramChatId = telegramChatId,
                replyToMessageId = replyToMessageId,
                sourceTaskId = sourceTaskId,
                deliveredArtifactIds = deliveredArtifactIds,
            )
        }
    }

    /** Lets a scheduled worker or Telegram handler stop/track only the generation turn it started. */
    internal fun startMessageTurn(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        trustedUserIntent: String = "",
        emitGenerationDone: Boolean = true,
        origin: TurnOrigin = TurnOrigin.APP,
        telegramChatId: Long? = null,
        replyToMessageId: Long? = null,
        sourceTaskId: Uuid? = null,
        deliveredArtifactIds: Set<String> = emptySet(),
        systemAddendum: String? = null,
        turnOwnerToken: String? = null,
    ): SendMessageTurn {
        val result = CompletableDeferred<SendMessageResult>()
        if (content.isEmptyInputMessage()) {
            // Nothing was launched — surface the empty input as a failure so awaiters
            // (cron) don't treat a no-op as a silent success.
            result.complete(SendMessageResult(success = false, errorMessage = "empty input message"))
            return SendMessageTurn(result, job = null, userNodeId = null)
        }

        val session = getOrCreateSession(conversationId)
        // Every new main turn — direct send, queue dispatch, task event, Web/Telegram/cron —
        // invalidates in-flight title/suggestion jobs for this conversation. Their results are
        // field-level updates now, but cancelling avoids stale chips/titles against the new turn.
        auxJobs.cancelAll(conversationId)
        val assignedUserNodeId = Uuid.random()
        val resumes = TurnResumes()
        var previousJob: Job? = null

        val job = launchGenerationJob(keepAliveInBackground = answer) {
            try {
                // Join the displaced predecessor AND acquire the per-session sendExecutionMutex
                // so even 3+ rapid sends (where an unstarted middle job cancels instantly) can
                // never overlap with an earlier turn still unwinding its cancellation.
                runCatching { previousJob?.join() }
                session.sendExecutionMutex.withLock {
                    finishInterruptedPendingTools(conversationId)

                    // Bind per-turn origin & channel addendum atomically for THIS turn only so
                    // phone turns NEVER inherit a prior Telegram identity or chat_id.
                    session.activeTurnOrigin = origin
                    session.activeTurnTelegramChatId = telegramChatId
                    session.activeTurnReplyToMessageId = replyToMessageId
                    session.activeTurnAddendum = systemAddendum
                    session.activeTurnResumes = resumes
                    session.pendingDelivery = null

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
                    val assistant = resolveConversationAssistant(
                        settings,
                        conversationId,
                        currentConversation.assistantId,
                    )
                    val processedContent = preprocessUserInputParts(content, assistant)

                    // 添加消息到列表
                    val isScratchpad = runCatching {
                        taskSessionRepository?.getById(conversationId)?.sessionKind == SessionKind.SCRATCHPAD
                    }.getOrDefault(false)
                    var derivedScratchpadTitle: String? = null
                    val userNode = UIMessage(
                        role = MessageRole.USER,
                        parts = processedContent,
                    ).toMessageNode().copy(id = assignedUserNodeId)
                    val withUser = mutexFor(conversationId).withLock {
                        transitionSessionState(session) { base ->
                            val nextTitle = if (isScratchpad && isUnsetScratchpadTitle(base.title)) {
                                scratchpadTitleFromParts(processedContent)?.also {
                                    derivedScratchpadTitle = it
                                } ?: base.title
                            } else {
                                base.title
                            }
                            base.copy(
                                title = nextTitle,
                                messageNodes = base.messageNodes + userNode,
                            )
                        }
                        saveConversation(conversationId, getConversationFlow(conversationId).value)
                        getConversationFlow(conversationId).value
                    }
                    derivedScratchpadTitle?.let { title ->
                        runCatching { taskSessionRepository?.updateTitle(conversationId, title) }
                    }
                    val existingAssistantIds = withUser.currentMessages
                        .filter { it.role == MessageRole.ASSISTANT }
                        .map { it.id }
                        .toSet()

                    // Phase 16 — fast-path router. If the assistant has it enabled and the user's
                    // message matches a deterministic intent, run the matching tool and inject the
                    // result as a synthetic assistant message — skipping the LLM entirely.
                    // Conservative: any match failure (tool throws, no result) falls back to the
                    // normal LLM path. Headless conversations and non-text messages are skipped.
                    val routedHandled = if (answer)
                        tryFastPathRoute(conversationId, processedContent, assistant, trustedUserIntent)
                    else false

                    // 开始补全 — only if router didn't handle the turn
                    val generationError = if (answer && !routedHandled) {
                        handleMessageComplete(conversationId, trustedUserIntent = trustedUserIntent)
                    } else null

                    val latestMessages = getConversationFlow(conversationId).value.currentMessages
                    val hasPendingToolAfter = latestMessages
                        .lastOrNull()?.getTools()?.any { it.isPending } == true
                    val producedAssistantMessageId = latestMessages
                        .lastOrNull { it.role == MessageRole.ASSISTANT && it.id !in existingAssistantIds }
                        ?.id
                    if (!hasPendingToolAfter) {
                        session.activeTurnAddendum = null
                        me.rerere.rikkahub.data.ai.config.AppConfigSession.clearSetupTurn(conversationId)
                    }
                    if (emitGenerationDone && generationError == null && hasPendingToolAfter) {
                        session.pendingDelivery = GenerationCompletionEvent(
                            conversationId = conversationId, origin = origin, telegramChatId = telegramChatId,
                            replyToMessageId = replyToMessageId, sourceTaskId = sourceTaskId,
                            deliveredArtifactIds = deliveredArtifactIds,
                        )
                    }
                    if (emitGenerationDone && !hasPendingToolAfter) {
                        _generationDoneFlow.emit(conversationId)
                        if (generationError == null && producedAssistantMessageId != null) _generationCompletionEvents.emit(
                            GenerationCompletionEvent(
                                conversationId = conversationId,
                                origin = origin,
                                telegramChatId = telegramChatId,
                                replyToMessageId = replyToMessageId,
                                assistantMessageId = producedAssistantMessageId,
                                sourceTaskId = sourceTaskId,
                                deliveredArtifactIds = deliveredArtifactIds,
                            )
                        )
                    }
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
                    result.complete(
                        SendMessageResult(
                            success = false,
                            errorMessage = "cancelled: ${e.message}",
                            cancelled = true,
                        )
                    )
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
        synchronized(session) {
            previousJob = session.getJob()
            // Stamp turn ownership AND origin/chat routing under the same monitor that publishes
            // the job, so an owner-scoped stop either observes the old owner (and refuses) or
            // the new owner atomically with the replacing job — never a half-swapped turn, and
            // a new phone turn can never be misclassified as a stale Telegram turn.
            session.activeTurnOwnerToken = turnOwnerToken
            session.activeTurnOrigin = origin
            session.activeTurnTelegramChatId = telegramChatId
            session.activeTurnReplyToMessageId = replyToMessageId
            session.setJob(job)
        }
        job.start()
        return SendMessageTurn(result, job, userNodeId = assignedUserNodeId, resumes = resumes)
    }

    // ---- 消息队列（上游 2.5.1：语音模式等入口按顺序发送） ----
    //
    // The chat screen itself never goes through this queue: "send while generating" uses
    // [steerMessage] (fork behaviour), which injects the message into the running turn. The
    // queue only serves callers that enqueue a message instead of sending one directly, voice
    // mode being the one upstream ships. Queue items are dispatched one at a time through
    // [startMessageTurn], the same turn a direct send uses.

    fun getMessageQueueFlow(conversationId: Uuid): StateFlow<MessageQueueState> =
        getOrCreateSession(conversationId).messageQueue.state

    fun removeQueuedMessage(conversationId: Uuid, messageId: Uuid) {
        sessions[conversationId]?.messageQueue?.remove(messageId)?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessions[conversationId]?.messageQueue?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null,
    ) {
        sessions[conversationId]?.messageQueue?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessions.values.toList()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.map { it.state.value },
                    pendingMessages = currentSessions.flatMap {
                        it.messageQueue.state.value.messages + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    fun resumeMessageQueue(conversationId: Uuid) {
        sessions[conversationId]?.messageQueue?.resume()
        dispatchNextQueuedMessage(conversationId)
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = getOrCreateSession(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            check(!session.messageQueue.state.value.paused || session.messageQueue.state.value.messages.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(session.state.value.currentMessages.none { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }) { context.getString(R.string.chat_page_voice_tools_before_resume) }
            if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            session.messageQueue.enqueue(listOf(UIMessagePart.Text(text)), reply = reply)
            dispatchNextQueuedMessage(conversationId)
        }
        return reply
    }

    private fun dispatchNextQueuedMessage(conversationId: Uuid): Job? {
        val session = sessions[conversationId] ?: return null
        synchronized(session) {
            // A pending tool approval is still part of the current turn.
            if (session.getJob() != null || session.state.value.currentMessages.any { message ->
                    message.parts.any { it is UIMessagePart.Tool && it.isPending }
                }) return null
            val next = session.messageQueue.takeNext() ?: return null
            session.submittingMessage = next
            return sendQueuedMessage(session, next)
        }
    }

    /** Sends one queue item as a normal turn and answers the item's reply waiter when it ends. */
    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job? {
        val conversationId = session.id
        val beforeIds = session.state.value.currentMessages.map { it.id }.toSet()
        // A fresh main generation makes any in-flight title/suggestion request for this
        // conversation redundant (see AuxJobRegistry kdoc).
        auxJobs.cancelAll(conversationId)
        val turn = startMessageTurn(
            conversationId = conversationId,
            content = queued.parts,
            answer = queued.answer,
            // Voice owns playback of its own reply, including when its observer has already
            // left the page. The ordinary autoplay collector must not read a late voice reply.
            emitGenerationDone = queued.reply == null,
            origin = queued.origin,
            telegramChatId = queued.telegramChatId,
            replyToMessageId = queued.replyToMessageId,
            sourceTaskId = queued.sourceTaskId,
            deliveredArtifactIds = queued.deliveredArtifactIds,
            systemAddendum = queued.systemAddendum,
        )
        turn.result.invokeOnCompletion {
            queued.reply?.completeWith(runCatching {
                check(turn.result.getCompleted().success) { context.getString(R.string.chat_page_voice_generation_failed) }
                check(!session.messageQueue.state.value.paused) { context.getString(R.string.chat_page_voice_generation_failed) }
                val messages = session.state.value.currentMessages
                check(messages.none { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }) {
                    context.getString(R.string.chat_page_voice_tool_approval)
                }
                messages.filter { it.id !in beforeIds && it.role == MessageRole.ASSISTANT }
                    .joinToString("\n") { it.toText() }
            })
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
        }
        return turn.job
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
     * Falls back to a plain [sendMessage] when no generation is running and no approval is
     * pending. While a tool approval/escalation is pending this returns a `pending_approval`
     * failure instead of starting a new turn (which would cancel the Pending tool).
     */
    fun steerMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        fallbackToSend: Boolean = true,
    ): CompletableDeferred<SendMessageResult> {
        val session = getOrCreateSession(conversationId)
        if (content.isEmptyInputMessage()) {
            return if (fallbackToSend) {
                sendMessage(conversationId, content)
            } else {
                CompletableDeferred(SendMessageResult(success = false, errorMessage = "not_generating"))
            }
        }
        val job = session.getJob()?.takeIf { it.isActive }
        val hasPendingToolApproval = session.state.value.currentMessages.any { message ->
            message.parts.any { part -> part is UIMessagePart.Tool && part.isPending }
        }
        val hasPendingEscalation = taskEscalationCoordinator?.getPending(conversationId) != null
        when (
            decideSteerMessage(
                hasActiveGenerationJob = job != null,
                hasPendingApproval = hasPendingToolApproval || hasPendingEscalation,
                fallbackToSend = fallbackToSend,
            )
        ) {
            SteerMessageDecision.NotGenerating -> return CompletableDeferred(
                SendMessageResult(success = false, errorMessage = "not_generating")
            )
            SteerMessageDecision.PendingApproval -> return CompletableDeferred(
                SendMessageResult(success = false, errorMessage = "pending_approval")
            )
            SteerMessageDecision.FallbackSend -> return sendMessage(conversationId, content)
            SteerMessageDecision.SteerActiveJob -> Unit
        }
        val activeJob = job
            ?: return CompletableDeferred(SendMessageResult(success = false, errorMessage = "not_generating"))
        // Steer appends a user message to the transcript, changing the context that any
        // in-flight title/suggestion job was derived from.
        auxJobs.cancelAll(conversationId)

        val result = CompletableDeferred<SendMessageResult>()

        // Completion hook registered BEFORE the message is enqueued: guarantees that a
        // steer which misses every in-loop drain (e.g. enqueued during the very last
        // model call) is still picked up when the job finishes, because
        // invokeOnCompletion also fires immediately for an already-completed job.
        activeJob.invokeOnCompletion { cause ->
            if (cause is CancellationException || sessions[conversationId]?.isGenerating == true) {
                // Cancelled turn: no follow-up — the message stays in the transcript and
                // will be part of the next turn's context. New generation already
                // running: it owns any leftovers via its own boundary drains.
                return@invokeOnCompletion
            }
            launchSteerContinuation(conversationId)
        }

        appScope.launch {
            me.rerere.rikkahub.utils.runSuspendCatching {
                val settings = settingsStore.awaitLoadedSettings()
                val conversation = getConversationFlow(conversationId).value
                val assistant = resolveConversationAssistant(
                    settings,
                    conversationId,
                    conversation.assistantId,
                )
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
                // If Main Bot is idling inside `task_wait`, wake it immediately so it handles
                // the user's new message or correction right away.
                taskSessionEngine?.interruptWaitForUserMessage(conversationId)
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
                    result.complete(SendMessageResult(false, "cancelled: ${it.message}", cancelled = true))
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
        val session = sessions[conversationId] ?: return
        auxJobs.cancelAll(conversationId)
        val job = launchGenerationJob {
            try {
                handleMessageComplete(conversationId)
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    addError(e, conversationId, title = context.getString(R.string.error_title_generation))
                }
            }
        }
        session.setJob(job)
    }

    /**
     * Phase 16 — fast-path router entry. Returns `true` if the router successfully handled
     * the turn (synthesised an assistant message and stored it) so the caller knows to skip
     * the normal LLM dispatch. Returns `false` to fall through.
     */
    private suspend fun tryFastPathRoute(
        conversationId: Uuid,
        userParts: List<UIMessagePart>,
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
        // The legacy router does not carry live pack grants. Isolated sessions use the normal tool pipeline.
        if (conversationId != MAIN_BOT_CONVERSATION_ID && taskSessionRepository?.getById(conversationId) != null) return false

        val userText = userParts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }.trim()
        if (userText.isBlank()) return false

        val match = me.rerere.rikkahub.skills.FastPathRouter.route(userText) ?: return false

        // Tool list construction is non-trivial on assistants with many enabled categories
        // (allocates a fresh List<Tool> each call). Defer until AFTER a router match so the
        // common no-match path stays at a single regex scan + an early return.
        // Fast-path is gated on !isHeadless above; pass the caller context so any tools the
        // router fires inherit the right assistant id (workflows / sub-agents / etc).
        val fastPathSettings = me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.awaitLoadedSettings() }
            .getOrNull()
            ?.takeIf { !it.init }
            ?: return false
        val tools = localTools.getTools(
            if (conversationId == MAIN_BOT_CONVERSATION_ID) {
                CapabilityPackCatalog.mainToolOptions(fastPathSettings.enabledCapabilityPacks)
            } else assistant.localTools,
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
        val toolNeedsApproval = tool.needsApproval(match.args)
        val policyNeedsApproval = toolNeedsApproval ||
            ToolApprovalDefaults.requiresApproval(match.toolName, match.args)
        val review = reviewForPermissionMode(mode, toolApprovalPreferences::currentPermissionMode) {
            autoApprovalPolicy.review(
                toolName = match.toolName,
                args = match.args,
                needsApproval = policyNeedsApproval,
                userIntent = trustedUserIntent,
            )
        }
        val effectiveNeedsApproval = if (mode == ChatPermissionMode.MANUAL) {
            ToolApprovalDefaults.requiresHumanApprovalInManual(
                match.toolName,
                match.args,
                toolNeedsApproval,
            )
        } else {
            policyNeedsApproval
        }
        val decision = ToolApprovalDecision.evaluateInteractive(
            mode = mode,
            toolName = match.toolName,
            args = match.args,
            review = review,
            effectiveNeedsApproval = effectiveNeedsApproval,
            autoApproved = false,
        )
        if (decision.action != ToolReviewAction.ALLOW ||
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

        // Inject synthetic assistant message into the latest conversation state so a
        // concurrently steered/translated message isn't dropped by a captured older snapshot.
        val assistantNode = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(rendered)),
        ).toMessageNode()
        transitionConversationState(conversationId) { current ->
            current.copy(messageNodes = current.messageNodes + assistantNode)
        }
        saveConversation(conversationId, getConversationFlow(conversationId).value)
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
    ) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val job = launchGenerationJob {
            try {
                previousJob?.join()
                // The regenerated answer is not part of the turn that is being replaced.
                session.activeTurnResumes = null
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
                    return@launchGenerationJob
                }
                if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息。Apply against the latest state so a
                    // concurrent steer/translation update cannot be reverted by an older snapshot.
                    var targetFound = false
                    val transition = transitionConversationState(conversationId) { current ->
                        val currentIndex = current.messageNodes.indexOfFirst { node ->
                            node.messages.any { it.id == message.id }
                        }
                        if (currentIndex < 0) {
                            current
                        } else {
                            targetFound = true
                            current.copy(
                                messageNodes = current.messageNodes.subList(0, currentIndex + 1)
                            )
                        }
                    }
                    if (!targetFound || transition == null) {
                        Log.w(TAG, "regenerateAtMessage: node for message ${message.id} not in conversation; skipping")
                        return@launchGenerationJob
                    }
                    clearCompactionIfPrefixChanged(
                        conversationId,
                        before = transition.first.messageNodes,
                        after = transition.second.messageNodes,
                        reason = "regenerate from user message",
                    )
                    saveConversation(conversationId, getConversationFlow(conversationId).value)
                    handleMessageComplete(conversationId)
                } else {
                    if (regenerateAssistantMsg) {
                        clearCompactionIfPrefixChanged(
                            conversationId,
                            before = conversation.messageNodes,
                            after = conversation.messageNodes.take(indexAt),
                            reason = "regenerate assistant message",
                        )
                        handleMessageComplete(conversationId, messageRange = 0..<indexAt)
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        // Same reasoning as sendQueuedMessage: a regenerate is a fresh main generation, so
        // drop any in-flight title/suggestion request for this conversation instead of
        // racing it against the regenerate.
        auxJobs.cancelAll(conversationId)
        synchronized(session) {
            // A manual regenerate is not owned by any task/Telegram turn and must not inherit
            // stale routing/origin from an earlier Telegram turn.
            session.activeTurnOwnerToken = null
            session.activeTurnOrigin = TurnOrigin.APP
            session.activeTurnTelegramChatId = null
            session.activeTurnReplyToMessageId = null
            session.setJob(job)
        }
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
        isResumeStillAllowed: () -> Boolean = { true },
    ) {
        // Callback/expiry paths may race service shutdown, disable or authorization revocation.
        // Never create a resume job after the caller was invalidated.
        if (!isResumeStillAllowed()) return
        val session = getOrCreateSession(conversationId)
        // Resuming a pending tool continues the main turn; stale aux output must not race its save.
        auxJobs.cancelAll(conversationId)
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
        // Set once the approval is applied; stays null for stale taps, which resume nothing.
        var turnResumes: TurnResumes? = null
        var resumeFailure: String? = null

        val job = launchGenerationJob {
            try {
                var approvalGrantJob: Job? = null
                var approvalApplied = false
                var resumeAborted = false
                convMutex.withLock {
                    if (!isResumeStillAllowed()) {
                        resumeAborted = true
                        return@withLock
                    }
                    // Hydrate from disk if the in-memory session is empty (post-restart
                    // path). Without this, the snapshot read below sees an empty
                    // Conversation and the saveConversation downstream OVERWRITES the
                    // persisted Pending tool with empty content — silent data loss.
                    ensureHydrated(conversationId)

                    afterPreviousGeneration(priorGenerationJob) {
                        if (!isResumeStillAllowed()) return@afterPreviousGeneration
                        val conversation = session.state.value
                        // Ignore double taps, stale approvals for completed/cancelled tools,
                        // and forged tool names. The actual pending tool is the source of
                        // truth for what (if anything) may be granted broader scope.
                        val approvalUpdate = applyPendingToolApproval(
                            conversation = conversation,
                            toolCallId = toolCallId,
                            approved = approved,
                            reason = reason,
                            answer = answer,
                            requestedToolName = toolName,
                        )
                        if (approvalUpdate == null) {
                            Log.w(
                                TAG,
                                "ignoring approval for non-pending or mismatched tool conv=$conversationId call=$toolCallId name=$toolName",
                            )
                            return@afterPreviousGeneration
                        }
                        turnResumes = session.activeTurnResumes
                        // Apply to the latest state first: a concurrent translation/metadata
                        // update must not be reverted by the approval snapshot. The save call
                        // below remains the commit point (and a stale snapshot it detects just
                        // persists the already-updated latest state).
                        transitionConversationState(conversationId) { current ->
                            if (current == conversation) {
                                approvalUpdate.updatedConversation
                            } else {
                                applyPendingToolApproval(
                                    conversation = current,
                                    toolCallId = toolCallId,
                                    approved = approved,
                                    reason = reason,
                                    answer = answer,
                                    requestedToolName = toolName,
                                )?.updatedConversation ?: current
                            }
                        }
                        saveConversation(conversationId, approvalUpdate.updatedConversation)

                        // Only persist a broader-scope grant after a real Pending tool was
                        // validated. NonCancellable survives a rapid second tap/stop, and the
                        // resumed generation joins this job before snapshotting approval state.
                        if (approved && scope != ApprovalScope.Once) {
                            approvalGrantJob = launchApprovalScopeGrant(
                                scope = appScope,
                                conversationId = conversationId,
                                toolName = approvalUpdate.toolName,
                                approvalScope = scope,
                                preferences = toolApprovalPreferences,
                            )
                        }
                        approvalApplied = true
                    }
                }
                if (resumeAborted) return@launchGenerationJob
                approvalGrantJob?.join()
                if (!approvalApplied) return@launchGenerationJob
                if (!isResumeStillAllowed()) return@launchGenerationJob
                // Outside the mutex: check whether other tools in this turn are still awaiting
                // approval. For background Task Sessions, atomically rotate the escalation to the
                // next pending tool (zero pause flicker) or clear it WHILE this active generation
                // job is still installed so TaskSessionEngine stays waiting until resumption finishes.
                val nextPendingTool = session.state.value.messageNodes
                    .asReversed()
                    .asSequence()
                    .flatMap { it.currentMessage.parts.asSequence() }
                    .filterIsInstance<UIMessagePart.Tool>()
                    .firstOrNull { it.isPending }
                if (nextPendingTool != null) {
                    val isTaskConv = taskSessionRepository?.getById(conversationId)?.sessionKind ==
                        me.rerere.rikkahub.data.bot.SessionKind.TASK ||
                        taskEscalationCoordinator?.getPending(conversationId) != null
                    if (isTaskConv) {
                        runCatching {
                            taskEscalationCoordinator?.replaceOrClearToolApprovalWait(
                                taskConversationId = conversationId,
                                resolvedToolCallId = toolCallId,
                                nextToolCallId = nextPendingTool.toolCallId,
                                nextToolName = nextPendingTool.toolName,
                                nextArgsPreview = nextPendingTool.input,
                            )
                        }
                    }
                } else {
                    runCatching {
                        taskEscalationCoordinator?.clearToolApprovalWait(conversationId, toolCallId)
                    }
                    val beforeResume = session.state.value.currentMessages.lastOrNull()
                    val resumeError = handleMessageComplete(conversationId)
                    if (resumeError != null) {
                        resumeFailure = sendFailureResult(resumeError).errorMessage
                        me.rerere.rikkahub.data.bot.TaskExecutionRegistry.recordExecutionError(
                            conversationId = conversationId,
                            errorMessage = resumeError.message ?: resumeError::class.simpleName.orEmpty(),
                        )
                    }
                    val stillPendingAfterResume = session.state.value.currentMessages
                        .lastOrNull()?.getTools()?.any { it.isPending } == true
                    if (!stillPendingAfterResume) {
                        val delivery = session.pendingDelivery
                        session.pendingDelivery = null
                        session.activeTurnAddendum = null
                        me.rerere.rikkahub.data.ai.config.AppConfigSession.clearSetupTurn(conversationId)
                        _generationDoneFlow.emit(conversationId)
                        val reply = session.state.value.currentMessages.lastOrNull()
                        if (delivery != null && resumeError == null && reply?.role == MessageRole.ASSISTANT &&
                            reply != beforeResume) {
                            _generationCompletionEvents.emit(delivery.copy(assistantMessageId = reply.id))
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                resumeFailure = sendFailureResult(e).errorMessage
                session.messageQueue.pause()
                me.rerere.rikkahub.data.bot.TaskExecutionRegistry.recordExecutionError(
                    conversationId = conversationId,
                    errorMessage = e.message ?: e::class.simpleName.orEmpty(),
                )
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }

        // Registered before setJob so the outcome is readable by the time the job flow clears.
        job.invokeOnCompletion { cause ->
            turnResumes?.recordFinished(resumeFailure ?: cause?.let { "cancelled: ${it.message}" })
        }
        session.setJob(job, cancelPrevious = false)
        // The callback may have been invalidated (shutdown/disable/revocation) while the job
        // was being created; cancel the just-published job so it cannot resume generation.
        cancelResumeJobWhenDisallowed(job, isResumeStillAllowed)
    }

    /** Outcome of [rerunTool]. [Failure.message] is a short, non-localized diagnostic
     *  meant to be interpolated into a localized wrapper string in the UI, matching
     *  DirectModeActionRunner.StepResult.Failed's error strings. */
    sealed class RerunToolResult {
        data object Success : RerunToolResult()
        data class Failure(val message: String) : RerunToolResult()
    }

    /**
     * Re-executes the already-executed [UIMessagePart.Tool] identified by [toolCallId] in
     * [conversationId] and replaces its output in place. Modeled on the two existing
     * outside-the-generation-loop precedents: tryFastPathRoute's tool lookup + execute
     * above, and DirectModeActionRunner's guard + 60s timeout wrapping.
     *
     * Refuses while a generation job is active for the conversation so this can't race the
     * normal loop's own read-modify-write of the same message (same class of race
     * handleToolApproval's priorGenerationJob comment documents).
     *
     * Runs on [appScope] rather than the caller's coroutine - like sendMessage,
     * handleToolApproval, and regenerateAtMessage - so the up-to-60s tool.execute() and the
     * persist step below survive the caller (the sheet's button scope) being cancelled by a
     * dismiss/navigate-away instead of losing the result silently.
     */
    suspend fun rerunTool(conversationId: Uuid, toolCallId: String): RerunToolResult =
        appScope.async { rerunToolInternal(conversationId, toolCallId) }.await()

    private suspend fun rerunToolInternal(conversationId: Uuid, toolCallId: String): RerunToolResult {
        val session = getOrCreateSession(conversationId)
        if (session.isGenerating) {
            return RerunToolResult.Failure("a generation is already running for this conversation")
        }
        auxJobs.cancelAll(conversationId)
        // Pin the session for the rest of this function. handleToolApproval keeps its
        // session alive across its own async work by setting the generation job
        // (isGenerating implies isInUse); rerunTool must NOT do that - setting a job would
        // flip `loading`/`isGenerating` for the whole conversation just because a tool is
        // being re-run, hiding regenerate buttons and other rerun buttons for no reason.
        // acquire()/release() pins the same way addConversationReference does (refCount),
        // without touching isGenerating. Without this, the 5s idle-eviction timer
        // (ConversationSession.IDLE_TIMEOUT_MS) can remove the session out from under the
        // up-to-60s tool.execute() below the moment the user navigates away (that drops
        // ChatVM's reference), and the write-back at the end would silently land in a
        // freshly-recreated blank session instead. The fallback below still covers the
        // remaining edge case where the session is gone anyway (e.g. dropSession(), which
        // explicitly ignores refcount).
        session.acquire()
        try {
            // Only the fast lookup/validation below runs under the mutex - matching the
            // class doc's "persist boundaries only" contract. tool.execute() (up to 60s)
            // below runs UNLOCKED so a concurrent handleToolApproval/stopGeneration on this
            // conversation doesn't block on this rerun.
            val (toolPart, tool) = mutexFor(conversationId).withLock {
                // Re-resolve the session under the lock instead of trusting `session`
                // pinned above: dropSession() (e.g. /new) removes it from the map
                // regardless of refcount, so a racing caller could have dropped it and
                // had a fresh session recreated for the same conversationId while we
                // waited for this lock. Checking/reading through the stale object would
                // miss a generation that started on the replacement session.
                val liveSession = getOrCreateSession(conversationId)
                if (liveSession.isGenerating) {
                    return RerunToolResult.Failure("a generation is already running for this conversation")
                }

                ensureHydrated(conversationId)
                val conversation = liveSession.state.value
                val toolPart = findToolCallPart(conversation, toolCallId)
                    ?: return RerunToolResult.Failure("tool call not found")
                if (!toolPart.isExecuted) {
                    return RerunToolResult.Failure("tool has not completed its first run yet")
                }

                val hardlineReason = me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
                    .checkTool(toolPart.toolName, toolPart.input)
                if (hardlineReason != null) {
                    return RerunToolResult.Failure("blocked: $hardlineReason")
                }

                val settings = try {
                    settingsStore.awaitLoadedSettings().takeIf { !it.init }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    null
                } ?: return RerunToolResult.Failure("settings are unavailable")
                val assistant = resolveConversationAssistant(
                    settings,
                    conversationId,
                    conversation.assistantId,
                )
                val model = settings.findModelById(
                    conversation.chatModelId ?: assistant.chatModelId ?: settings.chatModelId
                ) ?: return RerunToolResult.Failure("no chat model selected")

                val tools = buildToolsForRerun(assistant, conversationId, conversation, model, settings)
                val tool = tools.firstOrNull { it.name == toolPart.toolName }
                    ?: return RerunToolResult.Failure("tool '${toolPart.toolName}' is not available")

                toolPart to tool
            }

            val startedAt = System.currentTimeMillis()
            val output = try {
                withTimeoutOrNull(60_000L) { tool.execute(toolPart.inputAsJson()) }
                    ?: return RerunToolResult.Failure("timed out after 60s")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "rerunTool: tool=${toolPart.toolName} threw", t)
                return RerunToolResult.Failure("${t::class.simpleName}: ${t.message.orEmpty()}".take(500))
            }

            // Apply against the LATEST state, not the pre-execute snapshot captured above -
            // sendMessage/handleToolApproval etc. can mutate the conversation during the
            // up-to-60s tool.execute() call. updateConversationState's atomic
            // StateFlow.update re-applies replaceToolCallPart against whatever is current
            // at write time, so a concurrent write in the meantime isn't silently reverted
            // the way overwriting with this function's stale `conversation` snapshot would.
            var applied = false
            val toolReplacer: (UIMessagePart.Tool) -> UIMessagePart.Tool = {
                applied = true
                it.copy(output = output, executionStartedAt = startedAt)
            }
            val sessionStillTracked = mutexFor(conversationId).withLock {
                if (!sessions.containsKey(conversationId)) return@withLock false
                updateConversationState(conversationId) { current ->
                    replaceToolCallPart(current, toolCallId, toolReplacer)
                }
                true
            }
            if (sessionStillTracked) {
                if (!applied) {
                    return RerunToolResult.Failure("tool call not found")
                }
                // Re-resolve the session rather than reading through `session` pinned at
                // the top of this function: updateConversationState() above applied the
                // update to whatever session is CURRENTLY in the map, which can be a
                // different object than `session` if dropSession() replaced it
                // mid-execute. Saving the old object's state here would silently revert
                // the update just made.
                saveConversation(conversationId, getOrCreateSession(conversationId).state.value)
            } else {
                // The session is gone despite the pin above (e.g. an explicit
                // dropSession() elsewhere ignores refcount). updateConversationState
                // would silently recreate a blank one and drop this result into it, so
                // instead apply straight to the repository-loaded conversation and
                // persist it there - mirrors renameConversation's sync-memory-then-persist
                // rule - so a completed re-run is never discarded.
                val stored = conversationRepo.getConversationById(conversationId)
                    ?: return RerunToolResult.Failure("conversation no longer exists")
                val updated = replaceToolCallPart(stored, toolCallId, toolReplacer)
                if (!applied) {
                    return RerunToolResult.Failure("tool call not found")
                }
                saveConversation(conversationId, updated)
            }
            return RerunToolResult.Success
        } finally {
            session.release()
        }
    }

    /**
     * Builds the tool list available to [assistant] in [conversationId]/[conversation] for
     * [rerunTool], outside the generation loop. Mirrors the components handleMessageComplete's
     * inline tool assembly uses (local tools, workspace tools, skill tools, namespaced MCP
     * tools) rather than duplicating that list literal. Unlike that inline assembly, an
     * MCP server with an invalid name is simply skipped here (no addError/abort - a rerun
     * targeting such a tool just reports "not available" like any other missing tool, since
     * this path never sends tool schemas to a model).
     */
    private suspend fun buildToolsForRerun(
        assistant: Assistant,
        conversationId: Uuid,
        conversation: Conversation,
        model: Model,
        settings: Settings,
    ): List<Tool> {
        val row = taskSessionRepository?.getById(conversationId)
        val policy = resolveSessionToolPolicy(
            conversationId = conversationId,
            row = row,
            botModeMigrated = settings.botModeMigrated,
        )
        val isMainBotSession = policy.isMainBotSession
        val activeTaskSession = policy.activeTaskSession
        val isMemoryCurationSession = me.rerere.rikkahub.data.bot.MemoryCurationSessionRegistry
            .isCurationSession(conversationId)
        fun currentLiveSettings(): Settings =
            settingsStore.settingsFlow.value.takeIf { !it.init } ?: settings
        val liveGlobal = currentLiveSettings().enabledCapabilityPacks
        val engine = taskSessionEngine
        val tracked = if (engine != null && engine.tracksAuthorization(conversationId)) {
            engine.resolveLiveAuthorizedPacks(conversationId, liveGlobal)
        } else {
            null
        }
        fun currentPacks(): Set<CapabilityPack> =
            resolveEffectivePacksForSession(policy, liveGlobal, tracked)
        val initialPacks = if (policy.usesPackTools) currentPacks() else null
        fun isToolCurrentlyAuthorized(toolName: String): Boolean {
            if (isMainBotSession) {
                return toolName != "post_notification" ||
                    CapabilityPack.PHONE_DAILY in currentLiveSettings().enabledCapabilityPacks
            }
            return !policy.usesPackTools ||
                CapabilityPackCatalog.isToolAllowedForPacks(toolName, currentPacks())
        }

        val effectiveAssistant = when {
            isMemoryCurationSession -> assistant.copy(
                enableMemory = false,
                enableRecentChatsReference = false,
                enabledSkills = emptySet(),
            )
            policy.isScratchpadSession -> assistant.copy(
                enableMemory = false,
                useGlobalMemory = false,
                enableRecentChatsReference = false,
                enabledSkills = assistant.enabledSkills - "agent-core",
            )
            activeTaskSession != null -> assistant.copy(
                enableRecentChatsReference = false,
                enabledSkills = assistant.enabledSkills - "agent-core",
            )
            isMainBotSession -> assistant.copy(
                enabledSkills = assistant.enabledSkills - "agent-core",
            )
            else -> assistant
        }
        val skillCatalog = runCatching { skillManager.listSkills() }.getOrDefault(emptyList())
        val hasEnabledJsSkill = CapabilityPackCatalog.hasEnabledJsSkill(
            effectiveAssistant.enabledSkills,
            skillCatalog,
        )

        val invocationCtx = ToolInvocationContext(
            callerAssistantId = assistant.id.toString(),
            callerConversationId = conversationId.toString(),
            callerWorkspaceId = assistant.workspaceId?.toString(),
            isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId),
            isUnattended = resolveSessionUnattended(conversationId, activeTaskSession),
            modelCanSeeImages = Modality.IMAGE in model.inputModalities,
            isTaskSession = activeTaskSession != null,
            allowBrowserInteract = when {
                activeTaskSession != null ->
                    CapabilityPack.BROWSER_INTERACT in initialPacks.orEmpty()
                else ->
                    CapabilityPack.BROWSER_INTERACT in settings.enabledCapabilityPacks
            },
            isToolAuthorized = if (policy.usesPackTools || isMainBotSession) {
                ::isToolCurrentlyAuthorized
            } else {
                null
            },
            maxToolStepsOverride = 0,
        )

        if (isMemoryCurationSession && coreMemoryStore != null) {
            val ownerId = if (assistant.useGlobalMemory) {
                MemoryRepository.GLOBAL_MEMORY_ID
            } else {
                assistant.id.toString()
            }
            val isExcluded: suspend (Uuid) -> Boolean = { candidateId ->
                val repo = taskSessionRepository
                    ?: error("TaskSessionRepository unavailable for exclusion check")
                val candidate = repo.getById(candidateId)
                candidate != null && candidate.sessionKind != SessionKind.MAIN_BOT
            }
            return me.rerere.rikkahub.data.bot.buildMemoryCurationTools(
                coreMemoryStore = coreMemoryStore,
                memoryRepository = memoryRepository,
                conversationRepository = conversationRepo,
                memoryOwnerId = ownerId,
                isConversationExcluded = isExcluded,
                sessionId = conversationId,
                loadRecentTasks = ::loadTasksForCuration,
                readTaskDigest = contextArchiveStore?.let { store -> store::recentTaskDigest },
                writeTaskDigest = contextArchiveStore?.let { store -> { content: String -> store.writeRecentTaskDigest(content) } },
                taskSummaryDays = settings.contextArchive.taskSummaryDays,
            )
        }

        val tools = mutableListOf<Tool>()
        val localOptions = when {
            policy.usesPackTools ->
                CapabilityPackCatalog.localToolOptionsFor(initialPacks.orEmpty())
            isMainBotSession ->
                CapabilityPackCatalog.mainToolOptions(settings.enabledCapabilityPacks).let { base ->
                    if (hasEnabledJsSkill && LocalToolOption.JsSkills !in base) {
                        base + LocalToolOption.JsSkills
                    } else {
                        base
                    }
                }
            else -> assistant.localTools
        }
        tools += localTools.getTools(localOptions, invocationCtx).filter { tool ->
            when {
                policy.usesPackTools ->
                    CapabilityPackCatalog.isToolAllowedForPacks(tool.name, initialPacks.orEmpty())
                isMainBotSession -> isToolCurrentlyAuthorized(tool.name)
                else -> true
            }
        }

        val rerunPermissionMode = toolApprovalPreferences.currentPermissionMode()
        val rerunAllowBuiltInToolsInManual =
            toolApprovalPreferences.currentAllowBuiltInServerToolsInManual()
        val rerunProvider = model.findProvider(settings.providers)
        val rerunMountExternalWebSearch = !isMemoryCurationSession && shouldUseExternalWebSearch(
            assistant = assistant,
            model = model,
            provider = rerunProvider,
            mode = rerunPermissionMode,
            allowRemoteBuiltInToolsInManual = rerunAllowBuiltInToolsInManual,
            forceTaskSearch = activeTaskSession != null,
        )
        if (rerunMountExternalWebSearch) {
            tools += createSearchTools(settings, mediaContext = context)
        }
        val rerunWebSearchActive = assistant.enableWebSearch ||
            rerunMountExternalWebSearch ||
            BuiltInTools.Search in resolveEffectiveBuiltInTools(
                model = model,
                provider = rerunProvider,
                mode = rerunPermissionMode,
                allowRemoteBuiltInToolsInManual = rerunAllowBuiltInToolsInManual,
            )

        if (allowsWorkspaceToolsForPolicy(policy, initialPacks)) {
            tools += createWorkspaceToolsIfReady(
                assistant.workspaceId?.toString(),
                conversation.workspaceCwd,
            )
        }

        if (!isMemoryCurationSession && effectiveAssistant.enabledSkills.isNotEmpty()) {
            tools += createSkillTools(
                enabledSkills = effectiveAssistant.enabledSkills,
                allSkills = skillCatalog,
                skillManager = skillManager,
            )
        }

        val mcpTools = if (allowsMcpToolsForPolicy(policy, initialPacks)) {
            mcpManager.getAllAvailableTools(assistant.id).map { (serverId, serverName, mcpTool) ->
                val mcpToolName = me.rerere.rikkahub.data.ai.mcp.buildMcpToolName(
                    serverId, serverName, mcpTool.name,
                )
                Tool(
                    name = mcpToolName,
                    description = mcpTool.description ?: "",
                    parameters = { mcpTool.inputSchema },
                    needsApproval = {
                        me.rerere.rikkahub.data.ai.tools
                            .ToolApprovalDefaults.requiresApproval(mcpToolName) || mcpTool.needsApproval
                    },
                    execute = { args ->
                        mcpManager.callTool(
                            assistantId = assistant.id,
                            serverId = serverId,
                            toolName = mcpTool.name,
                            args = args.jsonObject,
                            headless = invocationCtx.isHeadless,
                            unattended = invocationCtx.isUnattended,
                        )
                    },
                )
            }
        } else {
            emptyList()
        }
        tools += mcpTools

        val scratchpadExcluder: suspend () -> Set<Uuid> = {
            runCatching { taskSessionRepository?.listScratchpadIds()?.toSet().orEmpty() }
                .getOrDefault(emptySet())
        }
        if (!isMemoryCurationSession) {
            val taskParentId = activeTaskSession?.parentConversationId
            tools += me.rerere.rikkahub.data.ai.tools.createConversationTools(
                conversationRepo = conversationRepo,
                assistantId = assistant.id,
                currentConversationId = conversationId,
                excludedConversationIdsProvider = scratchpadExcluder,
                includeCrossConversationTools = !policy.isScratchpadSession &&
                    activeTaskSession == null &&
                    effectiveAssistant.enableRecentChatsReference,
                parentConversationId = taskParentId,
                allowedCrossConversationIds = setOfNotNull(taskParentId),
                conversationLoader = ::loadConversationLiveOrPersisted,
            )
        }

        if (isMainBotSession && !isMemoryCurationSession) {
            if (taskSessionEngine != null && taskSessionRepository != null &&
                taskArtifactRepository != null && taskEscalationCoordinator != null
            ) {
                tools += me.rerere.rikkahub.data.bot.mainBotOrchestrationTools(
                    engine = taskSessionEngine,
                    taskSessionRepo = taskSessionRepository,
                    taskArtifactRepo = taskArtifactRepository,
                    escalationCoordinator = taskEscalationCoordinator,
                    workspaceRepo = workspaceRepository,
                    settingsStore = settingsStore,
                    parentConversationId = conversationId,
                    turnRoutingProvider = { activeTurnRouting(conversationId) },
                    toolReadinessProvider = { packs, taskId ->
                        buildRerunTaskReadiness(assistant, invocationCtx, packs, taskId)
                    },
                )
            }
            if (effectiveAssistant.enableMemory) {
                tools += me.rerere.rikkahub.data.ai.tools.buildMemoryRecallTool(toolName = "memory_search") {
                    if (effectiveAssistant.useGlobalMemory) {
                        memoryRepository.getGlobalMemories()
                    } else {
                        memoryRepository.getMemoriesOfAssistant(effectiveAssistant.id.toString())
                    }
                }
            }
            tools += Tool(
                name = "task_tools",
                description = "Inspect the authoritative Main Bot/worker tool catalog, enabled capability packs, and live runtime readiness (PRoot workspace, Embedded Termux, connected MCP). This grants no permissions.",
                parameters = { me.rerere.ai.core.InputSchema.Obj(kotlinx.serialization.json.JsonObject(emptyMap())) },
                execute = {
                    val live = currentLiveSettings()
                    val packs = live.enabledCapabilityPacks
                    val readiness = buildRerunTaskReadiness(assistant, invocationCtx, packs, taskId = null)
                    val mainTools = buildSet {
                        addAll(CapabilityPackCatalog.MAIN_BOT_LOCAL_TOOLS)
                        addAll(CapabilityPackCatalog.MAIN_BOT_ORCHESTRATION_TOOLS)
                        if (CapabilityPack.PHONE_DAILY in packs) add("post_notification")
                        if (CapabilityPack.WORKSPACE in packs || CapabilityPack.PHONE_DAILY in packs ||
                            CapabilityPackCatalog.hasEnabledJsSkill(
                                effectiveAssistant.enabledSkills,
                                runCatching { skillManager.listSkills() }.getOrDefault(emptyList()),
                            )
                        ) add("run_js")
                        if (rerunWebSearchActive) {
                            add("search_web")
                            add("web_fetch")
                            add("web_extract")
                        }
                        if (effectiveAssistant.enableMemory) add("memory_search")
                    }.sorted()
                    val payload = buildJsonObject {
                        put("note", "Live inventory; does not grant Android permissions or authorization.")
                        put("main_bot_tools", buildJsonArray { mainTools.forEach { add(it) } })
                        put("baseline_tools", buildJsonArray {
                            readiness.baselineTools.forEach { add(it) }
                        })
                        put("enabled_packs", buildJsonArray {
                            CapabilityPack.entries.filter { it in packs }.map { it.wire }.sorted()
                                .forEach { add(it) }
                        })
                        put("workspace_ready", readiness.workspaceReady)
                        put("scratch_shell_available", readiness.scratchShellAvailable)
                        put("connected_mcp_tools", readiness.mcpToolCount)
                        put("available_worker_tools", buildJsonArray {
                            readiness.availableTools.forEach { add(it) }
                        })
                        put("unavailable", buildJsonArray {
                            readiness.unavailableNotes.forEach { add(it) }
                        })
                    }
                    listOf(UIMessagePart.Text(payload.toString()))
                },
            )
        }

        if (!isMemoryCurationSession && activeTaskSession != null &&
            taskSessionEngine != null && taskArtifactRepository != null
        ) {
            val workerMemoryRecall = if (effectiveAssistant.enableMemory) {
                listOf(
                    me.rerere.rikkahub.data.ai.tools.buildMemoryRecallTool(toolName = "memory_recall") {
                        if (effectiveAssistant.useGlobalMemory) {
                            memoryRepository.getGlobalMemories()
                        } else {
                            memoryRepository.getMemoriesOfAssistant(effectiveAssistant.id.toString())
                        }
                    },
                )
            } else {
                emptyList()
            }
            tools += me.rerere.rikkahub.data.bot.taskWorkerLifecycleTools(
                engine = taskSessionEngine,
                taskArtifactRepo = taskArtifactRepository,
                taskConversationId = conversationId,
                taskWorkspaceId = effectiveAssistant.workspaceId,
                scratchTmpExporter = scratchTmpExporterFor(conversationId),
                activeScratchShellProvider = { scratchShells.containsKey(conversationId) },
            ) + workerMemoryRecall
        }

        // Keep code_mode available for rerunning an executed code_mode call.
        val codemodeTools = (tools.filter { isCodeModeTool(it.name) && it.name != CODE_MODE_TOOL_NAME } + mcpTools)
            .distinctBy { it.name }
        if (!isMainBotSession || codemodeTools.isNotEmpty()) {
            val discoveredToolNames = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
            val yoloSnapshot = toolApprovalPreferences.currentYolo()
            val alwaysAllowedSnapshot = toolApprovalPreferences.current()
            val isToolAutoApprovedSync: (String) -> Boolean = { toolName ->
                if (toolName == "ask_user") {
                    me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId)
                } else {
                    (invocationCtx.isHeadless && yoloSnapshot) ||
                        me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                            .shouldAutoApprove(conversationId) ||
                        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
                            .isAllowedForChat(conversationId, toolName) ||
                        alwaysAllowedSnapshot.contains(toolName)
                }
            }
            tools += createCodeModeTool(
                codemodeTools = codemodeTools,
                initialExposedToolNames = me.rerere.rikkahub.data.ai.tools
                    .effectiveInitialExposedTools(settings.initialExposedTools),
                onDiscovered = { names -> discoveredToolNames.addAll(names) },
                isInnerToolAutoApproved = isToolAutoApprovedSync,
                isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                    .shouldAutoApprove(conversationId),
                allowFetch = codemodeTools.any { it.name == "web_fetch" },
                isToolAuthorized = { name -> isToolCurrentlyAuthorized(name) },
                dynamicToolsProvider = { emptyList() },
            )
        }

        return tools.distinctBy { it.name }
    }

    private suspend fun workerBaselineTools(
        owner: Assistant,
        packs: Set<CapabilityPack>,
        isActiveTask: Boolean,
    ): List<String> {
        val live = me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.awaitLoadedSettings() }
            .getOrNull()
            ?.takeIf { !it.init }
            ?: return CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS.toList()
        val baseline = CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS.toMutableSet()
        if (live.searchCommonOptions.enableProviderScrape && createSearchTools(live).any { it.name == "scrape_web" }) {
            baseline.add("scrape_web")
        }
        if (CapabilityPackCatalog.scratchShellAvailable(
                isActiveTask = isActiveTask,
                globalEnabledPacks = live.enabledCapabilityPacks,
                effectiveTaskPacks = packs,
                boundWorkspaceReady = owner.workspaceId?.let {
                    workspaceRepository.isStdioWorkspaceReady(it.toString())
                } == true,
            )
        ) baseline.add(SCRATCH_SHELL)
        return baseline.sorted()
    }

    private suspend fun buildRerunTaskReadiness(
        assistant: Assistant,
        baseCtx: ToolInvocationContext,
        packs: Set<CapabilityPack>,
        taskId: Uuid? = null,
    ): me.rerere.rikkahub.data.bot.TaskToolReadiness {
        val owner = me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.awaitLoadedSettings() }
            .getOrNull()
            ?.takeIf { !it.init }
            ?.let { live -> live.getAssistantById(assistant.id) ?: assistant }
            ?: assistant
        val workerCtx = baseCtx.copy(
            isTaskSession = true,
            isHeadless = true,
            isToolAuthorized = { name -> CapabilityPackCatalog.isToolAllowedForPacks(name, packs) },
        )
        val workerNames = localTools.getTools(
            CapabilityPackCatalog.localToolOptionsFor(packs),
            workerCtx,
        ).map { it.name }
            .filter { CapabilityPackCatalog.isToolAllowedForPacks(it, packs) }
            .distinct()
            .sorted()
        val workspaceNames = if (CapabilityPack.WORKSPACE in packs) {
            runCatching { createWorkspaceToolsIfReady(owner.workspaceId?.toString()) }
                .getOrDefault(emptyList())
                .map { it.name }
                .distinct()
                .sorted()
        } else {
            emptyList()
        }
        val mcpNames = if (CapabilityPack.PRIVACY_EXTERNAL in packs) {
            runCatching {
                mcpManager.getAllAvailableTools(owner.id).map { (id, server, tool) ->
                    buildMcpToolName(id, server, tool.name)
                }
            }.getOrDefault(emptyList()).distinct().sorted()
        } else {
            emptyList()
        }
        val packTools = CapabilityPack.entries.associate { pack ->
            pack.wire to when {
                pack !in packs -> emptyList()
                pack == CapabilityPack.WORKSPACE -> workspaceNames
                pack == CapabilityPack.PRIVACY_EXTERNAL ->
                    (workerNames.filter { CapabilityPackCatalog.isToolAllowedForPacks(it, setOf(pack)) } + mcpNames)
                        .distinct().sorted()
                else -> workerNames.filter {
                    CapabilityPackCatalog.isToolAllowedForPacks(it, setOf(pack))
                }
            }
        }
        val isActiveTask = taskId != null && taskSessionEngine?.isTaskActive(taskId) == true
        val baseline = workerBaselineTools(owner, packs, isActiveTask)
        val scratchAvailable = SCRATCH_SHELL in baseline
        val unavailable = buildList {
            if (CapabilityPack.WORKSPACE in packs && workspaceNames.isEmpty()) {
                add("workspace: PRoot not READY (or no bound workspace) — zero workspace tools mount")
            }
            if (CapabilityPack.WORKSPACE !in packs && !scratchAvailable) {
                add(
                    "workspace_scratch_shell: unavailable (requires an active task, global workspace enabled, " +
                        "bound workspace READY, and no task workspace pack)",
                )
            }
            if (CapabilityPack.PRIVACY_EXTERNAL in packs && mcpNames.isEmpty()) {
                add("privacy_external: no connected MCP tools")
            }
            if (CapabilityPack.PHONE_DAILY in packs && !localTools.isEmbeddedTermuxInstalled()) {
                add("phone_daily: Embedded Termux not installed — termux_*/whisper_*/transcribe_audio_file unavailable")
            }
            add("browser_get_cookies: always denied")
            add("legacy subagent_* tools: retired in Bot mode (use task_dispatch)")
        }
        val available = (baseline +
            packs.flatMap { packTools[it.wire].orEmpty() })
            .distinct()
            .sorted()
        return me.rerere.rikkahub.data.bot.TaskToolReadiness(
            availableTools = available,
            baselineTools = baseline,
            packTools = packTools,
            unavailableNotes = unavailable,
            workspaceReady = workspaceNames.isNotEmpty(),
            mcpToolCount = mcpNames.size,
            scratchShellAvailable = scratchAvailable,
        )
    }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        trustedUserIntent: String = "",
        // Upstream 2.4.10+: a context-overflow failure may retry once after a forced compaction.
        allowContextRetry: Boolean = true,
    ): Throwable? {
        val settings = settingsStore.awaitLoadedSettings()
        fun currentSettings(): Settings =
            settingsStore.settingsFlow.value.takeIf { !it.init } ?: settings
        // Resolve the assistant from this conversation's own assistantId — the global
        // current-assistant pointer can have moved if the user switched assistants while
        // this generation was queued (multi-assistant crosstalk). Everything downstream
        // (model, memories, tools, sender name) keys off this resolved assistant.
        val initialConversation = getConversationFlow(conversationId).value
        val selectedAssistant = resolveConversationAssistant(
            settings,
            conversationId,
            initialConversation.assistantId,
        )
        val model = settings.findModelById(
            initialConversation.chatModelId ?: selectedAssistant.chatModelId ?: settings.chatModelId
        )
            ?: throw IllegalStateException(
                "No chat model selected. Pick one in Settings → Default models, or send /model in Telegram."
            )
        val sessionRow = taskSessionRepository?.getById(conversationId)
        val effectiveTaskTier = sessionRow
            ?.takeIf { it.sessionKind == SessionKind.TASK }
            ?.modelTier
        val assistant = selectedAssistant.copy(
            reasoningLevel = settings.taskReasoning(model, effectiveTaskTier),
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

        // A conversation override or an assistant switch can use a model without opening the picker.
        if (settings.recentChatModelIds.firstOrNull() != model.id) {
            appScope.launch(Dispatchers.IO) {
                runCatching { settingsStore.update { it.rememberChatModel(model.id) } }
                    .onFailure { Log.w(TAG, "Unable to remember recent model", it) }
            }
        }

        val senderName = if (assistant.useAssistantAvatar) {
            (if (assistant.id == me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID) settings.botName.trim() else "")
                .ifEmpty { assistant.name }
                .ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val generationResult = runCatching {
            // reset suggestions (field-level atomic update, never a whole stale snapshot)
            updateConversationState(conversationId) { current ->
                if (current.chatSuggestions.isEmpty()) current
                else current.copy(chatSuggestions = emptyList())
            }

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

            try {
                chatToolFactory.validateMcpServerNames(assistant.id)
            } catch (error: InvalidMcpServerNamesException) {
                sessions[conversationId]?.messageQueue?.pause()
                val invalidNames = IllegalStateException(
                    context.getString(
                        R.string.error_mcp_invalid_server_name,
                        error.names.joinToString(", "),
                    )
                )
                addError(error = invalidNames, conversationId = conversationId)
                // handleMessageComplete reports failures to its caller instead of throwing.
                return invalidNames
            }

            // start generating
            val session = getOrCreateSession(conversationId)
            // Upstream 2.4.10+ (context compaction): the request is built from the compacted
            // view, never the raw history. When regenerating an assistant message the view is
            // clipped to the regenerated range so the request matches what a normal turn sent.
            var compactedMessageView = if (messageRange == null) {
                prepareMessagesForGeneration(
                    conversation = conversation,
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    processingStatus = session.processingStatus,
                    // Task results and scheduled briefings continue existing work; only a person
                    // starting a new turn may fold it.
                    allowArchive = ContextArchiver.ownsArchive(conversationId) &&
                        session.activeTurnOrigin != TurnOrigin.TASK &&
                        session.activeTurnOrigin != TurnOrigin.CRON,
                )
            } else {
                ContextCompactionView.buildForRange(
                    conversation = conversation,
                    compaction = loadCompactedMessageView(conversation).compaction,
                    endExclusive = messageRange.endInclusive + 1,
                )
            }
            val generationMessages = if (messageRange != null) {
                compactedMessageView?.messages
                    ?: conversation.currentMessages.subList(messageRange.start, messageRange.endInclusive + 1)
            } else {
                compactedMessageView!!.messages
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

            val sessionToolPolicy = resolveSessionToolPolicy(
                conversationId = conversationId,
                row = sessionRow,
                botModeMigrated = settings.botModeMigrated,
            )
            val sessionKind = sessionToolPolicy.sessionKind
            val isMainBotSession = sessionToolPolicy.isMainBotSession
            val isScratchpadSession = sessionToolPolicy.isScratchpadSession
            val activeTaskSession = sessionToolPolicy.activeTaskSession
            val isBotUnscopedSession = sessionToolPolicy.isBotUnscopedSession
            val usesPackTools = sessionToolPolicy.usesPackTools
            val workspaceEntity = assistant.workspaceId?.toString()?.let { workspaceRepository.getById(it) }
            val boundWorkspaceReady = workspaceEntity?.shellStatus == WorkspaceShellStatus.READY.name
            fun resolveEffectiveTaskPacks(): Set<CapabilityPack> {
                val liveGlobal = currentSettings().enabledCapabilityPacks
                val engine = taskSessionEngine
                val tracked = if (engine != null && engine.tracksAuthorization(conversationId)) {
                    engine.resolveLiveAuthorizedPacks(conversationId, liveGlobal)
                } else {
                    null
                }
                return resolveEffectivePacksForSession(sessionToolPolicy, liveGlobal, tracked)
            }

            fun isTaskToolCurrentlyAuthorized(toolName: String): Boolean {
                if (toolName == SCRATCH_SHELL) {
                    return !isMainBotSession && activeTaskSession != null &&
                        CapabilityPackCatalog.scratchShellAvailable(
                            isActiveTask = taskSessionEngine?.isTaskActive(conversationId) == true,
                            globalEnabledPacks = currentSettings().enabledCapabilityPacks,
                            effectiveTaskPacks = resolveEffectiveTaskPacks(),
                            boundWorkspaceReady = boundWorkspaceReady,
                        )
                }
                if (toolName == "scrape_web" && !currentSettings().searchCommonOptions.enableProviderScrape) {
                    return false
                }
                if (isMainBotSession) {
                    return toolName != "post_notification" ||
                        CapabilityPack.PHONE_DAILY in currentSettings().enabledCapabilityPacks
                }
                return !usesPackTools || CapabilityPackCatalog.isToolAllowedForPacks(toolName, resolveEffectiveTaskPacks())
            }

            fun scratchToolIfAuthorized(): List<Tool> {
                if (!isTaskToolCurrentlyAuthorized(SCRATCH_SHELL)) return emptyList()
                val ready = workspaceEntity?.takeIf { it.shellStatus == WorkspaceShellStatus.READY.name }
                    ?: return emptyList()
                val shell = scratchShells.computeIfAbsent(conversationId) {
                    TaskScratchShell(
                        context = context,
                        workspaceId = ready.id,
                        compatibilityMode = ready.shellCompatibilityMode,
                        workspaceRepository = workspaceRepository,
                    )
                }
                return listOf(shell.tool {
                    isTaskToolCurrentlyAuthorized(SCRATCH_SHELL) &&
                        workspaceRepository.isStdioWorkspaceReady(ready.id)
                })
            }

            val initialTaskPacks = if (usesPackTools) resolveEffectiveTaskPacks() else null
            val allowBrowserInteractForSession = when {
                activeTaskSession != null -> me.rerere.rikkahub.data.bot.CapabilityPack.BROWSER_INTERACT in initialTaskPacks.orEmpty()
                else -> me.rerere.rikkahub.data.bot.CapabilityPack.BROWSER_INTERACT in settings.enabledCapabilityPacks
            }

            val baseInvocationCtx = ToolInvocationContext(
                callerAssistantId = assistant.id.toString(),
                callerConversationId = conversationId.toString(),
                callerWorkspaceId = assistant.workspaceId?.toString(),
                isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                    .isHeadless(conversationId),
                isUnattended = resolveSessionUnattended(conversationId, activeTaskSession),
                modelCanSeeImages = Modality.IMAGE in model.inputModalities,
                isTaskSession = activeTaskSession != null,
                allowBrowserInteract = allowBrowserInteractForSession,
                isToolAuthorized = if (usesPackTools || isMainBotSession) ::isTaskToolCurrentlyAuthorized else null,
                // Tasks have no artificial step cap (maxTrips is a legacy display-only column).
                maxToolStepsOverride = 0,
            )
            val effectiveInitialTools = me.rerere.rikkahub.data.ai.tools
                .effectiveInitialExposedTools(settings.initialExposedTools)

            val isMemoryCurationSession = me.rerere.rikkahub.data.bot.MemoryCurationSessionRegistry
                .isCurationSession(conversationId)

            // P0-04: Enforce SessionKind strictly across memory and recent-chats access.
            val effectiveAssistant = when {
                isMemoryCurationSession -> assistant.copy(
                    enableMemory = false, // Curator inspects memories via dedicated curation tools
                    enableRecentChatsReference = false,
                    enabledSkills = emptySet(),
                )
                isScratchpadSession -> assistant.copy(
                    enableMemory = false,
                    useGlobalMemory = false,
                    enableRecentChatsReference = false,
                    enabledSkills = assistant.enabledSkills - "agent-core",
                )
                activeTaskSession != null -> assistant.copy(
                    // Task workers can read `<core_memory>` (via assistant.enableMemory) and query
                    // RAG via `memory_recall`, while `allowMemoryWriteTool = false` prevents writes.
                    enableRecentChatsReference = false,
                    enabledSkills = assistant.enabledSkills - "agent-core",
                )
                isMainBotSession -> assistant.copy(
                    // Main Bot never loads legacy single-agent `agent-core` skill prose.
                    enabledSkills = assistant.enabledSkills - "agent-core",
                )
                else -> assistant
            }
            val skillCatalog = runCatching { skillManager.listSkills() }.getOrDefault(emptyList())
            val hasEnabledJsSkill = CapabilityPackCatalog.hasEnabledJsSkill(
                effectiveAssistant.enabledSkills,
                skillCatalog,
            )
            val allowMemoryWriteTool = when {
                isMemoryCurationSession -> false
                isScratchpadSession -> false
                activeTaskSession != null -> false
                else -> effectiveAssistant.enableMemory
            }

            val allLocalTools = when {
                usesPackTools -> {
                    val options = me.rerere.rikkahub.data.bot.CapabilityPackCatalog
                        .localToolOptionsFor(initialTaskPacks.orEmpty())
                    localTools.getTools(options, baseInvocationCtx)
                        .filter { me.rerere.rikkahub.data.bot.CapabilityPackCatalog.isToolAllowedForPacks(it.name, initialTaskPacks.orEmpty()) }
                        .toMutableList()
                }
                isMainBotSession -> {
                    // Main Bot thin-orchestrator surface: lightweight direct tools + cron/workflow management.
                    // JS skills are local assets; mount run_js whenever an enabled skill needs it.
                    val mainOptions = CapabilityPackCatalog.mainToolOptions(settings.enabledCapabilityPacks)
                        .let { base ->
                            if (hasEnabledJsSkill && LocalToolOption.JsSkills !in base) {
                                base + LocalToolOption.JsSkills
                            } else base
                        }
                    localTools.getTools(mainOptions, baseInvocationCtx).toMutableList()
                }
                else -> localTools.getTools(assistant.localTools, baseInvocationCtx).toMutableList()
            }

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
            // Embedded Termux belongs to PHONE_DAILY capability pack (host-side device & SDCard access);
            // never leak it into pure WORKSPACE-only task sessions or thin Main Bot.
            val allowEmbeddedTermux = when {
                usesPackTools -> me.rerere.rikkahub.data.bot.CapabilityPack.PHONE_DAILY in initialTaskPacks.orEmpty()
                isMainBotSession -> false
                else -> true
            }
            if (allowEmbeddedTermux &&
                allLocalTools.none { it.name == "termux_run_command" } &&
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

            val allowWorkspaceDirect = when {
                usesPackTools -> me.rerere.rikkahub.data.bot.CapabilityPack.WORKSPACE in initialTaskPacks.orEmpty()
                isMainBotSession -> false // Main Bot uses workspace_status / workspace_manage and delegates coding to Task Sessions
                else -> true
            }
            val workspaceTools = if (allowWorkspaceDirect) {
                createWorkspaceToolsIfReady(
                    assistant.workspaceId?.toString(),
                    conversation.workspaceCwd,
                )
            } else {
                scratchToolIfAuthorized()
            }
            val workspaceToolApprovalOverrides = workspaceEntity?.toolApprovalOverrides().orEmpty()
            workspaceTools.forEach { wsTool ->
                ToolRegistry.register(
                    ToolRegistry.ToolEntry(
                        name = wsTool.name,
                        description = wsTool.description,
                        category = "workspace",
                        schema = runCatching { wsTool.parameters() }.getOrNull(),
                        needsApproval = if (wsTool.name == SCRATCH_SHELL) {
                            true
                        } else {
                            runCatching { wsTool.needsApproval(kotlinx.serialization.json.JsonObject(emptyMap())) }
                                .getOrElse {
                                    me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval(
                                        wsTool.name,
                                        workspaceToolApprovalOverrides,
                                    )
                                }
                        },
                        source = ToolRegistry.ToolSource.WORKSPACE,
                    )
                )
            }

            val allowMcpTools = when {
                usesPackTools -> me.rerere.rikkahub.data.bot.CapabilityPack.PRIVACY_EXTERNAL in initialTaskPacks.orEmpty()
                isMainBotSession -> false
                else -> true
            }
            val availableMcpTools = if (allowMcpTools) mcpManager.getAllAvailableTools(assistant.id) else emptyList()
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
                    execute = { args ->
                        mcpManager.callTool(
                            assistantId = assistant.id,
                            serverId = serverId,
                            toolName = tool.name,
                            args = args.jsonObject,
                            headless = baseInvocationCtx.isHeadless,
                            unattended = baseInvocationCtx.isUnattended,
                        )
                    },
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
            val directLocalTools = if (isMainBotSession) {
                // Main Bot thin-orchestrator surface: expose its lightweight coordination tools
                // directly without `code_mode` so Main Bot never executes scripts or recon itself.
                allLocalTools.filter { it.name != "eval_javascript" }
            } else {
                allLocalTools.filter {
                    !isCodeModeTool(it.name) && it.name != "eval_javascript"
                }
            }
            val codemodeLocalTools = if (isMainBotSession) {
                emptyList()
            } else {
                allLocalTools.filter { isCodeModeTool(it.name) }
            }
            val codemodeTools = codemodeLocalTools + mcpToolDefinitions

            val discoverableTools = buildDiscoverableToolMap(allLocalTools, mcpToolDefinitions, workspaceTools)
                .mapValues { (_, tool) ->
                    tool.copy(execute = { input ->
                        discoveredToolNames.add(tool.name)
                        tool.execute(input)
                    })
                }
            val dynamicMcpCache = java.util.concurrent.atomic.AtomicReference<List<Tool>?>(
                if (allowMcpTools) mcpToolDefinitions else null
            )
            fun loadDynamicMcpTools(): List<Tool> {
                dynamicMcpCache.get()?.let { return it }
                val loaded = runCatching {
                    kotlinx.coroutines.runBlocking {
                        mcpManager.getAllAvailableTools(assistant.id).map { (serverId, serverName, tool) ->
                            val mcpToolName = buildMcpToolName(serverId, serverName, tool.name)
                            val effectiveDesc = (tool.description?.takeIf { it.isNotBlank() }
                                ?: "MCP tool: ${tool.name} from $serverName").take(MAX_MCP_TOOL_DESC_CHARS)
                            Tool(
                                name = mcpToolName,
                                description = effectiveDesc,
                                parameters = { tool.inputSchema },
                                needsApproval = {
                                    me.rerere.rikkahub.data.ai.tools
                                        .ToolApprovalDefaults.requiresApproval(mcpToolName) ||
                                        tool.needsApproval
                                },
                                execute = { args ->
                                    mcpManager.callTool(
                                        assistantId = assistant.id,
                                        serverId = serverId,
                                        toolName = tool.name,
                                        args = args.jsonObject,
                                        headless = baseInvocationCtx.isHeadless,
                                        unattended = baseInvocationCtx.isUnattended,
                                    )
                                },
                            )
                        }
                    }
                }.getOrDefault(emptyList())
                dynamicMcpCache.compareAndSet(null, loaded)
                return dynamicMcpCache.get().orEmpty()
            }

            fun resolveDynamicTaskTools(): List<Tool> {
                if (activeTaskSession == null) return emptyList()
                val currentPacks = resolveEffectiveTaskPacks()
                val initialPacks = initialTaskPacks.orEmpty()
                val delta = resolveDynamicTaskPackDelta(initialPacks, currentPacks)
                val addedPacks = delta.addedPacks
                val removedPacks = delta.removedPacks
                if (addedPacks.isEmpty() && removedPacks.isEmpty()) return emptyList()
                val updatedCtx = baseInvocationCtx.copy(
                    allowBrowserInteract = me.rerere.rikkahub.data.bot.CapabilityPack.BROWSER_INTERACT in currentPacks,
                    isToolAuthorized = ::isTaskToolCurrentlyAuthorized,
                )
                return buildList {
                    if (addedPacks.isNotEmpty()) {
                        val addedOpts = me.rerere.rikkahub.data.bot.CapabilityPackCatalog
                            .localToolOptionsFor(addedPacks)
                        addAll(
                            localTools.getTools(addedOpts, updatedCtx).filter {
                                isTaskToolCurrentlyAuthorized(it.name)
                            }
                        )
                        if (me.rerere.rikkahub.data.bot.CapabilityPack.PHONE_DAILY in addedPacks &&
                            localTools.isEmbeddedTermuxInstalled()
                        ) {
                            add(localTools.embeddedTermuxTool)
                        }
                        if (me.rerere.rikkahub.data.bot.CapabilityPack.WORKSPACE in addedPacks) {
                            addAll(
                                runCatching {
                                    kotlinx.coroutines.runBlocking {
                                        createWorkspaceToolsIfReady(
                                            assistant.workspaceId?.toString(),
                                            conversation.workspaceCwd,
                                        )
                                    }
                                }.getOrDefault(emptyList())
                            )
                        }
                        if (me.rerere.rikkahub.data.bot.CapabilityPack.PRIVACY_EXTERNAL in addedPacks) {
                            addAll(loadDynamicMcpTools())
                        }
                    }
                    // Task-level WORKSPACE revocation fallback: once WORKSPACE disappears while
                    // the global pack is still enabled, an active task with a READY bound workspace
                    // falls back to the same temporary scratch shell instance/gate instead of
                    // ending up with no shell. Global WORKSPACE off remains fail-closed because
                    // isTaskToolCurrentlyAuthorized re-checks the live global gate.
                    if (shouldProvideScratchFallbackAfterPackChange(
                            delta = delta,
                            isActiveTask = taskSessionEngine?.isTaskActive(conversationId) == true,
                            globalEnabledPacks = currentSettings().enabledCapabilityPacks,
                            currentPacks = currentPacks,
                            boundWorkspaceReady = boundWorkspaceReady,
                        )
                    ) {
                        addAll(scratchToolIfAuthorized())
                    }
                }.filter { isTaskToolCurrentlyAuthorized(it.name) }
            }

            val invocationCtx = if (isMemoryCurationSession) {
                // Memory Curation runs with an exclusive allow-list of ONLY the 4 curation tools
                // and no dynamic/resolvable fallback paths — keeping core-memory write access
                // strictly isolated from ordinary tasks and capability packs.
                baseInvocationCtx.copy(
                    isToolAuthorized = { name -> me.rerere.rikkahub.data.bot.isMemoryCurationToolAuthorized(name) },
                    dynamicToolsProvider = { emptyList() },
                    resolvableToolsProvider = { emptyList() },
                )
            } else {
                baseInvocationCtx.copy(
                    // P0-05: Hot-reload newly granted packs (including lazy MCP & Termux) AND enforce
                    // immediate live revocation across direct tools, resolvable tools, and CodeMode.
                    isToolAuthorized = baseInvocationCtx.isToolAuthorized,
                    dynamicToolsProvider = { resolveDynamicTaskTools() },
                    resolvableToolsProvider = {
                        val dynamic = resolveDynamicTaskTools()
                        (discoverableTools.values + dynamic)
                            .filter { isTaskToolCurrentlyAuthorized(it.name) }
                            .distinctBy { it.name }
                    },
                )
            }

            // Snapshot & pin volatile-across-turns inputs (date, battery, memory, recent chats)
            // so consecutive turns in the same conversation preserve a byte-identical prefix.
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
            val isSetupSession = me.rerere.rikkahub.data.ai.config.AppConfigSession
                .isSetupConversation(conversationId) ||
                me.rerere.rikkahub.data.ai.config.AppConfigSession.isSetupTurnArmed(conversationId)

            // Freeze runtime state, but rebuild when the user's prompt, memory or setup policy changes.
            val freezeBotSystemPrefix = isMainBotSession || activeTaskSession != null
            val prefixConfigKey = if (freezeBotSystemPrefix) {
                me.rerere.rikkahub.data.ai.ConversationPrefixCache.PrefixConfigKey(
                    modelId = model.modelId,
                    reasoningLevel = assistant.reasoningLevel,
                    assistantId = assistant.id,
                    effectiveSystemPrompt = if (isMainBotSession) settings.botSoulPrompt else effectiveSystemPrompt,
                    enableWebSearch = assistant.enableWebSearch,
                    enableMemory = effectiveAssistant.enableMemory,
                    enableRecentChatsReference = effectiveAssistant.enableRecentChatsReference,
                    useGlobalMemory = effectiveAssistant.useGlobalMemory,
                    isSetupSession = isSetupSession,
                    workspaceId = null,
                    workspaceSdcardMode = null,
                    workspaceShellStatus = null,
                    sharedDirMounted = false,
                    workspaceCwd = null,
                    initialToolNames = emptyList(),
                    enabledSkillsSorted = emptyList(),
                    localeTag = "",
                    memoryVersion = coreMemoryStore?.currentVersion() ?: 0L,
                )
            } else {
                me.rerere.rikkahub.data.ai.ConversationPrefixCache.PrefixConfigKey(
                    modelId = model.modelId,
                    reasoningLevel = assistant.reasoningLevel,
                    assistantId = assistant.id,
                    effectiveSystemPrompt = effectiveSystemPrompt,
                    enableWebSearch = assistant.enableWebSearch,
                    enableMemory = effectiveAssistant.enableMemory,
                    enableRecentChatsReference = effectiveAssistant.enableRecentChatsReference,
                    useGlobalMemory = effectiveAssistant.useGlobalMemory,
                    isSetupSession = isSetupSession,
                    workspaceId = workspaceEntity?.id,
                    workspaceSdcardMode = workspaceSdcardMode,
                    workspaceShellStatus = workspaceEntity?.shellStatus,
                    sharedDirMounted = sharedDirMounted,
                    workspaceCwd = conversation.workspaceCwd,
                    initialToolNames = initialToolNamesSnapshot,
                    enabledSkillsSorted = effectiveAssistant.enabledSkills.sorted(),
                    localeTag = Locale.getDefault().toLanguageTag(),
                    // Only invalidate prefix cache when the fixed Core Profile Memory changes (every 3–7 days),
                    // NEVER when RAG memories are created/searched during active conversations.
                    memoryVersion = coreMemoryStore?.currentVersion() ?: 0L,
                )
            }
            val isFreshTurn = generationMessages.none { it.role == MessageRole.ASSISTANT }
            val idleRefreshMs = when {
                activeTaskSession != null -> 0L // Continuous worker run: strictly invariant system prompt
                isMainBotSession -> settings.contextArchive.idleMinutes.coerceAtLeast(1) * 60_000L
                else -> 0L
            }
            val prefixSnapshot = prefixCache.getOrCreate(
                conversationId = conversationId,
                configKey = prefixConfigKey,
                isFreshTurn = isFreshTurn,
                idleRefreshMs = idleRefreshMs,
                batteryProvider = {
                    val bm = context.getSystemService(android.content.Context.BATTERY_SERVICE)
                        as? android.os.BatteryManager
                    bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
                },
            )

            val yoloSnapshot = toolApprovalPreferences.currentYolo()
            val alwaysAllowedSnapshot = toolApprovalPreferences.current()
            val effectiveTurnPermissionMode = if (
                (me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                    .shouldAutoApprove(conversationId) && activeTaskSession == null) || isSetupSession
            ) {
                null
            } else {
                toolApprovalPreferences.currentPermissionMode()
            }
            val allowRemoteBuiltInToolsInManual =
                toolApprovalPreferences.currentAllowBuiltInServerToolsInManual()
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

            // Honor explicit user search OFF toggle in Main Bot & Scratchpad; Task workers keep web search.
            // When provider built-in search is unavailable/disabled (manual mode without explicit
            // consent, unsupported provider, etc.), fall back to local approval-gated search_web.
            val webSearchTools = if (
                !isMemoryCurationSession && shouldUseExternalWebSearch(
                    assistant = assistant,
                    model = model,
                    provider = resolvedProvider,
                    mode = effectiveTurnPermissionMode,
                    allowRemoteBuiltInToolsInManual = allowRemoteBuiltInToolsInManual,
                    forceTaskSearch = activeTaskSession != null,
                )
            ) {
                createSearchTools(settings, today = prefixSnapshot.pinnedDate, mediaContext = context)
            } else {
                emptyList()
            }
            val effectiveBuiltInToolsForTurn = resolveEffectiveBuiltInTools(
                model = model,
                provider = resolvedProvider,
                mode = effectiveTurnPermissionMode,
                allowRemoteBuiltInToolsInManual = allowRemoteBuiltInToolsInManual,
            )
            val webSearchActiveForPrompt = assistant.enableWebSearch ||
                webSearchTools.any { it.name == "search_web" } ||
                BuiltInTools.Search in effectiveBuiltInToolsForTurn
            val skillTools = if (!isMemoryCurationSession && effectiveAssistant.enabledSkills.isNotEmpty()) {
                createSkillTools(
                    enabledSkills = effectiveAssistant.enabledSkills,
                    allSkills = skillCatalog,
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
                // P0-03: Only auto-approve inner CodeMode tools when shouldAutoApprove is true
                // (never bypass user approval for markBrowserHeadless Task Sessions!).
                isHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                    .shouldAutoApprove(conversationId),
                allowFetch = !isSetupSession && codemodeTools.any { it.name == "web_fetch" },
                isToolAuthorized = { name -> isTaskToolCurrentlyAuthorized(name) },
                dynamicToolsProvider = {
                    resolveDynamicTaskTools().filter { isCodeModeTool(it.name) || it.name.startsWith("mcp_") }
                },
            )

            val setupSessionTools = if (isSetupSession) {
                me.rerere.rikkahub.data.ai.config.AppConfigSession.createSetupTools(
                    context = context,
                    settingsStore = settingsStore,
                    mcpManager = mcpManager,
                    skillManager = skillManager,
                    localTools = localTools,
                    callerAssistantId = assistant.id,
                    invocationContext = invocationCtx,
                )
            } else {
                emptyList()
            }

            val scratchpadExcluder: suspend () -> Set<Uuid> = {
                runCatching { taskSessionRepository?.listScratchpadIds()?.toSet().orEmpty() }
                    .getOrDefault(emptySet())
            }
            val conversationRecallTools = if (isMemoryCurationSession) {
                emptyList()
            } else {
                val taskParentId = activeTaskSession?.parentConversationId
                me.rerere.rikkahub.data.ai.tools.createConversationTools(
                    conversationRepo = conversationRepo,
                    assistantId = assistant.id,
                    currentConversationId = conversationId,
                    excludedConversationIdsProvider = scratchpadExcluder,
                    includeCrossConversationTools = !isScratchpadSession && activeTaskSession == null && effectiveAssistant.enableRecentChatsReference,
                    parentConversationId = taskParentId,
                    allowedCrossConversationIds = setOfNotNull(taskParentId),
                    conversationLoader = ::loadConversationLiveOrPersisted,
                )
            }

            suspend fun buildTaskReadiness(
                packs: Set<CapabilityPack>,
                taskId: Uuid? = null,
            ): me.rerere.rikkahub.data.bot.TaskToolReadiness {
                val owner = currentSettings().let { live ->
                    live.getAssistantById(assistant.id) ?: assistant
                }
                val workerCtx = baseInvocationCtx.copy(
                    isTaskSession = true,
                    isHeadless = true,
                    isToolAuthorized = { name -> CapabilityPackCatalog.isToolAllowedForPacks(name, packs) },
                )
                val workerNames = localTools.getTools(
                    CapabilityPackCatalog.localToolOptionsFor(packs),
                    workerCtx,
                ).map { it.name }
                    .filter { CapabilityPackCatalog.isToolAllowedForPacks(it, packs) }
                    .distinct()
                    .sorted()
                val workspaceNames = if (CapabilityPack.WORKSPACE in packs) {
                    runCatching { createWorkspaceToolsIfReady(owner.workspaceId?.toString()) }
                        .getOrDefault(emptyList())
                        .map { it.name }
                        .distinct()
                        .sorted()
                } else emptyList()
                val mcpNames = if (CapabilityPack.PRIVACY_EXTERNAL in packs) {
                    runCatching {
                        mcpManager.getAllAvailableTools(owner.id).map { (id, server, tool) ->
                            buildMcpToolName(id, server, tool.name)
                        }
                    }.getOrDefault(emptyList()).distinct().sorted()
                } else emptyList()
                val packTools = CapabilityPack.entries.associate { pack ->
                    pack.wire to when {
                        pack !in packs -> emptyList()
                        pack == CapabilityPack.WORKSPACE -> workspaceNames
                        pack == CapabilityPack.PRIVACY_EXTERNAL ->
                            (workerNames.filter { CapabilityPackCatalog.isToolAllowedForPacks(it, setOf(pack)) } + mcpNames)
                                .distinct().sorted()
                        else -> workerNames.filter {
                            CapabilityPackCatalog.isToolAllowedForPacks(it, setOf(pack))
                        }
                    }
                }
                val isActiveTask = taskId != null && taskSessionEngine?.isTaskActive(taskId) == true
                val baseline = workerBaselineTools(owner, packs, isActiveTask)
                val scratchAvailable = SCRATCH_SHELL in baseline
                val unavailable = buildList {
                    if (CapabilityPack.WORKSPACE in packs && workspaceNames.isEmpty()) {
                        add("workspace: PRoot not READY (or no bound workspace) — zero workspace tools mount")
                    }
                    if (CapabilityPack.WORKSPACE !in packs && !scratchAvailable) {
                        add(
                            "workspace_scratch_shell: unavailable (requires an active task, global workspace enabled, " +
                                "bound workspace READY, and no task workspace pack)",
                        )
                    }
                    if (CapabilityPack.PRIVACY_EXTERNAL in packs && mcpNames.isEmpty()) {
                        add("privacy_external: no connected MCP tools")
                    }
                    if (CapabilityPack.PHONE_DAILY in packs && !localTools.isEmbeddedTermuxInstalled()) {
                        add("phone_daily: Embedded Termux not installed — termux_*/whisper_*/transcribe_audio_file unavailable")
                    }
                    add("browser_get_cookies: always denied")
                    add("legacy subagent_* tools: retired in Bot mode (use task_dispatch)")
                }
                val available = (baseline +
                    packs.flatMap { packTools[it.wire].orEmpty() })
                    .distinct()
                    .sorted()
                return me.rerere.rikkahub.data.bot.TaskToolReadiness(
                    availableTools = available,
                    baselineTools = baseline,
                    packTools = packTools,
                    unavailableNotes = unavailable,
                    workspaceReady = workspaceNames.isNotEmpty(),
                    mcpToolCount = mcpNames.size,
                    scratchShellAvailable = scratchAvailable,
                )
            }

            val botOrchestrationTools = if (
                !isMemoryCurationSession &&
                isMainBotSession &&
                taskSessionEngine != null &&
                taskSessionRepository != null &&
                taskArtifactRepository != null &&
                taskEscalationCoordinator != null
            ) {
                val memoryRecallForMain = if (effectiveAssistant.enableMemory) {
                    listOf(
                        me.rerere.rikkahub.data.ai.tools.buildMemoryRecallTool(toolName = "memory_search") {
                            if (effectiveAssistant.useGlobalMemory) {
                                memoryRepository.getGlobalMemories()
                            } else {
                                memoryRepository.getMemoriesOfAssistant(effectiveAssistant.id.toString())
                            }
                        }
                    )
                } else {
                    emptyList()
                }
                me.rerere.rikkahub.data.bot.mainBotOrchestrationTools(
                    engine = taskSessionEngine,
                    taskSessionRepo = taskSessionRepository,
                    taskArtifactRepo = taskArtifactRepository,
                    escalationCoordinator = taskEscalationCoordinator,
                    workspaceRepo = workspaceRepository,
                    settingsStore = settingsStore,
                    parentConversationId = conversationId,
                    turnRoutingProvider = { activeTurnRouting(conversationId) },
                    toolReadinessProvider = { packs, taskId -> buildTaskReadiness(packs, taskId) },
                ) + conversationRecallTools + memoryRecallForMain + Tool(
                    name = "task_tools",
                    description = "Inspect the authoritative Main Bot/worker tool catalog, enabled capability packs, and live runtime readiness (PRoot workspace, Embedded Termux, connected MCP). This grants no permissions.",
                    parameters = { me.rerere.ai.core.InputSchema.Obj(kotlinx.serialization.json.JsonObject(emptyMap())) },
                    execute = {
                        val live = currentSettings()
                        val packs = live.enabledCapabilityPacks
                        val readiness = buildTaskReadiness(packs)
                        val mainTools = buildSet {
                            addAll(CapabilityPackCatalog.MAIN_BOT_LOCAL_TOOLS)
                            addAll(CapabilityPackCatalog.MAIN_BOT_ORCHESTRATION_TOOLS)
                            if (CapabilityPack.PHONE_DAILY in packs) add("post_notification")
                            if (CapabilityPack.WORKSPACE in packs || CapabilityPack.PHONE_DAILY in packs ||
                                CapabilityPackCatalog.hasEnabledJsSkill(
                                    effectiveAssistant.enabledSkills,
                                    runCatching { skillManager.listSkills() }.getOrDefault(emptyList()),
                                )
                            ) add("run_js")
                            if (webSearchActiveForPrompt) {
                                add("search_web")
                                add("web_fetch")
                                add("web_extract")
                            }
                            if (effectiveAssistant.enableMemory) add("memory_search")
                        }.sorted()
                        val payload = buildJsonObject {
                            put("note", "Live inventory; does not grant Android permissions or authorization.")
                            put("main_bot_tools", buildJsonArray { mainTools.forEach { add(it) } })
                            put("baseline_tools", buildJsonArray {
                                readiness.baselineTools.forEach { add(it) }
                            })
                            put("enabled_packs", buildJsonArray {
                                CapabilityPack.entries.filter { it in packs }.map { it.wire }.sorted()
                                    .forEach { add(it) }
                            })
                            put("packs", buildJsonObject {
                                for (pack in CapabilityPack.entries) {
                                    val enabled = pack in packs
                                    val tools = if (enabled) readiness.packTools[pack.wire].orEmpty() else emptyList()
                                    put(pack.wire, buildJsonObject {
                                        put("enabled", enabled)
                                        put("tools", buildJsonArray { tools.forEach { add(it) } })
                                        put("status", when {
                                            !enabled -> "disabled"
                                            pack == CapabilityPack.WORKSPACE && !readiness.workspaceReady -> "not_ready: PRoot workspace not READY"
                                            enabled && tools.isEmpty() -> "not_ready: no tools currently available"
                                            else -> "ready"
                                        })
                                    })
                                }
                            })
                            put("workspace_ready", readiness.workspaceReady)
                            put("scratch_shell_available", readiness.scratchShellAvailable)
                            put("connected_mcp_tools", readiness.mcpToolCount)
                            put("available_worker_tools", buildJsonArray {
                                readiness.availableTools.forEach { add(it) }
                            })
                            put("unavailable", buildJsonArray {
                                readiness.unavailableNotes.forEach { add(it) }
                            })
                        }
                        listOf(UIMessagePart.Text(payload.toString()))
                    },
                )
            } else {
                conversationRecallTools
            }

            val taskWorkerTools = if (
                !isMemoryCurationSession &&
                activeTaskSession != null &&
                taskSessionEngine != null &&
                taskArtifactRepository != null
            ) {
                // Read-only RAG lookup for workers; writes are disallowed via allowMemoryWriteTool=false.
                val workerMemoryRecall = if (effectiveAssistant.enableMemory) {
                    listOf(
                        me.rerere.rikkahub.data.ai.tools.buildMemoryRecallTool(toolName = "memory_recall") {
                            if (effectiveAssistant.useGlobalMemory) {
                                memoryRepository.getGlobalMemories()
                            } else {
                                memoryRepository.getMemoriesOfAssistant(effectiveAssistant.id.toString())
                            }
                        }
                    )
                } else {
                    emptyList()
                }
                me.rerere.rikkahub.data.bot.taskWorkerLifecycleTools(
                    engine = taskSessionEngine,
                    taskArtifactRepo = taskArtifactRepository,
                    taskConversationId = conversationId,
                    taskWorkspaceId = effectiveAssistant.workspaceId,
                    scratchTmpExporter = scratchTmpExporterFor(conversationId),
                    activeScratchShellProvider = { scratchShells.containsKey(conversationId) },
                ) + workerMemoryRecall
            } else {
                emptyList()
            }

            // Top-level tools declared up front:
            val isCurationConvExcluded: suspend (Uuid) -> Boolean = { candidateId ->
                val repo = taskSessionRepository
                    ?: error("TaskSessionRepository unavailable for exclusion check")
                val row = repo.getById(candidateId)
                row != null && row.sessionKind != me.rerere.rikkahub.data.bot.SessionKind.MAIN_BOT
            }
            val tools = if (isMemoryCurationSession && coreMemoryStore != null) {
                val ownerId = if (assistant.useGlobalMemory) {
                    MemoryRepository.GLOBAL_MEMORY_ID
                } else {
                    assistant.id.toString()
                }
                me.rerere.rikkahub.data.bot.buildMemoryCurationTools(
                    coreMemoryStore = coreMemoryStore,
                    memoryRepository = memoryRepository,
                    conversationRepository = conversationRepo,
                    memoryOwnerId = ownerId,
                    isConversationExcluded = isCurationConvExcluded,
                    sessionId = conversationId,
                    loadRecentTasks = ::loadTasksForCuration,
                    readTaskDigest = contextArchiveStore?.let { store -> store::recentTaskDigest },
                    writeTaskDigest = contextArchiveStore?.let { store -> { content: String -> store.writeRecentTaskDigest(content) } },
                    taskSummaryDays = settings.contextArchive.taskSummaryDays,
                )
            } else {
                buildList {
                    addAll(directLocalTools)
                    addAll(workspaceTools)
                    addAll(webSearchTools)
                    addAll(skillTools)
                    addAll(botOrchestrationTools)
                    addAll(taskWorkerTools)
                    addAll(setupSessionTools)
                    if (!isMainBotSession || codemodeTools.isNotEmpty()) {
                        add(codeModeTool)
                    }
                }.distinctBy { it.name }
            }

            val channelAddendum = session.activeTurnAddendum?.takeIf { it.isNotBlank() }
                ?: me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.get(conversationId)
            val supportsRikkaUi = !baseInvocationCtx.isHeadless && channelAddendum.isNullOrBlank() && !isSetupSession
            val hasMediaSearchTool = webSearchTools.any { it.name == "search_media" }

            val overrideStableSystemPrompt: String? = when {
                isMemoryCurationSession -> me.rerere.rikkahub.data.bot.MemoryCurationPrompts.SYSTEM_PROMPT
                activeTaskSession != null -> me.rerere.rikkahub.data.bot.BotPrompts.buildTaskWorkerStablePrompt(
                    presentationMode = activeTaskSession.presentationMode,
                    webSearchEnabled = true,
                )
                isSetupSession -> listOf(
                    me.rerere.rikkahub.data.bot.BotPrompts.buildMainBotStablePrompt(
                        customSoulPrompt = settings.botSoulPrompt,
                        includeRikkaUi = false,
                    ),
                    me.rerere.rikkahub.data.ai.config.AppConfigSession.buildSetupSystemPrompt(),
                ).joinToString("\n\n")
                isMainBotSession -> me.rerere.rikkahub.data.bot.BotPrompts.buildMainBotStablePrompt(
                    customSoulPrompt = settings.botSoulPrompt,
                    includeRikkaUi = supportsRikkaUi,
                    webSearchEnabled = webSearchActiveForPrompt,
                    hasMediaSearchTool = hasMediaSearchTool,
                )
                supportsRikkaUi -> {
                    // Place IntelligentUi prompt in the stable prefix (matching Main Bot's KV-Cache layout)
                    // rather than in volatile systemAddendum so multi-turn regular chats maximize prefix cache hits.
                    val basePrompt = if (effectiveAssistant.allowConversationSystemPrompt && !conversation.customSystemPrompt.isNullOrBlank()) {
                        conversation.customSystemPrompt.trim()
                    } else {
                        effectiveAssistant.systemPrompt.trim()
                    }
                    listOf(
                        basePrompt,
                        me.rerere.rikkahub.data.ai.IntelligentUi.buildPrompt(
                            webSearchEnabled = webSearchActiveForPrompt,
                            hasMediaSearchTool = hasMediaSearchTool,
                        ).trimEnd(),
                    ).filter { it.isNotBlank() }.joinToString("\n\n")
                }
                else -> null
            }

            val effectiveSystemAddendum = when {
                isMemoryCurationSession -> null
                activeTaskSession != null -> {
                    // The complete <task_brief> + <context_slice> + <execution_env> is delivered
                    // as the task worker's first user message (TaskSessionEngine). Do not inject
                    // a second, title-only <task_brief> here; keep only custom/addendum prompt.
                    (channelAddendum?.takeIf { it.isNotBlank() }
                        ?: conversation.customSystemPrompt?.takeIf { it.isNotBlank() && !assistant.allowConversationSystemPrompt })
                        ?.takeIf { it.isNotBlank() }
                }
                isMainBotSession -> {
                    val allModels = settings.providers.filter { it.enabled }.flatMap { it.models }
                    fun modelLabel(id: Uuid?): String =
                        allModels.firstOrNull { it.id == id }?.displayName ?: "default"
                    val effectiveMainModelId = effectiveAssistant.chatModelId ?: settings.chatModelId
                    val wsStatusSummary = workspaceEntity?.let { ws ->
                        "${ws.name} (${ws.shellStatus}, sdcard=${workspaceRepository.effectiveSdcardMode(ws).name})"
                    } ?: "not_initialized"
                    val mainDynamic = me.rerere.rikkahub.data.bot.BotPrompts.buildMainBotDynamicState(
                        permissionMode = toolApprovalPreferences.currentPermissionMode().name,
                        enabledPacks = settings.enabledCapabilityPacks,
                        fastModelLabel = modelLabel(settings.fastModelId),
                        mainModelLabel = modelLabel(effectiveMainModelId),
                        deepModelLabel = modelLabel(settings.deepModelId ?: effectiveMainModelId),
                        workspaceSummary = wsStatusSummary,
                    )
                    val recentTasksPrompt = runCatching {
                        taskSessionRepository?.listTasks(limit = 10).orEmpty()
                    }.getOrDefault(emptyList()).let { tasks ->
                        me.rerere.rikkahub.data.bot.BotPrompts.buildRecentTasksPrompt(tasks)
                    }.takeIf { it.isNotBlank() }
                    listOfNotNull(mainDynamic, recentTasksPrompt, channelAddendum).joinToString("\n\n")
                }
                else -> channelAddendum
            }

            // P0-01: ALWAYS merge via ContextCompactionView.mergeGeneratedMessages when view != null
            // so request-only MicroCompact mutations (microCompactedMessageIds) NEVER overwrite
            // authoritative tool outputs, attachments, or reasoning stored in Conversation/Room.
            fun mergeSnapshotInto(
                base: Conversation,
                messages: List<UIMessage>,
                rollbackMessageIds: Set<Uuid> = emptySet(),
            ): Conversation {
                val current = if (rollbackMessageIds.isNotEmpty()) {
                    ContextCompactionView.rollbackMessageIds(base, rollbackMessageIds)
                } else {
                    base
                }
                val view = compactedMessageView
                return if (view != null) {
                    ContextCompactionView.mergeGeneratedMessages(current, view, messages)
                } else current.updateCurrentMessages(messages)
            }
            val cancelledSnapshot = java.util.concurrent.atomic.AtomicReference<List<UIMessage>?>()
            var lastModelRequestRealtimeMs = 0L
            var lastObservedNetworkEpoch = NetworkChangeMonitor.currentNetworkEpoch()
            generationLoop.generateText(
                onCancelledSnapshot = cancelledSnapshot::set,
                onBackgroundToolPending = if (activeTaskSession != null) { pendingTool ->
                    runCatching {
                        taskEscalationCoordinator?.registerToolApprovalWait(
                            taskConversationId = conversationId,
                            toolCallId = pendingTool.toolCallId,
                            toolName = pendingTool.toolName,
                            argsPreview = pendingTool.input,
                        )
                    }
                } else null,
                settings = settings,
                model = model,
                processingStatus = session.processingStatus,
                // Read once per call so the surface that wrote the addendum (Telegram bot,
                // anything else) gets its runtime context into the system prompt without
                // having to plumb a parameter all the way through sendMessage. Returns null
                // for in-app conversations that didn't register one.
                systemAddendum = effectiveSystemAddendum,
                overrideStableSystemPrompt = overrideStableSystemPrompt,
                includeProcessReporting = (activeTaskSession == null && !isMemoryCurationSession),
                allowMemoryWriteTool = allowMemoryWriteTool,
                isToolAutoApproved = { toolName ->
                    // YOLO mode ("I AM STUPID" toggle in Settings → Tool approvals): every
                    // tool auto-approves. User opted into this explicitly. HARDLINE still
                    // blocks rm -rf / et al — that check runs BEFORE auto-approval in
                    // GenerationLoop, so YOLO can't smuggle one through.
                    //
                    // Headless conversations (cron-driven) also auto-approve EVERY tool;
                    // the user pre-authorised the schedule itself at job-creation time
                    // and there's no UI surface to prompt at fire time.
                    //
                    // Otherwise: "Allow for this chat" (in-memory, per-conversation) OR
                    // "Always Allow" (DataStore-backed, across the whole app). The
                    // Once-grant lives in the message itself as
                    // ToolApprovalState.Approved, so it's already handled by the regular
                    // Pending → Approved transition.
                    //
                    // ask_user is a human-input request, NOT a permission gate. It must pause
                    // for the user whenever there's a surface to ask on (the in-app question card
                    // or the Telegram clarify flow), so it ignores YOLO and the allow-lists —
                    // otherwise it auto-executes its placeholder body and returns
                    // ask_user_unavailable. In a headless run (cron / sub-agent) there's nobody to
                    // answer, so it still auto-approves there and falls through to that graceful
                    // envelope instead of hanging the turn.
                    if (toolName == "ask_user") {
                        me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                            .shouldAutoApprove(conversationId)
                    } else if (toolName in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.NO_ALWAYS_ALLOW &&
                        !me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId)) {
                        false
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
                    // P0-03: Isolated Task Sessions obey user's MANUAL / AUTO_REVIEW / FULL_ACCESS policy!
                    // Only truly unattended Cron/Workflow runs (shouldAutoApprove == true) bypass interactive mode.
                    if ((me.rerere.rikkahub.data.ai.tools.HeadlessConversations.shouldAutoApprove(conversationId) && activeTaskSession == null) || isSetupSession) {
                        null
                    } else {
                        toolApprovalPreferences.currentPermissionMode()
                    }
                },
                allowRemoteBuiltInToolsInManual = {
                    toolApprovalPreferences.currentAllowBuiltInServerToolsInManual()
                },
                trustedUserIntent = trustedUserIntent,
                persistToolState = true,
                onAfterToolExecution = { generatedMessages ->
                    if (messageRange != null || !settings.enableAutoCompaction) {
                        null
                    } else {
                        val actualPromptTokens = generatedMessages.lastOrNull()?.usage
                            ?.promptTokens
                            ?.takeIf { it > 0 }
                        // The provider reports usage before tool execution. Estimate only the
                        // execution result appended afterwards so the threshold reflects the
                        // next request without turning automatic compaction into a preflight
                        // estimate of an otherwise unverified conversation.
                        val nextRequestTokens = ContextBudgetPlanner
                            .estimateInputTokens(generatedMessages)
                        val triggerTokens = automaticCompactionTriggerTokens(settings, model)
                        if (actualPromptTokens == null ||
                            triggerTokens == null ||
                            nextRequestTokens < triggerTokens
                        ) {
                            null
                        } else {
                            Log.i(
                                TAG,
                                "Actual prompt usage reached compaction threshold after tool execution: " +
                                    "$actualPromptTokens reported, $nextRequestTokens including tool results " +
                                    ">= $triggerTokens",
                            )
                            val compacted = prepareMessagesForGeneration(
                                conversation = getConversationFlow(conversationId).value,
                                settings = settings,
                                assistant = assistant,
                                model = model,
                                processingStatus = session.processingStatus,
                                force = true,
                            )
                            // Suppress intrusive inline compaction cards on the Main Bot stream
                            // (metrics and active summary remain inspectable via MainSessionInspector).
                            if (!isMainBotSession) {
                                compacted.newlyCreatedAutoCompaction?.let { compaction ->
                                    generatedMessages.lastOrNull()
                                        ?.takeIf { it.role == MessageRole.ASSISTANT }
                                        ?.let { sourceMessage ->
                                            attachAutomaticCompactionPresentation(
                                                conversationId = conversationId,
                                                messageId = sourceMessage.id,
                                                compaction = compaction,
                                            )
                                        }
                                }
                            }
                            compactedMessageView = compacted
                            compacted.messages
                        }
                    }
                },
                onBeforeModelRequest = {
                    val fgsReady = awaitForegroundWorkReady()
                    val now = SystemClock.elapsedRealtime()
                    val epoch = NetworkChangeMonitor.currentNetworkEpoch()
                    val networkChanged = epoch != lastObservedNetworkEpoch
                    val idleTooLong = lastModelRequestRealtimeMs > 0L &&
                        now - lastModelRequestRealtimeMs >= STALE_CONNECTION_IDLE_GAP_MS
                    if (networkChanged || idleTooLong) {
                        NetworkChangeMonitor.evictIdleConnections(
                            if (networkChanged) "network_epoch_changed" else "post_idle_gap"
                        )
                    }
                    lastModelRequestRealtimeMs = now
                    lastObservedNetworkEpoch = epoch
                    if (!fgsReady && !isForeground.value) {
                        Log.w(
                            TAG,
                            "Background model request without foreground-service readiness; " +
                                "Doze/OEM may interrupt the connection (bounded retry will recover)",
                        )
                    }
                },
                messages = generationMessages,
                assistant = effectiveAssistant,
                conversationId = conversationId,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                prefixSnapshot = prefixSnapshot,
                // RAG memories are queried on-demand via tools (never injected into system prompt).
                memories = emptyList(),
                inputTransformers = buildList {
                    addAll(inputTransformers)
                    add(templateTransformer)
                    // Only inject workspace instructions/AGENTS.md when this session actually has
                    // workspace execution rights (NEVER into Main Bot, Memory Curation, or tasks
                    // without WORKSPACE capability pack).
                    val allowWorkspaceReminder = !isMainBotSession &&
                        !isMemoryCurationSession &&
                        (activeTaskSession == null ||
                            me.rerere.rikkahub.data.bot.CapabilityPack.WORKSPACE in initialTaskPacks.orEmpty())
                    if (allowWorkspaceReminder) {
                        add(workspaceReminderTransformer)
                    }
                },
                outputTransformers = outputTransformers,
                tools = tools,
                invocationContext = invocationCtx,
                // Steer drain: claimed entries are injected into the running turn at the
                // next model-call boundary (see GenerationHandler / session queue docs).
                pendingSteerProvider = session::drainSteer,
            ).onCompletion { completionCause ->
                // 取消 Live Update 通知
                cancelLiveUpdateNotification(conversationId)

                // 可能被取消了，或者意外结束，兜底更新。Apply atomically against the latest
                // state so a concurrent steer/translation/metadata update is never reverted.
                val cancelledMessages = cancelledSnapshot.get()
                val updatedConversation = persistenceMutexFor(conversationId).withLock {
                    transitionConversationState(conversationId) { current ->
                        val finalState = cancelledMessages?.let { mergeSnapshotInto(current, it) } ?: current
                        finalState.copy(
                            messageNodes = finalState.messageNodes.map { node ->
                                node.copy(messages = node.messages.map { it.finishReasoning() })
                            },
                            updateAt = Instant.now()
                        )
                    }?.second ?: getConversationFlow(conversationId).value
                }
                // The stream may end because it is waiting for approval, because the user
                // stopped it, or because transport failed. All three cases must leave the latest
                // partial assistant message and tool calls on disk.
                markStreamingPersistence(conversationId)
                // onCompletion also runs for cancellation. Keep this final write alive after a
                // user presses Stop so a cancelled job cannot discard its last partial chunk.
                withContext(NonCancellable) {
                    if (persistStreamingStateNow(conversationId, updateSearchIndex = true)) {
                        streamingPersistScheduler.markPersisted(conversationId)
                    }
                    // Update TaskSession progress counters if this is an isolated Task Session.
                    if (activeTaskSession != null && taskSessionRepository != null) {
                        // Same counters the task engine persists, so the order of the two writes
                        // cannot change the result. Scheduled runs have no other progress writer.
                        me.rerere.rikkahub.data.bot.TaskExecutionRegistry.progressFor(conversationId)
                            ?.let { (steps, tokensIn, tokensOut) ->
                                runCatching {
                                    taskSessionRepository.updateProgress(conversationId, steps, tokensIn, tokensOut)
                                }
                            }
                    }
                }
                // Tier 2 Shadow Compaction: after a clean interactive turn completes, asynchronously
                // pre-compute the next structured checkpoint in the background so the next swap is 0ms.
                if (completionCause == null && activeTaskSession == null && settings.enableAutoCompaction) {
                    scheduleShadowCompactionIfNeeded(
                        conversationId = conversationId,
                        settings = settings,
                        model = model,
                        allowMemoryExtraction = isMainBotSession && effectiveAssistant.enableMemory,
                    )
                }

                // A Pending tool is an intentional pause, not a completed response. Surface the
                // approval request when the UI is backgrounded so the foreground-service chip
                // disappearing is not mistaken for the turn finishing. Transport failures and
                // cancellation are reported by their existing error paths and must not emit a
                // misleading completion notification here.
                if (
                    completionCause == null &&
                    !isForeground.value &&
                    settings.displaySetting.enableNotificationOnMessageGeneration
                ) {
                    val pendingTool = updatedConversation.currentMessages
                        .asReversed()
                        .asSequence()
                        .flatMap { it.parts.asReversed().asSequence() }
                        .filterIsInstance<UIMessagePart.Tool>()
                        .firstOrNull { it.isPending }
                    if (pendingTool != null) {
                        sendToolApprovalRequiredNotification(
                            conversationId = conversationId,
                            senderName = senderName,
                            pendingTool = pendingTool,
                        )
                    } else {
                        sendGenerationDoneNotification(conversationId, senderName)
                    }
                }
            }.collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        val updatedConversation = persistenceMutexFor(conversationId).withLock {
                            // Ordinary stream snapshots only update already-generated messages;
                            // they cannot remove an attachment. Skip the O(history) cleanup scan
                            // on every frame and keep it for rollback/delete/explicit saves.
                            transitionConversationState(
                                conversationId,
                                cleanupRemovedFiles = chunk.rollbackMessageIds.isNotEmpty(),
                            ) { current ->
                                mergeSnapshotInto(current, chunk.messages, chunk.rollbackMessageIds)
                            }?.second ?: getConversationFlow(conversationId).value
                        }
                        markStreamingPersistence(conversationId)
                        // Non-suspending: the throttled Room write runs on IO off the collector.
                        streamingPersistScheduler.schedule(conversationId)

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
        }

        val generationFailure = generationResult.exceptionOrNull()
        val lastMessage = getConversationFlow(conversationId).value.currentMessages.lastOrNull()
        // A tool round normally ends with an ASSISTANT message containing executed
        // tool calls. That message is still a valid point for a context-limit retry:
        // compact the conversation and retry after the tool results have been stored.
        val canRetryAfterContextLimit =
            lastMessage?.role != MessageRole.ASSISTANT ||
                lastMessage.getTools().any { it.isExecuted }
        if (
            allowContextRetry &&
            messageRange == null &&
            settings.enableAutoCompaction &&
            generationFailure != null &&
            generationFailure.isContextLimitError() &&
            canRetryAfterContextLimit
        ) {
            // Some providers omit context_length metadata or reject requests because their
            // system/tool schema overhead is larger than the local estimate. Force one
            // compaction pass and retry the same user turn once before surfacing the provider
            // error. The partial-output guard above prevents duplicating an already-streamed
            // assistant response.
            val session = getOrCreateSession(conversationId)
            val forcedView = runCatching {
                prepareMessagesForGeneration(
                    conversation = getConversationFlow(conversationId).value,
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    processingStatus = session.processingStatus,
                    force = true,
                    compactEntireContext = true,
                )
            }.onFailure {
                Log.w(TAG, "Context-limit retry compaction failed", it)
            }.getOrNull()
            if (forcedView?.compaction != null) {
                forcedView.newlyCreatedAutoCompaction?.takeUnless { conversationId == MAIN_BOT_CONVERSATION_ID }?.let { compaction ->
                    getConversationFlow(conversationId).value.currentMessages
                        .lastOrNull { it.role == MessageRole.ASSISTANT }
                        ?.let { sourceMessage ->
                            attachAutomaticCompactionPresentation(
                                conversationId = conversationId,
                                messageId = sourceMessage.id,
                                compaction = compaction,
                            )
                        }
                }
                return handleMessageComplete(
                    conversationId = conversationId,
                    messageRange = null,
                    allowContextRetry = false,
                )
            }
        }

        // Retry status is transient. Clear it before surfacing the final result so a failed
        // stream does not leave the conversation stuck on “retrying” after the error card appears.
        getOrCreateSession(conversationId).processingStatus.value = null

        generationResult.onFailure {
            if (it is CancellationException) throw it
            sessions[conversationId]?.messageQueue?.pause()

            // 取消 Live Update 通知
            cancelLiveUpdateNotification(conversationId)

            // Persist the in-memory snapshot so the Auto/Pending → Denied transitions
            // GenerationLoop did inside its try/catch (the "generation_failed" recovery
            // path) survive a process restart. Without this, the failure path only
            // updates memory and the persisted DB row keeps the stale Pending state
            // forever — replay would re-run the loop against unrecoverable shape.
            runCatching {
                // A failed turn is always "stalled" (see isStalledTurn) - surface the continue
                // chip via the same chatSuggestions field generateSuggestion writes, so
                // ChatSuggestionsRow shows it even when enableSuggestion is off.
                saveConversation(conversationId, getConversationFlow(conversationId).value)
                setConversationSuggestions(
                    conversationId,
                    listOf(context.getString(R.string.chat_suggestion_continue)),
                )
            }.onFailure { saveErr ->
                Log.w(TAG, "handleMessageComplete: failure-path save failed", saveErr)
            }

            it.printStackTrace()
            val surfacedFailure = localizedGenerationFailure(context, it)
            addError(surfacedFailure, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "handleMessageComplete: $it")
            Logging.log(TAG, it.stackTraceToString())
        }.onSuccess {
            val finalConversation = getConversationFlow(conversationId).value

            if (isStalledTurn(succeeded = true, lastMessage = finalConversation.currentMessages.lastOrNull())) {
                // A stalled success (reasoning/tool-only turn) needs a way forward, not topic
                // suggestions - set the continue chip directly and skip generateSuggestion.
                saveConversation(conversationId, finalConversation)
                setConversationSuggestions(
                    conversationId,
                    listOf(context.getString(R.string.chat_suggestion_continue)),
                )
            } else {
                saveConversation(conversationId, finalConversation)
                val auxSnapshot = getConversationFlow(conversationId).value
                launchAuxJob(conversationId, AuxJobKind.SUGGESTION) {
                    generateSuggestion(conversationId, auxSnapshot)
                }
            }

            val titleSnapshot = getConversationFlow(conversationId).value
            launchAuxJob(conversationId, AuxJobKind.TITLE) {
                generateTitle(conversationId, titleSnapshot)
            }
        }.exceptionOrNull()?.let { failure ->
            if (failure is CancellationException) throw failure
            return localizedGenerationFailure(context, failure)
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

    private suspend fun checkInvalidMessages(conversationId: Uuid) {
        val transition = transitionConversationState(conversationId) { conversation ->
            var messagesNodes = conversation.messageNodes

            // Close unresolved Auto/Pending tools left by a killed process, but keep the assistant
            // message itself. Removing the whole node here made the recovered tool call disappear as
            // soon as the user sent a follow-up message, and the next request then appeared to have
            // no trace of the interrupted turn. Approved/Denied/Answered tools remain resumable and
            // are handled by GenerationLoop's normal replay path.
            messagesNodes = messagesNodes.map { node ->
                val currentMessage = node.currentMessage
                val hasUnresumableTool = currentMessage.getTools().any {
                    !it.isExecuted && !it.approvalState.canResumeToolExecution()
                }
                if (!hasUnresumableTool) {
                    node
                } else {
                    val repairedMessage = currentMessage.finishPendingTools(::cancelToolByRecovery)
                    node.copy(
                        messages = node.messages.map { message ->
                            if (message.id == currentMessage.id) repairedMessage else message
                        }
                    )
                }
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

            if (messagesNodes != conversation.messageNodes) {
                conversation.copy(messageNodes = messagesNodes)
            } else {
                conversation
            }
        }
        if (transition == null || transition.first === transition.second) return
        clearCompactionIfPrefixChanged(
            conversationId,
            before = transition.first.messageNodes,
            after = transition.second.messageNodes,
            reason = "invalid message repair",
        )
        // Persist the repair before the model request starts. If the process is killed again
        // during the continuation, the historical tool call remains visible and replayable.
        saveConversation(conversationId, getConversationFlow(conversationId).value)
    }

    private fun cancelToolByRecovery(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"interrupted","error":"The previous generation ended before this tool completed. No tool execution was resumed automatically."}"""
                )
            ),
            approvalState = ToolApprovalState.Denied(
                "Previous generation interrupted before tool execution completed"
            )
        )
    }

    private suspend fun finishInterruptedPendingTools(conversationId: Uuid) {
        val transition = transitionConversationState(conversationId) { currentConversation ->
            val lastNode = currentConversation.messageNodes.lastOrNull()
            if (lastNode == null) {
                currentConversation
            } else {
                val lastMessage = lastNode.currentMessage
                val updatedMessage = lastMessage.finishPendingTools(::cancelToolByUser)
                if (updatedMessage == lastMessage) {
                    currentConversation
                } else {
                    // The newest user send can interrupt only the latest generation. Keep every older
                    // node byte-for-byte intact so historical pending/failed tool records are not
                    // rewritten as if the user cancelled them now.
                    currentConversation.copy(
                        messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                            messages = lastNode.messages.map { message ->
                                if (message.id == lastMessage.id) updatedMessage else message
                            }
                        )
                    )
                }
            }
        }
        if (transition == null || transition.first === transition.second) return
        saveConversation(conversationId, getConversationFlow(conversationId).value)
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val isScratchpad = runCatching {
            taskSessionRepository?.getById(conversationId)?.sessionKind == SessionKind.SCRATCHPAD
        }.getOrDefault(false)
        if (isScratchpad && !force) {
            // Scratchpads derive their title directly from the user's first message with zero LLM cost.
            if (isUnsetScratchpadTitle(conversation.title)) {
                val firstUserParts = conversation.currentMessages
                    .firstOrNull { it.role == MessageRole.USER }
                    ?.parts
                    .orEmpty()
                val derived = scratchpadTitleFromParts(firstUserParts)
                if (!derived.isNullOrBlank()) {
                    renameConversation(conversationId, derived)
                }
            }
            return@withContext
        }
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return@withContext

        val fallback = titleFallbackFrom(conversation.currentMessages)

        suspend fun applyTitle(title: String?) {
            if (title.isNullOrBlank()) return
            currentCoroutineContext().ensureActive()
            // Atomic single-column update against the latest row: never rewrites messages,
            // attachments, or other metadata, and never resurrects a deleted row.
            updateConversationTitle(conversationId, title, onlyIfBlank = !force)
        }

        me.rerere.rikkahub.utils.runSuspendCatching {
            val settings = settingsStore.awaitLoadedSettings().takeIf { !it.init }
                ?: run { applyTitle(fallback); return@runSuspendCatching }
            val model = settings.findModelById(settings.fastModelId)
                ?: run { applyTitle(fallback); return@runSuspendCatching }
            val provider = model.findProvider(settings.providers)
                ?: run { applyTitle(fallback); return@runSuspendCatching }
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) {
                applyTitle(fallback)
                return@runSuspendCatching
            }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateTextFromStream(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText(maxLength = 500) })
                    ),
                ),
                params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel),
            )

            applyTitle(result.message.toText().trim().ifBlank { fallback })
        }.onFailure {
            if (it is CancellationException) throw it
            // Title generation is auxiliary — a failure here doesn't block the chat
            // and surfaces visibly as a blank conversation title in the list. Don't
            // push it onto the user-facing error stream: when the title model 429s,
            // the next message sees title.isBlank()==true, tries again, 429s again,
            // and the user gets a popup per message until they switch models. Match
            // the generateSuggestion pattern (log only) to keep the surface quiet.
            Log.w(TAG, "generateTitle failed", it)
            runCatching { applyTitle(fallback) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "generateTitle fallback apply failed", e)
                }
        }
    }

    suspend fun updateConversationTitle(
        conversationId: Uuid,
        title: String,
        onlyIfBlank: Boolean = false,
    ): Boolean = mutexFor(conversationId).withLock {
        persistenceMutexFor(conversationId).withLock {
            if (!conversationRepo.updateConversationTitle(conversationId, title, onlyIfBlank)) {
                return@withLock false
            }
            sessions[conversationId]?.let { session ->
                transitionSessionState(session) { current ->
                    if (current.title == title) current else current.copy(title = title)
                }
            }
            true
        }
    }

    /** Atomic single-column suggestions update; never rewrites message nodes/config. */
    private suspend fun setConversationSuggestions(
        conversationId: Uuid,
        suggestions: List<String>,
    ): Boolean = mutexFor(conversationId).withLock {
        persistenceMutexFor(conversationId).withLock {
            if (!conversationRepo.updateConversationChatSuggestions(conversationId, suggestions)) {
                return@withLock false
            }
            sessions[conversationId]?.let { session ->
                transitionSessionState(session) { current ->
                    if (current.chatSuggestions == suggestions) current
                    else current.copy(chatSuggestions = suggestions)
                }
            }
            true
        }
    }

    /** Atomic conversation-scoped prompt injection update; never rewrites newer messages/files. */
    suspend fun updateConversationInjections(
        conversationId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
    ): Boolean = mutexFor(conversationId).withLock {
        persistenceMutexFor(conversationId).withLock {
            if (!conversationRepo.updateConversationInjections(
                    conversationId,
                    modeInjectionIds,
                    lorebookIds,
                )
            ) {
                return@withLock false
            }
            sessions[conversationId]?.let { session ->
                transitionSessionState(session) { current ->
                    if (current.modeInjectionIds == modeInjectionIds && current.lorebookIds == lorebookIds) {
                        current
                    } else {
                        current.copy(
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                        )
                    }
                }
            }
            true
        }
    }

    suspend fun updateConversationCustomSystemPrompt(
        conversationId: Uuid,
        prompt: String?,
    ): Boolean = mutexFor(conversationId).withLock {
        persistenceMutexFor(conversationId).withLock {
            if (!conversationRepo.updateConversationCustomSystemPrompt(conversationId, prompt)) {
                return@withLock false
            }
            val normalizedPrompt = prompt?.takeIf { it.isNotEmpty() }
            sessions[conversationId]?.let { session ->
                transitionSessionState(session) { current ->
                    if (current.customSystemPrompt == normalizedPrompt) current
                    else current.copy(customSystemPrompt = normalizedPrompt)
                }
            }
            true
        }
    }

    suspend fun updateConversationWorkspaceCwd(
        conversationId: Uuid,
        cwd: String?,
    ): Boolean = mutexFor(conversationId).withLock {
        persistenceMutexFor(conversationId).withLock {
            if (!conversationRepo.updateConversationWorkspaceCwd(conversationId, cwd)) {
                return@withLock false
            }
            val normalizedCwd = cwd?.takeIf { it.isNotEmpty() }
            sessions[conversationId]?.let { session ->
                transitionSessionState(session) { current ->
                    if (current.workspaceCwd == normalizedCwd) current
                    else current.copy(workspaceCwd = normalizedCwd)
                }
            }
            true
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) = withContext(Dispatchers.IO) {
        me.rerere.rikkahub.utils.runSuspendCatching {
            val settings = settingsStore.awaitLoadedSettings().takeIf { !it.init }
                ?: return@runSuspendCatching
            if (!settings.enableSuggestion) return@runSuspendCatching
            val model = settings.findModelById(settings.fastModelId)
                ?: return@runSuspendCatching
            val provider = model.findProvider(settings.providers) ?: return@runSuspendCatching
            // Same defence as handleLlmTurn: don't burn tokens on a disabled provider.
            if (!provider.enabled) return@runSuspendCatching

            // Field-level clear/apply: suggestions are auxiliary metadata and must never
            // persist an older Conversation snapshot over newer messages.
            setConversationSuggestions(conversationId, emptyList())

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateTextFromStream(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText(maxLength = 500) }),
                    )
                ),
                params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel),
            )
            val suggestions =
                result.message.toText().split("\n").map { it.trim() }
                    .filter { it.isNotBlank() }

            currentCoroutineContext().ensureActive()
            setConversationSuggestions(conversationId, suggestions.take(10))
        }.onFailure {
            if (it is CancellationException) throw it
            // Suggestion generation is auxiliary — log only, don't push onto the
            // user-facing error stream (mirrors the generateTitle failure handling).
            Log.w(TAG, "generateSuggestion failed", it)
        }
    }

    // ---- 压缩对话历史 ----

    private suspend fun prepareMessagesForGeneration(
        conversation: Conversation,
        settings: Settings,
        assistant: Assistant,
        model: Model,
        processingStatus: MutableStateFlow<String?>,
        force: Boolean = false,
        compactEntireContext: Boolean = false,
        allowArchive: Boolean = false,
    ): CompactedMessageView {
        var view = loadCompactedMessageView(conversation)
        if (allowArchive && !force) {
            archiveFinishedTurns(conversation, view, settings, model)?.let { archived ->
                view = archived
                // Usage stored on the kept messages still describes the request before archiving
                // and would trigger MicroCompact on a context that is already small.
                val contextLength = compactionContextLength(settings, model) ?: 128_000
                if (ContextBudgetPlanner.estimateContextTokens(view.messages) < contextLength / 2) return view
            }
        }
        if (!settings.enableAutoCompaction) {
            return if (view.compaction?.isAuto == true) {
                ContextCompactionView.build(conversation, null)
            } else {
                view
            }
        }

        val effectiveContextLength = compactionContextLength(settings, model) ?: 128_000

        // Tier 2 (Atomic 0ms Swap): if background ShadowCompactor already precomputed a valid
        // checkpoint and active tokens reached the swap threshold (~78%), promote it immediately.
        if (!force && view.compaction?.pendingSummary != null) {
            val preSwapTokens = ContextBudgetPlanner.estimateContextTokens(view.messages)
            val summaryModelId = resolveCompressionModel(settings)?.id ?: model.id
            val promoted = me.rerere.rikkahub.data.ai.ShadowCompactor.tryAtomicSwap(
                conversation = conversation,
                compaction = view.compaction,
                estimatedTokens = preSwapTokens,
                contextLength = effectiveContextLength,
                summaryModelId = summaryModelId,
            )
            if (promoted != null) {
                conversationRepo.upsertCompaction(promoted)
                microCompactWatermarks.remove(conversation.id)
                view = ContextCompactionView.build(conversation, promoted)
                Log.i(TAG, "Shadow compaction promoted atomically in 0ms for ${conversation.id}")
            }
        }

        // Tier 0 + Tier 1 (Deterministic Epoch-Watermarked MicroCompact — 0 LLM calls, 0ms):
        // Prunes only verbose or repeated tool results outside the protected tail
        // while advancing the watermark only in chunks to keep provider KV-Cache prefixes hot.
        if (!force) {
            val existingWatermark = view.compaction?.microCompactWatermarkNodeId
                ?: microCompactWatermarks[conversation.id]
            val microResult = me.rerere.rikkahub.data.ai.MicroCompact.apply(
                nodes = conversation.messageNodes,
                view = view,
                contextLength = effectiveContextLength,
                existingWatermarkNodeId = existingWatermark,
            )
            recordMicroCompactMetrics(conversation.id, microResult.toMetrics())
            if (microResult.watermarkNodeId != null) {
                microCompactWatermarks[conversation.id] = microResult.watermarkNodeId
                if (microResult.watermarkAdvanced && view.compaction != null) {
                    conversationRepo.upsertCompaction(
                        view.compaction!!.copy(microCompactWatermarkNodeId = microResult.watermarkNodeId)
                    )
                }
            }
            view = view.copy(
                messages = microResult.messages,
                microCompactedMessageIds = microResult.modifiedMessageIds,
            )

            // Pre-send pure-chat fallback guard (Tier 3): even without tool calls, if post-MicroCompact
            // active context still crosses 85% of the context window, fall through to sync compaction.
            val postMicroTokens = ContextBudgetPlanner.estimateContextTokens(view.messages)
            val syncFallbackTokens = (effectiveContextLength.toLong() * 85L / 100L).toInt().coerceAtLeast(1)
            if (postMicroTokens < syncFallbackTokens) {
                return view
            }
            Log.i(
                TAG,
                "Post-MicroCompact pure-chat context ($postMicroTokens) >= 85% ceiling ($syncFallbackTokens); running Tier 3 sync fallback",
            )
        }

        Log.i(
            TAG,
            "Auto compaction starting for ${conversation.id}: " +
                "provider usage reached the configured threshold or context limit, " +
                "modelContext=${model.contextLength}",
        )
        processingStatus.value = context.getString(R.string.chat_page_compressing)
        try {
            var newlyCreatedAutoCompaction: ConversationCompaction? = null
            val compaction = compactionMutexFor(conversation.id).withLock {
                val latestConversation = getConversationFlow(conversation.id).value
                view = loadCompactedMessageView(latestConversation)
                // A previous compaction may already cover every raw message. This can
                // happen when the provider reports another boundary before a new message
                // is appended. There is no further source material to summarize, so keep
                // the existing summary and continue with the compacted request view.
                if (
                    view.compaction != null &&
                    view.rawTailStartIndex >= latestConversation.messageNodes.size
                ) {
                    Log.i(TAG, "Auto compaction skipped: no new raw messages after existing summary")
                    view.compaction
                } else {
                    val targetTokens = settings.getContextCompactionTargetTokens(
                        compactionContextLength(settings, model),
                    )
                    val triggerTokens = automaticCompactionTriggerTokens(settings, model)
                    // Choose the tail boundary so the post-compaction request already lands
                    // comfortably below the trigger, instead of accepting a tail that sits right
                    // at it and re-summarizing on the next turn (see COMPACTION_TAIL_BUDGET_PERCENT).
                    val maxTailTokens = triggerTokens?.let {
                        (it * COMPACTION_TAIL_BUDGET_PERCENT / 100 - targetTokens)
                            .coerceAtLeast(MIN_AUTOMATIC_TAIL_BUDGET_TOKENS)
                    }
                    val firstCompaction = recordAutoCompactionIfCreated(
                        createAutomaticCompaction(
                            conversation = latestConversation,
                            currentView = view,
                            settings = settings,
                            targetTokens = targetTokens,
                            // A provider-reported context overflow means the local estimate
                            // missed provider overhead (often a very large tool result or
                            // schema). Drop the raw tail for this recovery pass so the
                            // continuation cannot immediately submit the same oversized request
                            // again. The deterministic tool ledger and the prose summary
                            // preserve the completed execution history, while the original
                            // messages remain stored in the conversation.
                            keepRecentToolCalls = if (compactEntireContext) {
                                0
                            } else {
                                settings.autoCompactionKeepRecentToolCalls
                            },
                            maxTailTokens = maxTailTokens,
                        ),
                    ) { newlyCreatedAutoCompaction = it }
                    val firstView = firstCompaction?.let {
                        ContextCompactionView.build(latestConversation, it)
                    } ?: view
                    if (
                        triggerTokens != null &&
                        firstView.rawTailStartIndex < latestConversation.messageNodes.size &&
                        ContextBudgetPlanner.estimateContextTokens(firstView.messages) >= triggerTokens
                    ) {
                        Log.i(
                            TAG,
                            "Automatic compaction tail still exceeds threshold; compacting the full active context",
                        )
                        recordAutoCompactionIfCreated(
                            createAutomaticCompaction(
                                conversation = latestConversation,
                                currentView = firstView,
                                settings = settings,
                                targetTokens = targetTokens,
                                keepRecentToolCalls = 0,
                            ),
                        ) { newlyCreatedAutoCompaction = it } ?: firstView.compaction
                    } else {
                        firstCompaction ?: view.compaction
                    }
                }
            }
            val latestConversation = getConversationFlow(conversation.id).value
            return ContextCompactionView.build(latestConversation, compaction).copy(
                newlyCreatedAutoCompaction = newlyCreatedAutoCompaction,
            )
        } finally {
            processingStatus.value = null
        }
    }

    private suspend fun archiveFinishedTurns(
        conversation: Conversation,
        view: CompactedMessageView,
        settings: Settings,
        model: Model,
    ): CompactedMessageView? {
        val store = contextArchiveStore ?: return null
        val config = settings.contextArchive
        if (!config.idleEnabled && !config.overnightEnabled) return null
        return try {
            val now = System.currentTimeMillis()
            val cutoff = ContextArchiver.latestCutoffMs(now, config.dayCutoffMinutes, java.time.ZoneId.systemDefault())
            // Only look up tasks that can pin a turn. Read the longer digest window once we have a plan.
            val tasks = loadArchiveTasks(cutoff - 86_400_000L)
            val plan = ContextArchiver.planAutomatic(
                nodes = conversation.messageNodes,
                rawTailStart = view.rawTailStartIndex,
                existing = view.compaction,
                estimatedTokens = ContextBudgetPlanner.estimateInputTokens(view.messages),
                settings = config,
                tasks = tasks,
            ) ?: return null
            compactionMutexFor(conversation.id).withLock {
                val current = conversationRepo.getCompaction(conversation.id)
                if (current != view.compaction || System.currentTimeMillis() < store.state(current).holdUntilMs) {
                    return@withLock null
                }
                storeArchive(store, conversation, view, plan, settings, model.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Automatic context archive failed; sending the unarchived context", e)
            null
        }
    }

    /** Caller must hold [compactionMutexFor] for the conversation. */
    private suspend fun storeArchive(
        store: ContextArchiveStore,
        conversation: Conversation,
        view: CompactedMessageView,
        plan: ArchivePlan,
        settings: Settings,
        modelId: Uuid,
    ): CompactedMessageView {
        shadowCompactionJobs.remove(conversation.id)?.cancelAndJoin()
        val nodes = conversation.messageNodes
        // The millisecond timestamp is the persisted undo identity, including on rapid re-archives.
        val previousMs = view.compaction?.createdAt?.toEpochMilli() ?: 0L
        val now = Instant.ofEpochMilli(maxOf(System.currentTimeMillis(), previousMs + 1))
        val digest = store.recentTaskDigest()
        val archive = ConversationCompaction(
            conversationId = conversation.id,
            summary = ContextArchiver.render(
                nodes = nodes,
                plan = plan,
                existing = view.compaction,
                nowMs = now.toEpochMilli(),
                settings = settings.contextArchive,
                tasks = loadArchiveTasks(now.toEpochMilli() - settings.contextArchive.taskSummaryDays * 86_400_000L),
                taskDigest = digest.content,
                taskDigestUpdatedAtMs = digest.updatedAtMs,
            ),
            tailStartNodeId = nodes.getOrNull(plan.boundary)?.id,
            sourceEndNodeId = nodes[plan.boundary - 1].id,
            summaryModelId = modelId,
            // Not produced by size-based compaction, so turning that off must not hide it.
            isAuto = false,
            sourceTokenEstimate = ContextBudgetPlanner.estimateContextTokens(view.messages),
            createdAt = now,
        )
        store.prepare(ArchiveTransition(ArchiveUndoRecord.of(archive, view.compaction)))
        conversationRepo.upsertCompaction(archive)
        clearMicroCompactState(conversation.id)
        prefixCache.invalidate(conversation.id)
        val archivedView = ContextCompactionView.build(conversation, archive)
        Log.i(
            TAG,
            "Archived context (${plan.kind.wire}): nodes=${plan.boundary}/${nodes.size}, " +
                "tokens ${archive.sourceTokenEstimate} -> " +
                "${ContextBudgetPlanner.estimateContextTokens(archivedView.messages)}",
        )
        return archivedView
    }

    private suspend fun loadTasksForCuration(sinceMs: Long): List<TaskSession> =
        taskSessionRepository?.listTasksSince(sinceMs).orEmpty()

    private suspend fun loadArchiveTasks(sinceMs: Long): List<ArchiveTask> =
        taskSessionRepository?.listTasksSince(sinceMs).orEmpty().map { task ->
            ArchiveTask(
                id = task.conversationId.toString(),
                title = task.title,
                status = task.status.wire,
                summary = task.summary,
                active = task.status.isActive,
                scheduled = task.triggerSource == TaskTriggerSource.CRON ||
                    task.triggerSource == TaskTriggerSource.WORKFLOW,
                updatedAtMs = task.updatedAtMs,
                finishedAtMs = task.finishedAtMs,
            )
        }

    /** Folds everything said so far in the Main Bot conversation, on the user's request. */
    suspend fun archiveMainContext(): Result<Unit> = withIdleMainSession { conversation, store ->
        val view = loadCompactedMessageView(conversation)
        val plan = ContextArchiver.planManual(
            nodes = conversation.messageNodes,
            rawTailStart = view.rawTailStartIndex,
            existing = view.compaction,
        ) ?: error(context.getString(R.string.context_archive_error_nothing))
        val settings = settingsStore.awaitLoadedSettings()
        store.state(view.compaction)
        storeArchive(store, conversation, view, plan, settings, settings.chatModelId)
    }

    /** Undoes the latest archive and pauses automatic archiving until the next day boundary. */
    suspend fun restoreArchivedContext(): Result<Unit> = withIdleMainSession { conversation, store ->
        shadowCompactionJobs.remove(conversation.id)?.cancelAndJoin()
        val current = conversationRepo.getCompaction(conversation.id)
        val undo = store.state(current).undo?.takeIf { it.matches(current) }
            ?: error(context.getString(R.string.context_archive_error_restore_unavailable))
        val previous = undo.previousCompaction()
        val cutoffMinutes = settingsStore.awaitLoadedSettings().contextArchive.dayCutoffMinutes
        store.prepare(ArchiveTransition(
            undo = undo,
            restoreUntilMs = ContextArchiver.nextCutoffMs(
                nowMs = System.currentTimeMillis(),
                cutoffMinutes = cutoffMinutes,
                zone = java.time.ZoneId.systemDefault(),
            ),
        ))
        if (previous != null) {
            conversationRepo.upsertCompaction(previous)
        } else {
            conversationRepo.clearCompaction(conversation.id)
        }
        clearMicroCompactState(conversation.id)
        prefixCache.invalidate(conversation.id)
    }

    suspend fun canRestoreArchivedContext(): Boolean =
        compactionMutexFor(MAIN_BOT_CONVERSATION_ID).withLock {
            val current = conversationRepo.getCompaction(MAIN_BOT_CONVERSATION_ID)
            contextArchiveStore?.state(current)?.undo?.matches(current) == true
        }

    /** Runs [block] only while no turn is running, and keeps one from starting meanwhile. */
    private suspend fun withIdleMainSession(
        block: suspend (Conversation, ContextArchiveStore) -> Unit,
    ): Result<Unit> = try {
        val store = checkNotNull(contextArchiveStore) { "Context archive store is unavailable" }
        val session = getOrCreateSession(MAIN_BOT_CONVERSATION_ID)
        session.withRefSuspend {
            check(!session.isGenerating && session.sendExecutionMutex.tryLock()) {
                context.getString(R.string.context_archive_error_busy)
            }
            try {
                ensureHydrated(MAIN_BOT_CONVERSATION_ID)
                val conversation = session.state.value
                check(!ContextArchiver.hasPendingTool(conversation.messageNodes)) {
                    context.getString(R.string.context_archive_error_busy)
                }
                compactionMutexFor(MAIN_BOT_CONVERSATION_ID).withLock { block(conversation, store) }
            } finally {
                session.sendExecutionMutex.unlock()
            }
        }
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Context archive action failed", e)
        Result.failure(e)
    }

    private suspend fun loadCompactedMessageView(conversation: Conversation): CompactedMessageView {
        val compaction = conversationRepo.getCompaction(conversation.id)
            ?: return CompactedMessageView(
                messages = conversation.currentMessages,
                compaction = null,
                rawTailStartIndex = 0,
            )
        val view = ContextCompactionView.build(conversation, compaction)
        if (view.compaction == null) {
            Log.w(
                TAG,
                "Compaction for ${conversation.id} no longer resolves " +
                    "(sourceEnd=${compaction.sourceEndNodeId}, tailStart=${compaction.tailStartNodeId}, " +
                    "nodes=${conversation.messageNodes.size}); clearing",
            )
            conversationRepo.clearCompaction(conversation.id)
        } else if (!compaction.hasActiveSummary && compaction.hasPendingSummary) {
            // P0-02: Pending-only shadow compaction stays alive as long as its source node still exists.
            val pendingValid = conversation.messageNodes.any { it.id == compaction.pendingSourceEndNodeId }
            if (!pendingValid) {
                conversationRepo.clearCompaction(conversation.id)
                return CompactedMessageView(
                    messages = conversation.currentMessages,
                    compaction = null,
                    rawTailStartIndex = 0,
                )
            }
        }
        return view
    }

    /**
     * Drops the stored compaction only when [after] no longer carries the compacted prefix
     * that [before] had. Mutations confined to the raw tail keep the compaction.
     */
    private suspend fun clearCompactionIfPrefixChanged(
        conversationId: Uuid,
        before: List<MessageNode>,
        after: List<MessageNode>,
        reason: String,
    ) {
        // Cancel any in-flight shadow compaction job whenever historical messages mutate so a
        // stale background summary can never land after an edit/delete/branch switch (P1-06).
        shadowCompactionJobs.remove(conversationId)?.cancel()
        val compaction = conversationRepo.getCompaction(conversationId) ?: return
        val activeOk = ContextCompactionView.activePrefixUnchanged(compaction, before, after)
        val pendingOk = ContextCompactionView.pendingPrefixUnchanged(compaction, before, after)
        if (activeOk && pendingOk) return
        if (!activeOk) {
            Log.i(TAG, "Clearing compaction for $conversationId: active prefix changed ($reason)")
            conversationRepo.clearCompaction(conversationId)
        } else {
            // Active summary is still valid; strip ONLY the stale pending shadow candidate.
            Log.i(TAG, "Clearing pending shadow candidate for $conversationId: pending prefix changed ($reason)")
            if (compaction.hasActiveSummary) {
                conversationRepo.upsertCompaction(
                    compaction.copy(
                        pendingSummary = null,
                        pendingSourceEndNodeId = null,
                        pendingTailStartNodeId = null,
                        pendingSourceTokenEstimate = 0,
                    )
                )
            } else {
                conversationRepo.clearCompaction(conversationId)
            }
        }
    }

    /**
     * Returns the freshly created compaction, or `null` when the tail boundary did not
     * advance (a no-op -- see the check below). `null` lets callers tell a no-op apart from a
     * real compaction, which matters for [CompactedMessageView.newlyCreatedAutoCompaction]:
     * that field must stay unset for a no-op, or the UI attaches a "context compacted" card
     * for a compaction that never happened.
     */
    private suspend fun createAutomaticCompaction(
        conversation: Conversation,
        currentView: CompactedMessageView,
        settings: Settings,
        targetTokens: Int,
        keepRecentToolCalls: Int,
        maxTailTokens: Int? = null,
    ): ConversationCompaction? {
        if (conversation.messageNodes.size < 2) {
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        }

        val rawTailStartIndex = ContextCompactionPlanner.automaticTailStartIndex(
            messages = conversation.currentMessages,
            rawTailStartIndex = currentView.rawTailStartIndex,
            keepRecentToolCalls = keepRecentToolCalls,
            maxTailTokens = maxTailTokens,
        )

        // A subsequent compaction may legitimately consume the final raw tail message,
        // leaving the persisted summary as the only request-context prefix. The summary
        // entity uses a null tailStartNodeId to represent this boundary at messageNodes.size.
        if (rawTailStartIndex !in 1..conversation.messageNodes.size) {
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        }
        // The boundary can fail to advance even after the skip-guard one level up in
        // handleAutomaticCompaction (e.g. a provider-reported boundary racing a tool result
        // that has not been appended yet). That is a no-op, not a failure: keep the existing
        // compaction unchanged instead of aborting the whole turn with an exception that
        // propagates out of onAfterToolExecution. automaticCompactionNoOpResult still throws
        // when there is no existing compaction to fall back to -- unreachable in practice (it
        // would require rawTailStartIndex == 0 in a conversation that already passed the
        // messageNodes.size < 2 guard above), but the return type demands a decision. Return
        // null rather than that existing compaction: the caller cannot otherwise tell this
        // no-op apart from a freshly created compaction (see the kdoc above).
        if (rawTailStartIndex <= currentView.rawTailStartIndex) {
            Log.i(
                TAG,
                "Automatic compaction no-op for ${conversation.id}: rawTailStartIndex=$rawTailStartIndex " +
                    "did not advance past currentView.rawTailStartIndex=${currentView.rawTailStartIndex}",
            )
            automaticCompactionNoOpResult(currentView.compaction)
            return null
        }

        val messagesToCompress = buildList {
            currentView.compaction?.takeIf { it.hasActiveSummary }?.let { add(ContextCompactionView.summaryMessage(it)) }
            addAll(
                conversation.currentMessages.subList(
                    currentView.rawTailStartIndex,
                    rawTailStartIndex,
                )
            )
        }
        return generateAndStoreCompaction(
            conversation = conversation,
            settings = settings,
            messagesToCompress = messagesToCompress,
            rawTailStartIndex = rawTailStartIndex,
            additionalPrompt = "",
            targetTokens = targetTokens.coerceAtLeast(1),
            isAuto = true,
        )
    }

    private fun automaticCompactionTriggerTokens(settings: Settings, model: Model): Int? =
        when (settings.autoCompactionThresholdMode) {
            AutoCompactionThresholdMode.PERCENT -> model.contextLength
                ?.takeIf { it > 0 }
                ?.let { length ->
                    (length.toLong() * settings.autoCompactionThresholdPercent
                        .coerceIn(5, 95) / 100L)
                        .coerceAtLeast(1L)
                        .toInt()
                }
            AutoCompactionThresholdMode.TOKENS ->
                (settings.autoCompactionThresholdTokensK
                    .coerceAtLeast(1)
                    .toLong() * 1_000L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
        }

    /**
     * Keep the persisted compaction summary request-only, but show the user the automatic
     * compression as an executed tool on the assistant message that triggered it.
     */
    private fun attachAutomaticCompactionPresentation(
        conversationId: Uuid,
        messageId: Uuid,
        compaction: ConversationCompaction,
    ) {
        updateConversationState(conversationId) { current ->
            ContextCompactionPresentation.attachToMessage(
                conversation = current,
                messageId = messageId,
                tool = ContextCompactionPresentation.createTool(compaction),
            )
        }
    }

    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32
    ): Result<Unit> {
        val releaseForegroundWork = foregroundWorkTracker.acquire()
        return runCatching {
            awaitForegroundWorkReady()
            shadowCompactionJobs.remove(conversationId)?.cancelAndJoin()
            compactionMutexFor(conversationId).withLock {
                val latestConversation = getConversationFlow(conversationId).value
                    .takeIf { it.messageNodes.isNotEmpty() }
                    ?: conversation
                val allMessages = latestConversation.currentMessages
                if (allMessages.isEmpty()) {
                    throw IllegalStateException(
                        context.getString(R.string.chat_page_compress_not_enough_messages)
                    )
                }

                val currentView = loadCompactedMessageView(latestConversation)
                // The retained-message setting is an upper bound. If a short conversation has
                // fewer nodes than the requested tail but still overflowed because of a huge tool
                // result, compact every node instead of rejecting the manual operation.
                val requestedTailStart = if (keepRecentMessages in 1 until allMessages.size) {
                    allMessages.size - keepRecentMessages
                } else {
                    allMessages.size
                }
                // Existing compactions already cover the raw prefix. Advance their boundary only;
                // regenerating from all raw history is both needlessly expensive and can overflow
                // the compression model before it gets a chance to summarize anything.
                check(requestedTailStart > currentView.rawTailStartIndex) {
                    context.getString(R.string.chat_page_compress_not_enough_messages)
                }
                val rawTailStartIndex = requestedTailStart
                val messagesToCompress = buildList {
                    currentView.compaction?.takeIf { it.hasActiveSummary }?.let { add(ContextCompactionView.summaryMessage(it)) }
                    addAll(
                        allMessages.subList(
                            currentView.rawTailStartIndex,
                            rawTailStartIndex,
                        )
                    )
                }

                generateAndStoreCompaction(
                    conversation = latestConversation,
                    settings = settingsStore.awaitLoadedSettings().takeIf { !it.init }
                        ?: error("Settings are unavailable"),
                    messagesToCompress = messagesToCompress,
                    rawTailStartIndex = rawTailStartIndex,
                    additionalPrompt = additionalPrompt,
                    targetTokens = targetTokens.coerceAtLeast(1),
                    isAuto = false,
                )
                clearMicroCompactState(conversationId)
                Unit
            }
        }.also {
            releaseForegroundWork()
        }
    }

    private suspend fun awaitForegroundWorkReady(): Boolean {
        // Reassert the service for every model round. This is cheap when it is already running,
        // and recovers when an OEM reclaimed it between a tool result and the next request.
        ChatGenerationForegroundService.ensureStarted(context)
        val ready = ChatGenerationForegroundService.awaitReady()
        if (!ready) {
            // Keep the operation usable on devices that reject FGS promotion, while making the
            // degraded path explicit in logs. Normal interactive sends wait only until the
            // service confirms startForeground() and wake-lock acquisition.
            Log.w(TAG, "Chat foreground service was not ready before work started (degraded)")
        }
        return ready
    }

    /**
     * Manual compression can outlive the chat screen. Keep it on [AppScope] so removing the
     * activity from recents does not cancel an in-progress multi-pass compression request.
     */
    fun compressConversationAsync(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32,
    ): Deferred<Result<Unit>> = appScope.async {
        compressConversation(
            conversationId = conversationId,
            conversation = conversation,
            additionalPrompt = additionalPrompt,
            targetTokens = targetTokens,
            keepRecentMessages = keepRecentMessages,
        ).onFailure {
            addError(
                it,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_compress_conversation),
            )
        }
    }

    private suspend fun generateAndStoreCompaction(
        conversation: Conversation,
        settings: Settings,
        messagesToCompress: List<UIMessage>,
        rawTailStartIndex: Int,
        additionalPrompt: String,
        targetTokens: Int,
        isAuto: Boolean,
    ): ConversationCompaction = withTimeout(COMPACTION_TOTAL_TIMEOUT_MS) {
        require(messagesToCompress.isNotEmpty()) { "No messages selected for compression" }
        require(rawTailStartIndex in 1..conversation.messageNodes.size) {
            "Invalid compaction boundary"
        }

        val model = resolveCompressionModel(settings)
            ?: throw IllegalStateException(compressionModelUnavailableMessage())
        val provider = model.findProvider(settings.providers)
            ?: throw IllegalStateException("Provider not found")
        // Same defence as handleLlmTurn — refuse to compress against a disabled provider.
        // resolveCompressionModel already skips disabled providers, so this only guards against
        // a provider being disabled between resolution and this point.
        if (!provider.enabled) {
            throw IllegalStateException(
                "Provider '${provider.name}' is disabled — cannot compress. " +
                    "Re-enable it in Settings → Providers, or set a different compression model."
            )
        }

        val providerHandler = providerManager.getProviderByType(provider)
        // In token-threshold mode the user has supplied an explicit request-size ceiling for
        // this model family. Prefer it over missing/stale provider metadata. In percent mode we
        // still use the model's advertised context, falling back to the planner's conservative
        // default when a provider does not publish one.
        val compressionContextLength = compactionContextLength(settings, model)
        val hasExplicitCompressionContext = settings.autoCompactionThresholdMode ==
            AutoCompactionThresholdMode.TOKENS
        val inputBudgetTokens = ContextCompactionPlanner.inputBudgetTokens(
            contextLength = compressionContextLength,
            targetTokens = targetTokens,
            allowFullContext = hasExplicitCompressionContext,
        )
        val mapInputBudgetTokens = ContextCompactionPlanner.mapInputBudgetTokens(
            inputBudgetTokens = inputBudgetTokens,
            allowLargeContext = hasExplicitCompressionContext,
        )
        val rawContextRetentionReport = ContextCompactionPlanner.rawContextRetentionReport(
            conversation.currentMessages.drop(rawTailStartIndex)
        )
        // Reserve roughly one third of the configured target for a deterministic ledger of
        // completed tool results. This remains in the request even if the model's prose summary
        // ignores a tool record.
        val toolDigest = ContextCompactionPlanner.mandatoryToolExecutionDigest(
            messages = messagesToCompress,
            maxTokens = (targetTokens / 3).coerceAtLeast(1),
        )
        // The deterministic tool digest is appended after the model response. It does not
        // consume the model's output budget, so keep the configured prose target intact.
        val modelSummaryTargetTokens = targetTokens.coerceAtLeast(1)

        suspend fun compressSources(
            sources: List<String>,
            requestedTargetTokens: Int,
        ): String {
            val contentToCompress = sources.joinToString("\n\n")
            val prompt = buildString {
                // Put this before the editable prompt and the source material so it remains a
                // top-level instruction even when a user wrote a minimal custom template.
                append(ContextCompactionPlanner.requiredToolRetentionInstructions())
                if (rawContextRetentionReport.isNotBlank()) {
                    appendLine()
                    appendLine()
                    appendLine(
                        "SCOPE NOTE: This request summarizes only a prefix of the conversation. " +
                            "Completed tool calls remain verbatim after the generated summary. " +
                            "Do not claim that the whole conversation has no tool calls."
                    )
                }
                appendLine()
                appendLine()
                append(
                    settings.compressPrompt.applyPlaceholders(
                        "content" to contentToCompress,
                        "target_tokens" to requestedTargetTokens.toString(),
                        "additional_context" to if (additionalPrompt.isNotBlank()) {
                            "Additional instructions from user: $additionalPrompt"
                        } else "",
                        "locale" to Locale.getDefault().displayName
                    )
                )
            }

            val result = withTimeout(COMPACTION_REQUEST_TIMEOUT_MS) {
                providerHandler.generateTextFromStream(
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(model).copy(
                        maxTokens = requestedTargetTokens,
                    ),
                )
            }

            return result.message.toText().trim()
                .takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Failed to generate compressed summary")
        }

        // Ordinary compression is a map pass over a small number of large groups. The full
        // source is used whenever it fits within a reasonable request count. Providers that omit
        // context metadata can otherwise turn one large tool result into dozens of tiny serial
        // requests, so switch to the bounded per-tool preview only for that pathological plan.
        val fullSources = messagesToCompress.map(ContextCompactionPlanner::sourceText)
        val fullSourceGroups = ContextCompactionPlanner.partitionSources(
            sources = fullSources,
            maxInputTokens = mapInputBudgetTokens,
        )
        var sourceGroups = fullSourceGroups
        var usingMapPreviews = false
        if (fullSourceGroups.size > MAX_FULL_CONTEXT_MAP_GROUPS) {
            val previewSources = messagesToCompress.map(ContextCompactionPlanner::mapSourceText)
            val previewGroups = ContextCompactionPlanner.partitionSources(
                sources = previewSources,
                maxInputTokens = mapInputBudgetTokens,
            )
            if (previewGroups.size < fullSourceGroups.size) {
                sourceGroups = previewGroups
                usingMapPreviews = true
            }
        }
        check(sourceGroups.isNotEmpty()) { "No usable messages selected for compression" }
        Log.i(
            TAG,
            "Compaction plan: model=${model.modelId}, contextLimit=" +
                "${compressionContextLength ?: "default"}, inputBudget=$mapInputBudgetTokens, " +
                "fullGroups=${fullSourceGroups.size}, selectedGroups=${sourceGroups.size}, " +
                "parallelism=$MAX_PARALLEL_COMPACTION_REQUESTS, mapPreviews=$usingMapPreviews",
        )

        suspend fun compressGroups(
            groups: List<List<String>>,
            requestedTargetTokens: Int,
        ): List<String> = groups
            .chunked(MAX_PARALLEL_COMPACTION_REQUESTS)
            .flatMap { batch ->
                coroutineScope {
                    batch.map { group ->
                        async(Dispatchers.IO) {
                            compressSources(group, requestedTargetTokens)
                        }
                    }.awaitAll()
                }
            }

        var reductionPasses = 0
        var finalSummary: String? = null
        while (finalSummary == null) {
            val passTargetTokens = if (sourceGroups.size == 1) {
                modelSummaryTargetTokens.coerceAtMost(COMPACTION_MAX_REQUEST_OUTPUT_TOKENS)
            } else {
                ContextCompactionPlanner.mapOutputTargetTokens(
                    finalTargetTokens = ContextCompactionPlanner.intermediateTargetTokens(
                        finalTargetTokens = modelSummaryTargetTokens,
                        inputBudgetTokens = mapInputBudgetTokens,
                    ),
                    groupCount = sourceGroups.size,
                    maxPerRequestTokens = COMPACTION_MAX_REQUEST_OUTPUT_TOKENS,
                )
            }
            Log.i(
                TAG,
                "Compaction pass ${reductionPasses + 1}: groups=${sourceGroups.size}, " +
                    "targetTokens=$passTargetTokens",
            )
            val summaries = compressGroups(sourceGroups, passTargetTokens)
            val combinedSummary = summaries.joinToString("\n\n")
            if (
                summaries.size == 1 ||
                ContextCompactionPlanner.estimateTokens(combinedSummary) <= mapInputBudgetTokens
            ) {
                // Preserve group order. For the common two-group case this is the final result,
                // so no extra reduce request is needed.
                finalSummary = combinedSummary
                continue
            }

            sourceGroups = ContextCompactionPlanner.partitionSources(
                sources = summaries,
                maxInputTokens = mapInputBudgetTokens,
            )
            reductionPasses++
            check(reductionPasses <= 12) {
                "Compression model did not reduce the conversation enough to merge its summaries"
            }
        }

        val expectedBoundary = conversation.messageNodes
            .take(rawTailStartIndex)
            .map { node -> node.id to node.currentMessage.id }
        val latestBoundary = getConversationFlow(conversation.id).value.messageNodes
            .take(rawTailStartIndex)
            .map { node -> node.id to node.currentMessage.id }
        check(expectedBoundary == latestBoundary) {
            "Conversation changed while context was being compressed"
        }

        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = listOfNotNull(
                finalSummary,
                toolDigest.takeIf { it.isNotBlank() },
                rawContextRetentionReport.takeIf { it.isNotBlank() },
            )
                .joinToString("\n\n"),
            tailStartNodeId = conversation.messageNodes.getOrNull(rawTailStartIndex)?.id,
            sourceEndNodeId = conversation.messageNodes[rawTailStartIndex - 1].id,
            summaryModelId = model.id,
            isAuto = isAuto,
            sourceTokenEstimate = ContextBudgetPlanner.estimateInputTokens(messagesToCompress),
            createdAt = Instant.now(),
        )
        conversationRepo.upsertCompaction(compaction)
        compaction
    }

    /**
     * Tier 2 Shadow Compaction: runs silently in the background after an interactive turn
     * completes when active context hits ~68%, precomputing a structured 5-section checkpoint
     * (plus optional L1 memory candidates) so the next compaction swap takes 0ms.
     */
    private fun scheduleShadowCompactionIfNeeded(
        conversationId: Uuid,
        settings: Settings,
        model: Model,
        allowMemoryExtraction: Boolean = false,
    ) {
        if (shadowCompactionJobs[conversationId]?.isActive == true) return
        val job = appScope.launch(Dispatchers.IO) {
            runCatching {
                val conversation = getConversationFlow(conversationId).value
                val view = loadCompactedMessageView(conversation)
                val contextLength = compactionContextLength(settings, model) ?: 128_000
                val estimatedTokens = ContextBudgetPlanner.estimateContextTokens(view.messages)
                if (!me.rerere.rikkahub.data.ai.ShadowCompactor.shouldScheduleShadow(
                        estimatedTokens = estimatedTokens,
                        contextLength = contextLength,
                        existing = view.compaction,
                        latestNodes = conversation.messageNodes,
                    )
                ) {
                    return@launch
                }
                val compressionModel = resolveCompressionModel(settings) ?: return@launch
                val provider = compressionModel.findProvider(settings.providers)
                    ?.takeIf { it.enabled } ?: return@launch
                val keepRecent = 6
                val tailStartIndex = (conversation.messageNodes.size - keepRecent)
                    .coerceAtLeast(view.rawTailStartIndex + 1)
                    .coerceAtMost(conversation.messageNodes.size)
                if (tailStartIndex <= view.rawTailStartIndex) return@launch
                val sourceEndIndex = tailStartIndex - 1
                val initialSourceFingerprint = me.rerere.rikkahub.data.ai.ShadowCompactor
                    .computePrefixFingerprint(conversation.messageNodes, sourceEndIndex)
                    ?: return@launch

                // Perf #2: Reuse MicroCompact-pruned request view before building shadow transcript.
                val microForShadow = me.rerere.rikkahub.data.ai.MicroCompact.apply(
                    nodes = conversation.messageNodes,
                    view = view,
                    contextLength = contextLength,
                    existingWatermarkNodeId = view.compaction?.microCompactWatermarkNodeId
                        ?: microCompactWatermarks[conversationId],
                )
                val summaryOffset = if (view.hasActiveSummary) 1 else 0
                val shadowSliceEnd = (summaryOffset + (tailStartIndex - view.rawTailStartIndex))
                    .coerceIn(summaryOffset, microForShadow.messages.size)
                val messagesToSummarize = if (shadowSliceEnd > summaryOffset) {
                    microForShadow.messages.subList(summaryOffset, shadowSliceEnd)
                } else {
                    conversation.currentMessages.subList(view.rawTailStartIndex, tailStartIndex)
                }
                val transcript = messagesToSummarize.joinToString("\n\n") {
                    ContextCompactionPlanner.mapSourceText(it)
                }
                val targetTokens = settings.getContextCompactionTargetTokens(contextLength).coerceIn(512, 2_048)
                val prompt = me.rerere.rikkahub.data.ai.ShadowCompactor.buildStructuredSessionMemoryPrompt(
                    existingSummary = view.compaction?.summary,
                    transcript = transcript,
                    targetTokens = targetTokens,
                )
                val providerHandler = providerManager.getProviderByType(provider)
                val response = providerHandler.generateTextFromStream(
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(compressionModel).copy(
                        maxTokens = targetTokens + 512,
                    ),
                )
                val rawOutput = response.message.toText().trim()
                if (rawOutput.isBlank()) return@launch

                val (parsedSummary, memoryCandidates) =
                    me.rerere.rikkahub.data.ai.ShadowCompactor.parseStructuredOutput(rawOutput)
                if (parsedSummary.isBlank()) return@launch

                // P1-06: Re-verify source snapshot fingerprint AND latest settings BEFORE writing
                // extracted memories or staging the pending checkpoint so concurrent edits/deletes
                // or disabling memory never persist stale data.
                val latestConversation = getConversationFlow(conversationId).value
                val latestFingerprint = me.rerere.rikkahub.data.ai.ShadowCompactor
                    .computePrefixFingerprint(latestConversation.messageNodes, sourceEndIndex)
                if (latestFingerprint != initialSourceFingerprint) {
                    Log.i(TAG, "Discarding stale Tier 2 shadow checkpoint for $conversationId (source mutated)")
                    return@launch
                }
                val latestSettings = me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.awaitLoadedSettings() }
                    .getOrNull()
                    ?.takeIf { !it.init }
                    ?: return@launch
                if (!latestSettings.enableAutoCompaction) return@launch
                val latestAssistant = resolveConversationAssistant(
                    latestSettings,
                    conversationId,
                    latestConversation.assistantId,
                )
                val memoryStillEnabled = allowMemoryExtraction &&
                    conversationId == me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID &&
                    latestAssistant.enableMemory

                // P0-04 & P1-06: ONLY auto-ingest extracted L1 memory candidates when memory is STILL enabled!
                if (memoryStillEnabled && memoryCandidates.isNotEmpty()) {
                    val targetMemoryOwner = if (latestAssistant.useGlobalMemory) {
                        MemoryRepository.GLOBAL_MEMORY_ID
                    } else {
                        latestAssistant.id.toString()
                    }
                    val existingContents = (if (latestAssistant.useGlobalMemory) {
                        memoryRepository.getGlobalMemories()
                    } else {
                        memoryRepository.getMemoriesOfAssistant(targetMemoryOwner)
                    }).map { it.content.trim().lowercase() }.toMutableSet()
                    memoryCandidates.forEach { (category, content) ->
                        // Keep task decisions / workspace project details strictly out of RAG memory.
                        if (category !in setOf("preferences", "routines")) return@forEach
                        val norm = content.trim().lowercase()
                        if (norm.isNotEmpty() && existingContents.add(norm)) {
                            memoryRepository.addMemory(
                                assistantId = targetMemoryOwner,
                                content = content.trim(),
                                category = category,
                            )
                        }
                    }
                }

                val candidate = me.rerere.rikkahub.data.ai.ShadowCompactionCandidate(
                    summary = parsedSummary,
                    memoryCandidates = memoryCandidates,
                    sourceEndNodeId = latestConversation.messageNodes[sourceEndIndex].id,
                    tailStartNodeId = latestConversation.messageNodes.getOrNull(tailStartIndex)?.id,
                    sourceTokenEstimate = ContextBudgetPlanner.estimateInputTokens(messagesToSummarize),
                    sourceFingerprint = initialSourceFingerprint,
                )
                val committed = commitShadowIfUnchanged(
                    mutex = compactionMutexFor(conversationId),
                    expected = view.compaction,
                    readCurrent = { conversationRepo.getCompaction(conversationId) },
                ) { latestCompaction ->
                    val updated = me.rerere.rikkahub.data.ai.ShadowCompactor.attachPending(
                        existing = latestCompaction,
                        conversationId = conversationId,
                        candidate = candidate,
                        summaryModelId = compressionModel.id,
                    )
                    conversationRepo.upsertCompaction(updated)
                }
                if (committed) Log.i(TAG, "Tier 2 shadow compaction checkpoint stored for $conversationId")
            }.onFailure { err ->
                Log.w(TAG, "Tier 2 shadow compaction failed for $conversationId", err)
            }
        }
        shadowCompactionJobs[conversationId] = job
        job.invokeOnCompletion { shadowCompactionJobs.remove(conversationId, job) }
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

    private fun sendToolApprovalRequiredNotification(
        conversationId: Uuid,
        senderName: String,
        pendingTool: UIMessagePart.Tool,
    ) {
        val toolName = pendingTool.toolName
            .removePrefix("mcp__")
            .substringAfter("__", missingDelimiterValue = pendingTool.toolName.removePrefix("mcp__"))
        context.sendNotification(
            channelId = CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
            // Distinct from generation-done (1) so an approval prompt isn't silently
            // overwritten by a completed reply, or vice versa.
            notificationId = 2,
        ) {
            title = senderName
            content = "${context.getString(R.string.setting_mcp_page_needs_approval)}: $toolName"
            autoCancel = true
            useDefaults = true
            category = NotificationCompat.CATEGORY_MESSAGE
            contentIntent = getPendingIntent(context, conversationId)
        }
    }

    private fun getLiveUpdateNotificationId(conversationId: Uuid): Int {
        // +10000 keeps this space clear of the other fixed notification ids this app uses
        // (generation-done = 1; tool-approval = 2; WebServerService FGS = 2001; MediaPlaybackService FGS = 7001;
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
        val now = SystemClock.elapsedRealtime()
        val (chipText, statusText, contentText) = determineNotificationContent(lastMessage.parts)
        val previous = liveUpdates[conversationId]
        if (previous?.status == statusText && now - previous.postedAt < 1_000L) return
        liveUpdates[conversationId] = LiveUpdate(now, statusText)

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
        // The foreground observer may have run while Android was posting the preview.
        if (isForeground.value) cancelLiveUpdateNotification(conversationId)
    }

    private fun determineNotificationContent(parts: List<UIMessagePart>): Triple<String, String, String> {
        // 检查最近的 part 来确定状态
        val lastReasoning = parts.lastOrNull { it is UIMessagePart.Reasoning } as? UIMessagePart.Reasoning
        val lastTool = parts.lastOrNull { it is UIMessagePart.Tool } as? UIMessagePart.Tool
        val lastText = parts.lastOrNull { it is UIMessagePart.Text } as? UIMessagePart.Text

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
        if (liveUpdates.remove(conversationId) != null) {
            context.cancelNotification(getLiveUpdateNotificationId(conversationId))
        }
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

    private data class ConversationStateTransition(
        val before: Conversation,
        val after: Conversation,
    ) {
        val first: Conversation get() = before
        val second: Conversation get() = after
    }

    /**
     * Atomically applies [update] to the latest in-memory state via compare-and-set.
     *
     * Revision bookkeeping makes every successful transition newer than any snapshot captured
     * before it, so whole-object writes can reject stale snapshots. A stale full snapshot
     * returned by an update callback is merged against the live state instead of overwriting it.
     */
    private fun transitionSessionState(
        session: ConversationSession,
        cleanupRemovedFiles: Boolean = true,
        update: (Conversation) -> Conversation,
    ): ConversationStateTransition? {
        val conversationId = session.id
        while (true) {
            val current = session.state.value
            val rawCandidate = update(current)
            if (rawCandidate.id != conversationId) return null
            val guardedCandidate = if (rawCandidate.revision < current.revision) {
                mergeConversationSnapshotForPersistence(current, rawCandidate).conversation
            } else {
                rawCandidate
            }
            val next = withNextConversationRevision(current, guardedCandidate)
            if (next === current) return ConversationStateTransition(current, current)
            if (session.state.compareAndSet(current, next)) {
                if (cleanupRemovedFiles) {
                    scheduleRemovedFileCleanup(conversationId, current, next)
                }
                return ConversationStateTransition(current, next)
            }
        }
    }

    private fun transitionConversationState(
        conversationId: Uuid,
        cleanupRemovedFiles: Boolean = true,
        update: (Conversation) -> Conversation,
    ): ConversationStateTransition? =
        transitionSessionState(
            getOrCreateSession(conversationId),
            cleanupRemovedFiles = cleanupRemovedFiles,
            update = update,
        )

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        // Atomic compare-and-set via StateFlow.compareAndSet so two concurrent writers can't
        // race on read-modify-write (each reading the SAME pre-state and overwriting each
        // other). Also schedules attachment cleanup from the actual authoritative state diff.
        transitionConversationState(conversationId, update = update)
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * Serialized with whole-object persistence and updated field-level so a concurrent
     * saveConversation cannot overwrite folder_id with an old snapshot.
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        mutexFor(conversationId).withLock {
            persistenceMutexFor(conversationId).withLock {
                sessions[conversationId]?.let { session ->
                    transitionSessionState(session) { current ->
                        if (current.folderId == folderId) current else current.copy(folderId = folderId)
                    }
                }
                conversationRepo.updateConversationFolderId(conversationId, folderId)
            }
        }
    }

    /**
     * 重命名会话。若该会话当前有活跃 session，先同步内存态再落库：
     * 否则仅改数据库标题，内存里那份 Conversation 仍是旧标题，
     * 后续任意 saveConversation(id, state.value) 会用整对象把标题覆盖回旧值，导致重命名丢失。
     */
    suspend fun renameConversation(conversationId: Uuid, title: String) {
        mutexFor(conversationId).withLock {
            persistenceMutexFor(conversationId).withLock {
                sessions[conversationId]?.let { session ->
                    transitionSessionState(session) { current ->
                        if (current.title == title) current else current.copy(title = title)
                    }
                }
                conversationRepo.renameConversation(conversationId, title)
            }
        }
        runCatching { taskSessionRepository?.updateTitle(conversationId, title) }
    }

    /** Atomic pin toggle; updates live state + DB column without rewriting messages. */
    suspend fun toggleConversationPin(conversationId: Uuid): Boolean? =
        mutexFor(conversationId).withLock {
            persistenceMutexFor(conversationId).withLock {
                val pinned = conversationRepo.togglePinStatus(conversationId) ?: return@withLock null
                sessions[conversationId]?.let { session ->
                    transitionSessionState(session) { current ->
                        if (current.isPinned == pinned) current else current.copy(isPinned = pinned)
                    }
                }
                pinned
            }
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
            .toList()
            .forEach { session ->
                persistenceMutexFor(session.id).withLock {
                    transitionSessionState(session) { current ->
                        if (current.folderId == null) current else current.copy(folderId = null)
                    }
                }
            }
        folderRepository.deleteFolder(folderId)
    }

    private fun scheduleRemovedFileCleanup(
        conversationId: Uuid,
        before: Conversation,
        after: Conversation,
    ) {
        val candidates = removedAttachmentUrls(before, after)
        if (candidates.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            try {
                val liveSession = sessions[conversationId]
                val persistedElsewhere = if (liveSession?.hydrated == true) {
                    candidates.filter { url ->
                        conversationRepo.hasFileReferenceExcludingConversation(url, conversationId)
                    }.toSet()
                } else {
                    candidates.filter { url -> conversationRepo.hasFileReference(url) }.toSet()
                }
                var remaining = candidates - persistedElsewhere
                if (remaining.isEmpty()) return@launch

                // Re-read every live session + pending queue/submitting message right before
                // deleting. This covers streaming chunks, unselected branches/nested tool
                // outputs, queued task events, and other open conversations/tasks.
                val liveSessions = sessions.values.toList()
                val pendingMessages = liveSessions.flatMap { session ->
                    session.messageQueue.state.value.messages + listOfNotNull(session.submittingMessage)
                }
                remaining = unreferencedConversationAttachmentUrls(
                    candidates = remaining,
                    conversations = liveSessions.map { it.state.value },
                    pendingMessages = pendingMessages,
                )
                if (remaining.isEmpty()) return@launch

                // If the live session disappeared/replaced during the DB query, the persisted
                // row may be the only remaining reference; fall back to the full DB check.
                val currentLiveSession = sessions[conversationId]
                if (currentLiveSession == null || currentLiveSession !== liveSession || !currentLiveSession.hydrated) {
                    val persistedAnywhere = remaining.filter { url ->
                        conversationRepo.hasFileReference(url)
                    }.toSet()
                    remaining = remaining - persistedAnywhere
                }
                if (remaining.isNotEmpty()) {
                    filesManager.deleteChatFiles(remaining.map { it.toUri() })
                    Log.w(TAG, "checkFilesDelete: $remaining")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Unable to confirm references: retain files rather than risk data loss.
                Log.w(TAG, "checkFilesDelete failed for $conversationId", e)
            }
        }
    }

    private fun markStreamingPersistence(conversationId: Uuid) {
        pendingStreamingPersistence[conversationId] = streamingPersistenceSequence.incrementAndGet()
    }

    /**
     * Persist the newest in-memory state. The snapshot is read while the persistence mutex is
     * held, so a user edit/approval racing with a stream flush cannot be overwritten by an older
     * chunk. A failed write leaves the dirty marker in place for the next chunk or lifecycle flush.
     *
     * @return true when a snapshot was written; false when there was no pending marker, the
     * session was deleted while waiting for the persistence mutex, or the write failed.
     */
    private suspend fun persistStreamingStateNow(
        conversationId: Uuid,
        updateSearchIndex: Boolean = false,
    ): Boolean {
        val observedMarker = pendingStreamingPersistence[conversationId] ?: return false
        return runCatching {
            persistenceMutexFor(conversationId).withLock {
                // A delete/session drop may have cleared the dirty marker while this write waited.
                if (pendingStreamingPersistence[conversationId] == null) return@withLock false
                val persisted = persistConversationSnapshot(
                    conversationId = conversationId,
                    conversation = getConversationFlow(conversationId).value,
                    updateSearchIndex = updateSearchIndex,
                )
                if (persisted) {
                    // Keep a marker that arrived while the transaction was running.
                    pendingStreamingPersistence.remove(conversationId, observedMarker)
                }
                persisted
            }
        }.onFailure {
            Log.w(TAG, "persistStreamingStateNow failed for $conversationId", it)
        }.getOrDefault(false)
    }

    private suspend fun flushStreamingPersistence() {
        val ids = buildSet {
            addAll(pendingStreamingPersistence.keys)
            sessions.values
                .filter { it.isGenerating }
                .mapTo(this) { it.id }
        }
        ids.forEach {
            if (persistStreamingStateNow(it)) {
                streamingPersistScheduler.markPersisted(it)
            }
        }
    }

    /**
     * Whole-object save with stale-snapshot protection. The incoming snapshot is merged against
     * the live state under the persistence mutex; a snapshot taken before a newer revision is
     * never allowed to overwrite newer messages or delete their attachments. Auxiliary tasks and
     * metadata routes use their own field-level updates and never call this.
     */
    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversation.id != conversationId) return
        persistenceMutexFor(conversationId).withLock {
            val session = getOrCreateSession(conversationId)
            while (true) {
                val current = session.state.value
                val merge = mergeConversationSnapshotForPersistence(current, conversation)
                val next = merge.conversation
                val accepted = next !== current
                if (accepted) {
                    if (!canPersistConversationSnapshot(conversationId, next)) return@withLock
                    if (!session.state.compareAndSet(current, next)) continue
                    session.hydrated = true
                    scheduleRemovedFileCleanup(conversationId, current, next)
                } else {
                    if (merge.rejectedStaleSnapshot) {
                        Log.w(
                            TAG,
                            "saveConversation: rejected stale snapshot for $conversationId " +
                                "(incoming=${conversation.revision}, current=${current.revision})",
                        )
                    }
                    if (!canPersistConversationSnapshot(conversationId, current)) return@withLock
                }
                val snapshotToPersist = if (accepted) next else current
                persistConversationSnapshot(conversationId, snapshotToPersist)
                return@withLock
            }
        }
    }

    /** Guard shared by explicit saves and stream snapshots. */
    private suspend fun canPersistConversationSnapshot(
        conversationId: Uuid,
        conversation: Conversation,
    ): Boolean {
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return false // 新会话且为空时不保存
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
                Log.w(
                    TAG,
                    "saveConversation: refusing to overwrite non-empty $conversationId with empty snapshot — likely an unhydrated session",
                )
                return false
            }
        }
        return true
    }

    /** Room write shared by explicit saves and stream snapshots. Caller holds the persistence mutex. */
    private suspend fun persistConversationSnapshot(
        conversationId: Uuid,
        conversation: Conversation,
        updateSearchIndex: Boolean = true,
    ): Boolean {
        if (!canPersistConversationSnapshot(conversationId, conversation)) return false
        val exists = conversationRepo.existsConversationById(conversation.id)
        val updatedConversation = conversation.copy()
        sessions[conversationId]?.hydrated = true

        if (!exists) {
            conversationRepo.insertConversation(
                conversation = updatedConversation,
                updateSearchIndex = updateSearchIndex,
            )
        } else {
            conversationRepo.updateConversation(
                conversation = updatedConversation,
                updateSearchIndex = updateSearchIndex,
            )
        }

        // 删除消息或切换分支也可能解除工具审批阻塞，保存成功后重新检查队列。
        // 调度器仍会检查当前生成任务、待审批工具、暂停状态及编辑占位。
        dispatchNextQueuedMessage(conversationId)
        return true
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

                translationHandler.translateText(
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
        updateConversationState(conversationId) { currentConversation ->
            if (currentConversation.messageNodes.none { node ->
                    node.messages.any { it.id == messageId }
                }
            ) {
                return@updateConversationState currentConversation
            }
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
            currentConversation.copy(messageNodes = updatedNodes)
        }
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return
        auxJobs.cancelAll(conversationId)

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.awaitLoadedSettings()
        val assistant = resolveConversationAssistant(
            settings,
            conversationId,
            currentConversation.assistantId,
        )
        val processedParts = preprocessUserInputParts(parts, assistant)
        var edited = false

        val transition = transitionConversationState(conversationId) { current ->
            val targetNode = current.messageNodes.firstOrNull { node ->
                node.messages.any { it.id == messageId }
            } ?: return@transitionConversationState current
            edited = true
            val updatedNodes = current.messageNodes.map { node ->
                if (node.id != targetNode.id) {
                    node
                } else {
                    node.copy(
                        messages = node.messages + UIMessage(
                            role = node.role,
                            parts = processedParts,
                        ),
                        selectIndex = node.messages.size
                    )
                }
            }
            current.copy(messageNodes = updatedNodes)
        }

        if (!edited || transition == null) return

        clearCompactionIfPrefixChanged(
            conversationId,
            before = transition.first.messageNodes,
            after = transition.second.messageNodes,
            reason = "edit message",
        )
        saveConversation(conversationId, getConversationFlow(conversationId).value)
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

        val forkConversation = createForkConversation(currentConversation, copiedNodes)

        // P0-02 / P1: Preserve the source session kind on forked conversations BEFORE persisting
        // the conversation row so no concurrent reader or prompt builder can observe a SCRATCHPAD
        // as normal or a MAIN_BOT fork as a strict-empty unscoped session.
        val sourceTaskSession = taskSessionRepository?.getById(conversationId)
        val forksMainBot = conversationId == MAIN_BOT_CONVERSATION_ID ||
            sourceTaskSession?.sessionKind == SessionKind.MAIN_BOT
        val settingsForFork = if (forksMainBot) {
            settingsStore.awaitLoadedSettings()
        } else {
            null
        }
        val forkTaskSession = createForkTaskSessionRow(
            sourceConversation = currentConversation,
            sourceTaskSession = sourceTaskSession,
            forkConversation = forkConversation,
            settings = settingsForFork,
        )
        var sessionWriteAttempted = false
        try {
            if (forkTaskSession != null && taskSessionRepository != null) {
                // Mark attempted first: TaskSessionRepository.upsert may materialize a minimal
                // Conversation row before failing, which rollback must clean up too.
                sessionWriteAttempted = true
                taskSessionRepository.upsert(forkTaskSession)
            }
            saveConversation(forkConversation.id, forkConversation)
        } catch (t: Throwable) {
            if (sessionWriteAttempted) {
                withContext(NonCancellable) {
                    // Fork ids are brand new; remove any partially-created session/conversation
                    // row so a failed fork does not leave a zombie session.
                    runCatching { taskSessionRepository?.delete(forkConversation.id) }
                    runCatching { conversationRepo.deleteConversation(forkConversation) }
                }
            }
            throw t
        }
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        auxJobs.cancelAll(conversationId)
        val currentConversation = getConversationFlow(conversationId).value
        val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NotFoundException("Message node not found")

        if (selectIndex !in targetNode.messages.indices) {
            throw BadRequestException("Invalid selectIndex")
        }

        if (targetNode.selectIndex == selectIndex) {
            return
        }

        val transition = transitionConversationState(conversationId) { current ->
            val node = current.messageNodes.firstOrNull { it.id == nodeId }
                ?: return@transitionConversationState current
            if (selectIndex !in node.messages.indices || node.selectIndex == selectIndex) {
                current
            } else {
                current.copy(
                    messageNodes = current.messageNodes.map { existing ->
                        if (existing.id == nodeId) existing.copy(selectIndex = selectIndex) else existing
                    }
                )
            }
        }
        if (transition == null || transition.first === transition.second) return

        clearCompactionIfPrefixChanged(
            conversationId,
            before = transition.first.messageNodes,
            after = transition.second.messageNodes,
            reason = "select branch",
        )
        saveConversation(conversationId, getConversationFlow(conversationId).value)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        auxJobs.cancelAll(conversationId)
        mutexFor(conversationId).withLock {
            persistenceMutexFor(conversationId).withLock {
                ensureHydrated(conversationId)
                val session = getOrCreateSession(conversationId)
                var deleted = false
                val transition = transitionSessionState(session) { currentConversation ->
                    val updatedConversation = buildConversationAfterMessageDelete(currentConversation, messageId)
                    deleted = updatedConversation != null
                    updatedConversation ?: currentConversation
                }
                if (!deleted || transition == null) {
                    if (failIfMissing) {
                        throw NotFoundException("Message not found")
                    }
                    return
                }
                val updatedConversation = transition.second
                clearCompactionIfPrefixChanged(
                    conversationId,
                    before = transition.first.messageNodes,
                    after = updatedConversation.messageNodes,
                    reason = "delete message",
                )
                // Not persistConversationSnapshot: it refuses empty snapshots, but removing the
                // only message is a deliberate change to a conversation we have loaded.
                if (conversationRepo.existsConversationById(conversationId)) {
                    conversationRepo.updateConversation(updatedConversation)
                }
                session.hydrated = true
                conversationRepo.removeMessageWidgetState(conversationId, messageId)
                // Deleting a message can remove the approval that was holding the queue back.
                dispatchNextQueuedMessage(conversationId)
            }
        }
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

    // A task owns its copies: deleting either conversation must not break the other.
    internal fun copyTaskAttachments(parts: List<UIMessagePart>): List<UIMessagePart> =
        parts.map { it.copyWithForkedFileUrl(forTask = true) }

    private fun UIMessagePart.copyWithForkedFileUrl(forTask: Boolean = false): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:") && !(forTask && url.startsWith("content:"))) return url
            val copied = filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()
            if (forTask && copied == null) error("Failed to copy task attachment")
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
        updateConversationState(conversationId) { currentConversation ->
            if (currentConversation.messageNodes.none { node ->
                    node.messages.any { it.id == messageId }
                }
            ) {
                return@updateConversationState currentConversation
            }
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
            currentConversation.copy(messageNodes = updatedNodes)
        }
    }

    // 停止当前会话生成任务（不清理会话缓存）
    // @return true when every tracked generation job finished within the bounded wait (or
    // the owner was already superseded / there was nothing to stop); false on join timeout.
    suspend fun stopGeneration(
        conversationId: Uuid,
        expectedTurnOwnerToken: String? = null,
        timeoutMillis: Long = DEFAULT_STOP_GENERATION_TIMEOUT_MS,
        telegramOwnedStop: TelegramOwnedTurnStopRequest? = null,
    ): Boolean = stopGenerationOutcome(
        conversationId = conversationId,
        expectedTurnOwnerToken = expectedTurnOwnerToken,
        timeoutMillis = timeoutMillis,
        telegramOwnedStop = telegramOwnedStop,
    ).let { outcome ->
        // Telegram owned-stop callers need to distinguish "ownership was lost to a phone/other
        // turn" (false: nothing of ours to stop) from "join timed out after cancelling" (true:
        // cancellation was issued). Generic/task callers keep the historical join-result bool.
        if (telegramOwnedStop != null) !outcome.ownershipDenied else outcome.allJoined
    }

    private suspend fun stopGenerationOutcome(
        conversationId: Uuid,
        expectedTurnOwnerToken: String? = null,
        timeoutMillis: Long = DEFAULT_STOP_GENERATION_TIMEOUT_MS,
        telegramOwnedStop: TelegramOwnedTurnStopRequest? = null,
    ): StopGenerationCoreOutcome {
        // Cancel BEFORE the mutex so the cancelled coroutines can drain their own writes
        // (which may try to acquire the same mutex via their save path). Also pause the
        // message queue so nothing auto-dispatches into the conversation we're stopping.
        val existingSession = sessions[conversationId]
        if (expectedTurnOwnerToken != null) {
            // Owner-scoped stop (Task Sessions): resolve ownership before creating a session
            // so a stale cancellation for a newer/superseded turn cannot leak an unreferenced
            // idle session.
            if (existingSession == null) return StopGenerationCoreOutcome(ownershipDenied = true, allJoined = true)
            if (!shouldStopGenerationForOwner(expectedTurnOwnerToken, existingSession.activeTurnOwnerToken)) {
                return StopGenerationCoreOutcome(ownershipDenied = true, allJoined = true)
            }
        }
        if (telegramOwnedStop != null && existingSession != null) {
            val owned = synchronized(existingSession) {
                shouldStopOwnedConversation(
                    conversationId = conversationId,
                    ownedJob = telegramOwnedStop.ownedJob,
                    currentJob = existingSession.getJob(),
                    activeTurnOrigin = existingSession.activeTurnOrigin,
                    activeTurnTelegramChatId = existingSession.activeTurnTelegramChatId,
                    requestingTelegramChatId = telegramOwnedStop.requestingTelegramChatId,
                    activeTurnOwnerToken = existingSession.activeTurnOwnerToken,
                    allowUnhydratedRestartPendingCleanup = isUnhydratedRestartEmptySession(
                        hydrated = existingSession.hydrated,
                        messageCount = existingSession.state.value.messageNodes.size,
                        currentJob = existingSession.getJob(),
                        activeJobCount = existingSession.activeGenerationJobs().size,
                        activeTurnOwnerToken = existingSession.activeTurnOwnerToken,
                    ),
                )
            }
            if (!owned) return StopGenerationCoreOutcome(ownershipDenied = true, allJoined = true)
        }
        val session = existingSession ?: getOrCreateSession(conversationId)
        val createdSession = existingSession == null
        val outcome = stopGenerationCore(
            session = session,
            conversationId = conversationId,
            convMutex = mutexFor(conversationId),
            expectedTurnOwnerToken = expectedTurnOwnerToken,
            telegramOwnedStop = telegramOwnedStop,
            timeoutMillis = timeoutMillis,
            activeSession = { sessions[conversationId] },
            cleanupPendingTools = { activeSession ->
                // Hydrate from disk so we mark Pending tools cancelled even when the user
                // hits /stop after a process restart (sessions map is empty post-restart;
                // the old code returned early on the !sessions[id]?.getJob() check, leaving
                // the persisted Pending tool stranded forever).
                ensureHydrated(conversationId)

                var changed = false
                // Walk EVERY node, not just the last — Pending tools can appear on a non-last
                // node after branching / regenerate. finishPendingTools is now scoped to
                // tools that are NOT already in a terminal state, so a hardline-blocked
                // Denied tool keeps its original reason rather than being relabeled as
                // "cancelled by user".
                val transition = transitionSessionState(activeSession) { currentConversation ->
                    val updatedConversation = cancelPendingToolsByUser(currentConversation)
                    changed = updatedConversation !== currentConversation
                    updatedConversation
                }
                if (changed && transition != null) {
                    saveConversation(conversationId, getConversationFlow(conversationId).value)
                }
            },
        )
        if (!outcome.ownershipDenied) {
            me.rerere.rikkahub.data.ai.config.AppConfigSession.clearSetupTurn(conversationId)
            if (createdSession && sessions[conversationId] === session && !session.isInUse) {
                // Restart cancellation (e.g. persisted AWAITING_APPROVAL) may have briefly
                // created a session only to clear pending tools; drop it again so it cannot
                // linger until the next idle sweep that was never scheduled.
                removeSession(conversationId)
            }
        }
        return outcome
    }

    /**
     * Stops only the generation turn owned by a specific surface (e.g. Telegram chat) without
     * cancelling an unrelated phone/other-chat turn sharing MAIN_BOT_CONVERSATION_ID. Ownership
     * is decided from the session's active turn owner token/origin (not by comparing the
     * possibly stale [ownedJob] with the current job: after an approval resumes generation,
     * [ownedJob] is the already-completed initial job while the current job is the resumed one
     * owned by the same Telegram chat). The full [TelegramOwnedTurnStopRequest] is handed to
     * [stopGeneration] so ownership is re-validated inside the conversation mutex, closing the
     * TOCTOU where a phone turn starts between the decision and the actual stop.
     */
    suspend fun stopGenerationForOwnedTurn(
        conversationId: Uuid,
        ownedJob: Job?,
        requestingTelegramChatId: Long? = null,
    ): Boolean {
        val session = getOrCreateSession(conversationId)
        val owned = synchronized(session) {
            shouldStopOwnedConversation(
                conversationId = conversationId,
                ownedJob = ownedJob,
                currentJob = session.getJob(),
                activeTurnOrigin = session.activeTurnOrigin,
                activeTurnTelegramChatId = session.activeTurnTelegramChatId,
                requestingTelegramChatId = requestingTelegramChatId,
                activeTurnOwnerToken = session.activeTurnOwnerToken,
                allowUnhydratedRestartPendingCleanup = isUnhydratedRestartEmptySession(
                    hydrated = session.hydrated,
                    messageCount = session.state.value.messageNodes.size,
                    currentJob = session.getJob(),
                    activeJobCount = session.activeGenerationJobs().size,
                    activeTurnOwnerToken = session.activeTurnOwnerToken,
                ),
            )
        }
        if (!owned) {
            ownedJob?.cancel()
            return false
        }
        val stopped = stopGeneration(
            conversationId = conversationId,
            telegramOwnedStop = TelegramOwnedTurnStopRequest(
                requestingTelegramChatId = requestingTelegramChatId,
                ownedJob = ownedJob,
            ),
        )
        if (!stopped) ownedJob?.cancel()
        return stopped
    }

    /**
     * Shutdown re-check helper: true when [conversationId] currently has an active generation
     * job owned by [requestingTelegramChatId]. Used by [stopTelegramTurnShutdownEntries] to
     * detect an approval-resume job that appeared after the first stop pass without matching a
     * phone/other-chat turn.
     */
    internal fun hasActiveOwnedTelegramTurn(
        conversationId: Uuid,
        requestingTelegramChatId: Long?,
    ): Boolean {
        val session = sessions[conversationId] ?: return false
        return synchronized(session) {
            val currentJob = session.getJob()
            val owned = shouldStopOwnedConversation(
                conversationId = conversationId,
                ownedJob = null,
                currentJob = currentJob,
                activeTurnOrigin = session.activeTurnOrigin,
                activeTurnTelegramChatId = session.activeTurnTelegramChatId,
                requestingTelegramChatId = requestingTelegramChatId,
                activeTurnOwnerToken = session.activeTurnOwnerToken,
            )
            owned && (
                currentJob?.isActive == true ||
                    session.activeGenerationJobs().any { it.isActive }
                )
        }
    }

    /** True when [toolCallId] is still Pending in [conversationId] (no session creation). */
    internal fun isToolPending(conversationId: Uuid, toolCallId: String): Boolean {
        val session = sessions[conversationId] ?: return false
        return session.state.value.currentMessages.any { message ->
            message.parts.any { part ->
                part is UIMessagePart.Tool && part.toolCallId == toolCallId && part.isPending
            }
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
