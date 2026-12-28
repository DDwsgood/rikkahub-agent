package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.service.RikkaAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import android.view.accessibility.AccessibilityNodeInfo

class ScreenToolGuardIntegrationTest {

    private fun protectedTree() = TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.icbc"))

    private fun sensitiveTree() = TestSafetyTree(
        rootNode = TestSafetyNode(
            pkg = "com.example.app",
            children = listOf(
                TestSafetyNode(
                    facts = ScreenFieldFacts(
                        isEditable = true,
                        hint = "Enter password hunter2",
                        viewId = "com.example:id/et_password",
                        className = "android.widget.EditText",
                    ),
                ),
            ),
        ),
    )

    private fun parse(result: String): JsonObject = Json.parseToJsonElement(result).jsonObject

    private fun assertBlocked(
        result: String,
        reason: String,
        category: String? = null,
        streamer: RecordingStreamer? = null,
        forbidden: List<String> = emptyList(),
    ) {
        val json = parse(result)
        assertEquals("screen_safety_blocked", json["error"]?.jsonPrimitive?.content)
        assertEquals(reason, json["reason"]?.jsonPrimitive?.content)
        if (category != null) assertEquals(category, json["category"]?.jsonPrimitive?.content)
        assertTrue("blocked envelope must pause", json["paused"]?.jsonPrimitive?.content == "true")
        assertEquals("streamer must not fire on blocked tool result", 0, streamer?.calls?.size ?: 0)
        forbidden.forEach { secret ->
            assertFalse("blocked envelope leaked '$secret': $result", result.contains(secret))
        }
    }

    // -- action tools -----------------------------------------------------------------------

    @Test
    fun `tap and long_press are blocked by guard without invoking action or streamer`() {
        val tapRuntime = TreeScreenToolRuntime(protectedTree())
        val tapStreamer = RecordingStreamer()
        val tap = tapTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = tapStreamer,
            screenToolRuntime = tapRuntime,
        )
        assertBlocked(
            execTool(tap, """{"x":100,"y":200}"""),
            reason = "protected_app",
            category = "banking",
            streamer = tapStreamer,
        )
        assertEquals(1, tapRuntime.runActionCalls)
        assertFalse(tapRuntime.actInvoked)

