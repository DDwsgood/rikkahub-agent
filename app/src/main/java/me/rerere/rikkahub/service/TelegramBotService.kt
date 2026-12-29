package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.bot.degradeArtifactTagsForPlainText
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.data.telegram.AttachmentKind
import me.rerere.rikkahub.data.telegram.TelegramActiveSenderTracker
import me.rerere.rikkahub.data.telegram.TelegramApiException
import me.rerere.rikkahub.data.telegram.TelegramApprovalScopeChoice
import me.rerere.rikkahub.data.telegram.TelegramAuthGate
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.data.telegram.TelegramCallbackQuery
import me.rerere.rikkahub.data.telegram.TelegramChatType
import me.rerere.rikkahub.data.telegram.TelegramEditOutcome
import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import me.rerere.rikkahub.data.telegram.TelegramMyChatMember
import me.rerere.rikkahub.data.telegram.TelegramTokenFormatException
import me.rerere.rikkahub.data.telegram.TelegramUpdateIdDeduper
import me.rerere.rikkahub.data.telegram.advanceTelegramOffset
import me.rerere.rikkahub.data.telegram.isTelegramApprovalScopeAllowed
import me.rerere.rikkahub.data.telegram.isTelegramAuthorized
import me.rerere.rikkahub.data.telegram.isTelegramToolApprovalAllowed
import me.rerere.rikkahub.data.telegram.parseCallbackQuery
import me.rerere.rikkahub.data.telegram.parseIncoming
import me.rerere.rikkahub.data.telegram.parseMyChatMember
import me.rerere.rikkahub.data.telegram.planTelegramWhitelistRevocations
import me.rerere.rikkahub.data.telegram.shouldDeleteTelegramMappingOnWhitelistChange
import me.rerere.rikkahub.data.telegram.telegramTokenFingerprint
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.android.ext.android.inject

internal const val TELEGRAM_LEGACY_CALLBACK_EXPIRED_TEXT: String =
    "This button is from an older session and has expired — send /stop or /new to clear it, then ask again."

internal const val TELEGRAM_UNKNOWN_CALLBACK_TOKEN_TEXT: String =
    "This button expired after a bot restart or the prompt was replaced — send /stop or /new, then ask again."

/**
 * Cross-chat ownership decision for expired approval-button cleanup. A live approval entry (or
 * the short token itself) names its owning chat; a foreign chat must only receive a toast and
 * must never clear the registry/token or cancel the pending tool. When neither carries chat info
 * (legacy raw ids), require a live chat mapping as the minimal fallback validation.
 */
internal fun shouldCleanupExpiredApprovalForChat(
    callbackChatId: Long,
    approvalChatId: Long?,
    tokenChatId: Long?,
    hasChatMapping: Boolean,
): Boolean = when {
    approvalChatId != null -> approvalChatId == callbackChatId
    tokenChatId != null -> tokenChatId == callbackChatId
    else -> hasChatMapping
}

/**
 * Foreground service that long-polls Telegram for incoming messages and routes them into the
 * existing chat pipeline so the LLM can reply, with full tool-calling.
 *
 * Outbound: TelegramTool (LLM-callable) + this service's outbound helpers exposed via the
 * shared singleton client.
 *
 * Lifecycle: started by TelegramTool's enable_telegram_bot, stopped by disable_telegram_bot,
 * also re-started after device boot via CronBootReceiver if config.enabled was true.
 */
class TelegramBotService : Service() {

    // The DI-injected dependencies are `internal` (not `private`) because the command
    // handler extension functions in TelegramCommandHandlers.kt access them. Module-private
    // is the same practical scope — only :app classes can resolve TelegramBotService, and
    // it's Koin-managed there.
    internal val prefs: TelegramBotPreferences by inject()
    internal val client: TelegramBotClient by inject()
    internal val activeSenderTracker: TelegramActiveSenderTracker by inject()
    internal val chatService: ChatService by inject()
    internal val conversationRepo: ConversationRepository by inject()
    internal val chatRepo: TelegramChatRepository by inject()
    internal val settingsStore: SettingsStore by inject()
    internal val taskSessionRepo: TaskSessionRepository by inject()
    internal val taskArtifactRepo: TaskArtifactRepository by inject()
    internal val taskSessionEngine: me.rerere.rikkahub.data.bot.TaskSessionEngine by inject()
    internal val escalationCoordinator: me.rerere.rikkahub.data.bot.TaskEscalationCoordinator by inject()
    internal val doctorChecks: me.rerere.rikkahub.ui.pages.setting.doctor.DoctorChecks by inject()
    internal val agentRunRepo: me.rerere.rikkahub.data.agentrun.AgentRunRepository by inject()
    // Phase 24 — shared long-poll stall tracker. The poll loop stamps it on every
    // getUpdates; the stall checker reads it; DoctorChecks reads it.
    private val pollStallTracker: me.rerere.rikkahub.data.telegram.TelegramPollStallTracker by inject()

    /**
     * Chats where the user explicitly sent `/new` while [Settings.telegramUnifiedMainThread]
     * is enabled, opting into an isolated scratchpad until they send `/main`.
     */
    internal val isolatedScratchpadChats: MutableSet<Long> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private var externalGenPumpJob: Job? = null
    private var configUnbindWatcherJob: Job? = null
    // Phase 24 — the periodic poll-stall checker coroutine. Launched alongside the poll
    // loop in onStartCommand, cancelled with the service scope.
    private var pollStallCheckerJob: Job? = null
    private var escalationBridgeJob: Job? = null
    /** Set once onDestroy/disable starts; prevents an in-flight handler from starting a new
     *  appScope generation after the shutdown snapshot has been captured. */
    @Volatile private var shuttingDown: Boolean = false

    private data class ForwardedEscalation(
        val chatId: Long,
        val messageId: Long,
        val token: String,
    )
    private val forwardedEscalations = java.util.concurrent.ConcurrentHashMap<String, ForwardedEscalation>()

    /**
     * Per-chat serialization for non-built-in messages. The poll loop launches each
     * inbound message in its own coroutine (so it can return to getUpdates immediately
     * and pick up /stop while a long generation is in flight), but two LLM round-trips
     * for the same chat must NOT interleave. Built-in slash commands skip this mutex
     * entirely so /stop and /new run the moment they arrive.
     */
    private val chatMutexes = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()
    internal fun mutexFor(chatId: Long): Mutex = chatMutexes.getOrPut(chatId) { Mutex() }

    /**
     * P0-05: Per-conversation mutex so two whitelisted chats sharing [MAIN_BOT_CONVERSATION_ID]
     * never interleave turns on the same underlying conversation.
     */
    private val conversationMutexes = java.util.concurrent.ConcurrentHashMap<Uuid, Mutex>()
    private fun conversationMutexFor(convId: Uuid): Mutex =
        conversationMutexes.getOrPut(convId) { Mutex() }

    private fun allowedArtifactRoots(sourceTaskId: Uuid? = null): List<java.io.File> = buildList {
        if (sourceTaskId != null) {
            add(java.io.File(applicationContext.filesDir, "task_artifacts/$sourceTaskId"))
        } else {
            add(java.io.File(applicationContext.filesDir, "task_artifacts"))
        }
        add(java.io.File(applicationContext.filesDir, "chat_files"))
        add(java.io.File(applicationContext.filesDir, "upload"))
        add(java.io.File(applicationContext.cacheDir, "workspace_share"))
        add(java.io.File(applicationContext.cacheDir, "telegram_outbox"))
    }

    /** Tracks the specific ChatService generation Job launched by each Telegram chat so
     *  /new and /stop on shared MAIN_BOT_CONVERSATION_ID never cancel an unrelated phone turn. */
    internal val activeGenerationJobsByChat = java.util.concurrent.ConcurrentHashMap<Long, Job>()

    /** Active/parked Telegram turn conversation per chat, used by shutdown cleanup even after
     *  the service scope is cancelled so ChatService's appScope generation job is stopped. */
    internal val ownedTurnConversationByChat = java.util.concurrent.ConcurrentHashMap<Long, Uuid>()

    /**
     * Live authorization gate: always re-reads DataStore (never trusts the poll-cycle cfg
     * snapshot) and tracks per-chat revocation generations so in-flight handlers cannot write
     * back mappings or send messages after whitelist revocation / disable.
     */
    private val authGate = TelegramAuthGate { prefs.current() }

    private fun authEpochFor(chatId: Long): Long = authGate.generationFor(chatId)

    internal fun bumpAuthEpoch(chatId: Long) {
        authGate.bumpGeneration(chatId)
    }

    private fun recordAuthorizedActor(chatId: Long, senderId: Long?) {
        activeSenderTracker.record(chatId, senderId)
    }

    private suspend fun authorizeActorNow(
        chatType: TelegramChatType,
        chatId: Long,
        senderId: Long?,
        expectedGeneration: Long? = null,
    ): TelegramBotConfig? {
        val cfg = authGate.currentAuthorizedConfig(
            chatType = chatType,
            chatId = chatId,
            senderId = senderId,
            expectedGeneration = expectedGeneration,
        ) ?: return null
        recordAuthorizedActor(chatId, senderId)
        return cfg
    }

    private suspend fun authorizeIncomingActorNow(
        m: TelegramIncomingMessage,
        expectedGeneration: Long? = null,
    ): TelegramBotConfig? = authorizeActorNow(m.chatType, m.chatId, m.senderId, expectedGeneration)

    internal suspend fun authorizeCallbackNow(cq: TelegramCallbackQuery): TelegramBotConfig? =
        authorizeActorNow(cq.chatType, cq.chatId, cq.senderId)

    /** Callback authorization plus live shutdown/revocation-generation check (before AND after). */
    private suspend fun isCallbackStillAuthorized(cq: TelegramCallbackQuery, epoch: Long): Boolean {
        if (!isCallbackResumeAllowed(cq.chatId, epoch)) return false
        if (authorizeCallbackNow(cq) == null) return false
        return isCallbackResumeAllowed(cq.chatId, epoch)
    }

    /** Synchronous resume guard passed into ChatService.handleToolApproval. */
    private fun isCallbackResumeAllowed(chatId: Long, epoch: Long): Boolean =
        isTelegramCallbackResumeAllowed(shuttingDown, epoch, authEpochFor(chatId))

    private suspend fun isActorStillAuthorizedForConversation(
        m: TelegramIncomingMessage,
        convId: Uuid,
        epoch: Long,
    ): Boolean {
        if (authEpochFor(m.chatId) != epoch) return false
        if (authorizeIncomingActorNow(m, epoch) == null) return false
        if (convId == MAIN_BOT_CONVERSATION_ID) {
            val settings = loadedSettingsOrNull() ?: return false
            if (!settings.telegramUnifiedMainThread) return false
        }
        val currentMapping = me.rerere.rikkahub.utils.runSuspendCatching { chatRepo.getByChatId(m.chatId) }
            .getOrNull() ?: return false
        return currentMapping.conversationId == convId.toString() && authEpochFor(m.chatId) == epoch
    }

