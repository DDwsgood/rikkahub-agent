package me.rerere.rikkahub.data.telegram

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyConfig
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TelegramScreenStreamCoreTest {

    private data class FakeCapture(val id: String = "screen")

    private class Fixture(
        var streamEnabled: Boolean = true,
        var streamEnabledThrows: Boolean = false,
        var chatId: Long? = 42L,
        var configProvider: suspend () -> ScreenSafetyConfig = { ScreenSafetyConfig() },
        var evaluate: suspend (ScreenSafetyConfig, String, Int) -> ScreenStreamSafetyEvaluation =
            { _, _, _ -> ScreenStreamSafetyEvaluation.Safe },
        var capture: suspend (Int) -> FakeCapture? = { FakeCapture() },
        var writeCache: (FakeCapture, String) -> File? = { c, _ -> File("${c.id}.png") },
        var sendPhoto: suspend (Long, File, String) -> Unit = { _, _, _ -> },
        var authorizeSend: suspend (String, Long) -> Boolean = { _, _ -> true },
    ) {
        var settleCalls = 0
        var evaluateCalls = 0
        var captureCalls = 0
        var cacheCalls = 0
        var recycleCalls = 0
        val sendCalls = mutableListOf<Triple<Long, File, String>>()
        val blocked = mutableListOf<ScreenSafetyVerdict.Deny>()
        val streamed = mutableListOf<String>()
        val logs = mutableListOf<String>()

        val core = TelegramScreenStreamCore<FakeCapture>(
            streamScreenshotsEnabled = {
                if (streamEnabledThrows) error("prefs broken")
                streamEnabled
            },
            resolveChatId = { chatId },
            settleDelay = { settleCalls++ },
            loadSafetyConfig = configProvider,
            evaluateActiveScreen = { config, tool ->
                evaluateCalls++
                evaluate(config, tool, evaluateCalls)
            },
            capture = {
                captureCalls++
                capture(captureCalls)
            },
            recycle = { recycleCalls++ },
            writeCache = { captured, label ->
                cacheCalls++
                writeCache(captured, label)
            },
            sendPhoto = { chat, file, caption ->
                sendCalls.add(Triple(chat, file, caption))
                sendPhoto(chat, file, caption)
            },
            onBlocked = { blocked.add(it) },
            onStreamed = { streamed.add(it) },
            logInfo = { logs.add(it) },
            logWarn = { message, _ -> logs.add(message) },
            logDebug = { logs.add(it) },
            authorizeSend = { convId, chatId -> authorizeSend(convId, chatId) },
        )
    }

    private val headless = ToolInvocationContext(
        callerConversationId = "conv-1",
        isHeadless = true,
    )

    @Test
    fun `non-headless stream off missing mapping and missing conversation are no-ops`() = runBlocking {
        val nonHeadless = Fixture()
        nonHeadless.core.streamIfHeadless(ToolInvocationContext(callerConversationId = "conv-1"), "Tap")
        assertEquals(0, nonHeadless.settleCalls)
        assertEquals(0, nonHeadless.evaluateCalls)
        assertEquals(0, nonHeadless.captureCalls)

        val off = Fixture(streamEnabled = false)
        off.core.streamIfHeadless(headless, "Tap")
        assertEquals(0, off.settleCalls)
        assertEquals(0, off.evaluateCalls)
        assertEquals(0, off.captureCalls)

        val noMapping = Fixture(chatId = null)
        noMapping.core.streamIfHeadless(headless, "Tap")
        assertEquals(0, noMapping.settleCalls)
        assertEquals(0, noMapping.evaluateCalls)
        assertEquals(0, noMapping.captureCalls)

        val noConv = Fixture()
        noConv.core.streamIfHeadless(ToolInvocationContext(isHeadless = true), "Tap")
        assertEquals(0, noConv.settleCalls)
        assertEquals(0, noConv.evaluateCalls)
        assertEquals(0, noConv.captureCalls)
    }

    @Test
    fun `unsafe screen verdicts skip capture cache send and never log action label`() = runBlocking {
        val verdicts = listOf(
            ScreenSafetyVerdict.Deny("protected_app", "banking", "com.icbc", "screenshot_stream"),
            ScreenSafetyVerdict.Deny("protected_field", "sensitive_hint", "com.example.app", "screenshot_stream"),
            ScreenSafetyVerdict.Deny("keyguard_locked", "system_auth", null, "screenshot_stream"),
            ScreenSafetyVerdict.Deny("unknown_foreground", "unknown", null, "screenshot_stream"),
            ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, "screenshot_stream"),
        )
        verdicts.forEach { deny ->
            val fixture = Fixture(
                evaluate = { _, _, _ -> ScreenStreamSafetyEvaluation.Blocked(deny) },
            )
            fixture.core.streamIfHeadless(headless, "Tap secret-hint-value")
            assertEquals("blocked verdict must stop before capture (${deny.reason})", 0, fixture.captureCalls)
            assertEquals(0, fixture.cacheCalls)
            assertEquals(0, fixture.sendCalls.size)
            assertEquals(0, fixture.recycleCalls)
            assertEquals(1, fixture.evaluateCalls)
            assertEquals(1, fixture.settleCalls)
            assertEquals(listOf(deny.reason), fixture.blocked.map { it.reason })
            assertFalse("blocked logs must not contain action label/screen content", fixture.logs.any { it.contains("secret") })
        }
    }

    @Test
    fun `config read exception fails closed without evaluating or capturing`() = runBlocking {
        var seenConfig: ScreenSafetyConfig? = null
        val fixture = Fixture(
            configProvider = { error("datastore broken") },
            evaluate = { config, _, _ ->
                seenConfig = config
                ScreenStreamSafetyEvaluation.Safe
            },
        )
        fixture.core.streamIfHeadless(headless, "Tap")
        assertEquals("config exception must block before evaluation", null, seenConfig)
        assertEquals(0, fixture.evaluateCalls)
        assertEquals(0, fixture.captureCalls)
        assertEquals(0, fixture.cacheCalls)
        assertEquals(0, fixture.sendCalls.size)
        assertEquals("safety_check_failed", fixture.blocked.single().reason)
        assertEquals("guard_error", fixture.blocked.single().category)
    }

    @Test
    fun `evaluation exception fails closed and service unavailable skips capture`() = runBlocking {
        val throwing = Fixture(
            evaluate = { _, _, _ -> error("guard crashed") },
        )
        throwing.core.streamIfHeadless(headless, "Tap")
        assertEquals(0, throwing.captureCalls)
        assertEquals(0, throwing.cacheCalls)
        assertEquals(0, throwing.sendCalls.size)
        assertEquals("safety_check_failed", throwing.blocked.single().reason)
        assertEquals("guard_error", throwing.blocked.single().category)

        val unavailable = Fixture(
            evaluate = { _, _, _ -> ScreenStreamSafetyEvaluation.ServiceUnavailable },
        )
        unavailable.core.streamIfHeadless(headless, "Tap")
        assertEquals(0, unavailable.captureCalls)
        assertEquals(0, unavailable.cacheCalls)
        assertEquals(0, unavailable.sendCalls.size)
        assertTrue(unavailable.blocked.isEmpty())
    }

    @Test
    fun `second safety check denial after capture prevents cache and send and recycles`() = runBlocking {
        var configLoads = 0
        val fixture = Fixture(
            configProvider = {
                configLoads++
                ScreenSafetyConfig()
            },
            evaluate = { _, _, call ->
                if (call == 1) {
                    ScreenStreamSafetyEvaluation.Safe
                } else {
                    ScreenStreamSafetyEvaluation.Blocked(
                        ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, "screenshot_stream")
                    )
                }
            },
        )
        fixture.core.streamIfHeadless(headless, "Tap")
        assertEquals(1, fixture.captureCalls)
        assertEquals("config must be reloaded before cache/send", 2, configLoads)
        assertEquals(0, fixture.cacheCalls)
        assertEquals(0, fixture.sendCalls.size)
        assertEquals(1, fixture.recycleCalls)
        assertEquals("safety_check_failed", fixture.blocked.single().reason)
        assertTrue(fixture.streamed.isEmpty())
    }

    @Test
    fun `second check service unavailable also skips cache send and recycles`() = runBlocking {
        val fixture = Fixture(
            evaluate = { _, _, call ->
                if (call == 1) ScreenStreamSafetyEvaluation.Safe
                else ScreenStreamSafetyEvaluation.ServiceUnavailable
            },
        )
        fixture.core.streamIfHeadless(headless, "Tap")
        assertEquals(1, fixture.captureCalls)
        assertEquals(0, fixture.cacheCalls)
        assertEquals(0, fixture.sendCalls.size)
        assertEquals(1, fixture.recycleCalls)
        assertTrue(fixture.blocked.isEmpty())
    }

    @Test
    fun `allowed screen captures caches recycles sends photo and signals`() = runBlocking {
        var configLoads = 0
        val fixture = Fixture(
            configProvider = {
                configLoads++
                ScreenSafetyConfig()
            },
            writeCache = { _, _ -> File("shot.png") },
        )
        fixture.core.streamIfHeadless(headless, "Tap (1, 2)")
        assertEquals(1, fixture.settleCalls)
        assertEquals(2, fixture.evaluateCalls)
        assertEquals(2, configLoads)
        assertEquals(1, fixture.captureCalls)
        assertEquals(1, fixture.cacheCalls)
        assertEquals(1, fixture.sendCalls.size)
        assertEquals(42L, fixture.sendCalls.single().first)
        assertEquals("shot.png", fixture.sendCalls.single().second.path)
        assertEquals("Tap (1, 2)", fixture.sendCalls.single().third)
        assertEquals(listOf("conv-1"), fixture.streamed)
        assertEquals(1, fixture.recycleCalls)
        assertTrue(fixture.blocked.isEmpty())
    }

    @Test
    fun `stream toggle read failure fails closed without capture or send`() = runBlocking {
        val fixture = Fixture(streamEnabledThrows = true)
        fixture.core.streamIfHeadless(headless, "Tap")
        assertEquals(0, fixture.settleCalls)
        assertEquals(0, fixture.evaluateCalls)
        assertEquals(0, fixture.captureCalls)
        assertEquals(0, fixture.cacheCalls)
        assertTrue(fixture.sendCalls.isEmpty())
        assertTrue(fixture.blocked.isEmpty())
    }

    @Test
    fun `send authorization recheck denial prevents sendPhoto and stream signal`() = runBlocking {
        val fixture = Fixture(authorizeSend = { _, _ -> false })
        fixture.core.streamIfHeadless(headless, "Tap")
        assertEquals(1, fixture.captureCalls)
        assertEquals(1, fixture.cacheCalls)
        assertTrue("revoked destination must not receive sendPhoto", fixture.sendCalls.isEmpty())
        assertTrue("revoked destination must not signal streamed", fixture.streamed.isEmpty())

        val throwing = Fixture(authorizeSend = { _, _ -> error("prefs unreadable") })
        throwing.core.streamIfHeadless(headless, "Tap")
        assertTrue(throwing.sendCalls.isEmpty())
        assertTrue(throwing.streamed.isEmpty())
    }

    @Test
    fun `capture failure write failure and send failure remain best effort`() = runBlocking {
        val noCapture = Fixture(capture = { null })
        noCapture.core.streamIfHeadless(headless, "Tap")
        assertEquals(0, noCapture.cacheCalls)
        assertEquals(0, noCapture.sendCalls.size)

        val writeFails = Fixture(writeCache = { _, _ -> null })
        writeFails.core.streamIfHeadless(headless, "Tap")
        assertEquals(1, writeFails.recycleCalls)
        assertEquals(0, writeFails.sendCalls.size)

        val sendFails = Fixture(sendPhoto = { _, _, _ -> error("network down") })
        sendFails.core.streamIfHeadless(headless, "Tap")
        assertEquals(1, sendFails.sendCalls.size)
        assertTrue("failed send must not signal streamed", sendFails.streamed.isEmpty())
    }

    @Test
    fun `caption is capped at max length`() {
        val fixture = Fixture()
        assertEquals("Tap (1, 2)", fixture.core.buildCaption("Tap (1, 2)"))
        val longLabel = "x".repeat(MAX_STREAM_CAPTION_CHARS + 10)
        val caption = fixture.core.buildCaption(longLabel)
        assertEquals(MAX_STREAM_CAPTION_CHARS, caption.length)
        assertTrue(caption.endsWith("…"))
    }
}
