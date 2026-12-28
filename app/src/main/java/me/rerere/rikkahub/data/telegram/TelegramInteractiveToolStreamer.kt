package me.rerere.rikkahub.data.telegram

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.InteractiveToolStreamer
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyConfig
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyGuard
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyVerdict
import me.rerere.rikkahub.data.preferences.ScreenSafetyPreferences
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.service.RikkaAccessibilityService
import java.io.File
import java.io.FileOutputStream

private const val TAG = "TelegramInteractiveStreamer"
private const val STREAM_DIR = "interactive-stream"
private const val MAX_CACHED_FILES = 20

/**
 * Per-conversation count of screenshots auto-streamed during the current turn. The Telegram
 * turn reads this at finalization: when it's >0, the final answer is posted as a fresh message
 * at the BOTTOM (below the streamed photos) instead of edited back into the top placeholder, so
 * the user doesn't have to scroll up past the photos to read it. Reset at the start of a turn.
 * Keyed by conversation-id string to avoid coupling to a specific UUID type across modules.
 */
object TelegramStreamSignal {
    private val counts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    fun noteScreenshot(conversationId: String) {
        counts.getOrPut(conversationId) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
    }

    fun count(conversationId: String): Int = counts[conversationId]?.get() ?: 0

    fun reset(conversationId: String) {
        counts.remove(conversationId)
    }
}

/**
 * [InteractiveToolStreamer] implementation that captures the real device screen via
 * [RikkaAccessibilityService] and sends the PNG to the originating Telegram chat.
 *
 * Flow:
 *  1. Guard: non-headless invocations bail immediately (no-op).
 *  2. Resolve the destination chat using the live config and current mapping: the bot must be
 *     usable (enabled + token) and the chat authorized (private chat whitelisted, or a group
 *     with an active whitelisted sender). Prefer the active turn's exact chat id over a single
 *     mapping row so multi-chat conversations never stream to the wrong chat. Fail closed on
 *     read errors, missing mappings, or missing authorization.
 *  3. Settle delay, then reload [ScreenSafetyPreferences] and evaluate the live active screen
 *     through [ScreenSafetyGuard]. Protected apps, sensitive fields, keyguard, unknown
 *     foreground, unreadable trees, missing service, or config errors all fail closed: no
 *     capture, no cache write, no sendPhoto, no screen/node content logged.
 *  4. Capture the screen using the live AccessibilityService.
 *  5. Re-run the safety config read + active-screen evaluation immediately before writing the
 *     cache/sending (closes the delay/capture race window); deny recycles the bitmap.
 *  6. Write PNG to [cacheDir]/interactive-stream/, capping the directory at
 *     [MAX_CACHED_FILES] oldest-first, and POST via [TelegramBotClient.sendPhoto].
 *
 * Every step is best-effort: exceptions are logged and swallowed. A missed screenshot
 * does NOT fail the originating tool.
 */