    /** Real persisted settings only; a warm cached value is acceptable, dummy is never returned. */
    private suspend fun loadedSettingsOrNull(): Settings? =
        me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.awaitLoadedSettings() }
            .getOrNull()
            ?.takeIf { !it.init }
            ?: settingsStore.settingsFlow.value.takeIf { !it.init }

    /** Chat-level authorization used by outbound/pump paths (no sender context available):
     *  requires a usable config, the target chat id in the whitelist, and a live mapping. */
    private suspend fun isChatStillAuthorizedForConversation(chatId: Long, convId: Uuid): Boolean {
        val cfg = me.rerere.rikkahub.utils.runSuspendCatching { prefs.current() }.getOrNull() ?: return false
        if (!cfg.isUsable || chatId !in cfg.whitelist) return false
        if (convId == MAIN_BOT_CONVERSATION_ID) {
            val settings = loadedSettingsOrNull() ?: return false
            if (!settings.telegramUnifiedMainThread) return false
        }
        val currentMapping = me.rerere.rikkahub.utils.runSuspendCatching { chatRepo.getByChatId(chatId) }
            .getOrNull() ?: return false
        return currentMapping.conversationId == convId.toString()
    }

    /**
     * Per-toolCallId mutex used to serialise inline-keyboard tap callbacks for the SAME
     * approval prompt. Without this, two whitelisted users tapping different scope
     * buttons on the same prompt within ~50ms each pass the `tool.isPending` check
     * (a snapshot read) and both call handleToolApproval; the second cancel()
     * interrupts the first's resume coroutine and the recorded scope can flip silently.
     */
    private val approvalMutexes = BoundedMutexCache(MAX_APPROVAL_MUTEX_ENTRIES)
    private fun approvalMutexFor(toolCallId: String): Mutex = approvalMutexes.forKey(toolCallId)

    /**
     * Tracks the active handleLlmTurn coroutine per chat so /stop and /new can cancel it
     * directly. Without this, a stop/reset cancels the ChatService generation job but
     * the handleLlmTurn loop stays parked on `getGenerationJobStateFlow(...).first { it != null }`
     * waiting forever for a generation that won't come — holding the per-chat mutex —
     * so every subsequent message bounces off `tryLock` with "previous turn waiting".
     * Recovery used to require force-stopping the app.
     */
    internal val turnJobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()

    /**
     * Conversations whose generation pump is currently being driven by an active
     * [handleIncoming] (i.e. a real Telegram-incoming-message turn). Used by the external
     * generation-done listener to AVOID double-pumping: when handleIncoming finishes a
     * turn, it streams the final text to Telegram itself, so the listener must skip.
     *
     * The listener fires for the OTHER case: a generation that wasn't kicked off by an
     * inbound Telegram message — e.g. the [SubAgentEngine.notifyParentIfBackground] wake
     * message, where a sub-agent finished and posted a synthetic user message into the
     * parent's conversation. Without this listener, the parent's LLM responds silently
     * to the wake — its reply lands in the in-app chat history but never reaches Telegram.
     */
    private val activeHandleIncomingConvs: java.util.concurrent.ConcurrentHashMap.KeySetView<Uuid, Boolean> =
        java.util.concurrent.ConcurrentHashMap.newKeySet<Uuid>()

    /**
     * Deferred-removal jobs for [activeHandleIncomingConvs]. When [handleIncoming] exits,
     * the set entry stays for [ACTIVE_INCOMING_LINGER_MS] so the external generation-done
     * pump still sees the conv as "Telegram-pumped right now" and skips it.
     *
     * Why the linger: [chatService.sendMessage]'s launch block emits to
     * [chatService.generationDoneFlow] BEFORE the launch block exits, but the pump's
     * `collect { }` lambda runs on a separate coroutine. There is a tiny window where
     * [handleIncoming] can return + run its finally (remove from activeHandleIncomingConvs)
     * BEFORE the pump's lambda processes the emit — typically observed on very fast
     * generations (sub-second), where handleIncoming's final Telegram edit + cleanup
     * race past the pump's scheduling latency. Without the linger the pump then sees
     * the conv as not-actively-pumped and sends a duplicate copy of the assistant text
     * to Telegram (visible to the user as the same reply landing twice in a row).
     *
     * A new handleIncoming for the same chat cancels any pending removal so the entry
     * doesn't get dropped mid-turn.
     */
    private val pendingActiveIncomingRemovals: java.util.concurrent.ConcurrentHashMap<Uuid, Job> =
        java.util.concurrent.ConcurrentHashMap<Uuid, Job>()

    /** Monotonic id of the current pollLoop instance; stale loops must not clear a newer
     *  loop's isPollWakeLockHeld flag or release its WakeLock state. */
    private val pollLoopSerial = java.util.concurrent.atomic.AtomicLong(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeServiceRef.set(this)
        // Do NOT call startForeground here. Android 12+ ForegroundServiceStartNotAllowedException
        // will fire on any auto-revive (START_STICKY / process restart / etc.) because the
        // foreground "ticket" only exists when the service was explicitly started via
        // startForegroundService() from a user-engaged context. We promote in onStartCommand.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startInForeground()
        } catch (e: Throwable) {
            // Most likely on Android 12+ ForegroundServiceStartNotAllowedException after
            // process revive without a fresh foreground ticket, OR SecurityException on
            // Android 14+ if the FOREGROUND_SERVICE_<TYPE> permission isn't declared.
            // Either way: log loudly so we don't fail silently again, then stop.
            android.util.Log.e("TelegramBotService", "startForeground failed; service will not run", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (pollJob?.isActive != true) {
            pollJob = scope.launch {
                // Apply proxy config changes made while the bot was stopped before the
                // first long-poll; pollLoop also refreshes (no-op when unchanged).
                runCatching { client.refreshNetwork() }
                    .onFailure { android.util.Log.w(TAG, "onStartCommand: refreshNetwork failed", client.sanitizedThrowable(it)) }
                pollLoop()
            }
        } else {
            // Proxy settings are normally locked while the bot runs, but an explicit
            // start while the service is already alive should still pick up config changes.
            scope.launch {
                runCatching { client.refreshNetwork() }
                    .onFailure { android.util.Log.w(TAG, "onStartCommand: refreshNetwork failed", client.sanitizedThrowable(it)) }
            }
        }
        // Phase 24 — launch the poll-stall checker as a child of the service scope (so it
        // is auto-cancelled on FGS teardown). It periodically asks the tracker whether
        // getUpdates has gone silent inside a still-live FGS; on a stall it recycles JUST
        // the poll loop (not the service). GUARDED like externalGenPumpJob below — every
        // onStartCommand would otherwise spawn a duplicate checker.
        if (pollStallCheckerJob?.isActive != true) {
            pollStallTracker.markUpdate()  // fresh baseline so the checker doesn't fire on stale state
            val checker = TelegramPollStallChecker(
                tracker = pollStallTracker,
                restartPollLoop = ::restartPollLoop,
                onEscalate = ::escalatePollStallToFgsRestart,
            )
            pollStallCheckerJob = scope.launch { checker.monitor() }
        }
        // Refresh the slash-command menu Telegram shows users every time the bot starts
        // (and any time the BUILT_IN_COMMANDS list changes between releases). Idempotent
        // and cheap; failures are logged but not fatal.
        scope.launch { registerBuiltInCommandsWithTelegram() }
        // External generation-done pump: when a chat-mapped conversation finishes a
        // generation that wasn't kicked off by handleIncoming (e.g. a sub-agent wake), push
        // the assistant's reply text to Telegram so the user sees it without polling.
        // GUARDED — onStartCommand runs many times in a session (service revive, APK
        // reinstall during dev, bot re-toggle). Without this guard, every call spawns a
        // fresh listener; each generationDoneFlow emit triggers ALL listeners; the chat
        // gets N duplicate replies for one sub-agent wake.
        if (externalGenPumpJob?.isActive != true) {
            externalGenPumpJob = scope.launch { listenForExternalGenerationCompletions() }
        }
        if (configUnbindWatcherJob?.isActive != true) {
            configUnbindWatcherJob = scope.launch { watchConfigChangesForImmediateUnbind() }
        }
        if (escalationBridgeJob?.isActive != true) {
            escalationBridgeJob = scope.launch { watchPendingEscalationsForTelegram() }
        }
        setRunning(true)
        // START_NOT_STICKY: don't auto-revive; revival without a fresh foreground ticket would
        // crash with the same exception. The boot receiver, RikkaHubApp.onCreate, and the user
        // re-enable cover the legitimate restart paths.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        setRunning(false)
        setPollWakeLockHeld(false)
        escalationBridgeJob = null
        // Capture + cancel Telegram-owned generation/turn jobs BEFORE cancelling the service
        // scope: handleLlmTurn's finally removes registry entries when its coroutine is
        // cancelled, so the appScope ChatService generation needs an independent shutdown.
        beginShutdownActiveTurns("onDestroy")
        forwardedEscalations.clear()
        EscalationPickRegistry.clear()
        TelegramCallbackTokenRegistry.clear()
        scope.cancel()
        activeServiceRef.compareAndSet(this, null)
        super.onDestroy()
    }

    /**
     * Cancels all Telegram-owned generation/turn jobs tracked by this service instance and
     * launches the suspend ChatService owned-turn stop in a process-lifetime cleanup scope
     * using NonCancellable. Safe to call from onDestroy / disable triggers; the map snapshot is
     * consumed atomically-ish via remove so repeated calls do not duplicate owned stops.
     */
    internal fun beginShutdownActiveTurns(reason: String): Int {
        shuttingDown = true
        val entries = captureTelegramTurnShutdownEntries(
            activeGenerationJobsByChat = activeGenerationJobsByChat,
            turnJobs = turnJobs,
            ownedTurnConversationByChat = ownedTurnConversationByChat,
        )
        for (entry in entries) {
            bumpAuthEpoch(entry.chatId)
            isolatedScratchpadChats.remove(entry.chatId)
            activeSenderTracker.clearChat(entry.chatId)
            ApprovalPromptRegistry.clearChat(entry.chatId)
            clearClarifyForChat(entry.chatId)
            forgetForwardedEscalationsForChat(entry.chatId)
        }
        activeSenderTracker.clearAll()
        if (entries.isNotEmpty()) {
            telegramTurnShutdownScope.launch {
                stopTelegramTurnShutdownEntries(
                    entries = entries,
                    resolveConversationId = { chatId ->
                        me.rerere.rikkahub.utils.runSuspendCatching {
                            chatRepo.getByChatId(chatId)?.conversationId
                                ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                        }.getOrNull()
                    },
                    stopOwnedTurn = { chatId, convId, ownedJob ->
                        chatService.stopGenerationForOwnedTurn(
                            conversationId = convId,
                            ownedJob = ownedJob,
                            requestingTelegramChatId = chatId,
                        )
                    },
                    onChatShutdown = { chatId ->
                        android.util.Log.i(
                            TAG,
                            "beginShutdownActiveTurns($reason): stopping owned turn for chat=$chatId",
                        )
                    },
                    hasActiveOwnedTurn = { chatId, convId ->
                        chatService.hasActiveOwnedTelegramTurn(convId, chatId)
                    },
                )
            }
        }
        return entries.size
    }

    /**
     * Forwards background TaskSession escalations (Cron / Telegram / Main Bot tasks waiting in
     * MANUAL or AUTO_REVIEW) to the user's Telegram chat with inline action buttons. Lives for
     * the lifetime of the foreground service; entries are removed when the pending map clears.
     */
    private suspend fun watchPendingEscalationsForTelegram() {
        escalationCoordinator.pendingEscalations.collect { pendingMap ->
            val activeKeys = pendingMap.entries.map { (taskId, esc) -> "$taskId|${esc.id}" }.toSet()
            val stale = forwardedEscalations.keys.filter { it !in activeKeys }
            for (key in stale) {
                val entry = forwardedEscalations.remove(key) ?: continue
                EscalationPickRegistry.remove(entry.token)
                runCatching {
                    client.editMessageText(entry.chatId, entry.messageId, "✅ 审批已处理或已取消")
                }
            }
            for ((taskId, esc) in pendingMap) {
                val key = "$taskId|${esc.id}"
                if (forwardedEscalations.containsKey(key)) continue
                val cfg = runCatching { prefs.current() }.getOrNull() ?: continue
                if (!cfg.isUsable || cfg.whitelist.isEmpty()) continue
                val mappedChats = runCatching {
                    chatRepo.listByConversationId(taskId.toString()).map { it.chatId }
                }.getOrDefault(emptyList())
                val targetChat = selectTelegramEscalationForwardChat(
                    defaultChatId = cfg.defaultChatId,
                    mappedChats = mappedChats,
                    whitelist = cfg.whitelist,
                    kind = esc.kind,
                    toolName = esc.toolName,
                ) ?: continue
                val token = EscalationPickRegistry.register(taskId, esc.id, esc.kind)
                val body = buildEscalationPromptText(esc)
                val keyboard = buildEscalationApprovalKeyboard(token, esc.kind, esc.options)
                val sent = runCatching {
                    client.sendMessage(
                        chatId = targetChat,
                        text = body,
                        parseMode = PARSE_MODE_HTML,
                        replyMarkup = keyboard,
                    )
                }.getOrNull()
                if (sent == null) {
                    EscalationPickRegistry.remove(token)
                    continue
                }
                val msgId = sent["message_id"]?.jsonPrimitive?.longOrNull
                if (msgId == null) {
                    EscalationPickRegistry.remove(token)
                    continue
                }
                forwardedEscalations[key] = ForwardedEscalation(targetChat, msgId, token)
            }
        }
    }

    private fun buildEscalationPromptText(
        esc: me.rerere.rikkahub.data.bot.PendingTaskEscalation,
    ): String = formatTelegramEscalationPromptText(esc)

    private suspend fun handleEscalationCallback(cq: TelegramCallbackQuery) {
        if (shuttingDown) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId, "Bot is stopping — action ignored") }
            return
        }
        val escalationEpoch = authEpochFor(cq.chatId)
        // Re-read live config at entry (never trust the poll-cycle snapshot): revoked chats /
        // disabled bots / non-whitelisted group members must not resolve escalations.
        if (authorizeCallbackNow(cq) == null || !isCallbackResumeAllowed(cq.chatId, escalationEpoch)) {
            android.util.Log.w(TAG, "handleEscalationCallback: dropping non-authorized escalation callback")
            runCatching { client.answerCallbackQuery(cq.callbackQueryId) }
            return
        }
        val rest = cq.data.removePrefix(ESCALATION_CB_PREFIX)
        val parts = rest.split(":", limit = 2)
        if (parts.size != 2) {
            client.answerCallbackQuery(cq.callbackQueryId, "malformed approval callback")
            return
        }
        val token = parts[0]
        val action = parts[1]
        if (!isEscalationActionAllowedInChat(cq.chatType, action)) {
            client.answerCallbackQuery(cq.callbackQueryId, "Global grants are only allowed in private chats")
            return
        }
        val peeked = EscalationPickRegistry.peek(token) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "approval prompt expired")
            return
        }
        val pending = escalationCoordinator.getPending(peeked.taskConversationId)
        if (pending == null || pending.id != peeked.escalationId) {
            client.answerCallbackQuery(cq.callbackQueryId, "approval prompt expired")
            return
        }
        val key = "${peeked.taskConversationId}|${peeked.escalationId}"
        forwardedEscalations[key]?.let { forwarded ->
            if (forwarded.chatId != cq.chatId) {
                client.answerCallbackQuery(cq.callbackQueryId, "approval prompt expired")
                return
            }
        }
        // P1-2: background tool-approval escalations must enforce the same private-chat-only
        // rule as inline approval keyboards before consuming the token or calling
        // handleToolApproval. Checking via peek means an unauthorized group tap cannot burn the
        // token needed for the legitimate private-chat approval.
        val rejection = if (
            peeked.kind == me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL &&
            !isTelegramToolApprovalAllowed(cq.chatType, pending.toolName.orEmpty())
        ) {
            "Configuration tools require approval in a private chat"
        } else {
            null
        }
        if (rejection != null) {
            client.answerCallbackQuery(cq.callbackQueryId, rejection)
            return
        }
        val target = EscalationPickRegistry.resolve(token) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "approval prompt expired")
            return
        }
        if (target.taskConversationId != peeked.taskConversationId ||
            target.escalationId != peeked.escalationId ||
            target.kind != peeked.kind
        ) {
            client.answerCallbackQuery(cq.callbackQueryId, "approval prompt expired")
            return
        }
        val resultText: String
        when (target.kind) {
            me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL -> {
                val approved = when (action) {
                    ESCALATION_ACTION_ALLOW_ONCE -> true
                    ESCALATION_ACTION_DENY -> false
                    else -> {
                        client.answerCallbackQuery(cq.callbackQueryId, "unknown action")
                        return
                    }
                }
                val toolCallId = pending.toolCallId
                if (toolCallId.isNullOrBlank()) {
                    client.answerCallbackQuery(cq.callbackQueryId, "tool call is missing; use the app")
                    return
                }
                if (!isCallbackStillAuthorized(cq, escalationEpoch)) {
                    runCatching { client.answerCallbackQuery(cq.callbackQueryId, "not authorized") }
                    return
                }
                client.answerCallbackQuery(
                    cq.callbackQueryId,
                    if (approved) "✅ Approved (once)" else "❌ Denied",
                )
                chatService.handleToolApproval(
                    conversationId = target.taskConversationId,
                    toolCallId = toolCallId,
                    approved = approved,
                    reason = if (!approved) "Denied by user via Telegram" else "",
                    toolName = pending.toolName,
                    isResumeStillAllowed = { isCallbackResumeAllowed(cq.chatId, escalationEpoch) },
                )
                resultText = if (approved) "✅ Approved once" else "❌ Denied"
            }
            me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST -> {
                val approved: Boolean
                val grantGlobal: Boolean
                when (action) {
                    ESCALATION_ACTION_ALLOW_ONCE -> { approved = true; grantGlobal = false }
                    ESCALATION_ACTION_ALLOW_GLOBAL -> { approved = true; grantGlobal = true }
                    ESCALATION_ACTION_DENY -> { approved = false; grantGlobal = false }
                    else -> {
                        client.answerCallbackQuery(cq.callbackQueryId, "unknown action")
                        return
                    }
                }
                val resolved = escalationCoordinator.resolveCapability(
                    taskConversationId = target.taskConversationId,
                    approved = approved,
                    grantGlobally = grantGlobal,
                    expectedEscalationId = target.escalationId,
                    expectedPack = pending.requestedPack,
                )
                if (!resolved) {
                    client.answerCallbackQuery(cq.callbackQueryId, "approval prompt expired")
                    return
                }
                val label = when {
                    !approved -> "❌ Denied"
                    grantGlobal -> "🌐 Approved globally"
                    else -> "✅ Approved once"
                }
                client.answerCallbackQuery(cq.callbackQueryId, label)
                resultText = label
            }
            me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_CLARIFICATION -> {
                if (!action.startsWith(ESCALATION_ACTION_OPTION_PREFIX)) {
                    client.answerCallbackQuery(cq.callbackQueryId, "unknown action")
                    return
                }
                val idx = action.removePrefix(ESCALATION_ACTION_OPTION_PREFIX).toIntOrNull()
                val option = idx?.let { pending.options.getOrNull(it) }
                if (option == null) {
                    client.answerCallbackQuery(cq.callbackQueryId, "option expired")
                    return
                }
                val resolved = escalationCoordinator.resolveAnswer(
                    taskConversationId = target.taskConversationId,
                    answer = option,
                    answeredByParent = false,
                    expectedEscalationId = target.escalationId,
                )
                if (!resolved) {
                    client.answerCallbackQuery(cq.callbackQueryId, "clarification expired")
                    return
                }
                client.answerCallbackQuery(cq.callbackQueryId, "✅ Answered")
                resultText = "✅ Answered: ${TelegramHtmlRenderer.escape(option.take(80))}"
            }
            else -> {
                client.answerCallbackQuery(cq.callbackQueryId, "unsupported escalation")
                return
            }
        }
        forwardedEscalations.remove(key)?.let { entry ->
            EscalationPickRegistry.remove(entry.token)
            scope.launch {
                runCatching {
                    client.editMessageText(entry.chatId, entry.messageId, resultText, parseMode = PARSE_MODE_HTML)
                }
            }
        }
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Telegram bot", NotificationManager.IMPORTANCE_LOW
            ))
        }
        val notif = buildForegroundNotification()
        // Android 14+ ties the runtime FGS type to the manifest declaration AND to a
        // hard daily-budget cap depending on the type. We previously used DATA_SYNC, which
        // caps at 6 hours/day per app — Telegram bot polling is intended to run
        // indefinitely, so we'd hit ForegroundServiceDidNotStopInTimeException. SPECIAL_USE
        // has no such cap (the manifest declares the subtype "long-running Telegram bot
        // long-poll loop") and is the correct flavor for app-specific long-running work
        // that doesn't fit any predefined Google category.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    /**
     * Build the foreground notification. If the strict whitelist has rejected at least one
     * sender, surface the most recent rejected sender_id in the body so the user has a way
     * to bootstrap an empty whitelist without spelunking through logcat.
     */
    private fun buildForegroundNotification(): android.app.Notification {
        val rejected = RejectedSenderLog.latest()
        val body = if (rejected != null) {
            "Rejected sender ${rejected.senderId} (chat ${rejected.chatId}). Add to whitelist if that was you."
        } else {
            "Routing inbound messages to RikkaHub"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Telegram bot listening")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(R.drawable.ic_notif_telegram)
            .setOngoing(true)
            .build()
    }

    /** Re-render the notification in place. Cheap (single NotificationManager call). */
    private fun updateForegroundNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIF_ID, buildForegroundNotification())
        } catch (e: Throwable) {
            // Notifications can fail in restricted contexts (POST_NOTIFICATIONS revoked,
            // channel blocked); non-fatal, but log so a vanished notification leaves a trace.
            android.util.Log.w(TAG, "updateForegroundNotification failed", e)
        }
    }

    /**
     * Long-poll Telegram, dispatch messages, advance offset. Acquires a partial WakeLock
     * around each getUpdates request so the CPU and network stay alive during Doze
     * maintenance windows on OEM-aggressive ROMs (Xiaomi/OPPO/OnePlus/Vivo). Without this,
     * the long-poll connection sits idle on a sleeping CPU and updates only arrive during
     * the device's brief maintenance bursts.
     */
    private suspend fun pollLoop() {
        android.util.Log.i(TAG, "pollLoop: starting")
        val loopSerial = pollLoopSerial.incrementAndGet()
        // Pick up proxy config changes made while the service was stopped (the client is a
        // Koin singleton, so its OkHttp layer is rebuilt here before the first long-poll).
        runCatching { client.refreshNetwork() }
            .onFailure { android.util.Log.w(TAG, "pollLoop: refreshNetwork failed", client.sanitizedThrowable(it)) }
        val pm = applicationContext.getSystemService(android.os.PowerManager::class.java)
        // Persisted offset + recent-update-id ring survives process death and is bound to the
        // current token fingerprint (a token swap resets both to avoid skipping new bot updates).
        val resumeState = runCatching { prefs.pollResumeState() }
            .onFailure { android.util.Log.w(TAG, "pollLoop: failed to load poll resume state", client.sanitizedThrowable(it)) }
            .getOrNull()
        // Never carry an offset across requests without its matching token fingerprint.
        var offset = resumeState?.offset ?: 0L
        val updateIdDeduper = TelegramUpdateIdDeduper(resumeState?.recentUpdateIds.orEmpty())
        var lastTokenFingerprint: String? = resumeState?.tokenFingerprint
        android.util.Log.i(TAG, "pollLoop: starting at offset=$offset (recent_updates=${updateIdDeduper.size})")
        var cycle = 0L
        var consecutiveErrors = 0
        // One bounded non-reference-counted WakeLock held across the whole poll loop,
        // INCLUDING retry backoff delays, renewed every cycle. Bounded timeout ensures a
        // wedged loop cannot leak the lock forever.
        val wakeLock = pm?.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK,
            "rikkahub:telegram_long_poll",
        )?.also { it.setReferenceCounted(false) }

        fun refreshWakeLock() {
            val shouldHold = shouldHoldPollWakeLock(pm?.isInteractive)
            if (shouldHold) {
                if (wakeLock != null) {
                    runCatching { wakeLock.acquire(WAKELOCK_HOLD_TIMEOUT_MS) }
                        .onFailure { android.util.Log.w(TAG, "pollLoop: wakelock acquire failed", it) }
                    if (loopSerial == pollLoopSerial.get()) {
                        setPollWakeLockHeld(wakeLock.isHeld)
                    }
                }
            } else {
                runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                if (loopSerial == pollLoopSerial.get()) {
                    setPollWakeLockHeld(false)
                }
            }
        }

        try {
            while (true) {
                val cfg = try { prefs.current() } catch (e: Throwable) {
                    android.util.Log.e(TAG, "pollLoop: prefs.current() failed", client.sanitizedThrowable(e)); null
                }
                if (cfg == null || !cfg.isUsable) {
                    android.util.Log.w(TAG, "pollLoop: cfg unusable (token_set=${cfg?.token?.isNotBlank()} enabled=${cfg?.enabled}); stopping")
                    stopSelf(); return
                }
                val currentTokenFingerprint = telegramTokenFingerprint(cfg.token)
                if (lastTokenFingerprint != null && lastTokenFingerprint != currentTokenFingerprint) {
                    android.util.Log.i(TAG, "pollLoop: token changed; resetting offset and update dedup")
                    offset = 0L
                    updateIdDeduper.clear()
                    consecutiveErrors = 0
                    // The token change already reset durable progress in the same DataStore edit.
                }
                lastTokenFingerprint = currentTokenFingerprint
                refreshWakeLock()
                try {
                    cycle++
                    val updates = client.getUpdates(offset, 30, tokenOverride = cfg.token)
                    suspend fun stillCurrent(): Boolean = prefs.current().let { it.isUsable && it.token == cfg.token }
                    if (!stillCurrent()) continue
                    pollStallTracker.markUpdate()
                    if (cycle <= 2 || updates.isNotEmpty()) {
                        android.util.Log.i(TAG, "pollLoop: cycle=$cycle offset=$offset updates=${updates.size}")
                    }
                    val offsetBefore = offset
                    var dedupStateChanged = false
                    for (u in updates.map { it as kotlinx.serialization.json.JsonObject }) {
                        val updateId = u["update_id"]?.jsonPrimitive?.longOrNull
                        // Always advance offset for every received update (including duplicates
                        // being skipped) so Telegram can confirm/drop it; only the side-effect
                        // dispatch is deduplicated.
                        offset = advanceTelegramOffset(offset, updateId)
                        val incoming = parseIncoming(u)
                        if (incoming != null) {
                            if (updateId != null && !updateIdDeduper.markSeen(updateId)) {
                                android.util.Log.i(TAG, "pollLoop: skipping duplicate update_id=$updateId")
                                continue
                            }
                            if (updateId != null) dedupStateChanged = true
                            android.util.Log.i(TAG, "pollLoop: dispatching message ${incoming.messageId} from chat=${incoming.chatId} sender=${incoming.senderId}")
                            scope.launch {
                                try { if (stillCurrent()) handleIncoming(cfg, incoming) }
                                catch (e: Throwable) { android.util.Log.e(TAG, "handleIncoming threw for message ${incoming.messageId}", client.sanitizedThrowable(e)) }
                            }
                            continue
                        }
                        val cq = parseCallbackQuery(u)
                        if (cq != null) {
                            if (updateId != null && !updateIdDeduper.markSeen(updateId)) {
                                android.util.Log.i(TAG, "pollLoop: skipping duplicate update_id=$updateId")
                                continue
                            }
                            if (updateId != null) dedupStateChanged = true
                            android.util.Log.i(TAG, "pollLoop: dispatching callback_query ${cq.callbackQueryId} from chat=${cq.chatId} sender=${cq.senderId}")
                            scope.launch {
                                try { if (stillCurrent()) handleCallbackQuery(cfg, cq) }
                                catch (e: Throwable) { android.util.Log.e(TAG, "handleCallbackQuery threw for ${cq.callbackQueryId}", client.sanitizedThrowable(e)) }
                            }
                            continue
                        }
                        val mcm = parseMyChatMember(u)
                        if (mcm != null) {
                            if (updateId != null && !updateIdDeduper.markSeen(updateId)) {
                                android.util.Log.i(TAG, "pollLoop: skipping duplicate update_id=$updateId")
                                continue
                            }
                            if (updateId != null) dedupStateChanged = true
                            android.util.Log.i(TAG, "pollLoop: my_chat_member chat=${mcm.chatId} newStatus=${mcm.newStatus}")
                            scope.launch {
                                try { if (stillCurrent()) handleMyChatMember(mcm) }
                                catch (e: Throwable) { android.util.Log.e(TAG, "handleMyChatMember threw for chat=${mcm.chatId}", client.sanitizedThrowable(e)) }
                            }
                            continue
                        }
                    }
                    val expectedTokenFp = currentTokenFingerprint
                    if ((offset != offsetBefore || dedupStateChanged) && expectedTokenFp != null) {
                        // Persist offset + dedup ring atomically. NonCancellable ensures a
                        // stall-recycle cancellation right after dispatch still commits the
                        // batch instead of replaying it on the fresh poll loop.
                        withContext(NonCancellable) {
                            runCatching {
                                prefs.commitPollProgress(
                                    expectedTokenFingerprint = expectedTokenFp,
                                    offset = offset,
                                    recentUpdateIds = updateIdDeduper.snapshot(),
                                )
                            }.onSuccess { committed ->
                                if (!committed) {
                                    android.util.Log.i(TAG, "pollLoop: token changed during poll; discarding stale batch progress")
                                }
                            }.onFailure {
                                android.util.Log.w(TAG, "pollLoop: failed to persist poll progress", client.sanitizedThrowable(it))
                            }
                        }
                    }
                    consecutiveErrors = 0
                } catch (e: TelegramTokenFormatException) {
                    android.util.Log.e(TAG, "pollLoop: malformed bot token; stopping", e)
                    if (!prefs.disableIfCurrent(cfg.token)) continue
                    postTokenInvalidNotification(400, "invalid token format")
                    stopSelf(); return
                } catch (e: TelegramApiException) {
                    val safeDescription = client.sanitizedText(e.description) ?: "unknown"
                    android.util.Log.e(
                        TAG,
                        "pollLoop: telegram api error ${e.errorCode}: $safeDescription",
                        client.sanitizedThrowable(e),
                    )
                    if (e.errorCode == 401 || e.errorCode == 404) {
                        android.util.Log.w(TAG, "pollLoop: bailing out; bot token rejected (${e.errorCode})")
                        if (!prefs.disableIfCurrent(cfg.token)) continue
                        postTokenInvalidNotification(e.errorCode, safeDescription)
                        stopSelf(); return
                    }
                    consecutiveErrors++
                    val retryAfterMs = e.retryAfterSec?.let { it * 1000L + 1000L } ?: 0L
                    delay(maxOf(computeBackoffMs(consecutiveErrors), retryAfterMs))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    android.util.Log.e(TAG, "pollLoop: unexpected error in cycle=$cycle", client.sanitizedThrowable(e))
                    consecutiveErrors++
                    delay(computeBackoffMs(consecutiveErrors))
                }
                // Renew (or release if screen turned on) before the next cycle/backoff.
                refreshWakeLock()
            }
        } finally {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
            if (loopSerial == pollLoopSerial.get()) {
                setPollWakeLockHeld(false)
                // Let the opt-in keep-alive lock resume immediately now that Telegram's
                // continuous coverage ended.
                runCatching { AgentKeepaliveService.refreshWakeLockIfRunning(applicationContext) }
            }
        }
    }

    /**
     * Phase 24 — recycle ONLY the long-poll coroutine, leaving the FGS alive. Called by
     * [TelegramPollStallChecker] when getUpdates has gone silent. Cancelling and
     * relaunching the poll job forces a fresh OkHttp connection + DNS lookup, which clears
     * the common "stuck socket after a background network transition" stall without the
     * cost of a full service restart (notification flash, OkHttp re-warm).
     */
    private fun restartPollLoop() {
        android.util.Log.w(TAG, "restartPollLoop: recycling the long-poll coroutine")
        val previous = pollJob
        // Wait for the cancelled loop to finish (including its NonCancellable progress
        // commit) before the replacement reads the persisted offset/dedup ring, so a stall
        // restart cannot race the old loop and re-dispatch the same batch.
        pollJob = scope.launch {
            try {
                previous?.cancelAndJoin()
            } catch (_: CancellationException) {
                return@launch
            }
            pollLoop()
        }
        previous?.cancel()
    }

    /**
     * Phase 24 — flapping-defence escalation. When the poll loop has been recycled past the
     * flap ceiling within the flap window, a local recycle clearly isn't fixing it (network
     * down, token issue, OEM freeze). Hand off to a full service restart via
     * [TelegramBotHealthWorker]'s next pass — it re-arms the FGS from scratch. Silent
     * recovery: no user notification (per spec).
     */
    private fun escalatePollStallToFgsRestart() {
        android.util.Log.w(TAG, "escalatePollStallToFgsRestart: poll loop flapping — requesting FGS restart")
        runCatching {
            // The health worker is idempotent (ExistingPeriodicWorkPolicy.KEEP) and its
            // next pass re-starts the service if it finds it unhealthy. Re-scheduling here
            // ensures the worker is armed even if it had been cancelled.
            TelegramBotHealthWorker.schedule(applicationContext)
            // Also stop ourselves so the worker's next pass brings up a clean instance —
            // START_NOT_STICKY means we won't auto-revive without a fresh foreground ticket,
            // which the health worker provides via startForegroundService.
            stopSelf()
        }.onFailure { android.util.Log.w(TAG, "escalatePollStallToFgsRestart failed", it) }
    }

    /** Capped exponential backoff: 5s, 10s, 20s, 40s, 80s, 120s (capped). */
    private fun computeBackoffMs(consecutiveErrors: Int): Long {
        val base = 5_000L
        val cap = 120_000L
        if (consecutiveErrors <= 0) return base
        val shift = (consecutiveErrors - 1).coerceAtMost(20)
        val computed = base shl shift
        return computed.coerceAtMost(cap)
    }

    /**
     * Long-lived listener for generations completing on chat-mapped conversations that
     * AREN'T currently being pumped by [handleIncoming]. Without this, sub-agent wake
     * messages — posted via [SubAgentEngine.notifyParentIfBackground] →
     * `chatService.sendMessage(parentConvId, …)` — kick off a generation in the parent's
     * Telegram conversation, but its assistant reply never reaches Telegram because
     * handleIncoming isn't running for that turn.
     *
     * The listener stays alive for the lifetime of the foreground service. Errors are
     * logged but do not break the loop — a single bad emit shouldn't kill our pump.
     */
    /**
     * P0-05: Immediately unbinds stale Telegram -> Main Bot mappings when the user disables
     * [Settings.telegramUnifiedMainThread] or revokes a chat ID from the Telegram whitelist,
     * so no further background outputs can leak into revoked or disconnected chats.
     */
    private fun forgetForwardedEscalationsForChat(chatId: Long) {
        val staleEscalations = forwardedEscalations.entries
            .filter { it.value.chatId == chatId }
            .map { it.key to it.value.token }
        staleEscalations.forEach { (key, token) ->
            forwardedEscalations.remove(key)
            EscalationPickRegistry.remove(token)
        }
    }

    /**
     * Cancel only the Telegram-owned turn for [chatId] and clear per-chat interaction state.
     * Uses [ChatService.stopGenerationForOwnedTurn] so a phone-owned turn sharing
     * MAIN_BOT_CONVERSATION_ID is never stopped.
     */
    private suspend fun cancelActiveTelegramTurnForChat(chatId: Long, convId: Uuid?) {
        turnJobs.remove(chatId)?.let { job -> runCatching { job.cancel() } }
        val stoppedOwned = this.stopOwnedTelegramTurnForChat(chatId, convId)
        ApprovalPromptRegistry.clearChat(chatId)
        clearClarifyForChat(chatId, cancelPendingTools = stoppedOwned)
        forgetForwardedEscalationsForChat(chatId)
    }

    private suspend fun watchConfigChangesForImmediateUnbind() {
        kotlinx.coroutines.coroutineScope {
            launch {
                settingsStore.settingsFlow
                    .map { it.telegramUnifiedMainThread }
                    .distinctUntilChanged()
                    .collect { unified ->
                        if (!unified) {
                            val affected = me.rerere.rikkahub.utils.runSuspendCatching {
                                chatRepo.listByConversationId(MAIN_BOT_CONVERSATION_ID.toString())
                            }.getOrDefault(emptyList())
                            for (row in affected) {
                                bumpAuthEpoch(row.chatId)
                                val convId = runCatching { Uuid.parse(row.conversationId) }.getOrNull()
                                cancelActiveTelegramTurnForChat(row.chatId, convId)
                            }
                            me.rerere.rikkahub.utils.runSuspendCatching {
                                chatRepo.deleteByConversationId(MAIN_BOT_CONVERSATION_ID.toString())
                            }.onFailure { err ->
                                android.util.Log.w(TAG, "config-unbind: failed to clear main-bot mappings", err)
                            }
                        }
                    }
            }
            launch {
                var previousEnabled: Boolean? = null
                prefs.flow
                    .map { it.enabled to it.whitelist }
                    .distinctUntilChanged()
                    .collect { (enabled, whitelist) ->
                        val becameDisabled = previousEnabled == true && !enabled
                        previousEnabled = enabled
                        val rows = me.rerere.rikkahub.utils.runSuspendCatching { chatRepo.listAll() }
                            .getOrDefault(emptyList())
                        val candidateChats = buildSet {
                            rows.forEach { add(it.chatId) }
                            activeSenderTracker.chatIds().forEach { add(it) }
                            turnJobs.keys.forEach { add(it) }
                            activeGenerationJobsByChat.keys.forEach { add(it) }
                            ownedTurnConversationByChat.keys.forEach { add(it) }
                        }
                        val revokedChats = planTelegramWhitelistRevocations(
                            candidateChats = candidateChats,
                            whitelist = whitelist,
                        ) { chatId -> activeSenderTracker.sendersFor(chatId) }
                        for (chatId in revokedChats) {
                            val row = rows.firstOrNull { it.chatId == chatId }
                            val convId = ownedTurnConversationByChat[chatId]
                                ?: row?.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                            withContext(NonCancellable) {
                                bumpAuthEpoch(chatId)
                                isolatedScratchpadChats.remove(chatId)
                                if (chatId >= 0L) {
                                    activeSenderTracker.clearChat(chatId)
                                } else {
                                    activeSenderTracker.pruneToWhitelist(chatId, whitelist)
                                }
                                cancelActiveTelegramTurnForChat(chatId, convId)
                                if (shouldDeleteTelegramMappingOnWhitelistChange(chatId, whitelist)) {
                                    me.rerere.rikkahub.utils.runSuspendCatching {
                                        chatRepo.deleteByChatId(chatId)
                                    }.onFailure { err ->
                                        android.util.Log.w(TAG, "config-unbind: failed to delete revoked mapping", err)
                                    }
                                }
                            }
                        }
                        if (becameDisabled) {
                            val activeChats = buildSet {
                                rows.forEach { add(it.chatId) }
                                turnJobs.keys.forEach { add(it) }
                                activeGenerationJobsByChat.keys.forEach { add(it) }
                                ownedTurnConversationByChat.keys.forEach { add(it) }
                                activeSenderTracker.chatIds().forEach { add(it) }
                                whitelist.forEach { add(it) }
                            }
                            withContext(NonCancellable) {
                                for (chatId in activeChats) {
                                    bumpAuthEpoch(chatId)
                                    val row = rows.firstOrNull { it.chatId == chatId }
                                    val convId = ownedTurnConversationByChat[chatId]
                                        ?: row?.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                                    activeSenderTracker.clearChat(chatId)
                                    cancelActiveTelegramTurnForChat(chatId, convId)
                                }
                                activeSenderTracker.clearAll()
                            }
                        }
                    }
            }
        }
    }

    private suspend fun listenForExternalGenerationCompletions() {
        chatService.generationCompletionEvents.collect { event ->
            val convId = event.conversationId
            // Skip if handleIncoming is driving THIS Telegram turn — it streams + finalises the
            // assistant text to Telegram on its own. Queued TASK/CRON events are NOT driven by
            // handleIncoming and must still route to their explicit target chat.
            if (event.origin == ChatService.TurnOrigin.TELEGRAM && convId in activeHandleIncomingConvs) {
                return@collect
            }
            val cfg = me.rerere.rikkahub.utils.runSuspendCatching { prefs.current() }.getOrNull() ?: return@collect
            if (!cfg.isUsable || cfg.whitelist.isEmpty()) return@collect
            val settings = loadedSettingsOrNull() ?: return@collect
            val isMainBotConv = convId == MAIN_BOT_CONVERSATION_ID

            val candidateRows = runCatching { chatRepo.listByConversationId(convId.toString()) }
                .getOrDefault(emptyList())
            if (candidateRows.isEmpty()) return@collect

            val eligibleChatIds = candidateRows
                .map { it.chatId }
                .distinct()
                .filter { chatId ->
                    shouldForwardCompletionToTelegram(
                        event = event,
                        isMainBotConv = isMainBotConv,
                        unifiedMainThread = settings.telegramUnifiedMainThread,
                        chatId = chatId,
                        whitelist = cfg.whitelist,
                    )
                }
            if (eligibleChatIds.isEmpty()) return@collect

            // Extract ONLY the assistant message produced by THIS completion event (never guess
            // by grabbing an arbitrary latest message from another turn).
            val text = runCatching {
                val conv = chatService.getConversationFlow(convId).value
                val selected = conv.messageNodes.mapNotNull { it.messages.getOrNull(it.selectIndex) }
                val targetAssistant = event.assistantMessageId?.let { targetId ->
                    selected.lastOrNull { it.id == targetId && it.role == MessageRole.ASSISTANT }
                }
                targetAssistant?.parts
                    ?.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
                    ?.joinToString("\n") { it.text }
                    ?.trim()
                    .orEmpty()
            }.getOrDefault("")

            if (text.isBlank()) {
                android.util.Log.i(TAG, "external-gen-pump: convId=$convId → empty assistant text, skipping")
                return@collect
            }
            val prepared = prepareTelegramReplyWithArtifacts(
                rawText = text,
                allowedRoots = allowedArtifactRoots(event.sourceTaskId),
            ) { id ->
                // P0-04: Only permit artifacts explicitly bound to this delivery event / source task.
                val allowedByEvent = event.sourceTaskId != null && id in event.deliveredArtifactIds
                if (!allowedByEvent) {
                    null
                } else {
                    val artifact = runCatching { taskArtifactRepo.getById(id) }.getOrNull()
                    if (artifact != null && event.sourceTaskId != null &&
                        artifact.taskConversationId != event.sourceTaskId
                    ) {
                        null
                    } else {
                        artifact
                    }
                }
            }
            for (targetChatId in eligibleChatIds) {
                if (!isChatStillAuthorizedForConversation(targetChatId, convId)) continue
                runCatching {
                    sendChunked(targetChatId, prepared.text, replyTo = event.replyToMessageId)
                    deliverArtifactMedia(targetChatId, prepared.mediaAttachments)
                    android.util.Log.i(
                        TAG,
                        "external-gen-pump: convId=$convId origin=${event.origin} → pushed ${prepared.text.length} chars (+${prepared.mediaAttachments.size} media) to Telegram chat $targetChatId",
                    )
                }.onFailure {
                    android.util.Log.w(TAG, "external-gen-pump: send failed for convId=$convId chat=$targetChatId", it)
                }
            }
        }
    }

    /**
     * Handle a `my_chat_member` update: the bot's membership in [TelegramMyChatMember.chatId]
     * just changed. We only care about the terminal states — `kicked` (user blocked the bot
     * in a private chat) and `left` (bot was removed from a group). On either, drop the
     * chat -> conversation mapping so subsequent outbound paths can't keep posting into a
     * dead chat, then cancel any parked turn for the chat. We don't try to send a goodbye
     * message — Telegram would 403 the send for `kicked` chats anyway.
     */
    private suspend fun handleMyChatMember(update: TelegramMyChatMember) {
        val terminal = update.newStatus == "kicked" || update.newStatus == "left"
        if (!terminal) return
        bumpAuthEpoch(update.chatId)
        val row = me.rerere.rikkahub.utils.runSuspendCatching { chatRepo.getByChatId(update.chatId) }.getOrNull()
        val convId = row?.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        cancelActiveTelegramTurnForChat(update.chatId, convId)
        // Cancel any parked turn for this chat so the per-chat mutex releases.
        turnJobs.remove(update.chatId)?.let { runCatching { it.cancelAndJoin() } }
        activeSenderTracker.clearChat(update.chatId)
        ownedTurnConversationByChat.remove(update.chatId)
        // Drop the chat -> conversation mapping. Conversation rows stay in the DB so the
        // user can still browse history in-app; only the Telegram routing breaks.
        isolatedScratchpadChats.remove(update.chatId)
        me.rerere.rikkahub.utils.runSuspendCatching { chatRepo.deleteByChatId(update.chatId) }
        // Stale approval keyboards in this chat are now orphan; their messageIds belong to
        // a chat we can no longer edit. Drop them from the registry so no future cancellation
        // sweep tries (and fails) to edit them.
        ApprovalPromptRegistry.clearChat(update.chatId)
    }

    /**
     * Surface a notification when the bot bails out due to an invalid token. The user has
     * no other way to discover that we stopped: the foreground service is gone, the next
     * inbound message would hit a dead bot, and the auto-revive paths only retry when the
     * bot is `enabled=true` (which we've just flipped to false).
     */
    private fun postTokenInvalidNotification(errorCode: Int, description: String) {
        try {
            val nm = applicationContext.getSystemService(android.app.NotificationManager::class.java)
            val channelId = "rikkahub_telegram_token_invalid"
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel(
                        channelId, "Telegram bot errors",
                        android.app.NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val builder = androidx.core.app.NotificationCompat.Builder(applicationContext, channelId)
                .setContentTitle("Telegram bot disabled")
                .setContentText("Token rejected (HTTP $errorCode). Set a new token in Settings → Telegram bot.")
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(
                    "Telegram returned $errorCode: $description. The bot has been disabled to stop retrying. Set a new token in Settings → Telegram bot, then re-enable."
                ))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
            androidx.core.app.NotificationManagerCompat.from(applicationContext)
                .notify(101, builder.build())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted — silent failure is fine
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "postTokenInvalidNotification failed", e)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private suspend fun handleIncoming(
        cfg: TelegramBotConfig,
        m: TelegramIncomingMessage,
    ) {
        val sender = m.senderId ?: run {
            android.util.Log.w(TAG, "handleIncoming: dropping — no sender id")
            return
        }
        // P1-07: never trust the poll-cycle cfg snapshot. Re-read the live persisted config
        // and require enabled + non-blank token + chat-type-aware actor authorization.
        val entryCfg = authorizeIncomingActorNow(m)
        if (entryCfg == null) {
            val live = me.rerere.rikkahub.utils.runSuspendCatching { prefs.current() }.getOrNull()
            if (live != null && live.isUsable &&
                !isTelegramAuthorized(m.chatType, m.chatId, sender, live.whitelist)
            ) {
                // Stash the rejected sender so the foreground notification + UI can surface
                // it for first-time bootstrap. Never log the full whitelist or message text.
                RejectedSenderLog.record(sender, m.chatId)
                updateForegroundNotification()
            }
            android.util.Log.w(TAG, "handleIncoming: dropping unauthorized/disabled update (chatType=${m.chatType})")
            return
        }
        // Built-in slash commands. These are handled entirely on-device — they never reach
        // the LLM, never spend tokens, and resolve in single-digit milliseconds. Critically,
        // they are NOT serialized behind any in-flight LLM call: that's what makes /stop
        // and /new actually responsive while a long generation is running.
        if (m.text.startsWith("/")) {
            // Re-check right before command dispatch so a whitelist revocation or disable
            // that raced the entry check cannot execute /model, /stream, /new, /doctor, etc.
            val commandCfg = authorizeIncomingActorNow(m)
            if (commandCfg == null) {
                android.util.Log.w(TAG, "handleIncoming: dropping slash command after authorization recheck")
                return
            }
            if (handleChannelRoutingCommand(m)) return
            if (handleBuiltInCommand(commandCfg, m)) return
        }

        // Re-check immediately before clarify/text handling and the LLM path.
        if (authorizeIncomingActorNow(m) == null) return

        // A pending interactive ask_user question awaiting a free-form reply consumes this
        // message as its answer (feeding it back to the parked generation) instead of starting
        // a new turn. A pending multi-option question does NOT consume plain text: stop the
        // owned turn first (never a phone/other-chat turn) and ask the user to resend, instead
        // of resuming a stale generation while rejecting this message behind the held mutex.
        when (decideTelegramIncomingClarifyAction(m.chatId, m.text, clarifyPending)) {
            TelegramIncomingClarifyAction.ResolveTextAnswer -> {
                if (tryResolveClarifyText(m)) return
            }
            TelegramIncomingClarifyAction.AbandonPendingClarify -> {
                if (abandonClarifyForIncomingMessage(m)) return
            }
            TelegramIncomingClarifyAction.ContinueNewTurn -> Unit
        }
        if (clarifyPending.values.any { it.chatId == m.chatId } &&
            abandonClarifyForIncomingMessage(m)
        ) {
            return
        }
        // Otherwise the message starts something new, so any earlier unanswered clarify for this
        // chat is abandoned — drop it so a stale entry doesn't linger.
        clearClarifyForChat(m.chatId)

        // Non-built-in messages run the LLM and must be serialized per-chat so two model
        // turns from the same chat don't interleave. Built-ins above ran without this lock
        // by design — that's the whole point of the fix.
        //
        // tryLock-with-timeout (vs the earlier blocking withLock) is what keeps the user
        // informed when a previous turn is paused on tool approval. Without this, sending
        // a follow-up message to a chat with an outstanding approval prompt sits silently
        // in the queue forever — the user has no idea their second message wasn't dropped
        // and not received.
        val mutex = mutexFor(m.chatId)
        var acquired = mutex.tryLock()
        if (!acquired) {
            // If the in-flight turn is idling inside `task_wait`, forward the incoming message
            // through `steerMessage` so the wait wakes immediately with `interrupted_by_user`
            // inside the SAME turn instead of cancelling the turn or bouncing the message.
            val mappedConvId = runCatching {
                chatRepo.getByChatId(m.chatId)?.conversationId?.let(Uuid::parse)
            }.getOrNull()
            if (mappedConvId != null && chatService.getWaitingForTasksFlow(mappedConvId).value != null) {
                val steerParts = buildInboundMessageParts(m)
                if (steerParts.isNotEmpty()) {
                    // Re-verify after async photo/attachment download: revocation during the
                    // download must not steer or deliver into the conversation.
                    if (authorizeIncomingActorNow(m) == null) return
                    // Re-verify after async photo/attachment download: only steer if the turn is
                    // STILL idling in task_wait with an active generation job; never fall back to
                    // headless ChatService.sendMessage (which would drop Telegram reply routing).
                    val stillWaiting = chatService.getWaitingForTasksFlow(mappedConvId).value != null
                    val activeJob = chatService.getGenerationJobStateFlow(mappedConvId).first()
                    if (stillWaiting && activeJob?.isActive == true) {
                        val steerResult = chatService.steerMessage(
                            conversationId = mappedConvId,
                            content = steerParts,
                            fallbackToSend = false,
                        ).await()
                        if (steerResult.success || steerResult.errorMessage != "not_generating") {
                            return
                        }
                    }
                    // Prior turn finished (or exited task_wait) while downloading attachment:
                    // acquire chat mutex (allowing brief teardown grace if LLM already ended) and
                    // run handleLlmTurn directly on the Telegram channel.
                    var acquiredAfterDownload = mutex.tryLock()
                    if (!acquiredAfterDownload && activeJob?.isActive != true) {
                        for (attempt in 0 until 10) {
                            kotlinx.coroutines.delay(100)
                            if (mutex.tryLock()) {
                                acquiredAfterDownload = true
                                break
                            }
                        }
                    }
                    if (acquiredAfterDownload) {
                        val turnJob = currentCoroutineContext()[Job]
                        if (turnJob != null) turnJobs[m.chatId] = turnJob
                        try {
                            handleLlmTurn(cfg, m, prebuiltParts = steerParts)
                        } finally {
                            turnJob?.let { turnJobs.remove(m.chatId, it) }
                            mutex.unlock()
                        }
                        return
                    }
                }
            }
            // The prior turn is parked. Two cases where a fresh user message is the
            // implicit "abandon that, do this instead" and we should auto-stop:
            //   (1) Pending approval keyboard sitting unanswered.
            //   (2) Tool already approved + currently RUNNING — typically a tool that
            //       backgrounded the app (take_photo to the camera, launch_app, the 6
            //       system intents) and is now waiting on an activity result. The user
            //       came back to the chat and started typing instead of finishing the
            //       activity → they changed their mind. Without this case the new
            //       message bounces with "previous turn still generating", which is
            //       confusing because no tokens are actually being generated.
            val stuckOnApproval = ApprovalPromptRegistry.snapshotForChat(m.chatId).isNotEmpty()
            val stuckOnRunningTool = !stuckOnApproval && hasInFlightApprovedTool(m.chatId)
            if (stuckOnApproval || stuckOnRunningTool) {
                autoCancelStuckTurn(m.chatId)
                acquired = mutex.tryLock()
            }
            if (!acquired) {
                if (authorizeIncomingActorNow(m) == null) return
                try {
                    client.sendMessage(
                        chatId = m.chatId,
                        text = "⏳ A previous turn is still generating. Send /stop to cancel it.",
                        replyToMessageId = m.messageId,
                    )
                } catch (_: Throwable) {}
                return
            }
        }
        // Register THIS coroutine as the chat's active turn so /stop and /new can cancel
        // it. Capture the parent Job from the running coroutine context. On exit (normal,
        // throw, or cancellation) the finally clears the registry and releases the mutex.
        val turnJob = currentCoroutineContext()[Job]
        if (turnJob != null) turnJobs[m.chatId] = turnJob
        try {
            handleLlmTurn(cfg, m)
        } finally {
            // remove ONLY the entry that's still us, in case /new replaced it concurrently
            turnJob?.let { turnJobs.remove(m.chatId, it) }
            mutex.unlock()
        }
    }

    /**
     * Builds the complete multimodal [UIMessagePart] list for an inbound Telegram message
     * (photos, captions, voice/audio, documents, plain text) so BOTH normal turns and
     * mid-`task_wait` steering preserve all attachments identically.
     */
    private suspend fun buildInboundMessageParts(m: TelegramIncomingMessage): List<UIMessagePart> {
        val (imageParts, photoPaths) = downloadInboundPhotos(client, m.chatId, m.photoFileIds)
        val photoNote = buildPhotoNote(photoPaths)
        val downloadedAttachments = downloadInboundAttachments(client, m.chatId, m.attachments)
        val attachmentNote = buildAttachmentNote(downloadedAttachments)
        return buildList {
            addAll(imageParts)
            val combinedText = listOf(m.text, photoNote, attachmentNote)
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
            if (combinedText.isNotEmpty()) add(UIMessagePart.Text(combinedText))
            else if (imageParts.isNotEmpty()) add(UIMessagePart.Text("(photo)"))
        }
    }

    /**
     * Body of an LLM-bound turn. Extracted from handleIncoming so the per-chat mutex wraps
     * exactly the section that owns the conversation/generation state. While this runs the
     * poll loop is still free to receive new messages and dispatch /stop into its own
     * coroutine, which calls chatService.stopGeneration(convId) and unblocks us.
     */
    @Suppress("UNUSED_PARAMETER")
    private suspend fun handleLlmTurn(
        cfg: TelegramBotConfig,
        m: TelegramIncomingMessage,
        prebuiltParts: List<UIMessagePart>? = null,
        epoch: Long? = null,
    ) {
        val turnEpoch = epoch ?: authEpochFor(m.chatId)
        val freshCfg = authorizeIncomingActorNow(m, turnEpoch) ?: return
        val (convId, wasCreated) = lookupOrCreateConversation(freshCfg, m, turnEpoch) ?: return
        conversationMutexFor(convId).withLock {
            val liveCfg = authorizeIncomingActorNow(m, turnEpoch) ?: return@withLock
            handleLlmTurnLocked(liveCfg, m, convId, wasCreated, prebuiltParts, turnEpoch)
        }
    }

    private suspend fun handleLlmTurnLocked(
        cfg: TelegramBotConfig,
        m: TelegramIncomingMessage,
        convId: Uuid,
        wasCreated: Boolean,
        prebuiltParts: List<UIMessagePart>? = null,
        epoch: Long = authEpochFor(m.chatId),
    ) {
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) return
        android.util.Log.i(TAG, "handleIncoming: routing to conv=$convId wasCreated=$wasCreated photos=${m.photoFileIds.size}")
        // UX: tell Telegram "the bot is typing" so the user sees activity while we generate.
        try { client.sendChatAction(m.chatId, "typing") } catch (_: Throwable) {}
        chatService.initializeConversation(convId)
        // Token-scoped browser-headless mark: shared MAIN_BOT_CONVERSATION_ID can be used by
        // concurrent phone/Telegram turns, so each turn owns a unique token and only releases
        // its own mark. Never use full mark() here: the bot has an approval channel and tool
        // calls must go through the per-tool approval gate.
        val browserHeadlessToken = "telegram:${m.chatId}:${Uuid.random()}"
        HeadlessConversations.acquireBrowserHeadless(convId, browserHeadlessToken)
        try {
        // Register the agent-context preamble as a SYSTEM addendum (sent once per
        // generation by GenerationHandler) instead of prepending it to the user message.
        // The previous design persisted the preamble inside `UIMessagePart.Text` so it
        // got replayed on every subsequent turn AND every agentic-loop step, burning
        // ~80 tokens × turn count of pure duplication.
        // Detect audio-class attachments BEFORE building the preamble so we can inject the
        // whisper_status hint in the same addendum. Voice / audio / video_note all count.
        val hasAudioAttachment = m.attachments.any { att ->
            att.kind == AttachmentKind.VOICE ||
            att.kind == AttachmentKind.AUDIO ||
            att.kind == AttachmentKind.VIDEO_NOTE
        }
        val hasPhotoAttachment = m.photoFileIds.isNotEmpty()
        // P1-07: Bind Telegram context preamble to THIS turn only (passed via startMessageTurn
        // instead of mutating shared ConversationSystemAddendum) so subsequent phone turns on
        // MAIN_BOT_CONVERSATION_ID NEVER inherit Telegram identity or chat_id.
        val turnSystemAddendum = buildAgentContextPreamble(
            cfg,
            m.chatId,
            wasCreated,
            hasAudioAttachment,
            hasPhotoAttachment,
        )
        val parts = prebuiltParts ?: buildInboundMessageParts(m)
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) {
            return
        }
        // Snapshot the conversation BEFORE sending so the streaming render can ignore the
        // previous turn's assistant content. Without this baseline, getGenerationJobStateFlow
        // briefly emits null between turns and `first { it == null }` returns immediately;
        // the placeholder then gets edited with the previous reply and finalized in that
        // stale state. Tracking the baseline lets us wait for the NEW turn to actually start
        // before declaring it done.
        val baselineMessageCount = conversationRepo.getConversationById(convId)
            ?.currentMessages?.size ?: 0
        if (!isActorStillAuthorizedForConversation(m, convId, epoch) ||
            shouldAbortStartedTelegramTurn(
                shuttingDown = shuttingDown,
                coroutineActive = currentCoroutineContext()[Job]?.isActive != false,
            )
        ) {
            return
        }

        ownedTurnConversationByChat[m.chatId] = convId
        val turnHandle = try {
            chatService.startMessageTurn(
                conversationId = convId,
                content = parts,
                origin = ChatService.TurnOrigin.TELEGRAM,
                telegramChatId = m.chatId,
                replyToMessageId = m.messageId,
                systemAddendum = turnSystemAddendum,
                turnOwnerToken = telegramTurnOwnerToken(m.chatId),
            )
        } catch (t: Throwable) {
            ownedTurnConversationByChat.remove(m.chatId, convId)
            throw t
        }
        val anchorUserNodeId = turnHandle.userNodeId
        turnHandle.job?.let { activeGenerationJobsByChat[m.chatId] = it }
        // P2-1 race: shutdown/disable may have snapshotted ownedTurnConversationByChat just
        // before startMessageTurn published the job. If so (or if this handler was cancelled),
        // immediately cancel the freshly-created appScope generation and clean up.
        if (cancelStartedTelegramTurnIfAborted(
                shuttingDown = shuttingDown,
                coroutineActive = currentCoroutineContext()[Job]?.isActive != false,
                job = turnHandle.job,
            )
        ) {
            turnHandle.job?.let { activeGenerationJobsByChat.remove(m.chatId, it) }
            ownedTurnConversationByChat.remove(m.chatId, convId)
            chatService.clearTurnAddendum(convId, expectedAddendum = turnSystemAddendum)
            return
        }

        // Phase 24 — open a cross-pillar ledger row for THIS Telegram turn. kind=telegram,
        // domain_id=conversation id; one row per turn (a fresh row each inbound message).
        // Marked terminal in the finally block below. Best-effort — never breaks the turn.
        val ledgerId = agentRunRepo.open(
            kind = me.rerere.rikkahub.data.agentrun.AgentRunKind.Telegram,
            domainId = convId.toString(),
            metadata = buildJsonObject {
                put("chat_id", m.chatId.toString())
                put("conversation_created", wasCreated)
            },
        )

        // Fresh per-turn screenshot signal so the finalizer's "post the answer at the bottom"
        // decision reflects only THIS turn's auto-streamed photos.
        me.rerere.rikkahub.data.telegram.TelegramStreamSignal.reset(convId.toString())

        // P1-07: re-verify immediately before sending the placeholder. If whitelist/chat auth
        // was revoked after the turn started, cancel the owned generation job and release the
        // headless token without sending anything or leaking the ledger row.
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) {
            turnHandle.job?.cancel()
            turnHandle.job?.let { activeGenerationJobsByChat.remove(m.chatId, it) }
            ownedTurnConversationByChat.remove(m.chatId, convId)
            chatService.clearTurnAddendum(convId, expectedAddendum = turnSystemAddendum)
            me.rerere.rikkahub.utils.runSuspendCatching {
                withContext(NonCancellable) {
                    agentRunRepo.markTerminal(
                        id = ledgerId,
                        status = resolveTelegramLedgerStatus(turnCancelled = true, hasGenerationFailure = false),
                        lastError = null,
                    )
                }
            }
            return
        }

        // Send the streaming placeholder once. The per-iteration editJob below edits it
        // in place during active generation, then stops while we wait on the user (so we
        // don't burn battery firing edits every 600ms for hours if the user is away).
        val placeholderId: Long? = try {
            val res = client.sendMessage(
                chatId = m.chatId,
                text = STREAM_PLACEHOLDER,
                replyToMessageId = m.messageId,
            )
            res["message_id"]?.jsonPrimitive?.longOrNull
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "handleIncoming: placeholder send failed", e)
            null
        }

        // Hold a session reference for the entire handleLlmTurn so the per-conversation
        // session isn't reaped by ChatService's onIdle callback while we're waiting on
        // the user to tap an approval button. Without this, the user-tap callback would
        // arrive AFTER the session was cleaned up, getOrCreateSession would build a fresh
        // empty Conversation, and the toolCallId lookup would return null ("tool no
        // longer active"). Released in finally regardless of how we exit.
        chatService.addConversationReference(convId)
        // Mark this conv as "Telegram-pumped right now" so the external generation-done
        // listener doesn't ALSO push a copy of the assistant text — handleIncoming
        // already streams + finalises it on its own. Cancel any pending deferred
        // removal first so a fast back-to-back turn doesn't drop the marker mid-turn.
        pendingActiveIncomingRemovals.remove(convId)?.cancel()
        activeHandleIncomingConvs.add(convId)
        // Tools we've already prompted for in this turn — tracked so a single tool call
        // doesn't get a second approval bubble if the loop re-enters before the user
        // resolves it.
        val promptedToolCallIds = mutableSetOf<String>()
        var iteration = 0
        // Captured when the generation flow throws (e.g. provider returns 4xx with a body
        // like "this model does not support image input"). Surfaced in the empty-reply
        // branch so the user sees the actual cause instead of the generic
        // "(model called tools but didn't reply)" hint.
        var generationError: Throwable? = null
        // ChatService.startMessageTurn catches provider/generation failures internally and
        // completes the returned SendMessageResult with success=false (the job still finishes
        // normally). Observe that handle so Telegram surfaces the real error and marks the
        // agent_run ledger failed instead of silently reporting a generic empty reply.
        var resultFailureMessage: String? = null
        var seenResumes = 0
        // Phase 24 — set when the turn is cancelled (/stop, /new) so the ledger row is
        // closed as `cancelled` rather than `succeeded` in the finally block.
        var turnCancelled = false
        try {
            // Loop: wait for the current generation to finish, look for any tool calls in
            // Pending state (LLM wants approval to run them), send approval prompts with
            // inline keyboards, and loop back when the user's tap restarts generation.
            // Exits when generation completes with no Pending tools left.
            while (true) {
                // First iteration: 10s cold-start window covers the race between
                // chatService.sendMessage and the job actually starting. Race it against
                // turnHandle.result so an already-finished/failed turn returns immediately
                // instead of waiting out the 10s window.
                // Subsequent iterations: we've sent approval prompts and are waiting on
                // the user — there's NO timeout. The user might be away from the phone
                // for hours; the prompt stays valid until they tap (or until app restart
                // since the session is process-local). /stop still cancels via the
                // built-in fast-path that bypasses the per-chat mutex.
                var generationCycleStarted = false
                if (iteration == 0) {
                    when (val start = awaitTelegramGenerationStartOrResult(
                        jobFlow = chatService.getGenerationJobStateFlow(convId),
                        result = turnHandle.result,
                        timeoutMs = 10_000L,
                    )) {
                        TelegramGenerationWait.Started -> generationCycleStarted = true
                        TelegramGenerationWait.TimedOut -> break  // cold-start safety net only
                        is TelegramGenerationWait.AlreadyCompleted -> {
                            telegramGenerationFailureMessage(start.result)?.let { failure ->
                                if (resultFailureMessage == null) resultFailureMessage = failure
                            }
                            // Ensure the initial job is fully settled (session flow cleared)
                            // before enumerating pending tools / waiting for a resume job.
                            withTimeoutOrNull(5_000L) { turnHandle.job?.join() }
                        }
                    }
                } else {
                    when (awaitTelegramResume(
                        jobFlow = chatService.getGenerationJobStateFlow(convId),
                        currentJob = { chatService.currentGenerationJob(convId) },
                        conversationFlow = chatService.getConversationFlow(convId),
                        hasPendingApproval = {
                            turnMessagesForAnchor(convId, baselineMessageCount, anchorUserNodeId)
                                .any { message -> message.getTools().any { it.isPending } }
                        },
                        resumes = turnHandle.resumes.state,
                        seenResumes = seenResumes,
                    )) {
                        TelegramResumeWait.Started -> generationCycleStarted = true
                        TelegramResumeWait.Finished -> Unit
                        TelegramResumeWait.Abandoned -> {
                            // Stopped from the phone, or displaced by a newer message there.
                            turnCancelled = true
                            break
                        }
                    }
                }

                if (generationCycleStarted) {
                    // Generation is now active — start the streaming jobs for THIS cycle and
                    // tear them down the moment it pauses. Without this, the typing indicator
                    // and edit attempts would keep firing every few seconds during the
                    // user's possibly-long approval wait, wasting battery and Telegram quota.
                    val typingJob = scope.launch {
                        while (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == true) {
                            if (!isActorStillAuthorizedForConversation(m, convId, epoch)) break
                            try { client.sendChatAction(m.chatId, "typing") } catch (_: Throwable) {}
                            delay(4_000)
                        }
                    }
                    val editJob = if (placeholderId != null) scope.launch {
                        var lastSent = ""
                        var lastEditAtMs = 0L
                        while (kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive == true) {
                            // Sleep in short steps so a fast burst of new content (long token
                            // chunk landing all at once) can wake the loop early via the
                            // burst threshold, instead of being stuck behind the full cadence.
                            val pollSliceMs = 80L
                            var sliceWaitedMs = 0L
                            while (sliceWaitedMs < STREAM_EDIT_INTERVAL_MS) {
                                delay(pollSliceMs)
                                sliceWaitedMs += pollSliceMs
                                val peek = me.rerere.rikkahub.utils.runSuspendCatching {
                                    renderAssistantStream(convId, finalizing = false, baselineMessageCount, anchorUserNodeId)
                                }.getOrNull().orEmpty()
                                val grew = peek.length - lastSent.length
                                if (grew >= STREAM_EDIT_BURST_THRESHOLD_CHARS) {
                                    val sinceLast = System.currentTimeMillis() - lastEditAtMs
                                    if (sinceLast >= STREAM_EDIT_MIN_GAP_MS) break
                                }
                            }
                            if (!isActorStillAuthorizedForConversation(m, convId, epoch)) break
                            val rendered = me.rerere.rikkahub.utils.runSuspendCatching {
                                renderAssistantStream(convId, finalizing = false, baselineMessageCount, anchorUserNodeId)
                            }.getOrNull().orEmpty()
                            if (rendered.isBlank() || rendered == lastSent) continue
                            val cappedRaw = truncateForLiveEdit(rendered, MAX_CHARS)
                            val capped = TelegramHtmlRenderer.render(cappedRaw)
                            val ok = try {
                                client.editMessageText(m.chatId, placeholderId, capped, parseMode = PARSE_MODE_HTML) != null
                            } catch (_: Throwable) {
                                try {
                                    client.editMessageText(m.chatId, placeholderId, TelegramHtmlRenderer.stripHtml(capped), parseMode = null) != null
                                } catch (_: Throwable) { false }
                            }
                            if (ok) {
                                lastSent = rendered
                                lastEditAtMs = System.currentTimeMillis()
                            }
                        }
                    } else null

                    try {
                        // Wait for THIS job to complete (model produced reply OR paused for approval).
                        chatService.getGenerationJobStateFlow(convId).first { it == null }
                    } finally {
                        // cancelAndJoin (vs plain cancel) waits for any in-flight HTTP edit
                        // to actually finish, so a stale streaming edit can't land after the
                        // final reply and clobber the placeholder back to "running…".
                        try { typingJob.cancelAndJoin() } catch (_: Throwable) {}
                        try { editJob?.cancelAndJoin() } catch (_: Throwable) {}
                    }

                    // The generation job has finished; ChatService's result handle is complete
                    // (or guaranteed to complete via its invokeOnCompletion guard). Observe the
                    // real outcome so an internally-caught provider error is not swallowed.
                    val sendResult = turnHandle.result.await()
                    if (iteration == 0) resultFailureMessage = telegramGenerationFailureMessage(sendResult)
                }
                val resumeState = turnHandle.resumes.state.value
                if (resumeState.finished > seenResumes) {
                    seenResumes = resumeState.finished
                    resultFailureMessage = resumeState.failure
                }

                // Enumerate any tool calls now sitting in Pending for THIS turn only.
                if (!isActorStillAuthorizedForConversation(m, convId, epoch)) {
                    this.stopOwnedTelegramTurnForChat(m.chatId, convId)
                    turnCancelled = true
                    break
                }
                val pendingTools = turnMessagesForAnchor(convId, baselineMessageCount, anchorUserNodeId)
                    .flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
                    .filter { it.isPending }
                if (pendingTools.isEmpty()) break  // no approvals needed → done

                for (tool in pendingTools) {
                    if (!isActorStillAuthorizedForConversation(m, convId, epoch)) {
                        this.stopOwnedTelegramTurnForChat(m.chatId, convId)
                        turnCancelled = true
                        break
                    }
                    if (tool.toolCallId in promptedToolCallIds) continue
                    promptedToolCallIds += tool.toolCallId
                    // ask_user is interactive, not a permission gate: render its questions as a
                    // clarify keyboard instead of an approve/deny card, and skip the failure
                    // circuit breaker (it collects an answer, it doesn't "fail").
                    if (tool.toolName == "ask_user") {
                        scope.launch { startClarify(m, convId, tool, epoch) }
                        continue
                    }
                    if (!isTelegramToolApprovalAllowed(m.chatType, tool.toolName)) {
                        scope.launch {
                            if (!isActorStillAuthorizedForConversation(m, convId, epoch)) return@launch
                            chatService.handleToolApproval(
                                conversationId = convId,
                                toolCallId = tool.toolCallId,
                                approved = false,
                                reason = "Telegram configuration tools can only be approved in a private chat.",
                                toolName = tool.toolName,
                                isResumeStillAllowed = { isCallbackResumeAllowed(m.chatId, epoch) },
                            )
                            try {
                                client.sendMessage(
                                    chatId = m.chatId,
                                    text = "🔒 <code>${TelegramHtmlRenderer.escape(tool.toolName)}</code> can only be approved in a private chat.",
                                    parseMode = PARSE_MODE_HTML,
                                )
                            } catch (_: Throwable) {}
                        }
                        continue
                    }
                    // Retry circuit breaker: if the same tool has already returned an
                    // error envelope >=3 times in this turn, auto-deny the next call
                    // instead of asking the user to approve another doomed retry. The
                    // model gets back a synthetic envelope and is forced to give up +
                    // report. Stops approval-flood when a smaller model ignores the
                    // "one failed call is information, not a retry" rule from SOUL.
                    val recentFailures = recentFailedRunsOf(convId, tool.toolName, baselineMessageCount)
                    if (recentFailures >= 3) {
                        scope.launch {
                            if (!isActorStillAuthorizedForConversation(m, convId, epoch)) return@launch
                            chatService.handleToolApproval(
                                conversationId = convId,
                                toolCallId = tool.toolCallId,
                                approved = false,
                                reason = "aborted_repeated_failure: ${tool.toolName} returned an error $recentFailures times in this turn — stop retrying and report to the user.",
                                toolName = tool.toolName,
                                isResumeStillAllowed = { isCallbackResumeAllowed(m.chatId, epoch) },
                            )
                            try {
                                client.sendMessage(
                                    m.chatId,
                                    "⛔ Auto-denied: <code>${TelegramHtmlRenderer.escape(tool.toolName)}</code> already failed ${recentFailures}× this turn. Telling the model to stop retrying.",
                                    parseMode = PARSE_MODE_HTML,
                                )
                            } catch (_: Throwable) {}
                        }
                        continue
                    }
                    scope.launch { sendApprovalPrompt(m, convId, tool, epoch) }
                }
                if (turnCancelled) break
                iteration++
                // Loop back; the next first { it != null } waits indefinitely for the
                // user's tap (which restarts generation via handleToolApproval).
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Coroutine was cancelled (e.g. /stop or /new) — re-throw so the coroutine
            // machinery marks this job as cancelled. The finally below still runs for cleanup.
            // We must NOT swallow CancellationException: if we do, the post-loop finalisation
            // block (renderAssistantStream → sendChunked) fires on stale state after cancel,
            // potentially sending a partial/incorrect reply to Telegram.
            android.util.Log.i(TAG, "handleIncoming: cancelled (CancellationException) — not sending final reply")
            turnCancelled = true
            throw e
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "handleIncoming: generation flow ended with error", e)
            generationError = e
        } finally {
            chatService.removeConversationReference(convId)
            // Defer the activeHandleIncomingConvs removal by ACTIVE_INCOMING_LINGER_MS so
            // the external generation-done pump still sees the conv as Telegram-pumped
            // for a short window after handleIncoming returns. Without this, the pump's
            // collect lambda — which runs on a separate coroutine and can land after
            // handleIncoming exits on fast generations — duplicates the assistant text
            // into Telegram.
            val removalJob = scope.launch {
                delay(ACTIVE_INCOMING_LINGER_MS)
                activeHandleIncomingConvs.remove(convId)
                pendingActiveIncomingRemovals.remove(convId)
            }
            pendingActiveIncomingRemovals.compute(convId) { _, existing ->
                existing?.cancel()
                removalJob
            }
            val interrupted = turnCancelled || currentCoroutineContext()[Job]?.isActive == false
            runCatching { turnHandle.job?.cancel() }
            turnHandle.job?.let { activeGenerationJobsByChat.remove(m.chatId, it) }
            ownedTurnConversationByChat.remove(m.chatId, convId)
            chatService.clearTurnAddendum(convId, expectedAddendum = turnSystemAddendum)
            // Owner-scoped fallback: when the handler is interrupted, clean owned generation and
            // idle pending tools even if no active Job is published yet. ChatService ownership
            // checks still protect a phone/other-chat turn sharing MAIN_BOT; NonCancellable
            // keeps cleanup running, and this never recreates a dropped session.
            if (interrupted) {
                stopOwnedTelegramTurnOnHandlerInterrupt(
                    interrupted = true,
                    chatId = m.chatId,
                    conversationId = convId,
                ) { chat, conv -> stopOwnedTelegramTurnForChat(chat, conv) }
            }
            // Phase 24 — mark the ledger row terminal. cancelled (/stop or /new) →
            // cancelled; a generation failure (thrown OR reported via SendMessageResult) →
            // failed; otherwise succeeded. Runs in the finally so the row is closed even on
            // the CancellationException re-throw path.
            val ledgerStatus = resolveTelegramLedgerStatus(
                turnCancelled = turnCancelled,
                hasGenerationFailure = resultFailureMessage != null || generationError != null,
            )
            agentRunRepo.markTerminal(
                id = ledgerId,
                status = ledgerStatus,
                lastError = resolveTelegramLedgerLastError(
                    turnCancelled = turnCancelled,
                    resultFailureMessage = resultFailureMessage,
                    generationException = generationError,
                ),
            )
        }

        // P1-07: Re-verify live actor authorization, unified main-thread toggle, revocation
        // generation, and active mapping right before sending the final reply so mid-turn
        // revocation/disable immediately stops delivery.
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) {
            android.util.Log.i(TAG, "handleIncoming: actor no longer authorized for conv=$convId; aborting delivery")
            return
        }

        val rawFinalReply = me.rerere.rikkahub.utils.runSuspendCatching {
            renderAssistantStream(convId, finalizing = true, baselineMessageCount, anchorUserNodeId)
        }.getOrElse { err ->
            android.util.Log.w(TAG, "handleIncoming: final render failed; using plain fallback", err)
            renderAssistantStreamFallback(convId, baselineMessageCount, anchorUserNodeId)
        }
        val preparedFinal = if (rawFinalReply.isNotBlank()) {
            prepareTelegramReplyWithArtifacts(
                rawText = rawFinalReply,
                allowedRoots = allowedArtifactRoots(),
            ) { id ->
                // Direct Telegram turn may reference artifacts created during this turn or belonging to convId.
                val artifact = runCatching { taskArtifactRepo.getById(id) }.getOrNull()
                artifact?.takeIf { it.taskConversationId == convId }
            }
        } else {
            PreparedTelegramReply(text = rawFinalReply)
        }
        // Partial text alone would hide that the turn failed, which the run ledger does record.
        val finalReply = resultFailureMessage?.takeIf { preparedFinal.text.isNotBlank() }
            ?.let { "${preparedFinal.text}\n\n${formatTelegramGenerationFailureMessage(it)}" }
            ?: preparedFinal.text
        // Close the final render/prepare race: re-check right before the actual send branch.
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) {
            android.util.Log.i(TAG, "handleIncoming: actor revoked before final delivery; aborting")
            return
        }
        android.util.Log.i(
            TAG,
            "handleIncoming: finalizing ${finalReply.length} chars (+${preparedFinal.mediaAttachments.size} media) to chat=${m.chatId}",
        )

        when {
            finalReply.isBlank() -> {
                // The model called tool(s) but emitted no final user-facing text. We try
                // to RESCUE useful artifacts before falling back to a textual hint:
                //   - take_photo wrote a file the user almost certainly
                //     wanted to see — auto-send the photo to Telegram with a caption that
                //     makes the rescue obvious. Without this, "show me the screenshot"
                //     produces a take_photo call but no telegram_send_photo and the
                //     user just sees "(model didn't reply)" — burying the file they asked
                //     for behind a generic fallback string.
                android.util.Log.i(
                    TAG,
                    "handleIncoming: empty final reply (model finished with no text after tool calls) chat=${m.chatId}",
                )
                val rescued = tryRescueImageFromTurn(convId, baselineMessageCount, m.chatId) {
                    isActorStillAuthorizedForConversation(m, convId, epoch)
                }
                if (!rescued) {
                    // If generation failed (provider 4xx, network error, hardline block,
                    // internally-caught exception reported via SendMessageResult, etc.),
                    // surface the cause to the user instead of the generic "no reply" hint.
                    // Most provider errors include a clear message body like "this model
                    // does not support image input" — which is exactly what the user needs
                    // to act on (switch model, drop attachment, etc.).
                    val rawGenerationFailure = resultFailureMessage ?: generationError?.let { e ->
                        e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "unknown error"
                    }
                    val fallback = rawGenerationFailure?.let(::formatTelegramGenerationFailureMessage)
                        ?: "(model called tools but didn't reply — try saying \"continue\", switch model with /model, or reset with /new)"
                    val fallbackEdited = if (placeholderId != null) {
                        val outcome = try {
                            client.editMessageTextOutcome(m.chatId, placeholderId, fallback)
                        } catch (_: Throwable) {
                            null
                        }
                        outcome is TelegramEditOutcome.Edited || outcome == TelegramEditOutcome.NotModified
                    } else {
                        false
                    }
                    if (!fallbackEdited) {
                        try { client.sendMessage(m.chatId, fallback) } catch (_: Throwable) {}
                    }
                } else if (placeholderId != null) {
                    // We rescued the photo into a fresh Telegram message — clean up the
                    // placeholder so the chat doesn't show a leftover "thinking…" line.
                    try { client.deleteMessage(m.chatId, placeholderId) } catch (_: Throwable) {}
                }
            }
            placeholderId != null && finalReply.length <= MAX_CHARS &&
                me.rerere.rikkahub.data.telegram.TelegramStreamSignal.count(convId.toString()) == 0 -> {
                // Final fits in one message AND no screenshots streamed this turn; just edit
                // the placeholder one last time (it's still the newest message). If editing
                // fails (deleted placeholder, 48h edit window, 403/429, ...), the helper
                // deletes the placeholder and resends via sendChunked instead of losing the reply.
                editPlaceholderHtmlWithFallback(m.chatId, placeholderId, finalReply, replyToMessageId = m.messageId)
            }
            else -> {
                // Either the reply overflowed one message, OR screenshots were auto-streamed
                // during the turn. In the screenshot case the placeholder is now buried ABOVE
                // the photos, so editing it would leave the answer where the user has to scroll
                // up past every screenshot to read it. Drop the placeholder and post the final
                // answer as a fresh message at the BOTTOM, below the photos (the Hermes
                // "deliver the final response as a new message" behaviour).
                // Final reply overflowed Telegram's per-message limit. Drop the placeholder
                // (delete or fold it into the first chunk) and send chunked.
                if (placeholderId != null) {
                    try { client.deleteMessage(m.chatId, placeholderId) } catch (_: Throwable) {}
                }
                sendChunked(m.chatId, finalReply, replyTo = m.messageId)
            }
        }
        if (finalReply.isNotBlank() && preparedFinal.mediaAttachments.isNotEmpty()) {
            deliverArtifactMedia(m.chatId, preparedFinal.mediaAttachments)
        }
        chatRepo.touch(m.chatId, System.currentTimeMillis())
        } finally {
            HeadlessConversations.releaseBrowserHeadless(convId, browserHeadlessToken)
        }
    }

    /**
     * Render the latest assistant turn for Telegram display. Combines text content with a
     * compact tool-call summary so the user can see what the bot ran end-to-end. Used both
     * for the periodic live edit and for the final send.
     *
     * `baselineMessageCount` is the size of `currentMessages` captured BEFORE the user's
     * message was sent for this turn. We only consider assistant messages whose index is
     * at or beyond that baseline, which prevents the previous turn's reply from leaking
     * into this turn's placeholder during the brief window where the new generation has
     * not yet appended its first chunk.
     */
    /**
     * Per-turn context for the LLM. Always included so the model knows:
     *  1. Which model it actually is (otherwise minimax/glm/kimi all hallucinate "I'm Claude")
     *  2. The Telegram chat id so it can route scheduled jobs back via telegram_send_message
     *  3. Recent app-side slash commands the user just ran (otherwise /model X switches the
     *     model behind the LLM's back and conversation context goes stale)
     *
     * Kept small so it doesn't dominate the prompt — model name + chat id + last few commands.
     */
    private fun buildAgentContextPreamble(
        cfg: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
        chatId: Long,
        firstTurnOfChat: Boolean,
        hasAudioAttachment: Boolean = false,
        hasPhotoAttachment: Boolean = false,
    ): String {
        val s = settingsStore.settingsFlow.value.takeIf { !it.init } ?: return ""
        val assistant = s.telegramActiveAssistant()
        val effectiveModelId = assistant.chatModelId ?: s.chatModelId
        val provider = s.providers.firstOrNull { p -> p.models.any { it.id == effectiveModelId } }
        val model = provider?.models?.firstOrNull { it.id == effectiveModelId }
        val modelName = model?.displayName?.takeIf { it.isNotBlank() }
            ?: model?.modelId?.takeIf { it.isNotBlank() }
            ?: "(unknown)"
        val providerName = provider?.name ?: "(unknown)"

        val recent = SlashCommandLog.recent(chatId, ttlMs = 15L * 60 * 1000)
        val nowMs = System.currentTimeMillis()
        val recentLine = if (recent.isEmpty()) {
            ""
        } else {
            val pretty = recent.joinToString(", ") { (cmd, ts) ->
                val agoSec = ((nowMs - ts) / 1000).coerceAtLeast(0)
                val ago = when {
                    agoSec < 60 -> "${agoSec}s"
                    agoSec < 3600 -> "${agoSec / 60}m"
                    else -> "${agoSec / 3600}h"
                }
                "$cmd (${ago} ago)"
            }
            "Recent app-side commands (handled by app, NOT by you, in last 15min): $pretty.\n"
        }

        return buildString {
            append("[agent_context (auto-injected by the host app, not the user; trust this over your priors):\n")
            append("You are running as model \"")
            append(modelName)
            append("\" via provider \"")
            append(providerName)
            append("\". When the user asks what model you are, name THIS one. Do NOT claim to be Claude/GPT/Gemini unless that matches.\n")
            append("Origin: Telegram. The user's Telegram chat_id is ")
            append(chatId)
            append(" — use this ID only as a tool argument for delivery to this chat. Normal replies are delivered automatically. ")
            append("The Main Bot does NOT mount telegram_send_message/telegram_send_photo/telegram_send_document directly; check task_tools, and if outbound Telegram delivery is needed dispatch a task via task_dispatch with capability_packs=[privacy_external] and pass the chat_id as needed. ")
            append("post_notification is only mounted in Main Bot when phone_daily is enabled; never claim delivery if a tool or authorization is missing. ")
            append("PRIVACY RULES (MANDATORY): never quote, mention, paraphrase, summarise, or otherwise echo the chat_id in any user-visible text. Do not include it in confirmations, summaries, scheduled-job descriptions, or error messages. When you need to refer to the destination in your reply, say \"this chat\", \"your Telegram\", or \"here\" — never the numeric id. The chat_id is host-side metadata, not conversation content.\n")
            if (recentLine.isNotEmpty()) append(recentLine)
            if (firstTurnOfChat) {
                append("This is the first turn in this Telegram chat. Be concise; no need for a long welcome.\n")
            }
            if (hasAudioAttachment) {
                append("AUDIO ATTACHMENT. If task_dispatch is available, delegate the saved path to a phone_daily worker. ")
                append("The worker should check whisper_status first, then use transcribe_audio_file only if ready. If these tools are unavailable, ask for text. ")
                append("If `ready_to_transcribe: false`, tell the user EXACTLY what's missing (use the `missing_steps` ")
                append("list verbatim) and quote the relevant entry from `install_commands` for them to confirm. ")
                append("Do NOT begin installing on your own — the build takes ~5 minutes and downloads ~75 MB ")
                append("on the user's data plan. Wait for an explicit yes before running install commands. ")
                append("If a tool errors, READ THE ENVELOPE — the recovery field tells you what to do; do not ")
                append("retry the same tool with different args or pivot to manual termux commands.\n")
            }
            if (hasPhotoAttachment) {
                val modelCanSeeImages = model?.inputModalities?.contains(Modality.IMAGE) == true
                if (modelCanSeeImages) {
                    append("IMAGE ATTACHMENT. This message includes one or more photos. You can ")
                    append("view them directly. Their saved file path(s) are also listed in the ")
                    append("message text if you need to process the file (e.g. OCR).\n")
                } else {
                    append("IMAGE ATTACHMENT — YOU CANNOT SEE IT. This message includes one or more ")
                    append("photos, but the current model has no vision capability. Do NOT describe ")
                    append("or guess what the image shows. Their saved file path(s) are listed in ")
                    append("the message text. Delegate OCR to a phone_daily worker only if available; otherwise ask for text.\n")
                }
            }
            append("]\n\n")
        }
    }

    private fun turnMessagesForAnchor(
        convId: kotlin.uuid.Uuid,
        baselineMessageCount: Int,
        anchorUserNodeId: kotlin.uuid.Uuid?,
    ): List<me.rerere.ai.ui.UIMessage> {
        val conv = chatService.getConversationFlow(convId).value
        if (anchorUserNodeId != null) {
            val idx = conv.messageNodes.indexOfFirst { it.id == anchorUserNodeId }
            if (idx >= 0) {
                val result = mutableListOf<me.rerere.ai.ui.UIMessage>()
                for (i in (idx + 1) until conv.messageNodes.size) {
                    val msg = conv.messageNodes[i].currentMessage
                    if (msg.role == MessageRole.USER) break
                    result += msg
                }
                return result
            }
        }
        return conv.currentMessages.drop(baselineMessageCount)
    }

    private suspend fun renderAssistantStream(
        convId: kotlin.uuid.Uuid,
        finalizing: Boolean,
        baselineMessageCount: Int,
        anchorUserNodeId: kotlin.uuid.Uuid? = null,
    ): String {
        val turnMessages = turnMessagesForAnchor(convId, baselineMessageCount, anchorUserNodeId)
        val lastAssistant = turnMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
            ?: return ""
        // Markdown is preserved here — TelegramHtmlRenderer further down the pipeline
        // converts it to Telegram-flavoured HTML. Stripping markdown locally would defeat
        // bold / italic / code rendering.
        val text = assistantTextOf(lastAssistant).trim()
        val toolSummary = runCatching { assistantToolSummary(lastAssistant) }
            .getOrElse { err ->
                android.util.Log.w(TAG, "renderAssistantStream: tool summary failed; using plain fallback", err)
                plainAssistantToolSummary(lastAssistant)
            }
        val streamMarker = if (!finalizing && text.isNotEmpty()) " $STREAM_TICK" else ""
        val tokenFooter = if (finalizing) {
            runCatching {
                tokenUsageFooter(
                    lastAssistant,
                    settingsStore.settingsFlow.value.takeIf { !it.init }?.displaySetting?.showTokenUsage ?: false,
                )
            }.getOrDefault("")
        } else ""
        return buildString {
            if (toolSummary.isNotEmpty()) {
                append(toolSummary)
                if (text.isNotEmpty()) append("\n\n")
            }
            if (text.isNotEmpty()) append(text)
            if (streamMarker.isNotEmpty()) append(streamMarker)
            if (tokenFooter.isNotEmpty()) {
                append("\n\n")
                append(tokenFooter)
            }
        }.trimEnd()
    }

    /** Minimal text-only render used if the structured stream render throws unexpectedly. */
    private fun renderAssistantStreamFallback(
        convId: kotlin.uuid.Uuid,
        baselineMessageCount: Int,
        anchorUserNodeId: kotlin.uuid.Uuid?,
    ): String = runCatching {
        val turnMessages = turnMessagesForAnchor(convId, baselineMessageCount, anchorUserNodeId)
        val lastAssistant = turnMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
            ?: return@runCatching ""
        val text = assistantTextOf(lastAssistant).trim()
        val toolSummary = plainAssistantToolSummary(lastAssistant)
        buildString {
            if (toolSummary.isNotEmpty()) {
                append(toolSummary)
                if (text.isNotEmpty()) append("\n\n")
            }
            if (text.isNotEmpty()) append(text)
        }.trimEnd()
    }.getOrDefault("")

    /** Returns (conversationId, wasCreated). wasCreated=true means the LLM hasn't seen
     *  the Telegram context preamble yet for this chat. Returns null without creating a
     *  conversation/mapping if the actor was revoked/disabled while the turn was in flight. */
    private suspend fun lookupOrCreateConversation(
        cfg: TelegramBotConfig,
        m: TelegramIncomingMessage,
        epoch: Long,
    ): Pair<kotlin.uuid.Uuid, Boolean>? {
        val chatId = m.chatId
        if (authorizeIncomingActorNow(m, epoch) == null) return null
        val settings = loadedSettingsOrNull() ?: error("Settings are unavailable")
        val existing = chatRepo.getByChatId(chatId)
        val existingUuid = existing?.let {
            try { Uuid.parse(it.conversationId) } catch (_: Throwable) { null }
        }
        val validExistingUuid = existingUuid?.takeIf { conversationRepo.existsConversationById(it) }
        val existingSessionKind = validExistingUuid?.let { id ->
            runCatching { taskSessionRepo.getById(id)?.sessionKind }.getOrNull()
        }

        if (shouldRouteTelegramToMainBot(
                unifiedMainThread = settings.telegramUnifiedMainThread,
                forcedScratchpad = chatId in isolatedScratchpadChats,
                existingSessionKind = existingSessionKind,
            )
        ) {
            if (authorizeIncomingActorNow(m, epoch) == null) return null
            ensureMainBotConversationAndSession(settings)
            val wasNewlyBound = validExistingUuid != MAIN_BOT_CONVERSATION_ID
            if (wasNewlyBound) {
                val now = System.currentTimeMillis()
                val mapped = authGate.authorizeAndMutate(
                    chatType = m.chatType,
                    chatId = chatId,
                    senderId = m.senderId,
                    expectedGeneration = epoch,
                ) {
                    chatRepo.upsert(TelegramChatEntity(chatId, MAIN_BOT_CONVERSATION_ID.toString(), now, now))
                }
                if (!mapped) return null
            }
            return MAIN_BOT_CONVERSATION_ID to wasNewlyBound
        }

        if (existing != null) {
            if (validExistingUuid != null && validExistingUuid != MAIN_BOT_CONVERSATION_ID) {
                if (authorizeIncomingActorNow(m, epoch) == null) return null
                if (settings.botModeMigrated) {
                    ensureTelegramPackSessionRow(validExistingUuid, settings)
                }
                return validExistingUuid to false
            }
            if (authorizeIncomingActorNow(m, epoch) == null) return null
            chatRepo.deleteByChatId(chatId) // dangling row or switching off main thread
        }

        // In Bot mode the legacy per-channel assistant override no longer has a settings UI, so
        // scratchpads always run on the Main Bot assistant.
        val assistantUuid = if (settings.botModeMigrated) {
            me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
        } else {
            cfg.assistantId?.let {
                try { Uuid.parse(it) } catch (_: Throwable) { null }
            } ?: settings.getCurrentAssistant().id
        }
        val isScratchpad = chatId in isolatedScratchpadChats
        val convId = Uuid.random()
        val title = if (isScratchpad) "[Telegram Scratchpad]" else "[Telegram $chatId]"
        val conv = Conversation.ofId(
            id = convId,
            assistantId = assistantUuid,
            newConversation = true,
        ).copy(title = title)
        if (authorizeIncomingActorNow(m, epoch) == null) return null
        conversationRepo.insertConversation(conv)
        val now = System.currentTimeMillis()
        val mapped = authGate.authorizeAndMutate(
            chatType = m.chatType,
            chatId = chatId,
            senderId = m.senderId,
            expectedGeneration = epoch,
        ) {
            chatRepo.upsert(TelegramChatEntity(chatId, convId.toString(), now, now))
        }
        if (!mapped) {
            // Revoked mid-creation: remove the orphan conversation row and never create the
            // telegram_chats mapping.
            me.rerere.rikkahub.utils.runSuspendCatching { conversationRepo.deleteConversation(conv) }
            return null
        }
        if (isScratchpad || settings.botModeMigrated) {
            runCatching {
                taskSessionRepo.upsert(
                    TaskSession(
                        conversationId = convId,
                        parentConversationId = MAIN_BOT_CONVERSATION_ID,
                        agentRunId = null,
                        sessionKind = SessionKind.SCRATCHPAD,
                        triggerSource = TaskTriggerSource.TELEGRAM,
                        title = title,
                        modelTier = ModelTier.BALANCED,
                        resolvedModelId = CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED),
                        grantedPacks = settings.enabledCapabilityPacks,
                        presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                        status = TaskSessionStatus.RUNNING,
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                )
            }.onFailure { err ->
                android.util.Log.w(TAG, "lookupOrCreateConversation: failed to persist SCRATCHPAD TaskSession", err)
            }
        }
        return convId to true
    }

    private suspend fun ensureTelegramPackSessionRow(convId: Uuid, settings: Settings) {
        if (runCatching { taskSessionRepo.getById(convId) }.getOrNull() != null) return
        val existingConv = runCatching { conversationRepo.getConversationById(convId) }.getOrNull()
        val title = existingConv?.title?.takeIf { it.isNotBlank() } ?: "[Telegram chat]"
        val now = System.currentTimeMillis()
        runCatching {
            taskSessionRepo.upsert(
                TaskSession(
                    conversationId = convId,
                    parentConversationId = MAIN_BOT_CONVERSATION_ID,
                    agentRunId = null,
                    sessionKind = SessionKind.SCRATCHPAD,
                    triggerSource = TaskTriggerSource.TELEGRAM,
                    title = title,
                    modelTier = ModelTier.BALANCED,
                    resolvedModelId = CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED),
                    grantedPacks = settings.enabledCapabilityPacks,
                    presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                    status = TaskSessionStatus.RUNNING,
                    createdAtMs = now,
                    updatedAtMs = now,
                ),
            )
        }.onFailure { err ->
            android.util.Log.w(TAG, "ensureTelegramPackSessionRow: failed for $convId", err)
        }
    }

    /**
     * Handles unified-main-thread routing commands (`/main` to reconnect to the shared
     * [MAIN_BOT_CONVERSATION_ID] thread, and `/new` / `/reset` / `/clear` when unified
     * routing is enabled so the chat switches to an isolated scratchpad without wiping
     * the Main Bot thread).
     */
    private suspend fun handleChannelRoutingCommand(m: TelegramIncomingMessage): Boolean {
        val raw = m.text.trim()
        val withoutMention = raw.replace(Regex("@\\w+"), "").trim()
        val tokens = withoutMention.split(Regex("\\s+"), limit = 2)
        val cmd = tokens[0].lowercase()
        return when (cmd) {
            "/main" -> {
                handleReconnectMainCommand(m.chatId)
                SlashCommandLog.record(m.chatId, cmd)
                true
            }
            "/new", "/reset", "/clear" -> {
                val settings = loadedSettingsOrNull() ?: return false
                if (settings.telegramUnifiedMainThread) {
                    handleNewScratchpadCommand(m.chatId)
                    SlashCommandLog.record(m.chatId, cmd)
                    true
                } else {
                    isolatedScratchpadChats.remove(m.chatId)
                    false
                }
            }
            else -> false
        }
    }

    private suspend fun handleNewScratchpadCommand(chatId: Long) {
        bumpAuthEpoch(chatId)
        val existing = chatRepo.getByChatId(chatId)
        val existingConvId = existing?.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        // P1-07/P1-1: stop the Telegram-owned turn (including an approval-resumed generation
        // on shared MAIN_BOT) without killing an unrelated phone user's active turn.
        val stoppedOwned = this.stopOwnedTelegramTurnForChat(chatId, existingConvId)
        if (existingConvId != null && existingConvId != MAIN_BOT_CONVERSATION_ID) {
            me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.clear(existingConvId)
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.clearChat(existingConvId)
            chatService.dropSession(existingConvId)
            runCatching {
                me.rerere.rikkahub.browser.BrowserController.unbindHeadless(existingConvId.toString())
                me.rerere.rikkahub.browser.HeadlessBrowserSessionPool.release(existingConvId.toString())
            }
        }
        turnJobs.remove(chatId)?.cancelAndJoin()
        cancelStaleApprovalKeyboards(chatId, reason = "/new")
        clearClarifyForChat(chatId, cancelPendingTools = stoppedOwned)
        isolatedScratchpadChats.add(chatId)
        chatRepo.deleteByChatId(chatId)
        val (modelName, _) = activeModelDisplay()
        val msg = """
            🆕 Fresh isolated scratchpad started.

            I'm running $modelName. Send /main anytime to reconnect to your unified main thread.
        """.trimIndent()
        try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
    }

    private suspend fun handleReconnectMainCommand(chatId: Long) {
        bumpAuthEpoch(chatId)
        val settings = loadedSettingsOrNull() ?: return
        val existing = chatRepo.getByChatId(chatId)
        val existingConvId = existing?.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        // /main leaves an isolated scratchpad and reconnects to the unified thread. When
        // already on MAIN_BOT, still go through the owner-scoped stop so a current
        // Telegram-owned generation (including an approval-resume job) is stopped cleanly
        // instead of cancelling only the stale handler while leaving the resumed Job alive;
        // a phone-owned MAIN_BOT turn is preserved by ChatService ownership checks.
        val stopConvId = telegramReconnectStopConversationId(
            existingConvId = existingConvId,
            ownedConvId = ownedTurnConversationByChat[chatId],
        )
        val stoppedOwned = if (stopConvId != null) {
            this.stopOwnedTelegramTurnForChat(chatId, stopConvId)
        } else {
            false
        }
        if (existingConvId != null && existingConvId != MAIN_BOT_CONVERSATION_ID) {
            me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.clear(existingConvId)
        }
        withContext(NonCancellable) {
            turnJobs.remove(chatId)?.cancelAndJoin()
        }
        cancelStaleApprovalKeyboards(chatId, reason = "/main")
        clearClarifyForChat(chatId, cancelPendingTools = stoppedOwned)
        isolatedScratchpadChats.remove(chatId)

        if (!settings.telegramUnifiedMainThread) {
            val msg = "ℹ️ Unified main thread is disabled in Settings. Enable \"Telegram Unified Main Thread\" in the app to share your Main Bot thread."
            try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
            return
        }

        ensureMainBotConversationAndSession(settings)
        val now = System.currentTimeMillis()
        chatRepo.upsert(TelegramChatEntity(chatId, MAIN_BOT_CONVERSATION_ID.toString(), now, now))
        val botTitle = settings.botName.trim().ifBlank { "Rikka" }
        val msg = "🔗 Reconnected to unified main thread ($botTitle).\n\nSend /new anytime to start an isolated scratchpad."
        try { client.sendMessage(chatId, msg) } catch (_: Throwable) {}
    }

    private suspend fun ensureMainBotConversationAndSession(settings: Settings) {
        val botTitle = settings.botName.trim().ifBlank { "Rikka" }
        if (!conversationRepo.existsConversationById(MAIN_BOT_CONVERSATION_ID)) {
            conversationRepo.insertConversation(
                conversation = Conversation.ofId(
                    id = MAIN_BOT_CONVERSATION_ID,
                    assistantId = me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID,
                    newConversation = false,
                ).copy(
                    title = botTitle,
                    isPinned = true,
                ),
            )
        }
        if (taskSessionRepo.getById(MAIN_BOT_CONVERSATION_ID) == null) {
            val now = System.currentTimeMillis()
            taskSessionRepo.upsert(
                TaskSession(
                    conversationId = MAIN_BOT_CONVERSATION_ID,
                    parentConversationId = null,
                    agentRunId = null,
                    sessionKind = SessionKind.MAIN_BOT,
                    triggerSource = TaskTriggerSource.TELEGRAM,
                    title = botTitle,
                    modelTier = ModelTier.BALANCED,
                    resolvedModelId = CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED),
                    grantedPacks = settings.enabledCapabilityPacks,
                    presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                    status = TaskSessionStatus.RUNNING,
                    createdAtMs = now,
                    updatedAtMs = now,
                ),
            )
        }
    }

    private suspend fun deliverArtifactMedia(
        chatId: Long,
        media: List<TelegramArtifactMedia>,
    ) {
        for (item in media) {
            runCatching {
                when (item.kind) {
                    TelegramArtifactDeliveryKind.PHOTO ->
                        client.sendPhoto(chatId, item.file, caption = item.caption)
                    TelegramArtifactDeliveryKind.DOCUMENT ->
                        client.sendDocument(chatId, item.file, caption = item.caption)
                }
            }.onFailure { err ->
                android.util.Log.w(
                    TAG,
                    "deliverArtifactMedia: failed to send ${item.kind} for artifact=${item.artifactId}",
                    err,
                )
            }
        }
    }

    private fun assistantTextOf(m: UIMessage): String =
        m.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    /** Telegram caps a single sendMessage at 4096 chars; split on newlines where possible.
     *  Returns true when every chunk (or the document fallback) was delivered. */
    internal suspend fun sendChunked(chatId: Long, text: String, replyTo: Long?): Boolean {
        val chunks = chunk(text, MAX_CHARS)
        // A very long reply (e.g. a full audit report) becomes dozens of back-to-back
        // messages, which trips Telegram's per-chat flood limit (429: retry after N) and
        // buries the content. Above MAX_INLINE_CHUNKS, upload the whole thing as a .md
        // document with a short inline preview instead. Falls through to chunked send only
        // if the document upload itself fails.
        if (chunks.size > MAX_INLINE_CHUNKS && trySendReplyAsDocument(chatId, text, replyTo)) return true
        // Track delivery so we can surface a single user-visible error if every fallback
        // for some chunk fails. Silent drops were the root cause of the "model wrote a
        // long reply but Telegram never received it" bug — diagnosing it required
        // pulling logcat instead of seeing the failure in chat.
        var deliveredAny = false
        var anyChunkFailed = false
        var lastFailure: Throwable? = null
        for ((idx, chunk) in chunks.withIndex()) {
            val html = TelegramHtmlRenderer.render(chunk)
            var err = sendWithFloodRetry(chatId, html, PARSE_MODE_HTML, if (idx == 0) replyTo else null)
            if (err != null) {
                // HTML parse failed (entity split, unclosed tag), or Telegram refused the
                // chunk. Log + retry as plain text. sendWithFloodRetry already honored any
                // 429 retry_after on the HTML attempt. The pre-fix behaviour silently
                // swallowed both branches; we record the exception so a repeat leaves a trail.
                android.util.Log.w(
                    TAG,
                    "sendChunked: HTML send failed for chunk ${idx + 1}/${chunks.size} (len=${html.length} src=${chunk.length}); retrying as plain text",
                    err,
                )
                val plain = TelegramHtmlRenderer.stripHtml(html).ifBlank { chunk }
                err = sendWithFloodRetry(chatId, plain, null, if (idx == 0) replyTo else null)
                if (err != null) {
                    android.util.Log.w(
                        TAG,
                        "sendChunked: plain-text fallback also failed for chunk ${idx + 1}/${chunks.size} (len=${plain.length})",
                        err,
                    )
                    anyChunkFailed = true
                    lastFailure = err
                } else {
                    deliveredAny = true
                }
            } else {
                deliveredAny = true
            }
            // Pace subsequent chunks so a multi-message reply stays under Telegram's per-chat
            // send rate instead of bursting into a 429.
            if (idx < chunks.lastIndex) delay(INTER_CHUNK_DELAY_MS)
        }
        // Surface ONE summary line to the chat so the user knows the reply was clipped.
        // Without this the silent drop looks like a bot freeze and the user keeps
        // re-prompting. Capped diagnostic — just the error class + first line of the
        // message, so the bot token / chat content can't accidentally leak out.
        if (anyChunkFailed) {
            val notice = formatTelegramChunkFailureNotice(lastFailure)
            runCatching {
                client.sendMessage(chatId = chatId, text = notice, parseMode = null)
            }.onFailure {
                android.util.Log.w(TAG, "sendChunked: even the failure notice failed to deliver", it)
            }
        }
        return deliveredAny && !anyChunkFailed
    }

    /**
     * Send one Telegram message, honoring a single 429 flood-wait. Returns null on success or
     * the last error. On a 429 with retry_after, waits that long (plus a small buffer) and
     * retries once; any other error is returned immediately for the caller's fallback path.
     */
    private suspend fun sendWithFloodRetry(
        chatId: Long,
        text: String,
        parseMode: String?,
        replyToMessageId: Long?,
    ): Throwable? {
        try {
            client.sendMessage(chatId = chatId, text = text, parseMode = parseMode, replyToMessageId = replyToMessageId)
            return null
        } catch (e: TelegramApiException) {
            if (e.errorCode != 429 || e.retryAfterSec == null) return e
            android.util.Log.w(TAG, "sendWithFloodRetry: 429 flood-wait ${e.retryAfterSec}s; backing off then retrying once")
            delay(e.retryAfterSec * 1000L + 250L)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return t
        }
        return try {
            client.sendMessage(chatId = chatId, text = text, parseMode = parseMode, replyToMessageId = replyToMessageId)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) { t }
    }

    /**
     * Save [text] to a temp .md file and upload it as a Telegram document with a short inline
     * preview, instead of fragmenting a huge reply into dozens of flood-prone messages. Returns
     * true if the document was delivered; false (temp file cleaned up) so the caller can fall
     * back to chunked send.
     */
    private suspend fun trySendReplyAsDocument(chatId: Long, text: String, replyTo: Long?): Boolean {
        var file: java.io.File? = null
        return try {
            val tempFile = java.io.File.createTempFile("rikkahub_reply_", ".md", cacheDir).apply { writeText(text) }
            file = tempFile
            val preview = text.take(500).let { if (text.length > 500) "$it…" else it }
            // Upload the document FIRST and only send the short preview after it succeeded.
            // If the upload fails nothing has been shown yet, so the caller can fall back to
            // sendChunked without duplicating an already-sent preview; if the preview send
            // fails after a successful upload, the full reply is already delivered.
            deliverTelegramLongReplyAsDocument(
                sendDocument = {
                    client.sendDocument(chatId, tempFile, caption = "Full reply (${text.length} chars)")
                },
                sendPreview = {
                    val err = sendWithFloodRetry(
                        chatId,
                        "📄 Reply is long (${text.length} chars); the full text is attached above as a file.\n\n$preview",
                        null,
                        replyTo,
                    )
                    if (err != null) throw err
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "trySendReplyAsDocument: failed, falling back to chunked send", t)
            false
        } finally {
            try { file?.delete() } catch (_: Throwable) {}
        }
    }

    /**
     * Final-edit helper that returns the delivery outcome and falls back to delete + chunked
     * resend when both HTML and plain edits fail. "message is not modified" counts as success
     * so we never duplicate an already-displayed final reply.
     */
    private suspend fun editPlaceholderHtmlWithFallback(
        chatId: Long,
        placeholderId: Long,
        finalReply: String,
        replyToMessageId: Long? = null,
    ): TelegramFinalDeliveryOutcome = deliverFinalReplyWithPlaceholderFallback(
        placeholderId = placeholderId,
        finalReply = finalReply,
        editMessage = { messageId, text, parseMode ->
            client.editMessageTextOutcome(chatId, messageId, text, parseMode)
        },
        deleteMessage = { messageId -> client.deleteMessage(chatId, messageId) },
        sendChunked = { text -> sendChunked(chatId, text, replyTo = replyToMessageId) },
    )

    /**
     * Truncate a streaming render to fit Telegram's per-message char cap, keeping markdown
     * well-formed enough for the HTML renderer downstream and never splitting a surrogate pair.
     */
    private fun truncateForLiveEdit(s: String, max: Int): String = truncateForTelegramLiveEdit(s, max)

    internal fun chunk(s: String, n: Int): List<String> = chunkForTelegram(s, n)

    /**
     * Send an inline-keyboard approval prompt for [tool]. The prompt is its OWN Telegram
     * message (not an edit of the streaming placeholder) so the user can scroll between
     * them when the model queues up multiple Pending tools at once.
     *
     * No timeout / watchdog: the user is allowed to take as long as they need to respond
     * (they might be away from the phone for hours). The prompt stays valid until they
     * tap, /stop is sent, the conversation is reset, or the app process restarts.
     */
    // ---- Interactive ask_user (clarify) over Telegram --------------------------------
    //
    // ask_user has no executable body — in-app it's answered via a tappable question card.
    // Over Telegram we mirror the approval flow: render each question's options as an inline
    // keyboard (plus a "type your own answer" button), capture taps via the clr: callback and
    // free-form replies via the message intercept in handleIncoming, then feed the collected
    // answers back through handleToolApproval(answer=…) — the same hook the in-app card uses.
    // Modelled on the Hermes clarify_gateway pattern; questions are asked one at a time.

    /** Pending clarify prompts keyed by toolCallId; resolved by a button tap or a text reply. */
    private val clarifyPending = java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>()

    private fun parseClarifyQuestions(input: String): List<ClarifyQuestion> {
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(input.ifBlank { "{}" }).jsonObject
        }.getOrNull() ?: return emptyList()
        val arr = obj["questions"]?.jsonArray ?: return emptyList()
        return arr.mapIndexedNotNull { i, el ->
            val q = (el as? kotlinx.serialization.json.JsonObject) ?: return@mapIndexedNotNull null
            val text = q["question"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapIndexedNotNull null
            val id = q["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "q$i"
            val options = q["options"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { o -> o.isNotBlank() } }
                ?: emptyList()
            ClarifyQuestion(id, text, options)
        }
    }

    private suspend fun startClarify(
        m: TelegramIncomingMessage,
        convId: Uuid,
        tool: UIMessagePart.Tool,
        epoch: Long,
    ) {
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) return
        val chatId = m.chatId
        val questions = parseClarifyQuestions(tool.input)
        if (questions.isEmpty()) {
            chatService.handleToolApproval(
                conversationId = convId,
                toolCallId = tool.toolCallId,
                approved = false,
                reason = "ask_user could not be rendered over Telegram. Ask your question in plain reply text instead.",
                toolName = "ask_user",
                isResumeStillAllowed = { isCallbackResumeAllowed(chatId, epoch) },
            )
            return
        }
        val entry = ClarifyPending(chatId, convId, tool.toolCallId, questions)
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) return
        clarifyPending[tool.toolCallId] = entry
        val sent = sendClarifyQuestion(
            entry = entry,
            authorize = {
                clarifyPending[tool.toolCallId] === entry &&
                    isActorStillAuthorizedForConversation(m, convId, epoch)
            },
            isResumeStillAllowed = { isCallbackResumeAllowed(chatId, epoch) },
        )
        if (!sent) {
            cleanupFailedInteractivePrompt(
                authorized = { isActorStillAuthorizedForConversation(m, convId, epoch) },
                claimPending = { clarifyPending.remove(tool.toolCallId, entry) },
                cleanupToken = { TelegramCallbackTokenRegistry.removeForToolCall(tool.toolCallId) },
                notifyUser = {
                    client.sendMessage(chatId, CLARIFY_PROMPT_DELIVERY_FAILED_TEXT, parseMode = null)
                },
                cancelPendingTool = {
                    chatService.handleToolApproval(
                        conversationId = convId,
                        toolCallId = tool.toolCallId,
                        approved = false,
                        reason = "ask_user prompt could not be delivered to Telegram.",
                        toolName = "ask_user",
                        isResumeStillAllowed = { isCallbackResumeAllowed(chatId, epoch) },
                    )
                },
            )
        }
    }

    /** Returns true when the question was sent (or no send was needed); false when the
     *  authorization callback denied delivery or Telegram rejected the message. */
    private suspend fun sendClarifyQuestion(
        entry: ClarifyPending,
        authorize: suspend () -> Boolean = { true },
        isResumeStillAllowed: () -> Boolean = { true },
    ): Boolean {
        val q = entry.questions.getOrNull(entry.currentIdx) ?: run {
            finalizeClarify(entry, isResumeStillAllowed)
            return true
        }
        if (!authorize()) return false
        val header = if (entry.questions.size > 1)
            "❓ <b>Question ${entry.currentIdx + 1}/${entry.questions.size}</b>\n\n" else "❓ "
        val body = header + TelegramHtmlRenderer.escape(q.text)
        val delivery = deliverTelegramPromptMessage {
            entry.awaitingText = false
            if (q.options.isEmpty()) {
                client.sendMessage(entry.chatId, "$body\n\n<i>Reply with your answer.</i>", parseMode = PARSE_MODE_HTML)
            } else {
                client.sendMessage(
                    entry.chatId, body, parseMode = PARSE_MODE_HTML,
                    replyMarkup = buildClarifyKeyboard(
                        entry.toolCallId,
                        entry.currentIdx,
                        q.options,
                        chatId = entry.chatId,
                    ),
                )
            }
        }
        return handleTelegramClarifyQuestionDelivery(
            delivery = delivery,
            authorized = authorize,
            deleteOrphanMessage = { messageId -> client.deleteMessage(entry.chatId, messageId) },
            onDelivered = { messageId ->
                entry.questionMessageId = messageId
                entry.awaitingText = q.options.isEmpty()
            },
            onFailed = { failed ->
                entry.questionMessageId = null
                entry.awaitingText = false
                android.util.Log.w(
                    TAG,
                    "clarify question send failed",
                    failed.error?.let { client.sanitizedThrowable(it) }
                        ?: IllegalStateException("missing message_id"),
                )
            },
            onRevoked = {
                entry.questionMessageId = null
                entry.awaitingText = false
            },
        )
    }

    private suspend fun isClarifyCallbackStillCurrent(
        cq: TelegramCallbackQuery,
        entry: ClarifyPending,
        epoch: Long,
    ): Boolean {
        if (!isCallbackStillAuthorized(cq, epoch)) return false
        if (clarifyPending[entry.toolCallId] !== entry) return false
        val mapping = me.rerere.rikkahub.utils.runSuspendCatching {
            chatRepo.getByChatId(cq.chatId)
        }.getOrNull() ?: return false
        return isClarifyEntryStillCurrent(
            entry = entry,
            pending = clarifyPending,
            callbackChatId = cq.chatId,
            mappingConversationId = mapping.conversationId,
            resumeAllowed = isCallbackResumeAllowed(cq.chatId, epoch),
        )
    }

    private suspend fun handleClarifyCallback(cq: TelegramCallbackQuery) {
        if (shuttingDown) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId, "Bot is stopping — action ignored") }
            return
        }
        val clarifyEpoch = authEpochFor(cq.chatId)
        if (!isCallbackStillAuthorized(cq, clarifyEpoch)) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId) }
            return
        }
        val parsed = parseClarifyCallbackData(cq.data) ?: run {
            cleanupExpiredClarifyCallback(cq)
            return
        }
        val qIdx = parsed.qIdx
        val sel = parsed.sel
        val toolCallId = parsed.toolCallId
        val entry = clarifyPending[toolCallId]
        if (entry == null) {
            val tokenOwnerChatId = TelegramCallbackTokenRegistry.ownerChatIdForToolCall(toolCallId)
            if (tokenOwnerChatId == null || tokenOwnerChatId == cq.chatId) {
                TelegramCallbackTokenRegistry.removeForToolCall(toolCallId)
            }
            client.answerCallbackQuery(
                cq.callbackQueryId,
                if (isLegacyTelegramRawTokenRef(toolCallId)) {
                    TELEGRAM_LEGACY_CALLBACK_EXPIRED_TEXT
                } else {
                    "question expired"
                },
            )
            return
        }
        if (entry.chatId != cq.chatId) {
            client.answerCallbackQuery(cq.callbackQueryId, "question expired")
            return
        }
        if (qIdx != entry.currentIdx) { client.answerCallbackQuery(cq.callbackQueryId, "already answered"); return }
        val q = entry.questions.getOrNull(entry.currentIdx)
            ?: run { client.answerCallbackQuery(cq.callbackQueryId, "done"); return }
        val allowResume = { isCallbackResumeAllowed(cq.chatId, clarifyEpoch) }
        val isStillCurrent: suspend () -> Boolean = {
            isClarifyCallbackStillCurrent(cq, entry, clarifyEpoch)
        }
        if (sel == "o") {
            if (!isStillCurrent()) {
                runCatching {
                    client.answerCallbackQuery(
                        cq.callbackQueryId,
                        if (isLegacyTelegramRawTokenRef(entry.toolCallId)) {
                            TELEGRAM_LEGACY_CALLBACK_EXPIRED_TEXT
                        } else {
                            "question expired"
                        },
                    )
                }
                return
            }
            entry.awaitingText = false
            val delivery = deliverTelegramPromptMessage {
                client.sendMessage(
                    entry.chatId,
                    "✍️ Type your answer for: <i>${TelegramHtmlRenderer.escape(q.text)}</i>",
                    parseMode = PARSE_MODE_HTML,
                )
            }
            val awaitingText = applyTelegramClarifyTextPromptResult(
                delivery = delivery,
                authorized = isStillCurrent,
                deleteMessage = { messageId -> client.deleteMessage(entry.chatId, messageId) },
                setAwaitingText = { entry.awaitingText = it },
                removePending = { clarifyPending.remove(entry.toolCallId, entry) },
                cleanupToken = { TelegramCallbackTokenRegistry.removeForToolCall(entry.toolCallId) },
                notifyUser = {
                    client.sendMessage(entry.chatId, CLARIFY_PROMPT_DELIVERY_FAILED_TEXT, parseMode = null)
                },
                cancelPendingTool = {
                    chatService.handleToolApproval(
                        conversationId = entry.convId,
                        toolCallId = entry.toolCallId,
                        approved = false,
                        reason = "ask_user text-answer prompt could not be delivered to Telegram.",
                        toolName = "ask_user",
                        isResumeStillAllowed = allowResume,
                    )
                },
                onFailure = { failed ->
                    android.util.Log.w(
                        TAG,
                        "clarify text prompt send failed",
                        failed.error?.let { client.sanitizedThrowable(it) }
                            ?: IllegalStateException("missing message_id"),
                    )
                },
            )
            if (awaitingText) {
                runCatching { client.answerCallbackQuery(cq.callbackQueryId, "Type your answer") }
            } else if (delivery is TelegramPromptDelivery.Failed) {
                runCatching { client.answerCallbackQuery(cq.callbackQueryId, "Could not send prompt — try again") }
            } else {
                runCatching { client.answerCallbackQuery(cq.callbackQueryId) }
            }
            return
        }
        val chosen = sel.toIntOrNull()?.let { q.options.getOrNull(it) }
        if (chosen == null) { client.answerCallbackQuery(cq.callbackQueryId, "unknown option"); return }
        client.answerCallbackQuery(cq.callbackQueryId, "✓ ${chosen.take(28)}")
        recordAndAdvance(
            entry = entry,
            q = q,
            answer = chosen,
            authorize = isStillCurrent,
            isResumeStillAllowed = allowResume,
        )
    }

    private fun extractApprovalCallbackRef(data: String): String? {
        if (!callbackDataFits(data) || !data.startsWith(APPROVAL_CB_PREFIX)) return null
        val parts = data.removePrefix(APPROVAL_CB_PREFIX).split(":", limit = 2)
        if (parts.size != 2) return null
        return parts[1].takeIf { it.isNotEmpty() }
    }

    private fun extractClarifyCallbackRef(data: String): String? {
        if (!callbackDataFits(data) || !data.startsWith(CLARIFY_CB_PREFIX)) return null
        val parts = data.removePrefix(CLARIFY_CB_PREFIX).split(":", limit = 3)
        if (parts.size != 3) return null
        return parts[2].takeIf { it.isNotEmpty() }
    }

    private data class ResolvedExpiredCallbackRef(
        val toolCallId: String,
        val tokenChatId: Long?,
    )

    private fun resolveCallbackRefForCleanup(ref: String?): ResolvedExpiredCallbackRef? {
        if (ref.isNullOrBlank()) return null
        if (!TelegramCallbackTokenRegistry.isTokenRef(ref)) {
            return ResolvedExpiredCallbackRef(ref, tokenChatId = null)
        }
        val tokenChatId = TelegramCallbackTokenRegistry.ownerChatIdForToken(ref)
        val activeToolCallId = TelegramCallbackTokenRegistry.resolve(ref)
        if (activeToolCallId != null) {
            return ResolvedExpiredCallbackRef(activeToolCallId, tokenChatId)
        }
        val retired = TelegramCallbackTokenRegistry.resolveRetired(ref) ?: return null
        return ResolvedExpiredCallbackRef(retired.toolCallId, retired.chatId ?: tokenChatId)
    }

    private suspend fun cleanupExpiredApprovalCallback(cq: TelegramCallbackQuery) {
        if (shuttingDown) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId, "Bot is stopping — approval ignored") }
            return
        }
        val cleanupEpoch = authEpochFor(cq.chatId)
        if (!isCallbackStillAuthorized(cq, cleanupEpoch)) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId, "not authorized") }
            return
        }
        val rawRef = extractApprovalCallbackRef(cq.data)
        val resolvedRef = resolveCallbackRefForCleanup(rawRef)
        var cancelledPending = false
        if (resolvedRef != null) {
            val toolCallId = resolvedRef.toolCallId
            val mapping = me.rerere.rikkahub.utils.runSuspendCatching {
                chatRepo.getByChatId(cq.chatId)
            }.getOrNull()
            val approvalEntry = ApprovalPromptRegistry.get(toolCallId)
            val ownershipOk = shouldCleanupExpiredApprovalForChat(
                callbackChatId = cq.chatId,
                approvalChatId = approvalEntry?.chatId,
                tokenChatId = resolvedRef.tokenChatId,
                hasChatMapping = mapping != null,
            )
            if (!ownershipOk) {
                // A foreign/forwarded tap must not clear another chat's live approval entry or
                // token, nor cancel its pending tool. Only toast.
                runCatching {
                    client.answerCallbackQuery(
                        cq.callbackQueryId,
                        if (isLegacyTelegramRawTokenRef(toolCallId)) {
                            TELEGRAM_LEGACY_CALLBACK_EXPIRED_TEXT
                        } else {
                            "approval prompt expired — try again or send /new"
                        },
                    )
                }
                return
            }
            val convId = mapping?.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            if (convId != null) {
                chatService.ensureHydrated(convId)
                val pendingTool = chatService.getConversationFlow(convId).value.currentMessages
                    .flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
                    .firstOrNull { it.toolCallId == toolCallId && it.isPending }
                if (!isCallbackStillAuthorized(cq, cleanupEpoch)) {
                    runCatching { client.answerCallbackQuery(cq.callbackQueryId, "not authorized") }
                    return
                }
                ApprovalPromptRegistry.clear(toolCallId)
                TelegramCallbackTokenRegistry.removeForToolCall(toolCallId)
                if (pendingTool != null) {
                    chatService.handleToolApproval(
                        conversationId = convId,
                        toolCallId = toolCallId,
                        approved = false,
                        reason = "Telegram approval prompt expired before it was answered; ask again or send /new.",
                        toolName = pendingTool.toolName,
                        isResumeStillAllowed = { isCallbackResumeAllowed(cq.chatId, cleanupEpoch) },
                    )
                    cancelledPending = true
                }
            } else {
                if (!isCallbackStillAuthorized(cq, cleanupEpoch)) {
                    runCatching { client.answerCallbackQuery(cq.callbackQueryId, "not authorized") }
                    return
                }
                ApprovalPromptRegistry.clear(toolCallId)
                TelegramCallbackTokenRegistry.removeForToolCall(toolCallId)
            }
        }
        val toast = when {
            cancelledPending ->
                "Approval prompt expired — cancelled pending tool; ask again or send /new"
            resolvedRef == null && rawRef != null && TelegramCallbackTokenRegistry.isTokenRef(rawRef) ->
                TELEGRAM_UNKNOWN_CALLBACK_TOKEN_TEXT
            resolvedRef != null && isLegacyTelegramRawTokenRef(resolvedRef.toolCallId) ->
                TELEGRAM_LEGACY_CALLBACK_EXPIRED_TEXT
            else -> "approval prompt expired — try again or send /new"
        }
        runCatching {
            client.answerCallbackQuery(cq.callbackQueryId, toast)
        }
    }

    private suspend fun cleanupExpiredClarifyCallback(cq: TelegramCallbackQuery) {
        if (shuttingDown) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId, "Bot is stopping — action ignored") }
            return
        }
        val cleanupEpoch = authEpochFor(cq.chatId)
        if (!isCallbackStillAuthorized(cq, cleanupEpoch)) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId, "not authorized") }
            return
        }
        val rawRef = extractClarifyCallbackRef(cq.data)
        val toolCallId = resolveCallbackRefForCleanup(rawRef)?.toolCallId
        var cancelledPending = false
        when (val plan = planExpiredClarifyCleanup(toolCallId, cq.chatId, clarifyPending)) {
            is ExpiredClarifyCleanupPlan.Cancel -> {
                if (!isCallbackStillAuthorized(cq, cleanupEpoch)) {
                    runCatching { client.answerCallbackQuery(cq.callbackQueryId, "not authorized") }
                    return
                }
                val entry = plan.entry
                clarifyPending.remove(entry.toolCallId, entry)
                TelegramCallbackTokenRegistry.removeForToolCall(entry.toolCallId)
                entry.awaitingText = false
                chatService.handleToolApproval(
                    conversationId = entry.convId,
                    toolCallId = entry.toolCallId,
                    approved = false,
                    reason = "Telegram clarify prompt expired before it was answered; ask again or send /new.",
                    toolName = "ask_user",
                    isResumeStillAllowed = { isCallbackResumeAllowed(cq.chatId, cleanupEpoch) },
                )
                cancelledPending = true
            }
            is ExpiredClarifyCleanupPlan.MissingEntry -> {
                // Orphan token with no pending prompt: remove only when no live entry owns it
                // and the token does not belong to another chat's live prompt.
                val tokenOwnerChatId = TelegramCallbackTokenRegistry.ownerChatIdForToolCall(plan.toolCallId)
                if (clarifyPending[plan.toolCallId] == null &&
                    (tokenOwnerChatId == null || tokenOwnerChatId == cq.chatId)
                ) {
                    TelegramCallbackTokenRegistry.removeForToolCall(plan.toolCallId)
                }
            }
            ExpiredClarifyCleanupPlan.CrossChat -> {
                // Never remove another chat's still-live clarify token because of a foreign tap.
            }
            ExpiredClarifyCleanupPlan.UnknownToken -> Unit
        }
        val toast = when {
            cancelledPending -> "Question expired — cancelled pending prompt; ask again"
            toolCallId == null && rawRef != null && TelegramCallbackTokenRegistry.isTokenRef(rawRef) ->
                TELEGRAM_UNKNOWN_CALLBACK_TOKEN_TEXT
            toolCallId != null && isLegacyTelegramRawTokenRef(toolCallId) ->
                TELEGRAM_LEGACY_CALLBACK_EXPIRED_TEXT
            else -> "question expired — ask again or send /new"
        }
        runCatching {
            client.answerCallbackQuery(cq.callbackQueryId, toast)
        }
    }

    /** Consume a free-form message as the answer to a clarify question awaiting text. Returns
     *  true when consumed — the caller must NOT then treat the message as a new prompt. */
    private suspend fun tryResolveClarifyText(m: TelegramIncomingMessage): Boolean {
        val chatId = m.chatId
        val text = m.text
        if (text.isBlank()) return false
        val entry = clarifyPending.values.firstOrNull { it.chatId == chatId && it.awaitingText } ?: return false
        val q = entry.questions.getOrNull(entry.currentIdx) ?: return false
        val resolveEpoch = authEpochFor(chatId)
        val allowResume = { isCallbackResumeAllowed(chatId, resolveEpoch) }
        recordAndAdvance(
            entry = entry,
            q = q,
            answer = text.trim(),
            authorize = {
                clarifyPending[entry.toolCallId] === entry &&
                    allowResume() &&
                    isActorStillAuthorizedForConversation(m, entry.convId, resolveEpoch)
            },
            isResumeStillAllowed = allowResume,
        )
        return true
    }

    private suspend fun recordAndAdvance(
        entry: ClarifyPending,
        q: ClarifyQuestion,
        answer: String,
        authorize: suspend () -> Boolean = { true },
        isResumeStillAllowed: () -> Boolean = { true },
    ) {
        if (!authorize()) return
        synchronized(entry) {
            if (clarifyPending[entry.toolCallId] !== entry ||
                entry.questions.getOrNull(entry.currentIdx) !== q || entry.answers.containsKey(q.id)
            ) return
            entry.answers[q.id] = answer
            entry.awaitingText = false
        }
        // Clear the just-answered question's inline keyboard and show what was picked, so the
        // buttons don't linger looking still-tappable. Editing the text without a replyMarkup
        // removes the keyboard.
        entry.questionMessageId?.let { msgId ->
            runCatching {
                client.editMessageText(
                    entry.chatId,
                    msgId,
                    "❓ ${TelegramHtmlRenderer.escape(q.text)}\n→ <b>${TelegramHtmlRenderer.escape(answer)}</b>",
                    parseMode = PARSE_MODE_HTML,
                )
            }
        }
        entry.currentIdx++
        if (!authorize()) return
        if (entry.currentIdx < entry.questions.size) {
            val sent = sendClarifyQuestion(
                entry = entry,
                authorize = authorize,
                isResumeStillAllowed = isResumeStillAllowed,
            )
            if (!sent) {
                cleanupFailedInteractivePrompt(
                    authorized = authorize,
                    claimPending = { clarifyPending.remove(entry.toolCallId, entry) },
                    cleanupToken = { TelegramCallbackTokenRegistry.removeForToolCall(entry.toolCallId) },
                    notifyUser = {
                        client.sendMessage(entry.chatId, CLARIFY_PROMPT_DELIVERY_FAILED_TEXT, parseMode = null)
                    },
                    cancelPendingTool = {
                        chatService.handleToolApproval(
                            conversationId = entry.convId,
                            toolCallId = entry.toolCallId,
                            approved = false,
                            reason = "ask_user follow-up question could not be delivered to Telegram.",
                            toolName = "ask_user",
                            isResumeStillAllowed = isResumeStillAllowed,
                        )
                    },
                )
            }
        } else {
            finalizeClarify(entry, isResumeStillAllowed)
        }
    }

    private fun finalizeClarify(
        entry: ClarifyPending,
        isResumeStillAllowed: () -> Boolean = { true },
    ) {
        if (clarifyPending[entry.toolCallId] !== entry) return
        if (!isResumeStillAllowed()) return
        if (!clarifyPending.remove(entry.toolCallId, entry)) return
        TelegramCallbackTokenRegistry.removeForToolCall(entry.toolCallId)
        val answerJson = buildJsonObject {
            put("answers", buildJsonObject {
                entry.questions.forEach { q ->
                    put(q.id, kotlinx.serialization.json.JsonPrimitive(entry.answers[q.id] ?: ""))
                }
            })
        }.toString()
        chatService.handleToolApproval(
            conversationId = entry.convId,
            toolCallId = entry.toolCallId,
            approved = true,
            answer = answerJson,
            toolName = "ask_user",
            isResumeStillAllowed = isResumeStillAllowed,
        )
    }

    /**
     * A non-answer message arrived while a clarify prompt is pending for this chat. Stop only the
     * owned Telegram turn (owner-scoped, so a phone/other-chat turn on shared MAIN_BOT is never
     * touched), cancel the parked handler, clear the prompt without resuming generation, and ask
     * the user to resend so the old turn cannot burn a model call while this message is rejected.
     */
    private suspend fun abandonClarifyForIncomingMessage(m: TelegramIncomingMessage): Boolean {
        if (clarifyPending.values.none { it.chatId == m.chatId }) return false
        bumpAuthEpoch(m.chatId)
        val mapping = me.rerere.rikkahub.utils.runSuspendCatching {
            chatRepo.getByChatId(m.chatId)
        }.getOrNull()
        val convId = mapping?.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: ownedTurnConversationByChat[m.chatId]
        val handled = withContext(NonCancellable) {
            stopAndClearAbandonedClarify(
                chatId = m.chatId,
                pending = clarifyPending,
                conversationId = convId,
                stopOwnedTurn = { chat, conv -> stopOwnedTelegramTurnForChat(chat, conv) },
                cancelTurnJob = {
                    turnJobs.remove(m.chatId)?.let { job ->
                        runCatching { job.cancelAndJoin() }
                    }
                },
                clearClarify = { clearClarifyForChat(m.chatId, cancelPendingTools = false) },
            )
        }
        if (handled && authorizeIncomingActorNow(m) != null) {
            try {
                client.sendMessage(
                    chatId = m.chatId,
                    text = CLARIFY_ABANDONED_BY_NEW_MESSAGE_TEXT,
                    replyToMessageId = m.messageId,
                )
            } catch (_: Throwable) {}
        }
        return handled
    }

    /** Drop any pending clarify prompts for a chat — the user moved on or cancelled the turn. */
    internal fun clearClarifyForChat(chatId: Long, cancelPendingTools: Boolean = true) {
        val clarifyEpoch = authEpochFor(chatId)
        clearTelegramClarifyForChat(
            chatId = chatId,
            pending = clarifyPending,
            cleanupToken = { toolCallId -> TelegramCallbackTokenRegistry.removeForToolCall(toolCallId) },
            cancelPendingTool = { entry ->
                // Cancelling the abandoned ask_user tool releases a turn otherwise parked
                // forever waiting for an answer whose keyboard/token was just removed.
                // Idempotent: /new and /stop already stopped the turn, so the tool is no
                // longer pending and no resume job is created. During shutdown the guard
                // prevents starting a new resume job; the shutdown stop pass cancels the
                // pending tool instead. Callers that did NOT own/stop the shared turn pass
                // cancelPendingTools=false so a phone-owned turn is never resumed.
                if (shouldCancelClarifyPendingTool(
                        cancelPendingTools = cancelPendingTools,
                        shuttingDown = shuttingDown,
                        isPending = chatService.isToolPending(entry.convId, entry.toolCallId),
                    )
                ) {
                    chatService.handleToolApproval(
                        conversationId = entry.convId,
                        toolCallId = entry.toolCallId,
                        approved = false,
                        reason = "clarify abandoned",
                        toolName = "ask_user",
                        isResumeStillAllowed = { isCallbackResumeAllowed(chatId, clarifyEpoch) },
                    )
                }
            },
            editQuestionCancelled = { entry ->
                // Best-effort remove the orphan question keyboard; never block cancellation.
                entry.questionMessageId?.let { msgId ->
                    scope.launch {
                        runCatching {
                            client.editMessageText(entry.chatId, msgId, "❌ Question cancelled", parseMode = null)
                        }
                    }
                }
            },
        )
    }

    private suspend fun sendApprovalPrompt(
        m: TelegramIncomingMessage,
        convId: Uuid,
        tool: UIMessagePart.Tool,
        epoch: Long,
    ) {
        val chatId = m.chatId
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) return
        if (!isTelegramToolApprovalAllowed(m.chatType, tool.toolName)) return
        // MCP control tools render their args via a redacting helper so Authorization /
        // X-Api-Key / Cookie values never reach the chat. Workflow_* tools render their
        // approval message in human-readable form via WorkflowApprovalRenderer (with key-name
        // redaction for token / password / private_key etc). Any tool the renderers don't
        // recognise falls back to the generic args display.
        val mcpRendered: String? = runCatching {
            val parsed = kotlinx.serialization.json.Json.parseToJsonElement(
                tool.input.ifBlank { "{}" }
            ) as? kotlinx.serialization.json.JsonObject
            parsed?.let {
                me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer.render(tool.toolName, it)
            }
        }.getOrNull()
        // Workflow_* mutators render their args in plain multi-line form ("Create workflow X / When: … / Do: …").
        // The plain variant is then escaped + wrapped in <pre> by the standard path, so the
        // existing approval-card chrome stays consistent across tools.
        val workflowRendered: String? = runCatching {
            if (me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer.isWorkflowTool(tool.toolName)
                && tool.toolName !in setOf("workflow_list", "workflow_get")) {
                me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer.renderPlain(
                    tool.toolName, tool.input.ifBlank { "{}" },
                )
            } else null
        }.getOrNull()
        // Dedicated renderers already redact their own content; keep their existing format
        // intact and only redact the generic JSON-args fallback (plus schedule_job extras below).
        val argsPreview = workflowRendered
            ?: mcpRendered
            ?: formatArgsForDisplay(tool.input).ifEmpty { "(no args)" }
        val text = buildString {
            append("⚠️ <b>Permission required</b>\n\n")
            append("Tool: <code>")
            append(TelegramHtmlRenderer.escape(tool.toolName))
            append("</code>\n")
            append("in: <pre>")
            append(TelegramHtmlRenderer.escape(argsPreview))
            append("</pre>")
            // schedule_job creates a future autonomous Task Session run, not a single tool
            // call. Approving it does NOT pre-approve future tool calls: each run follows the
            // current permission mode and capability packs, approval-gated tools pause the
            // run (unanswered approvals fail after a timeout), and Always Allow never covers
            // NO_ALWAYS_ALLOW tools outside full access mode. (HARDLINE blocks still apply.)
            if (tool.toolName == "schedule_job") {
                append("\n\n<i>⏰ Scheduled jobs run later on their own in a Task Session using ")
                append("your current permission mode and capability packs. Approving this only ")
                append("creates the schedule; it does not pre-approve future tool calls. Tools ")
                append("that need approval pause the run until you approve or deny; unanswered ")
                append("approvals fail the run after a timeout. Sensitive tools that cannot be ")
                append("set to Always Allow require fresh approval (unless Full access mode is ")
                append("active). Hardline-blocked commands (rm -rf /, mkfs, shutdown, …) still ")
                append("cannot run.</i>")
                // Surface mode-specific detail (mirrors the in-app approval card).
                val jobInput = runCatching {
                    kotlinx.serialization.json.Json.parseToJsonElement(tool.input.ifBlank { "{}" })
                        .jsonObject
                }.getOrNull()
                val mode = (jobInput?.get("mode") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                when (mode) {
                    "direct" -> {
                        // Inside this branch jobInput is smart-cast to non-null
                        // (mode being non-null implies the jobInput?.get(...) chain succeeded).
                        val actions = runCatching {
                            (jobInput?.get("actions") as? kotlinx.serialization.json.JsonArray)
                        }.getOrNull()
                        if (actions != null && actions.isNotEmpty()) {
                            append("\n\n<b>Actions:</b>")
                            actions.forEachIndexed { i, el ->
                                val obj = el as? JsonObject
                                val toolName = (obj?.get("tool") as? kotlinx.serialization.json.JsonPrimitive)
                                    ?.contentOrNull ?: "?"
                                val rawArgs = obj?.get("args")?.toString().orEmpty()
                                val args = redactTelegramDisplay(rawArgs)
                                val truncatedArgs = if (args.length > 120) args.take(120) + "…" else args
                                append("\n  ${i + 1}. <code>")
                                append(TelegramHtmlRenderer.escape(toolName))
                                append("</code> ")
                                append(TelegramHtmlRenderer.escape(truncatedArgs))
                            }
                        }
                    }
                    "llm" -> {
                        val prompt = (jobInput?.get("prompt") as? kotlinx.serialization.json.JsonPrimitive)
                            ?.contentOrNull ?: ""
                        if (prompt.isNotEmpty()) {
                            val safePrompt = redactTelegramDisplay(prompt)
                            val truncatedPrompt = if (safePrompt.length > 200) safePrompt.take(200) + "…" else safePrompt
                            append("\n\n<b>Prompt:</b> ")
                            append(TelegramHtmlRenderer.escape(truncatedPrompt))
                        }
                    }
                }
            }
        }
        if (!isActorStillAuthorizedForConversation(m, convId, epoch)) return
        val delivery = deliverTelegramPromptMessage {
            client.sendMessage(
                chatId = chatId,
                text = text,
                parseMode = PARSE_MODE_HTML,
                replyMarkup = buildApprovalKeyboard(
                    tool.toolCallId,
                    tool.toolName,
                    m.chatType,
                    chatId = chatId,
                ),
            )
        }
        when (delivery) {
            is TelegramPromptDelivery.Delivered -> {
                if (!isActorStillAuthorizedForConversation(m, convId, epoch)) {
                    // The turn was stopped/revoked while the prompt was in flight: remove the
                    // orphan keyboard message and never register a dead approval entry.
                    runCatching { client.deleteMessage(chatId, delivery.messageId) }
                    TelegramCallbackTokenRegistry.removeForToolCall(tool.toolCallId)
                    return
                }
                ApprovalPromptRegistry.register(tool.toolCallId, chatId, delivery.messageId)
            }
            is TelegramPromptDelivery.Failed -> {
                android.util.Log.w(
                    TAG,
                    "approval prompt send failed",
                    delivery.error?.let { client.sanitizedThrowable(it) }
                        ?: IllegalStateException("missing message_id"),
                )
                cleanupFailedInteractivePrompt(
                    authorized = { isActorStillAuthorizedForConversation(m, convId, epoch) },
                    cleanupToken = {
                        ApprovalPromptRegistry.clear(tool.toolCallId)
                        TelegramCallbackTokenRegistry.removeForToolCall(tool.toolCallId)
                    },
                    notifyUser = {
                        client.sendMessage(chatId, APPROVAL_PROMPT_DELIVERY_FAILED_TEXT, parseMode = null)
                    },
                    cancelPendingTool = {
                        chatService.handleToolApproval(
                            conversationId = convId,
                            toolCallId = tool.toolCallId,
                            approved = false,
                            reason = "Approval prompt could not be delivered to Telegram.",
                            toolName = tool.toolName,
                            isResumeStillAllowed = { isCallbackResumeAllowed(chatId, epoch) },
                        )
                    },
                )
            }
        }
    }

    /**
     * Handle a /model provider-picker tap (step 1 of the two-step flow). Resolves the
     * token → provider id, then re-renders the message in place as that provider's
     * model list with a "← Back to providers" footer button. PROVIDER_CB_BACK fires
     * a re-render in the other direction.
     *
     * This callback is the second-half of the issue-#1 fix — without it the user can't
     * see any models after picking a provider.
     */
    private suspend fun handleProviderPickCallback(cq: TelegramCallbackQuery) {
        if (authorizeCallbackNow(cq) == null) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId) }
            return
        }
        val s = loadedSettingsOrNull() ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "settings are unavailable")
            return
        }
        val assistant = s.telegramActiveAssistant()
        val effectiveModelId = assistant.chatModelId ?: s.chatModelId
        val enabledProviders = s.providers
            .filter { it.enabled }
            .filter { p -> p.models.any { it.type == me.rerere.ai.provider.ModelType.CHAT } }
        val currentPair = enabledProviders
            .flatMap { p -> p.models.map { p to it } }
            .firstOrNull { (_, m) -> m.id == effectiveModelId }
        val currentHeader = if (currentPair != null) {
            val name = currentPair.second.displayName.ifBlank { currentPair.second.modelId }
            "🧠 Current model: <b>${TelegramHtmlRenderer.escape(name)}</b> (${TelegramHtmlRenderer.escape(currentPair.first.name)})\n\n"
        } else "🧠 Current model: <i>not set</i>\n\n"

        if (cq.data == PROVIDER_CB_BACK) {
            // Re-render step 1. Drop stale model tokens; keep provider tokens valid so
            // the new keyboard's buttons still resolve.
            ModelPickRegistry.clear()
            client.answerCallbackQuery(cq.callbackQueryId, "")
            try {
                client.editMessageText(
                    cq.chatId,
                    cq.messageId,
                    currentHeader + "Tap a provider to see its models:",
                    parseMode = PARSE_MODE_HTML,
                    replyMarkup = buildProviderKeyboard(enabledProviders, currentPair?.first?.id),
                )
            } catch (e: Throwable) {
                android.util.Log.w(TAG, "handleProviderPickCallback: back-to-providers edit failed", e)
            }
            return
        }

        // Parse `mdp:<token>[:<page>]`. Page absent → 0 (initial provider tap).
        // Page present → user tapped Prev/Next from the model list.
        val rest = cq.data.removePrefix(PROVIDER_CB_PREFIX)
        val parts = rest.split(":", limit = 2)
        val token = parts[0]
        val requestedPage = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val providerId = ProviderPickRegistry.resolve(token) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "model picker has expired — send /model again")
            return
        }
        val provider = enabledProviders.firstOrNull { it.id.toString() == providerId } ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "provider no longer available")
            return
        }
        val providerModels = provider.models
            .filter { it.type == me.rerere.ai.provider.ModelType.CHAT }
            .map { provider to it }
        if (providerModels.isEmpty()) {
            client.answerCallbackQuery(cq.callbackQueryId, "no chat models in ${provider.name}")
            return
        }
        // Clamp page to valid range — guards against stale Prev/Next callbacks if the
        // model list shrunk between renders (provider rotated keys, etc.).
        val totalPages = maxOf(1, (providerModels.size + MODEL_PICKER_PAGE_SIZE - 1) / MODEL_PICKER_PAGE_SIZE)
        val page = requestedPage.coerceIn(0, totalPages - 1)
        // Reset model tokens — every page render mints fresh ones; old tokens from the
        // previous page (or the previous provider) won't resolve.
        ModelPickRegistry.clear()
        client.answerCallbackQuery(cq.callbackQueryId, "")
        val newText = buildModelPickerText(
            currentHeader = currentHeader,
            providerName = provider.name,
            modelCount = providerModels.size,
            page = page,
        )
        val keyboard = buildModelKeyboard(
            allModels = providerModels,
            page = page,
            providerToken = token,
            currentModelId = effectiveModelId,
            showBackButton = enabledProviders.size >= 2,
        )
        try {
            client.editMessageText(cq.chatId, cq.messageId, newText, parseMode = PARSE_MODE_HTML, replyMarkup = keyboard)
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "handleProviderPickCallback: model-list edit failed", e)
        }
    }

    /**
     * Handle a /model picker tap. Looks the short token up in [ModelPickRegistry],
     * switches the current assistant's chatModelId to the resolved model, and rewrites
     * the picker message in place to show the new selection.
     */
    private suspend fun handleModelPickCallback(cq: TelegramCallbackQuery) {
        if (authorizeCallbackNow(cq) == null) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId) }
            return
        }
        val token = cq.data.removePrefix(MODEL_CB_PREFIX)
        val modelId = ModelPickRegistry.resolve(token) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "model picker has expired — send /model again")
            return
        }
        val s = loadedSettingsOrNull() ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "settings are unavailable")
            return
        }
        val assistant = s.telegramActiveAssistant()
        val match = s.providers.flatMap { p -> p.models.map { p to it } }
            .firstOrNull { (_, m) -> m.id.toString() == modelId }
        if (match == null) {
            client.answerCallbackQuery(cq.callbackQueryId, "model no longer available")
            return
        }
        val (provider, model) = match
        if (authorizeCallbackNow(cq) == null) {
            runCatching { client.answerCallbackQuery(cq.callbackQueryId) }
            return
        }
        settingsStore.update { settings ->
            val targetId = if (settings.botModeMigrated) {
                me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
            } else {
                assistant.id
            }
            settings.copy(
                chatModelId = if (settings.botModeMigrated) model.id else settings.chatModelId,
                assistants = settings.assistants.map {
                    if (it.id == targetId) it.copy(chatModelId = model.id) else it
                },
            )
        }
        val name = model.displayName.ifBlank { model.modelId }
        client.answerCallbackQuery(cq.callbackQueryId, "✅ $name")
        try {
            val newText = buildString {
                append("🔄 Switched to <b>")
                append(TelegramHtmlRenderer.escape(name))
                append("</b> (")
                append(TelegramHtmlRenderer.escape(provider.name))
                append(")")
            }
            client.editMessageText(cq.chatId, cq.messageId, newText, parseMode = PARSE_MODE_HTML)
        } catch (e: Throwable) {
            android.util.Log.w(TAG, "handleModelPickCallback: switched-confirmation edit failed", e)
        }
    }

    /**
     * Handle a callback_query (inline-keyboard button tap). Whitelisted users only —
     * unauthorised taps are still acked (so Telegram clears the button spinner and stops
     * retrying the delivery) but no work is done. callback_data format:
     * "apv:<scope>:<toolCallId>" / "mdl:<token>" / "mdp:<token>" / "dfix:<id>".
     */
    @Suppress("UNUSED_PARAMETER")
    private suspend fun handleCallbackQuery(
        cfg: TelegramBotConfig,
        cq: TelegramCallbackQuery,
    ) {
        val cbStartMs = System.currentTimeMillis()
        android.util.Log.i(TAG, "cb:${cq.callbackQueryId} START chatType=${cq.chatType}")
        if (shuttingDown) {
            android.util.Log.w(TAG, "handleCallbackQuery: dropping callback during shutdown")
            runCatching { client.answerCallbackQuery(cq.callbackQueryId, "Bot is stopping — action ignored") }
            return
        }
        // P1-07/P1-08: re-read live config and authorize the actual sender (not just the
        // chat id) for every callback, including callbacks in groups/supergroups. Also latch
        // the authorization generation so shutdown/revocation racing later side effects is
        // detected before any approval/clarify resume is started.
        val callbackEpoch = authEpochFor(cq.chatId)
        if (!isCallbackStillAuthorized(cq, callbackEpoch)) {
            android.util.Log.w(TAG, "handleCallbackQuery: dropping non-authorized callback (chatType=${cq.chatType})")
            // ALWAYS ack, even when dropping. Spec requires answerCallbackQuery within
            // ~15 s or Telegram resends the tap multiple times — without this ack the
            // bot wastes a getUpdates round-trip on every retry. There is no probe-defence
            // value in withholding the ack: Telegram only routes callback_query updates
            // to the bot that produced the keyboard, so non-whitelisted taps cannot be
            // adversarial scans from outside.
            runCatching { client.answerCallbackQuery(cq.callbackQueryId) }
            return
        }
        // Dispatch by callback_data prefix. New keyboard surfaces (model picker, etc.)
        // get their own prefix so the parsing branches stay small.
        when {
            cq.data.startsWith(MODEL_CB_PREFIX) -> {
                handleModelPickCallback(cq); return
            }
            cq.data.startsWith(PROVIDER_CB_PREFIX) -> {
                handleProviderPickCallback(cq); return
            }
            cq.data.startsWith(DOCTOR_FIX_CB_PREFIX) -> {
                handleDoctorFixCallback(cq); return
            }
            cq.data.startsWith(CLARIFY_CB_PREFIX) -> {
                handleClarifyCallback(cq); return
            }
            cq.data.startsWith(ESCALATION_CB_PREFIX) -> {
                handleEscalationCallback(cq); return
            }
            cq.data.startsWith(APPROVAL_CB_PREFIX) -> {
                // Falls through to the approval-handling block below.
            }
            else -> {
                client.answerCallbackQuery(cq.callbackQueryId, "unknown action")
                return
            }
        }
        // Parse "apv:<scope>:<toolCallId-or-short-token>". Old messages with a raw
        // toolCallId whose callback_data fits 64 UTF-8 bytes stay compatible; overlong,
        // expired, or unknown references answer with an "expired" toast (clearing the
        // spinner) instead of leaving the pending tool/turn parked forever.
        val approvalData = parseApprovalCallbackData(cq.data) ?: run {
            cleanupExpiredApprovalCallback(cq)
            return
        }
        val scopeChar = approvalData.scopeChar
        val toolCallId = approvalData.toolCallId

        // Find the active conversation for this chat.
        val mapping = chatRepo.getByChatId(cq.chatId) ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "no active conversation")
            return
        }
        val convId = runCatching { Uuid.parse(mapping.conversationId) }.getOrNull() ?: run {
            client.answerCallbackQuery(cq.callbackQueryId, "could not resolve conversation")
            return
        }

        // Hydrate the in-memory ChatService session from disk if it's blank (post-restart
        // path). Without this the lookup below would miss the Pending tool persisted
        // before the restart, and the subsequent handleToolApproval write would
        // OVERWRITE the persisted state with empty content (silent data loss). The
        // ensureHydrated helper is idempotent on already-populated sessions.
        chatService.ensureHydrated(convId)

        // Serialise concurrent taps for THIS toolCallId so two whitelisted users hitting
        // different scope buttons within ~50ms can't both pass the isPending check, both
        // call handleToolApproval, and have the second cancel() interrupt the first's
        // resume — the recorded scope would flip silently. The mutex serves as an atomic
        // guard around (read-state, decide, mutate) so only one tap actually applies.
        // The cache never removes a mutex on the hot path: an unlocked mutex may still have a
        // waiter holding a reference from forKey(), and replacing it would allow two callbacks
        // for the same toolCallId to run concurrently. Bounded eviction below skips locked keys.
        val approvalMutex = approvalMutexFor(toolCallId)
        approvalMutex.withLock {
            // Waiting on the per-tool mutex may have outlived authorization/shutdown.
            if (!isCallbackStillAuthorized(cq, callbackEpoch)) {
                runCatching {
                    client.answerCallbackQuery(
                        cq.callbackQueryId,
                        if (shuttingDown) "Bot is stopping — action ignored" else "not authorized",
                    )
                }
                return@withLock
            }
            // Look up the tool to recover its name (callback_data only carries the call id).
            val tool = chatService.getConversationFlow(convId).value
                .currentMessages.flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
                .firstOrNull { it.toolCallId == toolCallId }
            val toolName = tool?.toolName ?: ""
            if (tool == null) {
                val approvalEntry = ApprovalPromptRegistry.get(toolCallId)
                if (approvalEntry == null || approvalEntry.chatId == cq.chatId) {
                    ApprovalPromptRegistry.clear(toolCallId)
                    TelegramCallbackTokenRegistry.removeForToolCall(toolCallId)
                }
                client.answerCallbackQuery(
                    cq.callbackQueryId,
                    if (isLegacyTelegramRawTokenRef(toolCallId)) {
                        TELEGRAM_LEGACY_CALLBACK_EXPIRED_TEXT
                    } else {
                        "tool no longer active"
                    },
                )
                return@withLock
            }
            if (!tool.isPending) {
                ApprovalPromptRegistry.clear(toolCallId)
                TelegramCallbackTokenRegistry.removeForToolCall(toolCallId)
                client.answerCallbackQuery(cq.callbackQueryId, "already resolved")
                return@withLock
            }

            val scopeChoice = when (scopeChar) {
                APPROVAL_CB_ONCE -> TelegramApprovalScopeChoice.ONCE
                APPROVAL_CB_CHAT -> TelegramApprovalScopeChoice.CONVERSATION
                APPROVAL_CB_ALWAYS -> TelegramApprovalScopeChoice.ALWAYS
                APPROVAL_CB_DENY -> TelegramApprovalScopeChoice.DENY
                else -> {
                    client.answerCallbackQuery(cq.callbackQueryId, "unknown scope")
                    return@withLock
                }
            }
            if (!isTelegramToolApprovalAllowed(cq.chatType, toolName)) {
                client.answerCallbackQuery(cq.callbackQueryId, "Configuration tools require approval in a private chat")
                return@withLock
            }
            if (!isTelegramApprovalScopeAllowed(cq.chatType, scopeChoice)) {
                client.answerCallbackQuery(cq.callbackQueryId, "Only available in private chats")
                return@withLock
            }
            if (scopeChoice == TelegramApprovalScopeChoice.CONVERSATION ||
                scopeChoice == TelegramApprovalScopeChoice.ALWAYS
            ) {
                if (!me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow(toolName)) {
                    client.answerCallbackQuery(cq.callbackQueryId, "This tool requires per-call approval")
                    return@withLock
                }
            }
            // Re-check immediately before mutating approval state: revocation/shutdown may
            // have landed while waiting on the per-toolCallId mutex.
            if (!isCallbackStillAuthorized(cq, callbackEpoch)) {
                runCatching {
                    client.answerCallbackQuery(
                        cq.callbackQueryId,
                        if (shuttingDown) "Bot is stopping — action ignored" else "not authorized",
                    )
                }
                return@withLock
            }
            val currentMapping = me.rerere.rikkahub.utils.runSuspendCatching { chatRepo.getByChatId(cq.chatId) }
                .getOrNull()
            if (currentMapping?.conversationId != convId.toString()) {
                client.answerCallbackQuery(cq.callbackQueryId, "no active conversation")
                return@withLock
            }
            val (approved, scope, label) = when (scopeChoice) {
                TelegramApprovalScopeChoice.ONCE -> Triple(true, ChatService.ApprovalScope.Once, "✅ Approved (once)")
                TelegramApprovalScopeChoice.CONVERSATION -> Triple(true, ChatService.ApprovalScope.ChatScope, "💬 Approved (conversation)")
                TelegramApprovalScopeChoice.ALWAYS -> Triple(true, ChatService.ApprovalScope.Always, "∞ Approved (always)")
                TelegramApprovalScopeChoice.DENY -> Triple(false, ChatService.ApprovalScope.Once, "❌ Denied")
            }

            // Ack the tap FIRST so Telegram's button spinner clears immediately. If we
            // ack only after handleToolApproval (which cancels prior generation, mutates
            // state, and triggers a fresh resume — non-trivial latency) the spinner sits
            // for the full mutation duration; the tap looks unregistered and the user
            // double-taps.
            val ackStart = System.currentTimeMillis()
            client.answerCallbackQuery(cq.callbackQueryId, label)
            android.util.Log.i(TAG, "cb:${cq.callbackQueryId} ACKED in ${System.currentTimeMillis() - ackStart} ms (total ${System.currentTimeMillis() - cbStartMs} ms since START)")

            // answerCallbackQuery is a suspend network call: re-check once more right before
            // creating the resume job so shutdown/revocation during the ack cannot resume.
            if (!isCallbackStillAuthorized(cq, callbackEpoch)) {
                return@withLock
            }
            chatService.handleToolApproval(
                conversationId = convId,
                toolCallId = toolCallId,
                approved = approved,
                reason = if (!approved) "Denied by user via Telegram" else "",
                scope = scope,
                toolName = toolName,
                isResumeStillAllowed = { isCallbackResumeAllowed(cq.chatId, callbackEpoch) },
            )
            // If authorization was invalidated while the approval was being submitted, skip
            // the success edit/token cleanup: the shutdown/revocation cleanup owns the turn.
            if (!isCallbackResumeAllowed(cq.chatId, callbackEpoch)) return@withLock
            // Fire the edit on a separate coroutine so handleCallbackQuery returns
            // immediately. Without this, the second tap arriving on a different card was
            // hitting Telegram's per-chat rate limit because edit-A was still in flight
            // while ack-B was being requested. The Mutex(toolCallId) is per-tool-call so
            // releasing it here is safe — there are no more state-sensitive operations.
            val newText = buildString {
                append("<b>")
                append(TelegramHtmlRenderer.escape(label))
                append("</b>\n")
                append("Tool: <code>")
                append(TelegramHtmlRenderer.escape(toolName))
                append("</code>")
            }
            // The local `scope` here is the ApprovalScope from the destructured Triple
            // above — needs the qualified field reference to dispatch on the bot's scope.
            this@TelegramBotService.scope.launch {
                try {
                    val editStart = System.currentTimeMillis()
                    client.editMessageText(cq.chatId, cq.messageId, newText, parseMode = PARSE_MODE_HTML)
                    android.util.Log.i(TAG, "cb:${cq.callbackQueryId} EDITED in ${System.currentTimeMillis() - editStart} ms (total ${System.currentTimeMillis() - cbStartMs} ms since START)")
                } catch (e: Throwable) {
                    android.util.Log.w(TAG, "cb:${cq.callbackQueryId} EDIT FAILED: ${e.message ?: e::class.simpleName}", e)
                }
            }
            ApprovalPromptRegistry.clear(toolCallId)
            TelegramCallbackTokenRegistry.removeForToolCall(toolCallId)
        }
        android.util.Log.i(TAG, "cb:${cq.callbackQueryId} END after ${System.currentTimeMillis() - cbStartMs} ms")
    }

    companion object {
        const val TAG = "TelegramBotService"
        const val CHANNEL_ID = "rikkahub_telegram_bot"
        const val NOTIF_ID = 0xA1B2

        // Telegram's HARD per-message limit is 4096. We chunk at 3500 (was 4000) because
        // chunks are markdown-rendered to HTML downstream and the rendered HTML can be
        // LONGER than the source: `**foo**` (7) → `<b>foo</b>` (10), a single `[text](url)`
        // can swell by 12+ chars per occurrence, and there's no upper bound on
        // markdown→HTML expansion in pathological cases. A 4000-char chunk packed with
        // bold + headers (e.g. a 25-paragraph story with `**Paragraph N:**` lines) easily
        // pushed Telegram over the 4096 cap and got 400 MESSAGE_TOO_LONG, then the
        // try-catches silently swallowed both the HTML and stripped-text retries leaving
        // the user with no message at all. 3500 leaves ~600 bytes of headroom — enough
        // for typical markdown-heavy text without making chunks needlessly small.
        const val MAX_CHARS = 3500

        /** Above this many chunks a reply is uploaded as a .md document instead of dozens of
         *  back-to-back messages (which trip Telegram's per-chat flood limit, 429 retry_after). */
        const val MAX_INLINE_CHUNKS = 6

        /** Pause between chunked messages so a multi-part reply stays under Telegram's per-chat
         *  send rate and doesn't flood into a 429. */
        const val INTER_CHUNK_DELAY_MS: Long = 400L

        /** How long an activeHandleIncomingConvs entry lingers after handleIncoming exits.
         *  The external generation-done pump can land its collect lambda AFTER the finally
         *  has removed the marker, on fast (sub-second) generations. Keeping the marker
         *  for an extra 5 seconds covers any realistic pump scheduling latency without
         *  blocking legitimate sub-agent wake messages from going through after that. */
        const val ACTIVE_INCOMING_LINGER_MS: Long = 5_000L

        /** Long-poll request can take ~50s server-side + a few seconds for the client to
         *  handle inbound updates and dispatch them. 75s is comfortable headroom; the wake
         *  lock is auto-released in finally before each next cycle so a longer hang cannot
         *  leak it. */
        const val WAKELOCK_TIMEOUT_MS: Long = 75_000L

        /** Continuous poll-loop WakeLock chunk (renewed every cycle, including backoff). */
        const val WAKELOCK_HOLD_TIMEOUT_MS: Long = 10L * 60_000L

        /**
         * Whether the long-poll cycle needs to hold a partial wake lock. The lock only
         * matters when the CPU would otherwise suspend mid-poll, i.e. when the screen is
         * off. While the device is interactive the CPU is already awake, so holding it
         * then is pure waste - profiling showed the unconditional acquire kept the lock
         * held ~100% of the time, which was the app's entire wake-lock budget. Gating on
         * the non-interactive state preserves Doze survival (screen-off always gets the
         * lock) while dropping the screen-on waste.
         *
         * @param isInteractive `PowerManager.isInteractive`, or `null` when no
         *   PowerManager is available - in which case we default to holding the lock
         *   (the safe choice: never weaker than the old unconditional behaviour).
         */
        fun shouldHoldPollWakeLock(isInteractive: Boolean?): Boolean = isInteractive != true

        /** Initial placeholder text the bot posts before streaming begins. */
        const val STREAM_PLACEHOLDER = "..."

        /** Trailing tick the live edit appends so the user can tell the bot is mid-stream
         *  versus finished. The final edit drops it. */
        const val STREAM_TICK = "▌"

        /** Timer-driven cadence for live edits. 600ms feels close to typing without
         *  tripping Telegram's edit limiter when paired with the gap floor below. */
        const val STREAM_EDIT_INTERVAL_MS: Long = 600L

        /** Hard floor between any two edits to the same placeholder, regardless of why
         *  the edit was triggered (timer or burst). Telegram returns 429 if you go faster. */
        const val STREAM_EDIT_MIN_GAP_MS: Long = 400L

        /** When the rendered text grows by at least this many characters since the last
         *  edit, fire an edit immediately instead of waiting for the next timer tick.
         *  Makes long token bursts feel instant. */
        const val STREAM_EDIT_BURST_THRESHOLD_CHARS: Int = 80

        /** parse_mode value for outbound LLM-generated messages. We render through
         *  TelegramHtmlRenderer first so the body uses Telegram's tiny HTML subset. */
        const val PARSE_MODE_HTML: String = "HTML"

        /** Inline-keyboard prefix for the /doctor "Run fix" buttons. callback_data is
         *  "dfix:<check_id>" where check_id is the DoctorCheck.id (e.g. "db.integrity").
         *  Check ids are short kebab/dot-cased identifiers, comfortably under the 64-byte cap. */
        const val DOCTOR_FIX_CB_PREFIX: String = "dfix:"

        // Other inline-keyboard prefixes, registries, and builders live in
        // TelegramKeyboards.kt (approval cards + the two-step /model picker).
        //
        // No approval timeout / auto-deny — the user explicitly asked for "no timeout
        // because the user is busy and might take long to answer". The streaming jobs
        // are torn down between iterations of handleLlmTurn (see the per-iteration
        // typing/edit launch + cancelAndJoin) so a long wait doesn't burn battery or
        // Telegram quota. /stop is still effective via the built-in fast-path.

        /**
         * Process-scoped registry of (toolCallId → (chatId, messageId)) for in-flight
         * approval prompts. Lets the callback handler edit/clean up the right Telegram
         * message when a tap arrives.
         *
         * Soft-capped at MAX_ENTRIES (FIFO of insertion order). Without the cap, a model
         * that produces many never-resolved approval prompts (user away for days) would
         * leak entries until process death. The cap evicts oldest first so any in-flight
         * approval the user might still tap stays addressable.
         */
        object ApprovalPromptRegistry {
            data class Entry(val chatId: Long, val messageId: Long)
            private const val MAX_ENTRIES = 256
            private val byCallId = java.util.concurrent.ConcurrentHashMap<String, Entry>()
            // Tracks insertion order so we know which entry is oldest when we hit the cap.
            // Bounded LinkedHashMap on the same key set would do this for us, but we need
            // concurrent reads, so we pair the concurrent map with a synchronised deque.
            private val insertionOrder = java.util.concurrent.LinkedBlockingDeque<String>()
            fun register(toolCallId: String, chatId: Long, messageId: Long) {
                val wasNew = byCallId.put(toolCallId, Entry(chatId, messageId)) == null
                if (wasNew) {
                    insertionOrder.addLast(toolCallId)
                    // Evict oldest entries while we're over the cap. If pollFirst returns a
                    // key that was already removed from byCallId (e.g. after a clear()), the
                    // remove is a no-op — that's fine, we keep looping until we're under cap.
                    while (byCallId.size > MAX_ENTRIES) {
                        val oldest = insertionOrder.pollFirst() ?: break
                        byCallId.remove(oldest)
                    }
                }
                // If the key was already present, byCallId is updated in-place above. The
                // existing position in insertionOrder is still correct for FIFO eviction
                // (re-registering the same toolCallId re-uses the original slot). No
                // structural change to insertionOrder needed.
            }
            fun get(toolCallId: String): Entry? = byCallId[toolCallId]
            fun clear(toolCallId: String) {
                if (byCallId.remove(toolCallId) != null) {
                    insertionOrder.remove(toolCallId)
                }
                TelegramCallbackTokenRegistry.removeForToolCall(toolCallId)
            }
            /** Drop every prompt we registered for [chatId]. Called on /new so a reset
             *  conversation doesn't leave stale (toolCallId → messageId) lookups behind. */
            fun clearChat(chatId: Long) {
                val toRemove = byCallId.entries.asSequence()
                    .filter { it.value.chatId == chatId }
                    .map { it.key }
                    .toList()
                for (k in toRemove) {
                    byCallId.remove(k)
                    insertionOrder.remove(k)
                    TelegramCallbackTokenRegistry.removeForToolCall(k)
                }
            }

            /** Snapshot of every entry whose chatId == [chatId]. Used by /stop and /new
             *  to edit each registered keyboard message in place to "Cancelled" before
             *  clearing the registry — without this the user sees orphan buttons forever. */
            fun snapshotForChat(chatId: Long): List<Pair<String, Entry>> {
                return byCallId.entries.asSequence()
                    .filter { it.value.chatId == chatId }
                    .map { it.key to it.value }
                    .toList()
            }
        }

        /**
         * Process-scoped log of the most recently rejected (non-whitelisted) sender. The
         * foreground notification reads this so a user who enabled the bot with an empty
         * whitelist can DM the bot once, see the rejection in the notification, and copy
         * their chat_id into the whitelist UI. Without this you'd have to dig through
         * logcat to discover your own Telegram chat_id.
         */
        data class RejectedSender(val senderId: Long, val chatId: Long, val atMs: Long)
        object RejectedSenderLog {
            @Volatile private var last: RejectedSender? = null
            fun record(senderId: Long, chatId: Long) {
                last = RejectedSender(senderId, chatId, System.currentTimeMillis())
            }
            fun latest(): RejectedSender? = last
            fun clear() { last = null }
        }

        /**
         * Process-scoped per-chat ring of recently-handled slash commands. Used to inject
         * "the user just ran /model X" context into the next LLM turn so the model knows
         * what the user did via the app's UI rather than via tool calls. Trims by TTL on
         * read so stale entries vanish without a sweeper.
         */
        object SlashCommandLog {
            private const val MAX_PER_CHAT = 8
            // MutableList values are always accessed under the list's own monitor. CHM
            // provides safe get/putIfAbsent so we can obtain the list atomically; all
            // mutations then go through synchronized(list) so record() and recent() never
            // interleave on the same entry. Using compute() directly was incorrect because
            // it held the CHM bucket lock — not list's monitor — while mutating the list,
            // allowing a concurrent recent() call holding list's monitor to see a
            // partially-updated list.
            private val byChat = java.util.concurrent.ConcurrentHashMap<Long, MutableList<Pair<String, Long>>>()

            fun record(chatId: Long, display: String) {
                val now = System.currentTimeMillis()
                val list = byChat.getOrPut(chatId) { mutableListOf() }
                synchronized(list) {
                    list.add(display to now)
                    while (list.size > MAX_PER_CHAT) list.removeAt(0)
                }
            }

            fun recent(chatId: Long, ttlMs: Long): List<Pair<String, Long>> {
                val list = byChat[chatId] ?: return emptyList()
                val cutoff = System.currentTimeMillis() - ttlMs
                synchronized(list) {
                    list.removeAll { (_, ts) -> ts < cutoff }
                    return list.toList()
                }
            }
        }

        /**
         * The single source of truth for the bot's built-in slash-command menu. Each entry
         * is (command-without-slash, description shown in Telegram's autocomplete menu).
         * Order matches what the user sees when they tap "/" in the chat.
         *
         * Telegram caps each description at 256 chars and the command at 32 chars; keep
         * descriptions short.
         */
        val BUILT_IN_COMMANDS: List<Pair<String, String>> = listOf(
            "start" to "Show a quick welcome and the most useful commands",
            "help" to "List every built-in slash command",
            "new" to "Start a fresh conversation / isolated scratchpad",
            "main" to "Reconnect to the unified main bot thread",
            "stop" to "Cancel the current generation immediately",
            "status" to "Show service state, current model, assistant, and rate limit",
            "model" to "Show or switch the chat model. Usage: /model [name]",
            "ratelimit" to "Show or set the assistant's max output tokens. Usage: /ratelimit [number|clear]",
            "doctor" to "Run app diagnostics — perms, services, DB, network, Termux",
            "stream" to "Show or toggle auto-streamed screenshots. Usage: /stream [on|off]",
        )

        private val activeServiceRef = java.util.concurrent.atomic.AtomicReference<TelegramBotService?>(null)

        /**
         * Called by disable paths (telegram_disable tool, debug importer, settings UI) before
         * stopping the service. Captures and cancels active Telegram turns synchronously and
         * launches appScope owned-turn cancellation in an independent cleanup scope, so a
         * concurrently cancelled service scope cannot leave a ChatService generation running.
         */
        fun cancelActiveTurnsForDisable() {
            runCatching { activeServiceRef.get()?.beginShutdownActiveTurns("disable") }
                .onFailure { android.util.Log.w(TAG, "cancelActiveTurnsForDisable failed", it) }
        }

        /** Set whenever the service is alive AND its long-poll loop is running. */
        @Volatile var isRunning: Boolean = false
            private set

        /**
         * True while the long-poll loop currently holds its continuous bounded partial
         * WakeLock (including during retry backoff delays). AgentKeepaliveService only
         * yields its own lock when this is true.
         */
        @Volatile var isPollWakeLockHeld: Boolean = false
            private set

        internal fun setPollWakeLockHeld(held: Boolean) {
            isPollWakeLockHeld = held
        }

        fun isHoldingPollWakeLock(): Boolean = isPollWakeLockHeld

        private val _running = MutableStateFlow(false)
        /** Observable variant of [isRunning] for settings UI status. */
        val running: StateFlow<Boolean> = _running.asStateFlow()

        private fun setRunning(value: Boolean) {
            isRunning = value
            _running.value = value
        }

        fun start(context: Context) {
            runTelegramBotStartActions(
                context = context,
                startService = { ctx ->
                    val intent = Intent(ctx, TelegramBotService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        ctx.startForegroundService(intent)
                    } else {
                        ctx.startService(intent)
                    }
                },
                scheduleHealthWorker = { ctx ->
                    runCatching { TelegramBotHealthWorker.schedule(ctx) }
                        .onFailure { android.util.Log.w(TAG, "failed to schedule Telegram health worker", it) }
                },
            )
        }

        fun stop(context: Context) {
            runTelegramBotStopActions(
                context = context,
                stopService = { ctx ->
                    ctx.stopService(Intent(ctx, TelegramBotService::class.java))
                },
                cancelHealthWorker = { ctx ->
                    runCatching { TelegramBotHealthWorker.cancel(ctx) }
                        .onFailure { android.util.Log.w(TAG, "failed to cancel Telegram health worker", it) }
                },
            )
        }
    }
}

