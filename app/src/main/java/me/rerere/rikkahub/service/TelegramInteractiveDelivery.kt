package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.telegram.TelegramEditOutcome
import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer

internal const val APPROVAL_PROMPT_DELIVERY_FAILED_TEXT: String =
    "⚠️ Could not show the tool approval prompt in Telegram. The request was cancelled — please try again or send /new."

internal const val CLARIFY_PROMPT_DELIVERY_FAILED_TEXT: String =
    "⚠️ Could not show the question prompt in Telegram. The request was cancelled — please ask again or send /new."

internal const val CLARIFY_ABANDONED_BY_NEW_MESSAGE_TEXT: String =
    "⚠️ The previous question was cancelled. Please resend your message."

internal enum class TelegramIncomingClarifyAction {
    ContinueNewTurn,
    ResolveTextAnswer,
    AbandonPendingClarify,
}

/** Decides how an inbound non-command message interacts with a pending clarify prompt. */
internal fun decideTelegramIncomingClarifyAction(
    chatId: Long,
    text: String,
    pending: Map<String, ClarifyPending>,
): TelegramIncomingClarifyAction {
    val chatEntries = pending.values.filter { it.chatId == chatId }
    if (chatEntries.isEmpty()) return TelegramIncomingClarifyAction.ContinueNewTurn
    if (text.isNotBlank() && chatEntries.any { it.awaitingText }) {
        return TelegramIncomingClarifyAction.ResolveTextAnswer
    }
    return TelegramIncomingClarifyAction.AbandonPendingClarify
}

/** Only an owned, still-pending ask_user tool may be cancelled when a clarify is abandoned; a
 * phone-owned shared turn or shutdown cleanup must not create a new resume job. */
internal fun shouldCancelClarifyPendingTool(
    cancelPendingTools: Boolean,
    shuttingDown: Boolean,
    isPending: Boolean,
): Boolean = cancelPendingTools && !shuttingDown && isPending

/** Revalidation used after clarify callback/text suspends so `/new` (entry removal, mapping
 * deletion, epoch bump) cannot let a stale callback send orphan prompts or resume generation. */
internal fun isClarifyEntryStillCurrent(
    entry: ClarifyPending,
    pending: Map<String, ClarifyPending>,
    callbackChatId: Long,
    mappingConversationId: String?,
    resumeAllowed: Boolean,
): Boolean = resumeAllowed &&
    entry.chatId == callbackChatId &&
    pending[entry.toolCallId] === entry &&
    mappingConversationId == entry.convId.toString()

internal sealed interface TelegramPromptDelivery {
    data class Delivered(val messageId: Long) : TelegramPromptDelivery
    data class Failed(val error: Throwable?) : TelegramPromptDelivery
}

internal fun extractTelegramMessageId(response: JsonObject?): Long? =
    (response?.get("message_id") as? JsonPrimitive)?.longOrNull

/**
 * Send an interactive prompt message and report whether Telegram assigned it a message id.
 * A missing/non-numeric message_id is treated as a delivery failure (never as success):
 * leaving a pending approval/clarify waiting on a card that was never sent would hang the turn.
 */
internal suspend fun deliverTelegramPromptMessage(
    send: suspend () -> JsonObject?,
): TelegramPromptDelivery {
    val response = try {
        send()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        return TelegramPromptDelivery.Failed(t)
    }
    val messageId = extractTelegramMessageId(response)
    return if (messageId != null) {
        TelegramPromptDelivery.Delivered(messageId)
    } else {
        TelegramPromptDelivery.Failed(null)
    }
}

/**
 * Failure cleanup for an approval or clarify prompt that could not be delivered:
 *  - always revoke any short callback token that may have been minted,
 *  - if the actor is still authorized, tell the user what happened and cancel the pending
 *    tool so the turn cannot wait forever for a button that does not exist.
 */