class TelegramInteractiveToolStreamer internal constructor(
    private val context: Context,
    private val client: TelegramBotClient,
    private val chatRepo: TelegramChatRepository,
    private val prefs: TelegramBotPreferences,
    private val screenSafetyPreferences: ScreenSafetyPreferences,
    private val activeSenderTracker: TelegramActiveSenderTracker = TelegramActiveSenderTracker(),
) : InteractiveToolStreamer {

    private val core: TelegramScreenStreamCore<Bitmap> = TelegramScreenStreamCore(
        streamScreenshotsEnabled = { prefs.current().streamScreenshots },
        resolveChatId = { convId -> resolveAuthorizedStreamChatId(convId) },
        loadSafetyConfig = { screenSafetyPreferences.current() },
        evaluateActiveScreen = { config, toolName -> evaluateLiveScreenSafety(config, toolName) },
        capture = { captureScreenOrNull() },
        recycle = { bitmap -> bitmap.recycle() },
        writeCache = { bitmap, label -> writeToCacheOrNull(bitmap, label) },
        sendPhoto = { chatId, file, caption -> client.sendPhoto(chatId, file, caption) },
        onBlocked = { verdict ->
            ScreenSafetyGuard.recordBlock(TELEGRAM_STREAM_TOOL_NAME, verdict)
            Log.d(TAG, "streamIfHeadless: blocked by screen safety reason=${verdict.reason}")
        },
        onStreamed = { convId -> TelegramStreamSignal.noteScreenshot(convId) },
        logInfo = { message -> Log.i(TAG, message) },
        logWarn = { message, t -> if (t != null) Log.w(TAG, message, t) else Log.w(TAG, message) },
        logDebug = { message -> Log.d(TAG, message) },
        authorizeSend = { convId, chatId -> resolveAuthorizedStreamChatId(convId) == chatId },
    )

    private suspend fun resolveAuthorizedStreamChatId(conversationId: String): Long? =
        resolveAuthorizedTelegramScreenChatId(
            conversationId = conversationId,
            loadConfig = { prefs.current() },
            lookupActiveTurnChatId = { id -> lookupActiveTurnTelegramChatId(id) },
            lookupMappedChatIds = { id -> chatRepo.listByConversationId(id).map { it.chatId } },
            activeSendersForChat = { chatId -> activeSenderTracker.sendersFor(chatId) },
        )

    private fun lookupActiveTurnTelegramChatId(conversationId: String): Long? {
        val uuid = runCatching { kotlin.uuid.Uuid.parse(conversationId) }.getOrNull() ?: return null
        val chatService = runCatching {
            org.koin.core.context.GlobalContext.get()
                .get<me.rerere.rikkahub.service.ChatService>()
        }.getOrNull() ?: return null
        return chatService.activeTurnRouting(uuid).first
    }

    override suspend fun streamIfHeadless(
        invocationContext: ToolInvocationContext?,
        actionLabel: String,
    ) = core.streamIfHeadless(invocationContext, actionLabel)

    private fun evaluateLiveScreenSafety(
        config: ScreenSafetyConfig,
        toolName: String,
    ): ScreenStreamSafetyEvaluation {
        val svc = me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle.activeService()
            ?: return ScreenStreamSafetyEvaluation.ServiceUnavailable
        return try {
            when (val verdict = ScreenSafetyGuard.evaluateActiveScreen(svc, toolName, config)) {
                ScreenSafetyVerdict.Allow -> ScreenStreamSafetyEvaluation.Safe
                is ScreenSafetyVerdict.Deny -> ScreenStreamSafetyEvaluation.Blocked(verdict)
            }
        } catch (_: Throwable) {
            ScreenStreamSafetyEvaluation.Blocked(
                ScreenSafetyVerdict.Deny(
                    reason = "safety_check_failed",
                    category = "guard_error",
                    packageName = null,
                    toolName = toolName,
                )
            )
        }
    }

    // -----------------------------------------------------------------------------------------
    // Screen capture
    // -----------------------------------------------------------------------------------------

    private suspend fun captureScreenOrNull(): Bitmap? {
        return runCatching {
            val svc = me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle.activeService()
                ?: return null
            val outcome = svc.captureScreenshot(displayId = 0)
            when (outcome) {
                is RikkaAccessibilityService.ScreenshotOutcome.Success -> outcome.bitmap
                is RikkaAccessibilityService.ScreenshotOutcome.Failure -> {
                    Log.d(TAG, "captureScreenOrNull: capture failed: ${outcome.reason}")
                    null
                }
            }
        }.getOrElse {
            Log.w(TAG, "captureScreenOrNull: exception during capture", it)
            null
        }
    }

    // -----------------------------------------------------------------------------------------
    // Cache write + sweep
    // -----------------------------------------------------------------------------------------

    private fun writeToCacheOrNull(bitmap: Bitmap, label: String): File? {
        return runCatching {
            val dir = File(context.cacheDir, STREAM_DIR).apply { mkdirs() }
            sweepCache(dir)
            val ts = System.currentTimeMillis()
            val safe = label.take(30).replace(Regex("[^A-Za-z0-9_\\-]"), "_")
            val file = File(dir, "${ts}_${safe}.png")
            FileOutputStream(file).use { os ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)
            }
            file
        }.getOrElse {
            Log.w(TAG, "writeToCacheOrNull: write failed", it)
            null
        }
    }

    /**
     * Keep at most [MAX_CACHED_FILES] files in the interactive-stream cache dir, removing
     * the oldest by last-modified time when the cap is exceeded.
     */
    private fun sweepCache(dir: File) {
        runCatching {
            val files = dir.listFiles() ?: return
            if (files.size <= MAX_CACHED_FILES) return
            files.sortedBy { it.lastModified() }
                .take(files.size - MAX_CACHED_FILES)
                .forEach { it.delete() }
        }.onFailure { Log.w(TAG, "sweepCache: sweep failed", it) }
    }
}