internal const val MAX_APPROVAL_MUTEX_ENTRIES: Int = 128

/**
 * Bounded per-key mutex cache so old approval cards cannot grow the map without bound.
 * Eviction skips held/locked mutexes: if every entry is busy the cache is allowed to grow
 * temporarily instead of splitting serialization for a key with two different mutexes.
 */
internal class BoundedMutexCache(private val maxEntries: Int = MAX_APPROVAL_MUTEX_ENTRIES) {
    private val mutexes = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val insertionOrder = java.util.ArrayDeque<String>()

    @Synchronized
    fun forKey(key: String): Mutex {
        mutexes[key]?.let { return it }
        val iterator = insertionOrder.iterator()
        while (mutexes.size >= maxEntries && iterator.hasNext()) {
            val candidateKey = iterator.next()
            val candidate = mutexes[candidateKey]
            if (candidate == null) {
                iterator.remove()
                continue
            }
            // Never evict a mutex that is currently held or that another caller may still be
            // waiting on: replacing it would break same-key serialization.
            if (candidate.isLocked) continue
            iterator.remove()
            mutexes.remove(candidateKey, candidate)
        }
        val mutex = Mutex()
        mutexes[key] = mutex
        insertionOrder.addLast(key)
        return mutex
    }

    @Synchronized
    fun remove(key: String, mutex: Mutex) {
        val current = mutexes[key] ?: return
        if (current !== mutex) return
        // Do not drop a held/possibly-waited-on mutex; callers should rely on bounded eviction.
        if (mutex.isLocked) return
        if (mutexes.remove(key, mutex)) {
            insertionOrder.remove(key)
        }
    }

