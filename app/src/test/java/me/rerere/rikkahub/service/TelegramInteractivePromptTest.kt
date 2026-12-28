package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.service.TelegramBotService.Companion.ApprovalPromptRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-09 failure cleanup: a prompt send that Telegram rejects (or that returns no
 * message_id) must revoke its short callback token and cancel the pending tool / notify
 * the user instead of leaving the turn parked forever. Unauthorized actors get no message.
 */
class TelegramInteractivePromptTest {

    @After
    fun tearDown() {
        TelegramCallbackTokenRegistry.clear()
    }

    @Test
    fun `delivered message id is parsed from response`() = runBlocking {
        val delivery = deliverTelegramPromptMessage {
            buildJsonObject { put("message_id", 1234L) }
        }
        assertTrue(delivery is TelegramPromptDelivery.Delivered)
        assertEquals(1234L, (delivery as TelegramPromptDelivery.Delivered).messageId)
    }

    @Test
    fun `missing or non-numeric message id is a failure`() = runBlocking {
        val missing = deliverTelegramPromptMessage { buildJsonObject { } }
        assertTrue(missing is TelegramPromptDelivery.Failed)

        val wrongType = deliverTelegramPromptMessage {
            buildJsonObject { put("message_id", buildJsonObject { put("nested", 1) }) }
        }
        assertTrue(wrongType is TelegramPromptDelivery.Failed)
        assertNull((wrongType as TelegramPromptDelivery.Failed).error)
    }

    @Test
    fun `send exception is captured as failure`() = runBlocking {
        val delivery = deliverTelegramPromptMessage {
            throw IllegalStateException("telegram rejected keyboard")
        }
        assertTrue(delivery is TelegramPromptDelivery.Failed)
        assertEquals(
            "telegram rejected keyboard",
            (delivery as TelegramPromptDelivery.Failed).error?.message,
        )
    }

    @Test
    fun `cleanup removes token notifies user and cancels pending tool`() = runBlocking {
        var tokenRemoved = false
        var notified = false
        var cancelled = false
        val result = cleanupFailedInteractivePrompt(
            authorized = { true },
            cleanupToken = { tokenRemoved = true },
            notifyUser = {
                notified = true
                assertTrue(APPROVAL_PROMPT_DELIVERY_FAILED_TEXT.contains("cancelled"))
            },
            cancelPendingTool = { cancelled = true },
        )
        assertTrue(result)
        assertTrue(tokenRemoved)
        assertTrue(notified)
        assertTrue(cancelled)
    }

    @Test
    fun `cleanup revokes token but does not notify unauthorized actor`() = runBlocking {
        var tokenRemoved = false
        var notified = false
        var cancelled = false
        val result = cleanupFailedInteractivePrompt(
            authorized = { false },
            cleanupToken = { tokenRemoved = true },
            notifyUser = { notified = true },
            cancelPendingTool = { cancelled = true },
        )
        assertFalse(result)
        assertTrue(tokenRemoved)
        assertFalse("unauthorized/revoked chat must not receive a new message", notified)
        assertFalse("unauthorized cleanup must not resume/mutate pending approval", cancelled)
    }

    @Test
    fun `cleanup still cancels pending tool when user notice fails`() = runBlocking {
        var cancelled = false
        val result = cleanupFailedInteractivePrompt(
            authorized = { true },
            cleanupToken = {},
            notifyUser = { throw IllegalStateException("send failed too") },
            cancelPendingTool = { cancelled = true },
        )
        assertTrue(result)
        assertTrue(cancelled)
    }

