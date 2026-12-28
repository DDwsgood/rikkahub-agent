package me.rerere.rikkahub.data.telegram

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1-1 screenshot stream live authorization:
 *  - resolveChatId reads live config and requires usable (enabled + token) + whitelist/active
 *    sender authorization (group chat id alone is never enough)
 *  - fail-closed on config read exceptions, missing/multiple mappings, and unauthorized targets
 *  - prefer the active turn's exact chat id over a single mapping row
 *  - revalidate destination immediately before sendPhoto
 */
class TelegramScreenStreamLiveAuthorizationTest {

    private val token = "123456789:TEST_TOKEN_abcdef123456"

    private fun cfg(
        enabled: Boolean = true,
        tokenValue: String = token,
        whitelist: Set<Long> = setOf(42L),
        streamScreenshots: Boolean = true,
    ) = TelegramBotConfig(
        token = tokenValue,
        enabled = enabled,
        whitelist = whitelist,
        streamScreenshots = streamScreenshots,
    )

    private class Harness(
        var config: () -> TelegramBotConfig,
        var mappedChatIds: List<Long> = listOf(42L),
        var activeTurnChatId: Long? = null,
        var activeSenders: Map<Long, Set<Long>> = emptyMap(),
        var onWriteCache: () -> Unit = {},
    ) {
        var captureCalls = 0
        val sendCalls = mutableListOf<Long>()

        private suspend fun resolve(conversationId: String): Long? =
            resolveAuthorizedTelegramScreenChatId(
                conversationId = conversationId,
                loadConfig = { config() },
                lookupActiveTurnChatId = { activeTurnChatId },
                lookupMappedChatIds = { mappedChatIds },
                activeSendersForChat = { chatId -> activeSenders[chatId] ?: emptySet() },
            )

        val core = TelegramScreenStreamCore<String>(
            streamScreenshotsEnabled = { config().streamScreenshots },
            resolveChatId = { convId -> resolve(convId) },
            settleDelay = {},
            loadSafetyConfig = { ScreenSafetyConfig() },
            evaluateActiveScreen = { _, _ -> ScreenStreamSafetyEvaluation.Safe },
            capture = {
                captureCalls++
                "screen"
            },
            recycle = { _ -> },
            writeCache = { _, _ ->
                onWriteCache()
                File("screen.png")
            },
            sendPhoto = { chatId, _, _ -> sendCalls += chatId },
            onBlocked = { _ -> },
            onStreamed = { _ -> },
            authorizeSend = { convId, chatId -> resolve(convId) == chatId },
        )

        suspend fun run() = core.streamIfHeadless(
            ToolInvocationContext(callerConversationId = "conv-1", isHeadless = true),
            "Tap",
        )
    }

    @Test
    fun `private whitelisted streaming still sends`() = runBlocking {
        val h = Harness(config = { cfg(whitelist = setOf(42L)) }, mappedChatIds = listOf(42L))
        h.run()
        assertEquals(1, h.captureCalls)
        assertEquals(listOf(42L), h.sendCalls)
    }

    @Test
    fun `disabled bot blank token and removed whitelist never capture or send`() = runBlocking {
        val cases = listOf(
            cfg(enabled = false, whitelist = setOf(42L)),
            cfg(enabled = true, tokenValue = "", whitelist = setOf(42L)),
            cfg(enabled = true, tokenValue = "   ", whitelist = setOf(42L)),
            cfg(enabled = true, whitelist = setOf(99L)),
            cfg(enabled = true, whitelist = emptySet()),
        )
        for (config in cases) {
            val h = Harness(config = { config }, mappedChatIds = listOf(42L))
            h.run()
            assertEquals("no capture for ${config.copy(token = "***")}", 0, h.captureCalls)
            assertTrue("no send for ${config.copy(token = "***")}", h.sendCalls.isEmpty())
            assertNull(
                resolveAuthorizedTelegramScreenChatId(
                    conversationId = "conv-1",
                    loadConfig = { config },
                    lookupActiveTurnChatId = { null },
                    lookupMappedChatIds = { listOf(42L) },
                    activeSendersForChat = { emptySet() },
                )
            )
        }
    }

