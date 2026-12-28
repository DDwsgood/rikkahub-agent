package me.rerere.rikkahub.data.ai.tools.local

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.service.RikkaAccessibilityService

/**
 * Injectable execution seam for screen tools. Production ([LiveScreenToolRuntime]) resolves
 * the live AccessibilityService and runs the shared guard/envelope logic; JVM tests inject a
 * runtime backed by a fake [ScreenSafetyTree] so guard denials are exercised end-to-end
 * without constructing Android framework objects.
 */
interface ScreenToolRuntime {

    /** Runs a gesture/node action through the shared fail-closed action envelope. */
    suspend fun runAction(
        toolName: String,
        safetyConfig: ScreenSafetyConfig,
        act: suspend (RikkaAccessibilityService) -> JsonObject,
    ): JsonObject

    /**
     * Resolves the active window root, evaluates the root safety guard, then runs [block].
     * When no active window exists [onNoActiveWindow] builds the tool-specific envelope.
     */
    suspend fun runWithActiveWindow(
        toolName: String,
        safetyConfig: ScreenSafetyConfig,
        onNoActiveWindow: suspend (RikkaAccessibilityService) -> JsonObject,
        block: suspend (RikkaAccessibilityService, AccessibilityNodeInfo) -> JsonObject,
    ): JsonObject
}

object LiveScreenToolRuntime : ScreenToolRuntime {
    override suspend fun runAction(
        toolName: String,
        safetyConfig: ScreenSafetyConfig,
        act: suspend (RikkaAccessibilityService) -> JsonObject,
    ): JsonObject = AccessibilityServiceHandle.withService { svc ->
        withActionEnvelope(
            svc = svc,
            toolName = toolName,
            safetyConfig = safetyConfig,
            act = act,
        )
    }

    override suspend fun runWithActiveWindow(
        toolName: String,
        safetyConfig: ScreenSafetyConfig,
        onNoActiveWindow: suspend (RikkaAccessibilityService) -> JsonObject,
        block: suspend (RikkaAccessibilityService, AccessibilityNodeInfo) -> JsonObject,
    ): JsonObject = AccessibilityServiceHandle.withService { svc ->
        val root = try {
            svc.rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (root == null) {
            onNoActiveWindow(svc)
        } else {
            val safety = ScreenSafetyGuard.evaluateRoot(svc, root, toolName, safetyConfig)
            if (safety is ScreenSafetyVerdict.Deny) {
                ScreenSafetyGuard.blockedResult(svc, toolName, safety)
            } else {
                block(svc, root)
            }
        }
    }
}

internal fun JsonObject.isScreenSafetyBlocked(): Boolean =
    (this["error"] as? JsonPrimitive)?.contentOrNull == "screen_safety_blocked"