        val longRuntime = TreeScreenToolRuntime(protectedTree())
        val longStreamer = RecordingStreamer()
        val longPress = longPressTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = longStreamer,
            screenToolRuntime = longRuntime,
        )
        assertBlocked(
            execTool(longPress, """{"x":10,"y":20,"duration_ms":500}"""),
            reason = "protected_app",
            category = "banking",
            streamer = longStreamer,
        )
        assertFalse(longRuntime.actInvoked)
    }

    @Test
    fun `swipe scroll and global_action are blocked by guard without action or streamer`() {
        val swipeRuntime = TreeScreenToolRuntime(protectedTree())
        val swipeStreamer = RecordingStreamer()
        val swipe = swipeTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = swipeStreamer,
            screenToolRuntime = swipeRuntime,
        )
        assertBlocked(
            execTool(swipe, """{"start_x":0,"start_y":0,"end_x":100,"end_y":100}"""),
            reason = "protected_app",
            category = "banking",
            streamer = swipeStreamer,
        )
        assertFalse(swipeRuntime.actInvoked)

        val scrollRuntime = TreeScreenToolRuntime(sensitiveTree())
        val scrollStreamer = RecordingStreamer()
        val scroll = scrollTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = scrollStreamer,
            screenToolRuntime = scrollRuntime,
        )
        assertBlocked(
            execTool(scroll, """{"direction":"down"}"""),
            reason = "protected_field",
            category = "sensitive_hint",
            streamer = scrollStreamer,
            forbidden = listOf("hunter2", "et_password"),
        )
        assertFalse(scrollRuntime.actInvoked)

        val globalRuntime = TreeScreenToolRuntime(
            TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.example.app"), keyguardLocked = true),
        )
        val globalStreamer = RecordingStreamer()
        val global = globalActionTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = globalStreamer,
            screenToolRuntime = globalRuntime,
        )
        assertBlocked(
            execTool(global, """{"action":"home"}"""),
            reason = "keyguard_locked",
            category = "system_auth",
            streamer = globalStreamer,
        )
        assertFalse(globalRuntime.actInvoked)
    }

    @Test
    fun `click_node and set_text guard denial does not invoke action streamer or leak selector text`() {
        val clickRuntime = TreeScreenToolRuntime(sensitiveTree())
        val clickStreamer = RecordingStreamer()
        val click = clickNodeTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = clickStreamer,
            screenToolRuntime = clickRuntime,
        )
        assertBlocked(
            execTool(click, """{"by":"text","value":"hunter2-secret"}"""),
            reason = "protected_field",
            category = "sensitive_hint",
            streamer = clickStreamer,
            forbidden = listOf("hunter2", "et_password", "hunter2-secret"),
        )
        assertFalse(clickRuntime.actInvoked)

        val setTextRuntime = TreeScreenToolRuntime(sensitiveTree())
        val setTextStreamer = RecordingStreamer()
        val setText = setTextTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = setTextStreamer,
            screenToolRuntime = setTextRuntime,
        )
        assertBlocked(
            execTool(setText, """{"by":"text","value":"hunter2-secret","text":"my-secret-input"}"""),
            reason = "protected_field",
            category = "sensitive_hint",
            streamer = setTextStreamer,
            forbidden = listOf("hunter2", "et_password", "my-secret-input"),
        )
        assertFalse(setTextRuntime.actInvoked)
    }

    // -- read tools -------------------------------------------------------------------------

    @Test
    fun `read_window_tree and find_node are blocked by guard without block execution or streamer`() {
        val windowRuntime = TreeScreenToolRuntime(protectedTree())
        val windowStreamer = RecordingStreamer()
        val windowTool = readWindowTreeTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = windowStreamer,
            screenToolRuntime = windowRuntime,
        )
        assertBlocked(
            execTool(windowTool, """{"verbose":true}"""),
            reason = "protected_app",
            category = "banking",
            streamer = windowStreamer,
        )
        assertEquals(1, windowRuntime.runRootCalls)
        assertFalse(windowRuntime.blockInvoked)

        val findRuntime = TreeScreenToolRuntime(sensitiveTree())
        val findStreamer = RecordingStreamer()
        val findTool = findNodeTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = findStreamer,
            screenToolRuntime = findRuntime,
        )
        val findResult = execTool(findTool, """{"by":"text","value":"hunter2-secret"}""")
        assertBlocked(
            findResult,
            reason = "protected_field",
            category = "sensitive_hint",
            streamer = findStreamer,
            forbidden = listOf("hunter2", "et_password", "hunter2-secret"),
        )
        assertEquals(1, findRuntime.runRootCalls)
        assertFalse(findRuntime.blockInvoked)
    }

    // -- normal / config failure paths ------------------------------------------------------

    @Test
    fun `normal allowed tools still call streamer when not blocked`() {
        val success = buildJsonObject { put("success", true) }
        val runtime = object : ScreenToolRuntime {
            override suspend fun runAction(
                toolName: String,
                safetyConfig: ScreenSafetyConfig,
                act: suspend (RikkaAccessibilityService) -> JsonObject,
            ): JsonObject = success

            override suspend fun runWithActiveWindow(
                toolName: String,
                safetyConfig: ScreenSafetyConfig,
                onNoActiveWindow: suspend (RikkaAccessibilityService) -> JsonObject,
                block: suspend (RikkaAccessibilityService, AccessibilityNodeInfo) -> JsonObject,
            ): JsonObject = success
        }
        val streamer = RecordingStreamer()
        val tap = tapTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = streamer,
            screenToolRuntime = runtime,
        )
        assertEquals("true", parse(execTool(tap, """{"x":1,"y":2}"""))["success"]?.jsonPrimitive?.content)
        assertEquals(1, streamer.calls.size)
    }

    @Test
    fun `guard config read failure fails closed through tools`() {
        val runtime = TreeScreenToolRuntime(protectedTree())
        val streamer = RecordingStreamer()
        val tap = tapTool(
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = streamer,
            screenSafetyConfig = { error("datastore broken") },
            screenToolRuntime = runtime,
        )
        assertBlocked(
            execTool(tap, """{"x":1,"y":2}"""),
            reason = "protected_app",
            category = "banking",
            streamer = streamer,
        )
        assertFalse(runtime.actInvoked)
    }
}
