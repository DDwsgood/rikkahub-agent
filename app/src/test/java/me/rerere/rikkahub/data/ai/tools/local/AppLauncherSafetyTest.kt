package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLauncherSafetyTest {

    private class FakePlatform(
        private val launchIntent: Boolean = true,
        private val handler: String? = "com.example.app",
    ) : AppLauncherPlatform {
        var launchAppCalls = 0
        var launchActivityCalls = 0
        var openUrlCalls = 0

        override fun hasLaunchIntent(pkg: String): Boolean = launchIntent
        override fun launchApp(pkg: String) { launchAppCalls++ }
        override fun launchActivity(pkg: String, activity: String) { launchActivityCalls++ }
        override fun resolveUrlHandler(url: String, pkg: String?): String? = handler
        override fun openUrl(url: String, pkg: String?) { openUrlCalls++ }
        override fun keyguardState(): AppLaunchKeyguardState =
            AppLaunchKeyguardState(false, false, false, false)
        override suspend fun waitForForeground(expectedPkg: String, keyguardLocked: Boolean): AppLaunchForegroundState =
            AppLaunchForegroundState(accessibilityRunning = false, currentPackage = null)
    }

    @Test
    fun `launch_app protected package returns warning and does not call streamer`() {
        val platform = FakePlatform()
        val streamer = RecordingStreamer()
        val tool = launchAppTool(
            context = NULL_CONTEXT,
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = streamer,
            platform = platform,
        )
        val json = Json.parseToJsonElement(execTool(tool, """{"package_name":"com.icbc"}""")).jsonObject
        assertEquals("true", json["success"]?.jsonPrimitive?.content)
        assertEquals("true", json["safety_protected"]?.jsonPrimitive?.content)
        assertTrue(json["safety_note"]?.jsonPrimitive?.content?.contains("protected") == true)
        assertEquals(1, platform.launchAppCalls)
        assertEquals("streamer must not capture a protected launch", 0, streamer.calls.size)
    }

    @Test
    fun `launch_activity protected package returns warning and skips streamer`() {
        val platform = FakePlatform()
        val streamer = RecordingStreamer()
        val tool = launchActivityTool(
            context = NULL_CONTEXT,
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = streamer,
            platform = platform,
        )
        val json = Json.parseToJsonElement(
            execTool(tool, """{"package_name":"com.icbc","activity_name":".MainActivity"}""")
        ).jsonObject
        assertEquals("true", json["success"]?.jsonPrimitive?.content)
        assertEquals("true", json["safety_protected"]?.jsonPrimitive?.content)
        assertEquals(1, platform.launchActivityCalls)
        assertEquals(0, streamer.calls.size)
    }

    @Test
    fun `open_url protected handler returns warning and skips streamer`() {
        val platform = FakePlatform(handler = "com.icbc")
        val streamer = RecordingStreamer()
        val tool = openUrlTool(
            context = NULL_CONTEXT,
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = streamer,
            platform = platform,
        )
        val json = Json.parseToJsonElement(
            execTool(tool, """{"url":"https://example.com"}""")
        ).jsonObject
        assertEquals("true", json["success"]?.jsonPrimitive?.content)
        assertEquals("true", json["safety_protected"]?.jsonPrimitive?.content)
        assertEquals("com.icbc", json["handler"]?.jsonPrimitive?.content)
        assertEquals(1, platform.openUrlCalls)
        assertEquals(0, streamer.calls.size)
    }

    @Test
    fun `normal launch_app still streams and missing intent returns error without streaming`() {
        val platform = FakePlatform(handler = "com.example.app")
        val streamer = RecordingStreamer()
        val tool = launchAppTool(
            context = NULL_CONTEXT,
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = streamer,
            platform = platform,
        )
        val json = Json.parseToJsonElement(execTool(tool, """{"package_name":"com.example.app"}""")).jsonObject
        assertEquals("true", json["success"]?.jsonPrimitive?.content)
        assertFalse(json.containsKey("safety_protected"))
        assertEquals(1, streamer.calls.size)

        val noIntentPlatform = FakePlatform(launchIntent = false)
        val noIntentStreamer = RecordingStreamer()
        val noIntentTool = launchAppTool(
            context = NULL_CONTEXT,
            invocationContext = ToolInvocationContext.EMPTY,
            streamer = noIntentStreamer,
            platform = noIntentPlatform,
        )
        val error = Json.parseToJsonElement(
            execTool(noIntentTool, """{"package_name":"com.icbc"}""")
        ).jsonObject
        assertEquals("no_launch_intent", error["error"]?.jsonPrimitive?.content)
        assertEquals(0, noIntentPlatform.launchAppCalls)
        assertEquals(0, noIntentStreamer.calls.size)
    }
}
