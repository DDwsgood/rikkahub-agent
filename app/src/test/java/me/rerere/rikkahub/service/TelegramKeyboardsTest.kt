package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.telegram.TelegramChatType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TelegramKeyboardsTest {

    @Before
    fun setUp() {
        TelegramCallbackTokenRegistry.clear()
    }

    @After
    fun tearDown() {
        TelegramCallbackTokenRegistry.clear()
    }

    private fun collectCallbackData(keyboard: JsonObject): List<String> {
        val rows = keyboard["inline_keyboard"]?.jsonArray ?: return emptyList()
        return rows.flatMap { row ->
            row.jsonArray.mapNotNull { button ->
                (button.jsonObject["callback_data"] as? JsonPrimitive)?.contentOrNull
            }
        }
    }

    @Test
    fun `callback data byte length uses utf8 not utf16 length`() {
        assertEquals(4, callbackDataByteLength("😀"))
        assertEquals(3, callbackDataByteLength("abc"))
        assertTrue(callbackDataFits("x".repeat(64)))
        assertFalse(callbackDataFits("x".repeat(65)))
        assertTrue(callbackDataFits("apv:1:" + "x".repeat(58)))
        assertFalse(callbackDataFits("apv:1:" + "x".repeat(59)))
        assertTrue(callbackDataFits("apv:1:" + "😀".repeat(14))) // 6 + 56 = 62 bytes
        assertFalse(callbackDataFits("apv:1:" + "😀".repeat(15))) // 6 + 60 = 66 bytes
    }

    @Test
    fun `short approval id keeps legacy raw callback_data`() {
        val keyboard = buildApprovalKeyboard("call-1", "workspace_shell", TelegramChatType.PRIVATE)
        val callbacks = collectCallbackData(keyboard)
        assertTrue(callbacks.contains("apv:1:call-1"))
        assertTrue(callbacks.contains("apv:2:call-1"))
        assertTrue(callbacks.contains("apv:3:call-1"))
        assertTrue(callbacks.contains("apv:4:call-1"))
        val parsed = parseApprovalCallbackData("apv:1:call-1")
        assertNotNull(parsed)
        assertEquals("1", parsed!!.scopeChar)
        assertEquals("call-1", parsed.toolCallId)
        assertEquals(0, TelegramCallbackTokenRegistry.count())
    }

    @Test
    fun `long approval id uses short token and every callback fits 64 bytes`() {
        val longId = "toolu_" + "x".repeat(120)
        val keyboard = buildApprovalKeyboard(longId, "workspace_shell", TelegramChatType.PRIVATE)
        val callbacks = collectCallbackData(keyboard)
        assertEquals(4, callbacks.size)
        for (cb in callbacks) {
            assertTrue("callback_data must fit 64 UTF-8 bytes: $cb (${callbackDataByteLength(cb)})", callbackDataFits(cb))
            assertFalse("raw long toolCallId must not be shipped", cb.contains(longId))
            val parsed = parseApprovalCallbackData(cb)
            assertNotNull("token callback must resolve: $cb", parsed)
            assertEquals(longId, parsed!!.toolCallId)
        }
        assertEquals(1, TelegramCallbackTokenRegistry.count())
        val scopes = callbacks.map { it.split(":", limit = 3)[1] }.toSet()
        assertEquals(setOf("1", "2", "3", "4"), scopes)
    }

    @Test
    fun `emoji rich toolCallId over byte limit uses short token`() {
        val longId = "call_" + "😀".repeat(30)
        assertTrue(callbackDataByteLength("apv:1:$longId") > MAX_CALLBACK_DATA_BYTES)
        val keyboard = buildApprovalKeyboard(longId, "workspace_shell", TelegramChatType.SUPERGROUP)
        val callbacks = collectCallbackData(keyboard)
        assertTrue(callbacks.isNotEmpty())
        for (cb in callbacks) {
            assertTrue(callbackDataFits(cb))
            assertEquals(longId, parseApprovalCallbackData(cb)?.toolCallId)
        }
        // Groups hide standing-grant buttons.
        assertFalse(callbacks.any { it.startsWith("apv:2:") || it.startsWith("apv:3:") })
    }

    @Test
    fun `long clarify id uses short token and preserves selection parsing`() {
        val longId = "call_" + "y".repeat(90)
        val keyboard = buildClarifyKeyboard(longId, qIdx = 2, options = listOf("Yes", "No"))
        val callbacks = collectCallbackData(keyboard)
        assertEquals(3, callbacks.size)
        for (cb in callbacks) {
            assertTrue("clarify callback too long: $cb (${callbackDataByteLength(cb)})", callbackDataFits(cb))
            val parsed = parseClarifyCallbackData(cb)
            assertNotNull("clarify callback must resolve: $cb", parsed)
            assertEquals(2, parsed!!.qIdx)
            assertEquals(longId, parsed.toolCallId)
        }
        val selections = callbacks.mapNotNull { parseClarifyCallbackData(it)?.sel }.toSet()
        assertEquals(setOf("0", "1", "o"), selections)
        assertEquals(1, TelegramCallbackTokenRegistry.count())
    }

    @Test
    fun `short clarify id keeps legacy raw callback_data`() {
        val keyboard = buildClarifyKeyboard("call-1", qIdx = 0, options = listOf("A"))
        val callbacks = collectCallbackData(keyboard)
        assertTrue(callbacks.contains("clr:0:0:call-1"))
        assertTrue(callbacks.contains("clr:0:o:call-1"))
        val parsed = parseClarifyCallbackData("clr:0:0:call-1")
        assertEquals(TelegramClarifyCallbackData(0, "0", "call-1"), parsed)
    }

    @Test
    fun `registry round trip ttl and remove`() {
        val longId = "toolu_long_identifier_for_registry"
        val token = TelegramCallbackTokenRegistry.register(longId, nowMs = 1_000L)
        assertTrue(TelegramCallbackTokenRegistry.isTokenRef(token))
        assertEquals(token, TelegramCallbackTokenRegistry.register(longId, nowMs = 1_500L))
        assertEquals(longId, TelegramCallbackTokenRegistry.resolve(token, nowMs = 1_000L))
        // Non-consuming for multi-button keyboards.
        assertEquals(longId, TelegramCallbackTokenRegistry.resolve(token, nowMs = 1_000L))
        assertEquals(longId, TelegramCallbackTokenRegistry.resolve(token, nowMs = 1_000L + TelegramCallbackTokenRegistry.TOKEN_TTL_MS))
        assertNull(
            "expired tokens must not resolve",
            TelegramCallbackTokenRegistry.resolve(token, nowMs = 1_000L + TelegramCallbackTokenRegistry.TOKEN_TTL_MS + 1L),
        )
        assertEquals(0, TelegramCallbackTokenRegistry.count())

        val tokenA = TelegramCallbackTokenRegistry.register("call-a", nowMs = 2_000L)
        val tokenB = TelegramCallbackTokenRegistry.register("call-b", nowMs = 2_000L)
        TelegramCallbackTokenRegistry.remove(tokenA)
        assertNull(TelegramCallbackTokenRegistry.resolve(tokenA, nowMs = 2_000L))
        assertEquals("call-b", TelegramCallbackTokenRegistry.resolve(tokenB, nowMs = 2_000L))
        TelegramCallbackTokenRegistry.removeForToolCall("call-b")
        assertNull(TelegramCallbackTokenRegistry.resolve(tokenB, nowMs = 2_000L))
        assertEquals(0, TelegramCallbackTokenRegistry.count())
    }

    @Test
    fun `registry prunes expired and evicts oldest at max entries`() {
        val now = 10_000L
        val expiredToken = TelegramCallbackTokenRegistry.register("expired-call", nowMs = now - TelegramCallbackTokenRegistry.TOKEN_TTL_MS - 1L)
        val freshToken = TelegramCallbackTokenRegistry.register("fresh-call", nowMs = now)
        TelegramCallbackTokenRegistry.pruneExpired(now)
        assertNull(TelegramCallbackTokenRegistry.resolve(expiredToken, nowMs = now))
        assertEquals("fresh-call", TelegramCallbackTokenRegistry.resolve(freshToken, nowMs = now))
        TelegramCallbackTokenRegistry.clear()

        val tokens = (0 until TelegramCallbackTokenRegistry.MAX_ENTRIES + 20).map { index ->
            TelegramCallbackTokenRegistry.register("call-$index", nowMs = now + index)
        }
        assertEquals(TelegramCallbackTokenRegistry.MAX_ENTRIES, TelegramCallbackTokenRegistry.count())
        assertNull(
            "oldest token should be evicted",
            TelegramCallbackTokenRegistry.resolve(tokens.first(), nowMs = now + 100),
        )
        val newest = tokens.last()
        assertEquals(
            "call-${TelegramCallbackTokenRegistry.MAX_ENTRIES + 19}",
            TelegramCallbackTokenRegistry.resolve(newest, nowMs = now + 100),
        )
        val newToken = TelegramCallbackTokenRegistry.register("call-new", nowMs = now + 200)
        assertNotEquals(tokens.first(), newToken)
        assertEquals(TelegramCallbackTokenRegistry.MAX_ENTRIES, TelegramCallbackTokenRegistry.count())
    }

    @Test
    fun `overlong expired and unknown callbacks parse as expired instead of throwing`() {
        assertNull(parseApprovalCallbackData("apv:1:" + "x".repeat(59)))
        assertNull(parseClarifyCallbackData("clr:0:0:" + "x".repeat(58)))
        assertNull(parseApprovalCallbackData("apv:1:" + "😀".repeat(20)))
        assertNull(parseApprovalCallbackData("apv:1"))
        assertNull(parseClarifyCallbackData("clr:0:0:~t999999"))
        assertNull(parseClarifyCallbackData("clr:bad:0:call-1"))

        val token = TelegramCallbackTokenRegistry.register("call-long", nowMs = 1_000L)
        assertNotNull(parseApprovalCallbackData("apv:1:$token", nowMs = 1_000L))
        assertNull(
            parseApprovalCallbackData("apv:1:$token", nowMs = 1_000L + TelegramCallbackTokenRegistry.TOKEN_TTL_MS + 1L),
        )
        assertEquals("call-long", resolveCallbackToolCallRef("call-long", nowMs = 1_000L))
        assertNull(resolveCallbackToolCallRef("~t999999", nowMs = 1_000L))
    }

    @Test
    fun `active prompt tokens are protected from TTL expiry and capacity eviction`() {
        val now = 1_000L
        val protectedId = "toolu_protected_" + "x".repeat(70)
        val protectedToken = TelegramCallbackTokenRegistry.register(
            protectedId,
            nowMs = now,
            protectActive = true,
        )
        assertTrue(TelegramCallbackTokenRegistry.isTokenRef(protectedToken))

        // Protected active prompt never expires after the legacy 24h TTL.
        assertEquals(
            protectedId,
            TelegramCallbackTokenRegistry.resolve(
                protectedToken,
                nowMs = now + TelegramCallbackTokenRegistry.TOKEN_TTL_MS + 1L,
            ),
        )

        // Fill well past MAX_ENTRIES with unprotected tokens; the active token must survive.
        repeat(TelegramCallbackTokenRegistry.MAX_ENTRIES + 10) { index ->
            TelegramCallbackTokenRegistry.register("call-$index", nowMs = now + 10L + index)
        }
        assertEquals(
            protectedId,
            TelegramCallbackTokenRegistry.resolve(
                protectedToken,
                nowMs = now + TelegramCallbackTokenRegistry.TOKEN_TTL_MS + 2L,
            ),
        )
    }

    @Test
    fun `expired token records retired tool id for pending cleanup`() {
        val now = 1_000L
        val token = TelegramCallbackTokenRegistry.register("call-expiring", nowMs = now)
        assertNull(
            TelegramCallbackTokenRegistry.resolve(
                token,
                nowMs = now + TelegramCallbackTokenRegistry.TOKEN_TTL_MS + 1L,
            ),
        )
        assertEquals(
            "call-expiring",
            TelegramCallbackTokenRegistry.resolveRetiredToolCallId(token),
        )
        assertEquals(0, TelegramCallbackTokenRegistry.count())
    }

    @Test
    fun `raw tool ids starting with tilde remain parseable alongside generated tokens`() {
        val rawApproval = parseApprovalCallbackData("apv:1:~legacy-call")
        assertEquals("~legacy-call", rawApproval?.toolCallId)
        val rawApprovalLetters = parseApprovalCallbackData("apv:1:~legacycall")
        assertEquals("~legacycall", rawApprovalLetters?.toolCallId)
        val rawClarify = parseClarifyCallbackData("clr:0:0:~raw-call")
        assertEquals("~raw-call", rawClarify?.toolCallId)

        val longId = "toolu_" + "y".repeat(90)
        val keyboard = buildClarifyKeyboard(longId, qIdx = 0, options = listOf("A"))
        val token = collectCallbackData(keyboard)
            .mapNotNull { parseClarifyCallbackData(it)?.toolCallId }
            .firstOrNull { it == longId }
        assertNotNull("generated short token must resolve", token)
        assertFalse(TelegramCallbackTokenRegistry.isTokenRef("~missing"))
        assertEquals(longId, resolveCallbackToolCallRef(TelegramCallbackTokenRegistry.register(longId).also {
            assertTrue(TelegramCallbackTokenRegistry.isTokenRef(it))
        }))
    }

    @Test
    fun `successful removal clears token and pending registry count`() {
        val longId = "toolu_remove_" + "z".repeat(80)
        val token = TelegramCallbackTokenRegistry.register(longId, protectActive = true)
        assertEquals(longId, parseApprovalCallbackData("apv:1:$token")?.toolCallId)
        assertEquals(1, TelegramCallbackTokenRegistry.count())

        TelegramCallbackTokenRegistry.removeForToolCall(longId)
        assertEquals(0, TelegramCallbackTokenRegistry.count())
        assertNull(parseApprovalCallbackData("apv:1:$token"))
    }
}
