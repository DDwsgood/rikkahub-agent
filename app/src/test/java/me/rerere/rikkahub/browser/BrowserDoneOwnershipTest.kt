package me.rerere.rikkahub.browser

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.browserDoneTool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression coverage for browser_done caller ownership. A real BrowserController binding is
 * installed through the WebView-free JVM bind seam so the arbitration logic (mode, session
 * presence, task window, action trail) runs exactly as in production.
 */
class BrowserDoneOwnershipTest {

    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private val fakeContext = FakeContext()

    @Before
    fun setUp() {
        BrowserController.resetForTest()
        HeadlessBrowserSessionPool.clearAll()
        BrowserController.singleTaskTimeoutMs = BrowserToolDefaults.DEFAULT_SINGLE_TASK_TIMEOUT_MS
    }

    @After
    fun tearDown() {
        BrowserController.resetForTest()
        HeadlessBrowserSessionPool.clearAll()
        BrowserController.singleTaskTimeoutMs = BrowserToolDefaults.DEFAULT_SINGLE_TASK_TIMEOUT_MS
        BrowserController.perToolTimeoutMs = BrowserToolDefaults.DEFAULT_PER_TOOL_TIMEOUT_MS
    }

    private fun invokeDone(context: ToolInvocationContext?, summary: String): Map<String, String> = runBlocking {
        val parts = browserDoneTool(context).execute(
            Json.parseToJsonElement("""{"summary":"$summary"}"""),
        )
        val text = (parts.single() as UIMessagePart.Text).text
        Json.parseToJsonElement(text).jsonObject.mapValues { it.value.jsonPrimitive.content }
    }

    private fun bindActiveHeadless(convId: String) {
        HeadlessBrowserSessionPool.getOrCreateWithLease(fakeContext, convId)
        assertTrue("headless bind for $convId must succeed", BrowserController.bindHeadlessForTest(convId))
        BrowserController.startTaskWindow()
        BrowserController.recordAction(BrowserAiActionKind.OPEN, "https://a.example")
    }

    @Test
    fun `non owner browser_done is rejected and does not release or pollute owner task`() {
        bindActiveHeadless("conv-A")

        val outB = invokeDone(ToolInvocationContext(callerConversationId = "conv-B"), "B summary")

        assertEquals("browser_session_mismatch", outB["error"])
        assertEquals("conv-A", BrowserController.activeConversationId())
        assertTrue("owner task window must stay active", BrowserController.currentTaskStartedAt != null)
        assertTrue(BrowserController.taskActiveFlow().value)
        assertFalse(
            "non-owner DONE must not write into the owner action trail",
            BrowserController.recentActionsFlow().value.any { it.kind == BrowserAiActionKind.DONE },
        )
        assertEquals(1, BrowserController.recentActionsFlow().value.size)
        assertFalse("B must not be able to preempt A", BrowserController.canBindHeadless("conv-B"))
        assertFalse("bindHeadless must still reject B", BrowserController.bindHeadlessForTest("conv-B"))

        val outA = invokeDone(ToolInvocationContext(callerConversationId = "conv-A"), "A summary")

        assertEquals("true", outA["success"])
        assertNull(BrowserController.currentTaskStartedAt)
        assertFalse(BrowserController.taskActiveFlow().value)
        val newest = BrowserController.recentActionsFlow().value.first()
        assertEquals(BrowserAiActionKind.DONE, newest.kind)
        assertEquals("A summary", newest.detail)
        assertTrue("A releasing its own window lets B take over", BrowserController.canBindHeadless("conv-B"))
    }

    @Test
    fun `empty invocation context is rejected while a headless owner is active`() {
        bindActiveHeadless("conv-A")

        val out = invokeDone(ToolInvocationContext(), "unknown caller")

        assertEquals("browser_session_mismatch", out["error"])
        assertEquals("conv-A", BrowserController.activeConversationId())
        assertTrue(BrowserController.currentTaskStartedAt != null)
        assertFalse(BrowserController.recentActionsFlow().value.any { it.kind == BrowserAiActionKind.DONE })
    }

    @Test
    fun `legacy null invocation context resolves to the active headless owner`() {
        bindActiveHeadless("conv-A")

        val out = invokeDone(null, "legacy summary")

        assertEquals("true", out["success"])
        assertNull(BrowserController.currentTaskStartedAt)
        assertFalse(BrowserController.taskActiveFlow().value)
        assertEquals("legacy summary", BrowserController.recentActionsFlow().value.first().detail)
    }

    @Test
    fun `foreground browser_done remains compatible without conversation context`() {
        BrowserController.bindForegroundForTest()
        BrowserController.startTaskWindow()

        val out = invokeDone(null, "foreground summary")

        assertEquals("true", out["success"])
        assertNull(BrowserController.currentTaskStartedAt)
        assertFalse(BrowserController.taskActiveFlow().value)
        assertEquals(BrowserAiActionKind.DONE, BrowserController.recentActionsFlow().value.first().kind)
    }

    @Test
    fun `foreground browser_done with conversation context still succeeds`() {
        BrowserController.bindForegroundForTest()
        BrowserController.startTaskWindow()

        val out = invokeDone(ToolInvocationContext(callerConversationId = "conv-any"), "fg summary")

        assertEquals("true", out["success"])
        assertNull(BrowserController.currentTaskStartedAt)
    }
}