internal suspend fun cleanupFailedInteractivePrompt(
    authorized: suspend () -> Boolean,
    cleanupToken: () -> Unit,
    notifyUser: suspend () -> Unit,
    cancelPendingTool: suspend () -> Unit,
    claimPending: () -> Boolean = { true },
): Boolean {
    // Authorization may itself depend on the pending entry. Check it before removal, then
    // claim by identity so a stale sender cannot cancel a replacement or revoke its token.
    val stillAuthorized = try {
        authorized()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
    if (!claimPending()) return false
    cleanupToken()
    if (!stillAuthorized) return false
    try {
        notifyUser()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        // Best effort; still cancel the pending tool so the turn cannot hang.
    }
    try {
        cancelPendingTool()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return false
    }
    return true
}

/**
 * Applies the result of sending a clarify question: on Delivered, re-check authorization and
 * delete the orphan message (returning false) if the actor was revoked/shut down while the
 * send was in flight; otherwise record the message id and return true. Failed delivery clears
 * awaiting state and returns false.
 */
internal suspend fun handleTelegramClarifyQuestionDelivery(
    delivery: TelegramPromptDelivery,
    authorized: suspend () -> Boolean,
    deleteOrphanMessage: suspend (Long) -> Unit,
    onDelivered: (Long) -> Unit,
    onFailed: (TelegramPromptDelivery.Failed) -> Unit,
    onRevoked: () -> Unit = {},
): Boolean = when (delivery) {
    is TelegramPromptDelivery.Delivered -> {
        if (!authorized()) {
            try {
                deleteOrphanMessage(delivery.messageId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best-effort orphan cleanup.
            }
            onRevoked()
            false
        } else {
            onDelivered(delivery.messageId)
            true
        }
    }
    is TelegramPromptDelivery.Failed -> {
        onFailed(delivery)
        false
    }
}

/**
 * Applies the result of the clarify "type your own answer" prompt. On Delivered + revoked,
 * deletes the orphan prompt and drops the pending entry/token without enabling text capture;
 * on Delivered + authorized flips awaitingText=true; on Failed rolls awaitingText back to
 * false, removes pending/token, and cancels the pending ask_user tool (when still authorized).
 */
internal suspend fun applyTelegramClarifyTextPromptResult(
    delivery: TelegramPromptDelivery,
    authorized: suspend () -> Boolean,
    deleteMessage: suspend (Long) -> Unit,
    setAwaitingText: (Boolean) -> Unit,
    removePending: () -> Boolean,
    cleanupToken: () -> Unit,
    notifyUser: suspend () -> Unit,
    cancelPendingTool: suspend () -> Unit,
    onFailure: (TelegramPromptDelivery.Failed) -> Unit = {},
): Boolean = when (delivery) {
    is TelegramPromptDelivery.Delivered -> {
        if (!authorized()) {
            try {
                deleteMessage(delivery.messageId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best-effort orphan cleanup.
            }
            setAwaitingText(false)
            if (removePending()) cleanupToken()
            false
        } else {
            setAwaitingText(true)
            true
        }
    }
    is TelegramPromptDelivery.Failed -> {
        setAwaitingText(false)
        onFailure(delivery)
        cleanupFailedInteractivePrompt(
            authorized = authorized,
            claimPending = removePending,
            cleanupToken = cleanupToken,
            notifyUser = notifyUser,
            cancelPendingTool = cancelPendingTool,
        )
        false
    }
}

internal enum class TelegramFinalDeliveryOutcome {
    EDITED,
    NOT_MODIFIED,
    RESENT,
    FAILED,
}

/**
 * Final reply delivery with placeholder fallback:
 *  1. Edit the streaming placeholder as Telegram HTML.
 *  2. If HTML is rejected, retry the same placeholder as plain text.
 *  3. If editing still fails (deleted placeholder, 48h edit window, 403/429/network error,
 *     message_too_long, ...), delete the placeholder and send the reply via [sendChunked].
 *
 * "message is not modified" is a success: the requested text is already displayed, so we
 * must not send a duplicate copy.
 */
internal suspend fun deliverFinalReplyWithPlaceholderFallback(
    placeholderId: Long,
    finalReply: String,
    editMessage: suspend (messageId: Long, text: String, parseMode: String?) -> TelegramEditOutcome?,
    deleteMessage: suspend (messageId: Long) -> Boolean,
    sendChunked: suspend (text: String) -> Boolean,
): TelegramFinalDeliveryOutcome {
    val html = runCatching { TelegramHtmlRenderer.render(finalReply) }
        .getOrElse { TelegramHtmlRenderer.escape(finalReply) }

    val htmlOutcome = attemptTelegramEdit(placeholderId, html, "HTML", editMessage)
    if (htmlOutcome is TelegramEditOutcome.Edited) return TelegramFinalDeliveryOutcome.EDITED
    if (htmlOutcome == TelegramEditOutcome.NotModified) return TelegramFinalDeliveryOutcome.NOT_MODIFIED

    val plainText = runCatching { TelegramHtmlRenderer.stripHtml(html) }
        .getOrElse { finalReply }
        .ifBlank { finalReply }
    val plainOutcome = attemptTelegramEdit(placeholderId, plainText, null, editMessage)
    if (plainOutcome is TelegramEditOutcome.Edited) return TelegramFinalDeliveryOutcome.EDITED
    if (plainOutcome == TelegramEditOutcome.NotModified) return TelegramFinalDeliveryOutcome.NOT_MODIFIED

    try {
        deleteMessage(placeholderId)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        // Best effort: deleted/expired placeholders may refuse deletion; still deliver the reply.
    }

    val resent = try {
        sendChunked(finalReply)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
    return if (resent) TelegramFinalDeliveryOutcome.RESENT else TelegramFinalDeliveryOutcome.FAILED
}

private suspend fun attemptTelegramEdit(
    placeholderId: Long,
    text: String,
    parseMode: String?,
    editMessage: suspend (messageId: Long, text: String, parseMode: String?) -> TelegramEditOutcome?,
): TelegramEditOutcome? = try {
    editMessage(placeholderId, text, parseMode)
} catch (e: CancellationException) {
    throw e
} catch (_: Throwable) {
    null
}