    @Synchronized
    fun size(): Int = mutexes.size
}

internal data class ClarifyQuestion(val id: String, val text: String, val options: List<String>)

internal class ClarifyPending(
    val chatId: Long,
    val convId: Uuid,
    val toolCallId: String,
    val questions: List<ClarifyQuestion>,
) {
    val answers = LinkedHashMap<String, String>()
    var currentIdx = 0
    var awaitingText = false
    /** message_id of the question currently on screen, so we can clear its keyboard once answered. */
    var questionMessageId: Long? = null
}

/** Removes every clarify entry for [chatId] and runs [onEntryAbandoned] for each removed entry. */
internal fun abandonClarifyForChat(
    chatId: Long,
    pending: java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>,
    onEntryAbandoned: (ClarifyPending) -> Unit,
): Int {
    val toRemove = pending.values.filter { it.chatId == chatId }
    var removed = 0
    for (entry in toRemove) {
        if (!pending.remove(entry.toolCallId, entry)) continue
        entry.awaitingText = false
        removed++
        onEntryAbandoned(entry)
    }
    return removed
}

/** Full abandon flow for one chat: token cleanup + pending-tool cancel + keyboard edit hook. */
internal fun clearTelegramClarifyForChat(
    chatId: Long,
    pending: java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>,
    cleanupToken: (String) -> Unit,
    cancelPendingTool: (ClarifyPending) -> Unit,
    editQuestionCancelled: (ClarifyPending) -> Unit,
): Int = abandonClarifyForChat(chatId, pending) { entry ->
    cleanupToken(entry.toolCallId)
    cancelPendingTool(entry)
    editQuestionCancelled(entry)
}

