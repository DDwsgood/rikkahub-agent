package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenStateTest {

    @Test
    fun `fnv1a64 is deterministic and order sensitive`() {
        assertEquals(fnv1a64(listOf("a", "b")), fnv1a64(listOf("a", "b")))
        assertNotEquals(fnv1a64(listOf("a", "b")), fnv1a64(listOf("b", "a")))
        // separator: ["ab","c"] must differ from ["a","bc"]
        assertNotEquals(fnv1a64(listOf("ab", "c")), fnv1a64(listOf("a", "bc")))
        assertNotEquals(fnv1a64(emptyList()), fnv1a64(listOf("")))
    }

    @Test
    fun `shadeOpen requires big systemui system window`() {
        val h = 2400
        val shade = SurfaceFacts("com.android.systemui", 3, 0, 2400)
        val statusBar = SurfaceFacts("com.android.systemui", 3, 0, 120)
        val bigAppWindow = SurfaceFacts("com.example.app", 1, 0, 2400)
        assertTrue(shadeOpen(listOf(statusBar, shade), h))
        assertFalse(shadeOpen(listOf(statusBar), h))
        assertFalse(shadeOpen(listOf(bigAppWindow), h))
        assertFalse(shadeOpen(emptyList(), h))
    }

    @Test
    fun `imeVisible detects input method window`() {
        assertTrue(imeVisible(listOf(SurfaceFacts("com.some.ime", 2, 1200, 2400))))
        assertFalse(imeVisible(listOf(SurfaceFacts("com.android.systemui", 3, 0, 120))))
    }

    @Test
    fun `parseNodeId accepts window colon index and rejects garbage`() {
        assertEquals(42 to 7, parseNodeId("42:7"))
        assertNull(parseNodeId("42"))
        assertNull(parseNodeId("42:0"))     // traversal index is 1-based
        assertNull(parseNodeId("a:b"))
        assertNull(parseNodeId("1:2:3"))
        assertNull(parseNodeId(""))
    }

    @Test
    fun `coordsOutOfBounds flags points outside the display`() {
        assertFalse(coordsOutOfBounds(0.0, 0.0, 1080, 2400))
        assertFalse(coordsOutOfBounds(1079.0, 2399.0, 1080, 2400))
        assertTrue(coordsOutOfBounds(1080.0, 100.0, 1080, 2400))
        assertTrue(coordsOutOfBounds(100.0, 2400.0, 1080, 2400))
    }

    @Test
    fun `awaitQuiet returns true once quiet window passes`() = runBlocking {
        var clock = 0L
        // no events after floor: quiet reached on first poll after quietMs
        val quiet = awaitQuiet(
            quietMs = 100, timeoutMs = 1000,
            now = { clock.also { clock += 50 } },
            lastEvent = { 0L },
            floor = 0L,
        )
        assertTrue(quiet)
    }

    @Test
    fun `awaitQuiet times out when events keep arriving`() = runBlocking {
        var clock = 0L
        val quiet = awaitQuiet(
            quietMs = 100, timeoutMs = 500,
            now = { clock.also { clock += 50 } },
            lastEvent = { clock },   // an event "just happened" at every poll
            floor = 0L,
        )
        assertFalse(quiet)
    }

    @Test
    fun `awaitQuiet floor prevents instant quiet from stale lastEvent`() = runBlocking {
        var clock = 1000L
        var polls = 0
        val quiet = awaitQuiet(
            quietMs = 100, timeoutMs = 1000,
            now = { polls++; clock.also { clock += 50 } },
            lastEvent = { 0L },      // stale: long before the action
            floor = 1000L,           // action just happened at t=1000
        )
        assertTrue(quiet)
        assertTrue("must actually wait, not return on first poll", polls > 1)
    }

    // -- safe-tree inspection / combined hash + safety ---------------------------------------

    @Test
    fun `inspectActiveTree returns allow and combined hash while recycling children`() {
        val child = TestSafetyNode(
            facts = ScreenFieldFacts(isEditable = true, hint = "Search", className = "android.widget.EditText"),
            nodeText = "hello",
            clickable = true,
            bounds = intArrayOf(1, 2, 3, 4),
        )
        val root = TestSafetyNode(
            pkg = "com.example.app",
            facts = ScreenFieldFacts(className = "android.widget.FrameLayout"),
            nodeText = "root",
            bounds = intArrayOf(0, 0, 10, 10),
            children = listOf(child),
        )
        val result = inspectActiveTree(
            tree = TestSafetyTree(rootNode = root),
            toolName = "tap",
            config = ScreenSafetyConfig(),
        )
        assertTrue(result.verdict is ScreenSafetyVerdict.Allow)
        val expected = fnv1a64(
            listOf(
                "android.widget.FrameLayout|root|null|0,0,10,10",
                "android.widget.EditText|hello|null|1,2,3,4",
            )
        )
        assertEquals(expected, result.hash)
        assertEquals(1, child.recycleCount)
        assertEquals(0, root.recycleCount)
    }

    @Test
    fun `inspectActiveTree fails closed on sensitive field keyguard unknown root and exceptions`() {
        val sensitiveChild = TestSafetyNode(
            facts = ScreenFieldFacts(isEditable = true, hint = "Enter password", className = "android.widget.EditText"),
        )
        val rootWithField = TestSafetyNode(pkg = "com.example.app", children = listOf(sensitiveChild))
        val fieldResult = inspectActiveTree(
            TestSafetyTree(rootNode = rootWithField),
            "tap",
            ScreenSafetyConfig(),
        )
        val fieldDeny = fieldResult.verdict as ScreenSafetyVerdict.Deny
        assertEquals("protected_field", fieldDeny.reason)
        assertEquals("sensitive_hint", fieldDeny.category)
        assertNull(fieldResult.hash)
        assertEquals(1, sensitiveChild.recycleCount)

        val keyguard = inspectActiveTree(
            TestSafetyTree(rootNode = TestSafetyNode(pkg = "com.example.app"), keyguardLocked = true),
            "tap",
            ScreenSafetyConfig(),
        )
        assertEquals("keyguard_locked", (keyguard.verdict as ScreenSafetyVerdict.Deny).reason)

        val nullRoot = inspectActiveTree(TestSafetyTree(rootNode = null), "tap", ScreenSafetyConfig())
        assertEquals("unknown_foreground", (nullRoot.verdict as ScreenSafetyVerdict.Deny).reason)

        val rootThrows = inspectActiveTree(TestSafetyTree(rootThrows = true), "tap", ScreenSafetyConfig())
        assertEquals("safety_check_failed", (rootThrows.verdict as ScreenSafetyVerdict.Deny).reason)
        assertEquals("guard_error", (rootThrows.verdict as ScreenSafetyVerdict.Deny).category)

        val keyguardThrows = inspectActiveTree(
            TestSafetyTree(rootNode = TestSafetyNode(), keyguardThrows = true),
            "tap",
            ScreenSafetyConfig(),
        )
        assertEquals("keyguard_locked", (keyguardThrows.verdict as ScreenSafetyVerdict.Deny).reason)

        val badFactsRoot = TestSafetyNode(classNameThrows = true)
        val badFacts = inspectActiveTree(TestSafetyTree(rootNode = badFactsRoot), "tap", ScreenSafetyConfig())
        assertEquals("safety_check_failed", (badFacts.verdict as ScreenSafetyVerdict.Deny).reason)
        assertEquals(0, badFactsRoot.recycleCount)

        val badTextChild = TestSafetyNode(textThrows = true)
        val badHashRoot = TestSafetyNode(pkg = "com.example.app", children = listOf(badTextChild))
        val badHash = inspectActiveTree(TestSafetyTree(rootNode = badHashRoot), "tap", ScreenSafetyConfig())
        assertEquals("safety_check_failed", (badHash.verdict as ScreenSafetyVerdict.Deny).reason)
        assertEquals(1, badTextChild.recycleCount)
    }

    @Test
    fun `inspectActiveTree when protection disabled still hashes without safety denial`() {
        val root = TestSafetyNode(pkg = "com.icbc", nodeText = "bank")
        val result = inspectActiveTree(
            TestSafetyTree(rootNode = root, keyguardLocked = true),
            "tap",
            ScreenSafetyConfig(enabled = false),
        )
        assertTrue(result.verdict is ScreenSafetyVerdict.Allow)
        assertEquals(
            fnv1a64(listOf("null|bank|null|0,0,0,0")),
            result.hash,
        )
        assertEquals(0, root.recycleCount)
    }

    @Test
    fun `hashTree caps matching nodes and recycles queued siblings`() {
        val first = TestSafetyNode(nodeText = "one", clickable = true)
        val second = TestSafetyNode(nodeText = "two", clickable = true)
        val third = TestSafetyNode(nodeText = "three", clickable = true)
        val root = TestSafetyNode(pkg = "com.example.app", children = listOf(first, second, third))
        val hash = hashTree(root, cap = 1)
        assertEquals(fnv1a64(listOf("null|one|null|0,0,0,0")), hash)
        assertEquals(1, first.recycleCount)
        assertEquals("queued siblings recycled after cap stop", 1, second.recycleCount)
        assertEquals(1, third.recycleCount)
        assertEquals(0, root.recycleCount)
    }

    // -- withActionEnvelope fail-closed -----------------------------------------------------

    private class ScriptedActionSafety(
        private val preflightResult: ScreenSafetyVerdict,
        private val inspectResults: List<ScreenTreeSafety>,
    ) : ActionEnvelopeSafety {
        var preflightCalls = 0
        var inspectCalls = 0
        var preflightThrows = false
        var inspectThrows = false

        override suspend fun preflight(toolName: String, config: ScreenSafetyConfig): ScreenSafetyVerdict {
            preflightCalls++
            if (preflightThrows) error("preflight boom")
            return preflightResult
        }

        override suspend fun inspectTree(toolName: String, config: ScreenSafetyConfig): ScreenTreeSafety {
            inspectCalls++
            if (inspectThrows) error("inspect boom")
            return inspectResults.getOrElse(inspectCalls - 1) { inspectResults.last() }
        }
    }

    private suspend fun blockedResultOf(
        safety: ActionEnvelopeSafety,
        config: ScreenSafetyConfig = ScreenSafetyConfig(),
        actInvoked: () -> Unit = {},
        act: suspend () -> JsonObject = {
            actInvoked()
            buildJsonObject { put("success", true) }
        },
    ): Pair<JsonObject, Boolean> {
        var invoked = false
        val result = withActionEnvelopeCore(
            toolName = "tap",
            safetyConfig = config,
            safety = safety,
            now = { 42L },
            awaitQuietAfter = { true },
            screenState = { _, _ -> buildJsonObject { put("state", true) } },
            onBlocked = { ScreenSafetyGuard.blockedEnvelope(it) },
            act = {
                invoked = true
                act()
            },
        )
        return result to invoked
    }

    @Test
    fun `withActionEnvelope blocks when second tree check is unsafe after allow preflight`() = runBlocking {
        val cases = listOf(
            ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, "tap"),
            ScreenSafetyVerdict.Deny("protected_app", "banking", "com.icbc", "tap"),
            ScreenSafetyVerdict.Deny("protected_field", "sensitive_hint", "com.example.app", "tap"),
        )
        cases.forEach { secondDeny ->
            val safety = ScriptedActionSafety(
                preflightResult = ScreenSafetyVerdict.Allow,
                inspectResults = listOf(ScreenTreeSafety(secondDeny, null)),
            )
            var actCalls = 0
            val (result, _) = blockedResultOf(safety, act = {
                actCalls++
                buildJsonObject { put("success", true) }
            })
            assertEquals("screen_safety_blocked", result["error"]?.jsonPrimitive?.content)
            assertEquals(secondDeny.reason, result["reason"]?.jsonPrimitive?.content)
            secondDeny.category?.let { assertEquals(it, result["category"]?.jsonPrimitive?.content) }
            assertEquals("act must not run when second safety check denies", 0, actCalls)
            assertEquals(1, safety.preflightCalls)
            assertEquals(1, safety.inspectCalls)
        }
    }

    @Test
    fun `withActionEnvelope blocks on preflight denial and fail-closed exceptions`() = runBlocking {
        val preflightDeny = ScriptedActionSafety(
            preflightResult = ScreenSafetyVerdict.Deny("protected_app", "banking", "com.icbc", "tap"),
            inspectResults = emptyList(),
        )
        val (denied, deniedInvoked) = blockedResultOf(preflightDeny)
        assertEquals("screen_safety_blocked", denied["error"]?.jsonPrimitive?.content)
        assertEquals("protected_app", denied["reason"]?.jsonPrimitive?.content)
        assertFalse(deniedInvoked)
        assertEquals("second check must not run after preflight deny", 0, preflightDeny.inspectCalls)

        val preflightThrows = ScriptedActionSafety(
            preflightResult = ScreenSafetyVerdict.Allow,
            inspectResults = emptyList(),
        ).apply { preflightThrows = true }
        val (failedPreflight, failedPreflightInvoked) = blockedResultOf(preflightThrows)
        assertEquals("screen_safety_blocked", failedPreflight["error"]?.jsonPrimitive?.content)
        assertEquals("safety_check_failed", failedPreflight["reason"]?.jsonPrimitive?.content)
        assertEquals("guard_error", failedPreflight["category"]?.jsonPrimitive?.content)
        assertFalse(failedPreflightInvoked)

        val inspectThrows = ScriptedActionSafety(
            preflightResult = ScreenSafetyVerdict.Allow,
            inspectResults = emptyList(),
        ).apply { inspectThrows = true }
        val (failedInspect, failedInspectInvoked) = blockedResultOf(inspectThrows)
        assertEquals("screen_safety_blocked", failedInspect["error"]?.jsonPrimitive?.content)
        assertEquals("safety_check_failed", failedInspect["reason"]?.jsonPrimitive?.content)
        assertFalse(failedInspectInvoked)
    }

    @Test
    fun `withActionEnvelope disabled protection still runs action and hashes tree`() = runBlocking {
        val tree = TestSafetyTree(
            rootNode = TestSafetyNode(pkg = "com.icbc", nodeText = "bank"),
            keyguardLocked = true,
        )
        var actCalls = 0
        val result = withActionEnvelopeCore(
            toolName = "tap",
            safetyConfig = ScreenSafetyConfig(enabled = false),
            safety = TreeActionEnvelopeSafety(tree),
            now = { 100L },
            awaitQuietAfter = { true },
            screenState = { changed, timedOut ->
                buildJsonObject {
                    put("changed", changed == true)
                    put("timed_out", timedOut)
                }
            },
            onBlocked = { ScreenSafetyGuard.blockedEnvelope(it) },
            act = {
                actCalls++
                buildJsonObject { put("success", true) }
            },
        )
        assertEquals(1, actCalls)
        assertEquals("true", result["success"]?.jsonPrimitive?.content)
        assertTrue(result.containsKey("after"))
        val after = result["after"]!!.jsonObject
        assertEquals("false", after["changed"]?.jsonPrimitive?.content)
        assertEquals("false", after["timed_out"]?.jsonPrimitive?.content)
    }

    @Test
    fun `withActionEnvelope reports screen changed when before and after hashes differ`() = runBlocking {
        val safety = object : ActionEnvelopeSafety {
            var inspectCount = 0
            override suspend fun preflight(toolName: String, config: ScreenSafetyConfig): ScreenSafetyVerdict =
                ScreenSafetyVerdict.Allow
            override suspend fun inspectTree(toolName: String, config: ScreenSafetyConfig): ScreenTreeSafety {
                inspectCount++
                return ScreenTreeSafety(ScreenSafetyVerdict.Allow, inspectCount.toLong())
            }
        }
        var quietFloor = -1L
        val result = withActionEnvelopeCore(
            toolName = "tap",
            safetyConfig = ScreenSafetyConfig(),
            safety = safety,
            now = { 55L },
            awaitQuietAfter = { floor ->
                quietFloor = floor
                true
            },
            screenState = { changed, timedOut ->
                buildJsonObject {
                    put("changed", changed == true)
                    put("timed_out", timedOut)
                }
            },
            onBlocked = { ScreenSafetyGuard.blockedEnvelope(it) },
            act = { buildJsonObject { put("success", true) } },
        )
        assertEquals(55L, quietFloor)
        assertEquals("true", result["after"]!!.jsonObject["changed"]?.jsonPrimitive?.content)
        assertEquals("false", result["after"]!!.jsonObject["timed_out"]?.jsonPrimitive?.content)
    }

    @Test
    fun `withActionEnvelope passes through tool error without after state`() = runBlocking {
        val safety = ScriptedActionSafety(
            preflightResult = ScreenSafetyVerdict.Allow,
            inspectResults = listOf(ScreenTreeSafety(ScreenSafetyVerdict.Allow, 1L)),
        )
        var quietCalled = false
        val result = withActionEnvelopeCore(
            toolName = "tap",
            safetyConfig = ScreenSafetyConfig(),
            safety = safety,
            now = { 0L },
            awaitQuietAfter = {
                quietCalled = true
                true
            },
            screenState = { _, _ -> buildJsonObject { put("unexpected", true) } },
            onBlocked = { ScreenSafetyGuard.blockedEnvelope(it) },
            act = { buildJsonObject { put("error", "out_of_bounds") } },
        )
        assertEquals("out_of_bounds", result["error"]?.jsonPrimitive?.content)
        assertFalse(result.containsKey("after"))
        assertFalse(quietCalled)
    }

}
