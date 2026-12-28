package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.resolveTelegramNotificationForwardChatId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val TEST_TELEGRAM_TOKEN = "123456789:TEST_TOKEN_SECRET_abcdef"

/**
 * P1-11/P2-16 notification forwarding boundary: only forward when the bot is usable
 * (enabled + non-blank token), the package is whitelisted, and the default chat is still in
 * the Telegram whitelist. Revoking the chat must stop forwarding even if defaultChatId is
 * left configured.
 */
class TelegramNotificationForwardGuardTest {

    private val packages = setOf("com.example.chat", "com.example.sms")

    private fun cfg(
        tokenValue: String = TEST_TELEGRAM_TOKEN,
        enabled: Boolean = true,
        defaultChatId: Long? = 42L,
        whitelist: Set<Long> = setOf(42L),
    ) = TelegramBotConfig(
        token = tokenValue,
        enabled = enabled,
        defaultChatId = defaultChatId,
        whitelist = whitelist,
    )

    @Test
    fun `usable bot with whitelisted package and whitelisted default chat forwards`() {
        assertEquals(42L, resolveTelegramNotificationForwardChatId(cfg(), "com.example.chat", packages))
        assertEquals(
            -100123L,
            resolveTelegramNotificationForwardChatId(
                cfg(defaultChatId = -100123L, whitelist = setOf(-100123L)),
                "com.example.chat",
                packages,
            ),
        )
    }

    @Test
    fun `disabled bot or blank token never forwards`() {
        assertNull(resolveTelegramNotificationForwardChatId(cfg(enabled = false), "com.example.chat", packages))
        assertNull(resolveTelegramNotificationForwardChatId(cfg(tokenValue = ""), "com.example.chat", packages))
        assertNull(resolveTelegramNotificationForwardChatId(cfg(tokenValue = "   "), "com.example.chat", packages))
        assertNull(resolveTelegramNotificationForwardChatId(null, "com.example.chat", packages))
    }

    @Test
    fun `revoking default chat from whitelist stops notification forwarding`() {
        val revoked = cfg(defaultChatId = 42L, whitelist = setOf(99L))
        assertNull(resolveTelegramNotificationForwardChatId(revoked, "com.example.chat", packages))
        assertNull(resolveTelegramNotificationForwardChatId(cfg(defaultChatId = 42L, whitelist = emptySet()), "com.example.chat", packages))
        assertNull(resolveTelegramNotificationForwardChatId(cfg(defaultChatId = null), "com.example.chat", packages))
    }

    @Test
    fun `non-whitelisted package is never forwarded`() {
        assertNull(resolveTelegramNotificationForwardChatId(cfg(), "com.example.bank", packages))
        assertNull(resolveTelegramNotificationForwardChatId(cfg(), "com.example.chat", emptySet()))
    }
}