internal sealed interface ExpiredClarifyCleanupPlan {
    data object UnknownToken : ExpiredClarifyCleanupPlan
    data class MissingEntry(val toolCallId: String) : ExpiredClarifyCleanupPlan
    data object CrossChat : ExpiredClarifyCleanupPlan
    data class Cancel(val entry: ClarifyPending) : ExpiredClarifyCleanupPlan
}

internal fun planExpiredClarifyCleanup(
    toolCallId: String?,
    callbackChatId: Long,
    clarifyPending: Map<String, ClarifyPending>,
): ExpiredClarifyCleanupPlan {
    if (toolCallId == null) return ExpiredClarifyCleanupPlan.UnknownToken
    val entry = clarifyPending[toolCallId]
        ?: return ExpiredClarifyCleanupPlan.MissingEntry(toolCallId)
    if (entry.chatId != callbackChatId) return ExpiredClarifyCleanupPlan.CrossChat
    return ExpiredClarifyCleanupPlan.Cancel(entry)
}

/** Pure callback resume guard: false once the service is shutting down or the auth epoch moved. */
internal fun isTelegramCallbackResumeAllowed(
    shuttingDown: Boolean,
    entryEpoch: Long,
    currentEpoch: Long,
): Boolean = !shuttingDown && entryEpoch == currentEpoch