    @Test
    fun `config read exception fails closed without capture or send`() = runBlocking {
        val h = Harness(config = { error("prefs unavailable") }, mappedChatIds = listOf(42L))
        h.run()
        assertEquals(0, h.captureCalls)
        assertTrue(h.sendCalls.isEmpty())
        assertNull(
            resolveAuthorizedTelegramScreenChatId(
                conversationId = "conv-1",
                loadConfig = { error("prefs unavailable") },
                lookupActiveTurnChatId = { null },
                lookupMappedChatIds = { listOf(42L) },
                activeSendersForChat = { emptySet() },
            )
        )
    }

    @Test
    fun `group mapping requires an active whitelisted sender`() = runBlocking {
        val groupId = -100123L
        val noSender = Harness(
            config = { cfg(whitelist = setOf(groupId, 7L)) },
            mappedChatIds = listOf(groupId),
            activeSenders = emptyMap(),
        )
        noSender.run()
        assertEquals(0, noSender.captureCalls)
        assertTrue(noSender.sendCalls.isEmpty())

        val onlyGroupIdWhitelisted = Harness(
            config = { cfg(whitelist = setOf(groupId)) },
            mappedChatIds = listOf(groupId),
            activeSenders = mapOf(groupId to setOf(7L)),
        )
        onlyGroupIdWhitelisted.run()
        assertEquals(0, onlyGroupIdWhitelisted.captureCalls)
        assertTrue(onlyGroupIdWhitelisted.sendCalls.isEmpty())

        val removedSender = Harness(
            config = { cfg(whitelist = setOf(groupId, 8L)) },
            mappedChatIds = listOf(groupId),
            activeSenders = mapOf(groupId to setOf(7L)),
        )
        removedSender.run()
        assertEquals(0, removedSender.captureCalls)
        assertTrue(removedSender.sendCalls.isEmpty())

        val allowedGroup = Harness(
            config = { cfg(whitelist = setOf(groupId, 7L)) },
            mappedChatIds = listOf(groupId),
            activeSenders = mapOf(groupId to setOf(7L)),
        )
        allowedGroup.run()
        assertEquals(1, allowedGroup.captureCalls)
        assertEquals(listOf(groupId), allowedGroup.sendCalls)
    }

    @Test
    fun `active turn routing picks exact chat and ambiguous fallback fails closed`() = runBlocking {
        val routed = Harness(
            config = { cfg(whitelist = setOf(42L, 43L)) },
            mappedChatIds = listOf(42L, 43L),
            activeTurnChatId = 43L,
        )
        routed.run()
        assertEquals(listOf(43L), routed.sendCalls)

        val unauthorizedRouted = Harness(
            config = { cfg(whitelist = setOf(42L)) },
            mappedChatIds = listOf(42L, 43L),
            activeTurnChatId = 43L,
        )
        unauthorizedRouted.run()
        assertTrue("active routing to unlisted chat must not fall back", unauthorizedRouted.sendCalls.isEmpty())

        val activeRoutingMissingMapping = Harness(
            config = { cfg(whitelist = setOf(42L, 43L)) },
            mappedChatIds = listOf(42L),
            activeTurnChatId = 43L,
        )
        activeRoutingMissingMapping.run()
        assertTrue(activeRoutingMissingMapping.sendCalls.isEmpty())

        val ambiguous = Harness(
            config = { cfg(whitelist = setOf(42L, 43L)) },
            mappedChatIds = listOf(42L, 43L),
            activeTurnChatId = null,
        )
        ambiguous.run()
        assertTrue("multiple mappings without active routing must fail closed", ambiguous.sendCalls.isEmpty())
    }

    @Test
    fun `authorization revoked after capture is rechecked before sendPhoto`() = runBlocking {
        var allowed = true
        val h = Harness(
            config = { cfg(enabled = allowed, whitelist = setOf(42L)) },
            mappedChatIds = listOf(42L),
            onWriteCache = { allowed = false },
        )
        h.run()
        assertEquals(1, h.captureCalls)
        assertTrue("send must be skipped after destination revocation", h.sendCalls.isEmpty())
    }
}
