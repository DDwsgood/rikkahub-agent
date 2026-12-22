package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserToolRuntimeControlsTest {

    @After
    fun tearDown() {
        BrowserController.stopCurrentTask()
    }

    @Test
    fun `stopCurrentTask cancels the registered pending browser dispatch`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        var cancelled = false
        val tool = withPendingBrowserTask(
            Tool(
                name = "browser_fake_inflight",
                description = "test",
                execute = {
                    started.complete(Unit)
                    try {
                        never.await()
                        emptyList()
                    } catch (error: CancellationException) {
                        cancelled = true
                        throw error
                    }
                },
            )
        )

        val call = launch(Dispatchers.Default) {
            tool.execute(Json.parseToJsonElement("{}"))
        }
        withTimeout(2_000L) { started.await() }
        assertNotNull("dispatch must be registered while in flight", BrowserController.pendingTaskJob)

        BrowserController.stopCurrentTask()
        withTimeout(2_000L) { call.join() }

        assertTrue("Stop AI must cancel the in-flight browser tool coroutine", cancelled)
        assertTrue(call.isCancelled)
        assertNull("cancelled dispatch must clear pendingTaskJob", BrowserController.pendingTaskJob)
    }

    @Test
    fun `successful pending browser dispatch clears its registration`() = runBlocking {
        val tool = withPendingBrowserTask(
            Tool(
                name = "browser_fake_ok",
                description = "test",
                execute = { listOf(UIMessagePart.Text("ok")) },
            )
        )
        val result = tool.execute(Json.parseToJsonElement("{}"))
        assertEquals(1, result.size)
        assertNull(BrowserController.pendingTaskJob)
    }

    @Test
    fun `runBoundedBrowserTool returns tool_timeout for a hanging request`() = runBlocking {
        val out = runBoundedBrowserTool(
            toolName = "browser_network_requests",
            timeoutMs = 30L,
        ) {
            delay(10_000L)
            buildJsonObject { put("success", true) }
        }
        assertEquals("tool_timeout", out["error"]?.jsonPrimitive?.contentOrNull)
        assertEquals("browser_network_requests", out["tool"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `runBoundedBrowserTool returns body when completed within budget`() = runBlocking {
        val out = runBoundedBrowserTool(
            toolName = "browser_network_requests",
            timeoutMs = 2_000L,
        ) {
            buildJsonObject { put("success", true) }
        }
        assertEquals("true", out["success"]?.jsonPrimitive?.contentOrNull)
        assertNull(out["error"])
    }
}