/**
 * `/main` stops whichever conversation this chat is leaving before reconnecting (including an
 * active MAIN_BOT Telegram turn); only null when there is nothing tracked/mapped. The ChatService
 * ownership check still protects an unrelated phone turn sharing MAIN_BOT.
 */
internal fun telegramReconnectStopConversationId(
    existingConvId: Uuid?,
    ownedConvId: Uuid?,
): Uuid? = existingConvId ?: ownedConvId

/** Captured Telegram-owned turns that must be stopped outside the service scope. */
internal data class TelegramTurnShutdownEntry(
    val chatId: Long,
    val conversationId: Uuid?,
    val ownedJob: Job?,
)

/**
 * Synchronously snapshots and clears Telegram turn tracking maps, cancelling the generation
 * job and parked handler coroutine per chat. Pure JVM-testable helper used by onDestroy /
 * disable cleanup; does not touch ChatService directly (its suspend stop runs in
 * [stopTelegramTurnShutdownEntries] on an independent NonCancellable scope).
 */
internal fun captureTelegramTurnShutdownEntries(
    activeGenerationJobsByChat: java.util.concurrent.ConcurrentHashMap<Long, Job>,
    turnJobs: java.util.concurrent.ConcurrentHashMap<Long, Job>,
    ownedTurnConversationByChat: java.util.concurrent.ConcurrentHashMap<Long, Uuid>,
    extraChatIds: Collection<Long> = emptyList(),
): List<TelegramTurnShutdownEntry> {
    val chatIds = buildSet<Long> {
        addAll(activeGenerationJobsByChat.keys)
        addAll(turnJobs.keys)
        addAll(ownedTurnConversationByChat.keys)
        addAll(extraChatIds)
    }
    return chatIds.map { chatId ->
        val ownedJob = activeGenerationJobsByChat.remove(chatId)
        ownedJob?.cancel()
        turnJobs.remove(chatId)?.let { job -> runCatching { job.cancel() } }
        val convId = ownedTurnConversationByChat.remove(chatId)
        TelegramTurnShutdownEntry(chatId, convId, ownedJob)
    }
}