    @Test
    fun `failed prompt flow clears short token so stale button is expired`() = runBlocking {
        val longId = "call_" + "z".repeat(90)
        val keyboard = buildApprovalKeyboard(longId, "workspace_shell")
        val callback = keyboard.toString()
        val tokenRef = Regex("""apv:1:(~[a-z0-9]+)""").find(callback)?.groupValues?.get(1)
        assertNotNull("expected short token in keyboard: $callback", tokenRef)
        assertEquals(longId, TelegramCallbackTokenRegistry.resolve(tokenRef!!))
        // Simulate send failure cleanup.
        val result = cleanupFailedInteractivePrompt(
            authorized = { true },
            cleanupToken = {
                TelegramCallbackTokenRegistry.removeForToolCall(longId)
                ApprovalPromptRegistry.clear(longId)
            },
            notifyUser = {},
            cancelPendingTool = {},
        )
        assertTrue(result)
        assertEquals(0, TelegramCallbackTokenRegistry.count())
        assertNull(TelegramCallbackTokenRegistry.resolve(tokenRef))
        assertNull("stale button must resolve as expired", parseApprovalCallbackData("apv:1:$tokenRef"))
    }

    @Test
    fun `clarify and approval handlers clean tokens cancel expired prompts and rollback text mode`() {
        val source = listOf(
            java.io.File("src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt"),
            java.io.File("app/src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("could not locate TelegramBotService.kt")

        val clarifyStart = source.indexOf("private suspend fun handleClarifyCallback(")
        val clarifyEnd = source.indexOf("private fun extractApprovalCallbackRef", clarifyStart)
        assertTrue("could not locate handleClarifyCallback", clarifyStart >= 0 && clarifyEnd > clarifyStart)
        val clarifyBody = source.substring(clarifyStart, clarifyEnd)
        assertTrue("expired clarify callbacks must clean pending", clarifyBody.contains("cleanupExpiredClarifyCallback(cq)"))
        assertTrue("clarify text prompt must use delivery result", clarifyBody.contains("deliverTelegramPromptMessage"))
        assertTrue("clarify text mode must reset awaitingText before send", clarifyBody.contains("entry.awaitingText = false"))
        assertTrue("clarify text mode sets awaitingText only after delivery", clarifyBody.contains("entry.awaitingText = true"))
        assertTrue("failed clarify delivery must cancel pending tool", clarifyBody.contains("cancelPendingTool ="))

        val cleanupStart = source.indexOf("private suspend fun cleanupExpiredClarifyCallback(")
        val cleanupEnd = source.indexOf("private suspend fun tryResolveClarifyText", cleanupStart)
        assertTrue("could not locate cleanupExpiredClarifyCallback", cleanupStart >= 0 && cleanupEnd > cleanupStart)
        val cleanupBody = source.substring(cleanupStart, cleanupEnd)
        assertTrue(cleanupBody.contains("chatService.handleToolApproval("))
        assertTrue(cleanupBody.contains("TelegramCallbackTokenRegistry.removeForToolCall"))

        val sendStart = source.indexOf("private suspend fun sendClarifyQuestion(")
        val sendEnd = source.indexOf("private suspend fun handleClarifyCallback", sendStart)
        assertTrue("could not locate sendClarifyQuestion", sendStart >= 0 && sendEnd > sendStart)
        val sendBody = source.substring(sendStart, sendEnd)
        assertTrue(
            "clarify delivery must delete orphan message if revoked",
            sendBody.contains("client.deleteMessage(entry.chatId, delivery.messageId)"),
        )

        val callbackStart = source.indexOf("private suspend fun handleCallbackQuery(")
        val callbackEnd = source.indexOf("companion object", callbackStart)
        assertTrue("could not locate handleCallbackQuery", callbackStart >= 0 && callbackEnd > callbackStart)
        val callbackBody = source.substring(callbackStart, callbackEnd)
        assertTrue(callbackBody.contains("cleanupExpiredApprovalCallback(cq)"))
        assertTrue(callbackBody.contains("TelegramCallbackTokenRegistry.removeForToolCall(toolCallId)"))

        val approvalCleanupStart = source.indexOf("private suspend fun cleanupExpiredApprovalCallback(")
        val approvalCleanupEnd = source.indexOf("private suspend fun cleanupExpiredClarifyCallback", approvalCleanupStart)
        assertTrue(approvalCleanupStart >= 0 && approvalCleanupEnd > approvalCleanupStart)
        assertTrue(
            source.substring(approvalCleanupStart, approvalCleanupEnd).contains("chatService.handleToolApproval("),
        )
    }
}
