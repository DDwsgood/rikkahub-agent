package me.rerere.rikkahub.data.telegram

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyConfig
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyGuard
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyVerdict
import java.io.File

internal const val TELEGRAM_STREAM_TOOL_NAME = "screenshot_stream"
internal const val MAX_STREAM_CAPTION_CHARS = 1024
internal const val SCREEN_STREAM_SETTLE_MS = 900L

internal sealed class ScreenStreamSafetyEvaluation {
    data object Safe : ScreenStreamSafetyEvaluation()
    data object ServiceUnavailable : ScreenStreamSafetyEvaluation()
    data class Blocked(val verdict: ScreenSafetyVerdict.Deny) : ScreenStreamSafetyEvaluation()
}

/**
 * JVM-testable core of the Telegram headless screenshot streamer.
 *
 * Safety contract: after the settle delay and again just before cache-write/send, reload the
 * screen-safety config and evaluate the live active screen. Any protected app, sensitive
 * field, keyguard, unknown foreground, unreadable tree, unavailable service, or config /
 * evaluation exception skips capture/send fail-closed. Nothing about the screen (text, node
 * details, hints, view ids) is logged or recorded; blocked checks call [onBlocked] with the
 * structured verdict only.
 */
internal class TelegramScreenStreamCore<C : Any>(
    private val streamScreenshotsEnabled: suspend () -> Boolean,
    private val resolveChatId: suspend (conversationId: String) -> Long?,
    private val settleDelay: suspend () -> Unit = { delay(SCREEN_STREAM_SETTLE_MS) },
    private val loadSafetyConfig: suspend () -> ScreenSafetyConfig,
    private val evaluateActiveScreen: suspend (config: ScreenSafetyConfig, toolName: String) -> ScreenStreamSafetyEvaluation,
    private val capture: suspend () -> C?,
    private val recycle: (C) -> Unit,
    private val writeCache: (C, String) -> File?,
    private val sendPhoto: suspend (chatId: Long, file: File, caption: String) -> Unit,
    private val onBlocked: (ScreenSafetyVerdict.Deny) -> Unit,
    private val onStreamed: (conversationId: String) -> Unit,
    private val logInfo: (String) -> Unit = {},
    private val logWarn: (String, Throwable?) -> Unit = { _, _ -> },
    private val logDebug: (String) -> Unit = {},
    private val authorizeSend: suspend (conversationId: String, chatId: Long) -> Boolean = { _, _ -> true },
) {
    suspend fun streamIfHeadless(
        invocationContext: ToolInvocationContext?,
        actionLabel: String,
    ) {
        if (invocationContext == null || !invocationContext.isHeadless) return

        val enabled = try {
            streamScreenshotsEnabled()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            // Fail closed: a failed preference read must never enable outbound screenshots.
            logWarn("streamIfHeadless: stream toggle read failed", t)
            false
        }
        if (!enabled) return

        val convId = invocationContext.callerConversationId ?: return
        val chatId = try {
            resolveChatId(convId)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            logWarn("streamIfHeadless: chat lookup failed", t)
            null
        } ?: return

        settleDelay()

        // Safety gate 1: after the settle delay, before touching the capture API.
        when (val pre = evaluateSafety(TELEGRAM_STREAM_TOOL_NAME)) {
            is ScreenStreamSafetyEvaluation.Blocked -> {
                onBlocked(pre.verdict)
                logDebug("streamIfHeadless: skipped before capture reason=${pre.verdict.reason}")
                return
            }
            ScreenStreamSafetyEvaluation.ServiceUnavailable -> {
                logDebug("streamIfHeadless: skipped, accessibility service unavailable")
                return
            }
            ScreenStreamSafetyEvaluation.Safe -> Unit
        }

        val captured = try {
            capture()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            logWarn("streamIfHeadless: capture threw", t)
            null
        } ?: run {
            logDebug("streamIfHeadless: no screenshot available")
            return
        }

        // Safety gate 2: right before writing cache / sending, closing the delay/capture race.
        when (val post = evaluateSafety(TELEGRAM_STREAM_TOOL_NAME)) {
            is ScreenStreamSafetyEvaluation.Blocked -> {
                onBlocked(post.verdict)
                safeRecycle(captured)
                logDebug("streamIfHeadless: skipped before send reason=${post.verdict.reason}")
                return
            }
            ScreenStreamSafetyEvaluation.ServiceUnavailable -> {
                safeRecycle(captured)
                logDebug("streamIfHeadless: skipped before send, accessibility service unavailable")
                return
            }
            ScreenStreamSafetyEvaluation.Safe -> Unit
        }

        val file = writeCache(captured, actionLabel) ?: run {
            safeRecycle(captured)
            logWarn("streamIfHeadless: failed to write screenshot to cache", null)
            return
        }
        safeRecycle(captured)

        val stillAuthorized = try {
            authorizeSend(convId, chatId)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            logWarn("streamIfHeadless: destination authorization check failed", t)
            false
        }
        if (!stillAuthorized) {
            logDebug("streamIfHeadless: destination authorization revoked before send")
            return
        }

        try {
            sendPhoto(chatId, file, buildCaption(actionLabel))
            onStreamed(convId)
            logInfo("streamIfHeadless: posted screenshot to chat=${chatId}")
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            logWarn("streamIfHeadless: sendPhoto failed", t)
        }
    }

    private suspend fun evaluateSafety(toolName: String): ScreenStreamSafetyEvaluation {
        val config = try {
            val raw = loadSafetyConfig()
            ScreenSafetyConfig(
                enabled = raw.enabled,
                customProtectedPackages = raw.customProtectedPackages
                    .mapNotNull { ScreenSafetyGuard.normalizePackageName(it) }
                    .toSet(),
            )
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            // A configuration read failure itself fails closed in the streamer: skip the
            // capture rather than risk streaming with a stale/defaulted allow decision.
            return ScreenStreamSafetyEvaluation.Blocked(
                ScreenSafetyVerdict.Deny(
                    reason = "safety_check_failed",
                    category = "guard_error",
                    packageName = null,
                    toolName = toolName,
                )
            )
        }
        return try {
            evaluateActiveScreen(config, toolName)
        } catch (c: CancellationException) {
            throw c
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

    private fun safeRecycle(captured: C) {
        runCatching { recycle(captured) }
    }

    internal fun buildCaption(actionLabel: String): String =
        if (actionLabel.length <= MAX_STREAM_CAPTION_CHARS) actionLabel
        else actionLabel.substring(0, MAX_STREAM_CAPTION_CHARS - 1) + "…"
}

/**
 * Resolves the destination chat for an auto-streamed screenshot using live config and mapping
 * state. Prefers the active Telegram turn's exact chat id (multi-chat conversations can have
 * several mappings), and fails closed on read errors, disabled/blank-token configs, revoked
 * whitelist/active-sender authorization, missing mappings, or ambiguous fallback mappings.
 */
internal suspend fun resolveAuthorizedTelegramScreenChatId(
    conversationId: String,
    loadConfig: suspend () -> TelegramBotConfig,
    lookupActiveTurnChatId: suspend (conversationId: String) -> Long?,
    lookupMappedChatIds: suspend (conversationId: String) -> List<Long>,
    activeSendersForChat: (Long) -> Set<Long>,
): Long? {
    val cfg = try {
        loadConfig()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        return null
    }
    if (!cfg.isUsable) return null

    val mappedChatIds = try {
        lookupMappedChatIds(conversationId).distinct()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        return null
    }
    if (mappedChatIds.isEmpty()) return null

    val activeChatId = try {
        lookupActiveTurnChatId(conversationId)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        null
    }
    if (activeChatId != null) {
        // The active turn's exact chat must still have a valid mapping and live authorization.
        if (activeChatId !in mappedChatIds) return null
        return activeChatId.takeIf {
            isTelegramScreenStreamChatAuthorized(cfg, it, activeSendersForChat(it))
        }
    }

    // Fallback: only route when the conversation has a single unambiguous mapping.
    if (mappedChatIds.size != 1) return null
    val chatId = mappedChatIds.single()
    return chatId.takeIf {
        isTelegramScreenStreamChatAuthorized(cfg, it, activeSendersForChat(it))
    }
}