/**
 * Completes shutdown by invoking the owned-turn stop for each captured chat. Runs every stop
 * in NonCancellable context so cancellation of the caller/service scope cannot skip ChatService
 * cleanup. The callback receives the originating chat id so
 * [ChatService.stopGenerationForOwnedTurn] preserves shared MAIN_BOT phone-turn ownership.
 */
internal suspend fun stopTelegramTurnShutdownEntries(
    entries: List<TelegramTurnShutdownEntry>,
    resolveConversationId: suspend (Long) -> Uuid? = { null },
    stopOwnedTurn: suspend (chatId: Long, conversationId: Uuid, ownedJob: Job?) -> Boolean,
    onChatShutdown: (Long) -> Unit = {},
    hasActiveOwnedTurn: suspend (chatId: Long, conversationId: Uuid) -> Boolean = { _, _ -> false },
): Int {
    var stopped = 0
    for (entry in entries) {
        onChatShutdown(entry.chatId)
        val resolvedConvId = entry.conversationId ?: try {
            resolveConversationId(entry.chatId)
        } catch (_: Throwable) {
            null
        }
        val convId = resolvedConvId ?: continue
        withContext(NonCancellable) {
            var chatStopped = false
            var attempts = 0
            // Re-check after each stop: an approval-resume job may have registered via
            // session.setJob after the first stop's cancelJobs snapshot. Ownership is checked
            // again by hasActiveOwnedTurn so a phone/other-chat turn is never matched.
            while (attempts < 3) {
                attempts++
                try {
                    if (stopOwnedTurn(entry.chatId, convId, entry.ownedJob)) {
                        chatStopped = true
                    }
                } catch (_: Throwable) {
                    // Best-effort: one failed chat stop must not skip the remaining chats.
                }
                val stillActive = try {
                    hasActiveOwnedTurn(entry.chatId, convId)
                } catch (_: Throwable) {
                    false
                }
                if (!stillActive) break
            }
            if (chatStopped) stopped++
        }
    }
    return stopped
}

