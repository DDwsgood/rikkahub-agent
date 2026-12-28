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
}
