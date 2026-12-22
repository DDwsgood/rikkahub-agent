package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeLockHandoffPolicyTest {

    @Test
    fun `keepalive retains its lock unless Telegram is running AND holding its poll lock`() {
        assertTrue(AgentKeepaliveService.shouldKeepaliveHoldWakeLock(telegramRunning = false, telegramHolding = false))
        assertTrue(AgentKeepaliveService.shouldKeepaliveHoldWakeLock(telegramRunning = true, telegramHolding = false))
        assertFalse(AgentKeepaliveService.shouldKeepaliveHoldWakeLock(telegramRunning = true, telegramHolding = true))
        assertTrue(AgentKeepaliveService.shouldKeepaliveHoldWakeLock(telegramRunning = false, telegramHolding = true))
    }

    @Test
    fun `Telegram continuous wake lock timeout outlives maximum backoff`() {
        // Max backoff is 120s; the continuous poll lock must remain valid across it.
        assertTrue(TelegramBotService.WAKELOCK_HOLD_TIMEOUT_MS > 120_000L + 30_000L)
    }

    @Test
    fun `chat generation foreground service tracks latest active conversation for deep link`() {
        val a = "test-conv-a-${System.nanoTime()}"
        val b = "test-conv-b-${System.nanoTime()}"
        ChatGenerationForegroundService.attachConversation(a)
        assertEquals(a, ChatGenerationForegroundService.latestActiveConversation())
        ChatGenerationForegroundService.attachConversation(b)
        assertEquals(b, ChatGenerationForegroundService.latestActiveConversation())
        ChatGenerationForegroundService.detachConversation(b)
        assertEquals(a, ChatGenerationForegroundService.latestActiveConversation())
        ChatGenerationForegroundService.detachConversation(a)
        assertNull(ChatGenerationForegroundService.latestActiveConversation())
    }
}