/**
 * Cancels one Telegram-owned turn for [chatId] and asks ChatService to stop its owned
 * generation. Removes the tracked maps synchronously first (so repeated /new, /reset and
 * revocation paths cannot resurrect stale Jobs); ChatService owns the shared-MAIN_BOT
 * decision and will leave an unrelated phone turn running.
 */
internal suspend fun stopTelegramOwnedTurnForChat(
    chatId: Long,
    fallbackConversationId: Uuid?,
    activeGenerationJobsByChat: java.util.concurrent.ConcurrentHashMap<Long, Job>,
    ownedTurnConversationByChat: java.util.concurrent.ConcurrentHashMap<Long, Uuid>,
    stopOwnedTurn: suspend (chatId: Long, conversationId: Uuid, ownedJob: Job?) -> Boolean,
): Boolean {
    val ownedJob = activeGenerationJobsByChat.remove(chatId)
    ownedJob?.cancel()
    val convId = ownedTurnConversationByChat.remove(chatId) ?: fallbackConversationId ?: return false
    return withContext(NonCancellable) {
        me.rerere.rikkahub.utils.runSuspendCatching {
            stopOwnedTurn(chatId, convId, ownedJob)
        }.getOrDefault(false)
    }
}

/**
 * Runs the owner-scoped interrupted-handler cleanup in NonCancellable context even when no
 * generation Job is published (e.g. an idle pending tool waiting for input). ChatService still
 * decides ownership, so a phone/other-chat turn sharing MAIN_BOT remains protected.
 */
internal suspend fun stopOwnedTelegramTurnOnHandlerInterrupt(
    interrupted: Boolean,
    chatId: Long,
    conversationId: Uuid,
    stopOwnedTurn: suspend (Long, Uuid) -> Boolean,
): Boolean {
    if (!interrupted) return false
    return withContext(NonCancellable) {
        runCatching { stopOwnedTurn(chatId, conversationId) }.getOrDefault(false)
    }
}

/**
 * Safe new-message handling when a clarify prompt is abandoned: stop the owned turn first, then
 * cancel its parked handler, then clear the clarify entry with cancellation disabled (the stop
 * already cancelled any owned pending tool; a phone-owned shared turn stays untouched). Returns
 * false without side effects when no clarify is pending for [chatId].
 */
internal suspend fun stopAndClearAbandonedClarify(
    chatId: Long,
    pending: Map<String, ClarifyPending>,
    conversationId: Uuid?,
    stopOwnedTurn: suspend (Long, Uuid) -> Boolean,
    cancelTurnJob: suspend () -> Unit,
    clearClarify: () -> Unit,
): Boolean {
    if (pending.values.none { it.chatId == chatId }) return false
    if (conversationId != null) {
        runCatching { stopOwnedTurn(chatId, conversationId) }
    }
    runCatching { cancelTurnJob() }
    clearClarify()
    return true
}

internal suspend fun TelegramBotService.stopOwnedTelegramTurnForChat(
    chatId: Long,
    fallbackConversationId: Uuid? = null,
): Boolean = stopTelegramOwnedTurnForChat(
    chatId = chatId,
    fallbackConversationId = fallbackConversationId,
    activeGenerationJobsByChat = activeGenerationJobsByChat,
    ownedTurnConversationByChat = ownedTurnConversationByChat,
) { chat, conv, ownedJob ->
    chatService.stopGenerationForOwnedTurn(
        conversationId = conv,
        ownedJob = ownedJob,
        requestingTelegramChatId = chat,
    )
}

/** Whether a Telegram turn that just called startMessageTurn must be aborted immediately. */
internal fun shouldAbortStartedTelegramTurn(shuttingDown: Boolean, coroutineActive: Boolean): Boolean =
    shuttingDown || !coroutineActive

/** Cancels the freshly-returned turnHandle.job when shutdown or coroutine cancellation won the race. */
internal fun cancelStartedTelegramTurnIfAborted(
    shuttingDown: Boolean,
    coroutineActive: Boolean,
    job: Job?,
): Boolean {
    if (!shouldAbortStartedTelegramTurn(shuttingDown, coroutineActive)) return false
    runCatching { job?.cancel() }
    return true
}

/** Process-lifetime cleanup scope for shutdown work that outlives the cancelled service scope. */
private val telegramTurnShutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Testable lifecycle wrapper: starting the bot always re-arms the periodic health worker. */
internal fun <T> runTelegramBotStartActions(
    context: T,
    startService: (T) -> Unit,
    scheduleHealthWorker: (T) -> Unit,
) {
    startService(context)
    scheduleHealthWorker(context)
}

/** Testable lifecycle wrapper: stopping the bot cancels the periodic health worker. */
internal fun <T> runTelegramBotStopActions(
    context: T,
    stopService: (T) -> Unit,
    cancelHealthWorker: (T) -> Unit,
) {
    stopService(context)
    cancelHealthWorker(context)
}

internal enum class TelegramArtifactDeliveryKind {
    PHOTO,
    DOCUMENT,
}

internal data class TelegramArtifactMedia(
    val artifactId: String,
    val kind: TelegramArtifactDeliveryKind,
    val file: java.io.File,
    val caption: String,
)

internal data class PreparedTelegramReply(
    val text: String,
    val mediaAttachments: List<TelegramArtifactMedia> = emptyList(),
)

/** Result of waiting for a Telegram generation cycle to start (or finish first). */
internal sealed interface TelegramGenerationWait {
    data object Started : TelegramGenerationWait
    data object TimedOut : TelegramGenerationWait
    data class AlreadyCompleted(val result: SendMessageResult) : TelegramGenerationWait
}

/**
 * First-iteration wait for the generation job to appear, raced against [result] completion.
 * ChatService can finish/fail a turn before the job StateFlow is observed non-null; checking
 * [Deferred.isCompleted] first and selecting on the result avoids burning the 10s cold-start
 * window on an already-finished turn and preserves the real SendMessageResult for error/ledger.
 */
internal suspend fun awaitTelegramGenerationStartOrResult(
    jobFlow: Flow<Job?>,
    result: Deferred<SendMessageResult>,
    timeoutMs: Long,
): TelegramGenerationWait {
    if (result.isCompleted) {
        return TelegramGenerationWait.AlreadyCompleted(result.await())
    }
    val outcome = withTimeoutOrNull(timeoutMs) {
        coroutineScope {
            val jobStart = async(start = CoroutineStart.UNDISPATCHED) {
                jobFlow.first { it != null }
            }
            try {
                select<TelegramGenerationWait> {
                    result.onAwait { TelegramGenerationWait.AlreadyCompleted(it) }
                    jobStart.onAwait { TelegramGenerationWait.Started }
                }
            } finally {
                jobStart.cancel()
            }
        }
    }
    return outcome ?: if (result.isCompleted) {
        TelegramGenerationWait.AlreadyCompleted(result.await())
    } else {
        TelegramGenerationWait.TimedOut
    }
}

internal enum class TelegramResumeWait {
    /** A generation is running for the conversation. */
    Started,

    /** A resume already ran to its end; its outcome is in [TurnResumes]. */
    Finished,

    /** The pending approvals were cleared without resuming, so no generation will follow. */
    Abandoned,
}

/**
 * Waits for the user to resolve this turn's pending approvals. There is no timeout: the user may
 * be away for hours. A resume can finish before the job flow is ever observed non-null, and
 * stopping the conversation clears the approvals without starting a job, so the job flow alone
 * cannot end this wait.
 */
internal suspend fun awaitTelegramResume(
    jobFlow: Flow<Job?>,
    currentJob: () -> Job?,
    conversationFlow: Flow<*>,
    hasPendingApproval: () -> Boolean,
    resumes: StateFlow<TurnResumes.State>,
    seenResumes: Int,
): TelegramResumeWait = merge(jobFlow, conversationFlow, resumes).mapNotNull {
    // Read order matters. An approval is applied inside its job, and the job reports its outcome
    // before the job flow clears: seeing no pending call and then no job implies the outcome is in.
    val pending = hasPendingApproval()
    val job = currentJob()
    when {
        resumes.value.finished > seenResumes -> TelegramResumeWait.Finished
        job != null -> TelegramResumeWait.Started
        !pending -> TelegramResumeWait.Abandoned
        else -> null
    }
}.first()

/** Extracts the user-visible error message from a failed [SendMessageResult] (null on success). */
internal fun telegramGenerationFailureMessage(result: SendMessageResult): String? =
    if (result.success) {
        null
    } else {
        result.errorMessage?.trim()?.takeIf { it.isNotEmpty() } ?: "generation failed"
    }

/** Formats the Telegram empty-reply fallback line for a generation failure (capped to 600 chars). */
internal fun formatTelegramGenerationFailureMessage(rawMessage: String?): String {
    val trimmed = rawMessage?.trim().orEmpty()
    val msg = if (trimmed.isEmpty()) {
        "unknown error"
    } else {
        redactTelegramDisplay(trimmed).trim().ifEmpty { "unknown error" }
    }
    val capped = if (msg.length <= 600) msg else msg.take(600) + "…"
    return "⚠️ Generation failed: $capped"
}

/** Formats the bounded failure notice shown when sendChunked's HTML/plain fallbacks fail. */
internal fun formatTelegramChunkFailureNotice(failure: Throwable?): String {
    val cls = failure?.javaClass?.simpleName.orEmpty()
    // Redact the COMPLETE message first so secrets split across newlines are recognised before
    // selecting the first line and truncating for display.
    val first = failure?.message
        ?.let(::redactTelegramDisplay)
        ?.lineSequence()
        ?.firstOrNull()
        ?.take(120)
        .orEmpty()
    return "⚠️ Reply too long for Telegram and the formatting was rejected by the API." +
        (if (cls.isNotBlank()) " ($cls${if (first.isNotBlank()) ": $first" else ""})" else "") +
        " Ask me to summarise, split the request, or save as a file."
}

/** Redacts secrets first, then elides/truncates Telegram display text. */
internal fun redactAndTruncateTelegramText(raw: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    return redactTelegramDisplay(raw).take(maxChars)
}

/**
 * Delivers a long reply as a document then a short preview. Uploading first means a failed
 * document upload leaves nothing visible to duplicate when the caller falls back to chunked
 * sends; a failed preview after a successful document never triggers a duplicate fallback.
 */
internal suspend fun deliverTelegramLongReplyAsDocument(
    sendDocument: suspend () -> Unit,
    sendPreview: suspend () -> Unit,
): Boolean {
    try {
        sendDocument()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return false
    }
    try {
        sendPreview()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        // Full reply already delivered as a document; do not duplicate it through fallback.
    }
    return true
}

/** Testable formatting of background-escalation prompts with redaction before truncation. */
internal fun formatTelegramEscalationPromptText(
    esc: me.rerere.rikkahub.data.bot.PendingTaskEscalation,
): String = buildString {
    appendLine("⚠️ <b>Background task needs your action</b>")
    appendLine()
    when (esc.kind) {
        me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL -> {
            appendLine("Tool: <code>${TelegramHtmlRenderer.escape(redactTelegramDisplay(esc.toolName.orEmpty()))}</code>")
            if (esc.question.isNotBlank()) {
                appendLine(TelegramHtmlRenderer.escape(redactTelegramDisplay(esc.question)))
            }
            if (esc.blockingReason.isNotBlank()) {
                appendLine("<i>${TelegramHtmlRenderer.escape(redactAndTruncateTelegramText(esc.blockingReason, 300))}</i>")
            }
            esc.toolArgsPreview?.takeIf { it.isNotBlank() }?.let { preview ->
                val redacted = redactAndTruncateTelegramText(preview, 600)
                appendLine("<pre>${TelegramHtmlRenderer.escape(redacted)}</pre>")
            }
        }
        me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST -> {
            if (esc.question.isNotBlank()) {
                appendLine(TelegramHtmlRenderer.escape(redactTelegramDisplay(esc.question)))
            }
            esc.requestedPack?.let {
                appendLine("Pack: <code>${TelegramHtmlRenderer.escape(redactTelegramDisplay(it.wire))}</code>")
            }
            if (esc.blockingReason.isNotBlank()) {
                appendLine(TelegramHtmlRenderer.escape(redactAndTruncateTelegramText(esc.blockingReason, 300)))
            }
            esc.targetScope?.let {
                appendLine("Scope: ${TelegramHtmlRenderer.escape(redactAndTruncateTelegramText(it, 200))}")
            }
        }
        else -> {
            if (esc.question.isNotBlank()) {
                appendLine(TelegramHtmlRenderer.escape(redactTelegramDisplay(esc.question)))
            }
            if (esc.blockingReason.isNotBlank()) {
                appendLine("<i>${TelegramHtmlRenderer.escape(redactAndTruncateTelegramText(esc.blockingReason, 300))}</i>")
            }
            if (!esc.canParentAnswer) {
                appendLine("<i>This clarification requires your direct answer.</i>")
            }
            if (esc.options.isEmpty()) {
                appendLine("<i>Free-text clarifications must be answered in the app task card.</i>")
            }
        }
    }
}.trimEnd()

/** Ledger terminal status for a Telegram turn: cancellation wins, then generation failure. */
internal fun resolveTelegramLedgerStatus(
    turnCancelled: Boolean,
    hasGenerationFailure: Boolean,
): me.rerere.rikkahub.data.agentrun.AgentRunStatus = when {
    turnCancelled -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.cancelled
    hasGenerationFailure -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.failed
    else -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.succeeded
}

/** Ledger lastError for a Telegram turn, preserving the real failure cause when present. */
internal fun resolveTelegramLedgerLastError(
    turnCancelled: Boolean,
    resultFailureMessage: String?,
    generationException: Throwable?,
): String? = when {
    turnCancelled -> null
    resultFailureMessage != null -> resultFailureMessage
    generationException != null -> "${generationException::class.simpleName}: ${generationException.message.orEmpty()}"
    else -> null
}

/**
 * Pure routing decision for Telegram unified main-thread mode.
 * Routes to [MAIN_BOT_CONVERSATION_ID] whenever [unifiedMainThread] is enabled and the chat
 * has not explicitly opted into an isolated scratchpad via `/new` (in-memory or persisted).
 */
internal fun shouldRouteTelegramToMainBot(
    unifiedMainThread: Boolean,
    forcedScratchpad: Boolean,
    existingSessionKind: SessionKind?,
): Boolean {
    if (!unifiedMainThread) return false
    if (forcedScratchpad) return false
    if (existingSessionKind == SessionKind.SCRATCHPAD) return false
    return true
}

/**
 * P0-05: Pure forwarding policy deciding whether an external generation completion event
 * may be pushed to Telegram [chatId].
 *
 * Strict guarantees:
 * - In-app user turns ([TurnOrigin.APP]) are NEVER pushed to Telegram (prevents private phone chats
 *   from leaking into external Telegram threads).
 * - Direct Telegram turns ([TurnOrigin.TELEGRAM]) are already handled by [TelegramBotService.handleLlmTurn].
 * - Only background automation / task briefings ([TurnOrigin.TASK], [TurnOrigin.CRON]) are eligible.
 * - For [MAIN_BOT_CONVERSATION_ID], [unifiedMainThread] MUST still be enabled.
 * - Target [chatId] MUST currently be in [whitelist].
 */
internal fun shouldForwardCompletionToTelegram(
    event: ChatService.GenerationCompletionEvent,
    isMainBotConv: Boolean,
    unifiedMainThread: Boolean,
    chatId: Long,
    whitelist: Set<Long>,
): Boolean {
    if (whitelist.isEmpty() || chatId !in whitelist) return false
    if (isMainBotConv && !unifiedMainThread) return false
    // P0-03: Never broadcast to unrelated chats.
    // - If an explicit target chat is specified, ONLY that exact chat receives the message.
    // - If no target chat is specified (phone-initiated task), NEVER forward on MAIN_BOT_CONVERSATION_ID,
    //   and NEVER broadcast TASK completions; only dedicated per-chat CRON conversations may forward.
    if (event.telegramChatId != null && event.telegramChatId != chatId) return false
    return when (event.origin) {
        ChatService.TurnOrigin.TASK -> event.telegramChatId == chatId
        ChatService.TurnOrigin.CRON -> {
            if (isMainBotConv) event.telegramChatId == chatId else true
        }
        ChatService.TurnOrigin.APP, ChatService.TurnOrigin.TELEGRAM, ChatService.TurnOrigin.EXTERNAL -> false
    }
}

/**
 * P0-06: Resolves a local file path or `file://` URI to an existing regular [java.io.File]
 * strictly contained within one of [allowedRoots] (after canonical path resolution so `..`
 * and symlinks cannot escape into app databases, preferences, or arbitrary files).
 */
internal fun resolveLocalArtifactFile(
    uriOrPath: String?,
    allowedRoots: List<java.io.File>,
): java.io.File? {
    if (allowedRoots.isEmpty()) return null
    val raw = uriOrPath?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val candidate = when {
        raw.startsWith("file:", ignoreCase = true) -> {
            runCatching { java.io.File(java.net.URI(raw)) }.getOrNull()
                ?: java.io.File(raw.removePrefix("file://").removePrefix("file:"))
        }
        raw.contains("://") -> return null
        else -> java.io.File(raw)
    }
    if (!candidate.exists() || !candidate.isFile) return null
    val canonicalTarget = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
    val targetPath = canonicalTarget.path
    val allowed = allowedRoots.any { root ->
        val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
        val rootPath = rootCanonical.path.trimEnd(java.io.File.separatorChar)
        targetPath == rootPath || targetPath.startsWith(rootPath + java.io.File.separatorChar)
    }
    return canonicalTarget.takeIf { allowed }
}

/**
 * Degrades `<artifact id="..." />` tags in an assistant reply into Telegram-safe plain text
 * via [degradeArtifactTagsForPlainText], and extracts any referenced local media/file artifacts
 * (`IMAGE` -> photo, `VIDEO`/`FILE` -> document) whose canonical path lies inside [allowedRoots].
 */
internal suspend fun prepareTelegramReplyWithArtifacts(
    rawText: String,
    allowedRoots: List<java.io.File> = emptyList(),
    resolveArtifact: suspend (String) -> TaskArtifact?,
): PreparedTelegramReply {
    if (!rawText.contains("<artifact", ignoreCase = true)) {
        return PreparedTelegramReply(text = rawText)
    }
    val referencedIds = linkedSetOf<String>()
    degradeArtifactTagsForPlainText(rawText) { id ->
        referencedIds += id
        null
    }
    if (referencedIds.isEmpty()) {
        return PreparedTelegramReply(text = rawText)
    }
    val resolvedById = linkedMapOf<String, TaskArtifact>()
    for (id in referencedIds) {
        val artifact = runCatching { resolveArtifact(id) }.getOrNull()
        if (artifact != null) {
            resolvedById[id] = artifact
        }
    }
    val degradedText = degradeArtifactTagsForPlainText(rawText) { id -> resolvedById[id] }
    val media = buildList {
        val seenPaths = hashSetOf<String>()
        for (id in referencedIds) {
            val artifact = resolvedById[id] ?: continue
            val kind = when (artifact.type) {
                ArtifactType.IMAGE -> TelegramArtifactDeliveryKind.PHOTO
                ArtifactType.VIDEO, ArtifactType.FILE -> TelegramArtifactDeliveryKind.DOCUMENT
                ArtifactType.URL, ArtifactType.TEXT, ArtifactType.RIKKA_UI -> null
            } ?: continue
            val localFile = resolveLocalArtifactFile(artifact.uriOrPath, allowedRoots) ?: continue
            val dedupKey = localFile.path
            if (!seenPaths.add(dedupKey)) continue
            add(
                TelegramArtifactMedia(
                    artifactId = artifact.id,
                    kind = kind,
                    file = localFile,
                    caption = artifact.title.trim().ifEmpty { localFile.name }.take(1000),
                ),
            )
        }
    }
    return PreparedTelegramReply(text = degradedText, mediaAttachments = media)
}
