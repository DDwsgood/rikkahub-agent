package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityServiceStatusTest {

    private fun evaluate(
        enabled: Boolean = true,
        bound: Boolean = true,
        instance: Boolean = true,
        connected: Boolean = true,
        responsive: Boolean? = true,
        failureHint: String? = null,
    ): AccessibilityServiceStatus = evaluateAccessibilityServiceStatus(
        AccessibilityServiceFacts(
            enabledInSettings = enabled,
            systemBound = bound,
            instancePresent = instance,
            lifecycleConnected = connected,
            interactionResponsive = responsive,
            failureHint = failureHint,
        )
    )

    @Test
    fun `normal connected bound responsive service is running`() {
        val status = evaluate()
        assertTrue(status.running)
        assertTrue(status.boundOrConnected)
        assertTrue(status.enabled)
        assertTrue(status.systemBound)
        assertTrue(status.instancePresent)
        assertTrue(status.lifecycleConnected)
        assertEquals(true, status.responsive)
        assertFalse(status.crashedHint)
        assertNull(status.notActiveReason)
    }

    @Test
    fun `disabled service is not running and not reported as crashed`() {
        val status = evaluate(
            enabled = false,
            bound = false,
            instance = false,
            connected = false,
            responsive = null,
        )
        assertFalse(status.running)
        assertFalse(status.crashedHint)
        assertEquals("accessibility_disabled", status.notActiveReason)
    }

    @Test
    fun `enabled but unbound service reports crashed hint instead of running`() {
        val status = evaluate(bound = false, instance = false, connected = false, responsive = null)
        assertFalse(status.running)
        assertTrue(status.enabled)
        assertTrue(status.crashedHint)
        assertEquals("accessibility_not_bound", status.notActiveReason)
    }

    @Test
    fun `stale singleton after unhandled crash is not running even when lifecycle flag stayed set`() {
        // The report's failure mode: instance never cleared, settings enabled, but OS binding
        // dropped/crashed. The system bound probe catches it.
        val status = evaluate(bound = false, instance = true, connected = true, responsive = null)
        assertFalse(status.running)
        assertTrue(status.boundOrConnected) // lifecycle still claims connected
        assertTrue(status.crashedHint)
        assertEquals("accessibility_not_bound", status.notActiveReason)
    }

    @Test
    fun `dual bound-but-unresponsive stale state fails closed with unresponsive reason`() {
        // Report initial dumpsys showed the service in both Bound services and Crashed services,
        // while screenshot/read operations failed with internal_error/no_active_window.
        val status = evaluate(bound = true, instance = true, connected = true, responsive = false)
        assertFalse(status.running)
        assertTrue(status.boundOrConnected)
        assertEquals(false, status.responsive)
        assertTrue(status.crashedHint)
        assertEquals("accessibility_unresponsive", status.notActiveReason)
    }

    @Test
    fun `lifecycle disconnect flags stale instance as not running`() {
        val status = evaluate(instance = true, connected = false, responsive = null)
        assertFalse(status.running)
        assertTrue(status.crashedHint)
        assertEquals("accessibility_connection_stale", status.notActiveReason)
        assertNull(status.responsive)
    }

    @Test
    fun `unknown responsiveness while screen off does not downgrade a connected service`() {
        val status = evaluate(responsive = null)
        assertTrue(status.running)
        assertFalse(status.crashedHint)
        assertNull(status.responsive)
    }

    @Test
    fun `stale bound service with no instance and settings enabled reports not connected`() {
        val status = evaluate(bound = true, instance = false, connected = false, responsive = null)
        assertFalse(status.running)
        assertTrue(status.crashedHint)
        assertTrue(status.boundOrConnected)
        assertEquals("accessibility_not_connected", status.notActiveReason)
    }

    @Test
    fun `STATUS permissions JSON keeps old booleans and adds explicit diagnostics`() {
        val normal = evaluate()
        val normalJson = buildJsonObject { putAccessibilityServiceStatus(normal) }
        assertEquals("true", normalJson["accessibilityEnabled"]?.jsonPrimitive?.content)
        assertEquals("true", normalJson["accessibilityRunning"]?.jsonPrimitive?.content)
        assertEquals("true", normalJson["accessibilityBoundOrConnected"]?.jsonPrimitive?.content)
        assertEquals("true", normalJson["accessibilityInstancePresent"]?.jsonPrimitive?.content)
        assertEquals("true", normalJson["accessibilityLifecycleConnected"]?.jsonPrimitive?.content)
        assertEquals("true", normalJson["accessibilitySystemBound"]?.jsonPrimitive?.content)
        assertEquals(true, normalJson["accessibilityResponsive"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(false, normalJson["accessibilityCrashedHint"]?.jsonPrimitive?.booleanOrNull)
        assertFalse(normalJson.containsKey("accessibilityNotActiveReason"))

        val crashed = evaluate(bound = true, instance = true, connected = true, responsive = false)
        val crashedJson = buildJsonObject { putAccessibilityServiceStatus(crashed) }
        assertEquals("true", crashedJson["accessibilityEnabled"]?.jsonPrimitive?.content)
        assertEquals("false", crashedJson["accessibilityRunning"]?.jsonPrimitive?.content)
        assertEquals("true", crashedJson["accessibilityBoundOrConnected"]?.jsonPrimitive?.content)
        assertEquals("true", crashedJson["accessibilityInstancePresent"]?.jsonPrimitive?.content)
        assertEquals("true", crashedJson["accessibilitySystemBound"]?.jsonPrimitive?.content)
        assertEquals(false, crashedJson["accessibilityResponsive"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(true, crashedJson["accessibilityCrashedHint"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(
            "accessibility_unresponsive",
            crashedJson["accessibilityNotActiveReason"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `withService fails closed offline without invoking block and keeps error envelope`() = runBlocking {
        var invoked = false
        val result: JsonObject = AccessibilityServiceHandle.withService {
            invoked = true
            buildJsonObject { put("success", true) }
        }
        assertFalse("block must not run when service is offline", invoked)
        assertEquals("AccessibilityService not active", result["error"]?.jsonPrimitive?.content)
        assertEquals(
            "Enable RikkaHub in Settings → Accessibility → Installed Apps",
            result["recovery"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `notActiveEnvelope includes optional reason while preserving legacy fields`() {
        val legacy = AccessibilityServiceHandle.notActiveEnvelope()
        assertEquals("AccessibilityService not active", legacy["error"]?.jsonPrimitive?.content)
        assertFalse(legacy.containsKey("reason"))
        val withReason = AccessibilityServiceHandle.notActiveEnvelope("accessibility_unresponsive")
        assertEquals("AccessibilityService not active", withReason["error"]?.jsonPrimitive?.content)
        assertEquals("accessibility_unresponsive", withReason["reason"]?.jsonPrimitive?.content)
        assertTrue(withReason.toString().contains("recovery"))
    }
}
