package me.rerere.rikkahub.data.ai.tools.local

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.service.RikkaAccessibilityService

/**
 * Bridge between the LLM tool factories and the live AccessibilityService.
 * The service publishes itself via [RikkaAccessibilityService.instance]; this object
 * validates that the process-local singleton is actually connected, OS-bound and responsive
 * before exposing it to tools, so a stale singleton after a system-side crash/unbind cannot
 * make tools report the service as active.
 */
object AccessibilityServiceHandle {

    /** True iff our component is listed in Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES. */
    fun isEnabledInSettings(ctx: Context): Boolean {
        val expected = ComponentName(ctx, RikkaAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(":").any { it.equals(expected, ignoreCase = true) }
    }

    /**
     * True iff AccessibilityManager reports our component in its currently bound services.
     * AOSP populates getEnabledAccessibilityServiceList() from mBoundServices (not the
     * Settings.Secure intent string), so a crashed service disappears from this list.
     */
    fun isSystemBound(ctx: Context): Boolean {
        val expected = ComponentName(ctx, RikkaAccessibilityService::class.java)
        val expectedLong = expected.flattenToString()
        val expectedShort = expected.flattenToShortString()
        val manager = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            ?: return false
        return try {
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { info ->
                    val id = info.id
                    id != null && (
                        id.equals(expectedLong, ignoreCase = true) ||
                            id.equals(expectedShort, ignoreCase = true)
                        )
                }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * True iff the service is enabled, bound/connected and its interaction probe is not failing.
     * Safe to call offline in JVM tests: returns false immediately when no service instance exists.
     */
    fun isRunning(): Boolean = resolveActiveService().service != null

    /**
     * Resolves the live service only when it is truly operational; otherwise null. Used by
     * screen-adjacent tools and diagnostics so a stale instance fails closed.
     */
    fun activeService(): RikkaAccessibilityService? = resolveActiveService().service

    /** Full status snapshot for diagnostics/STATUS. Uses [ctx] for Settings/Secure and the
     *  system bound-service probes; interaction probing is skipped when no service exists. */
    internal fun status(ctx: Context): AccessibilityServiceStatus {
        val svc = RikkaAccessibilityService.instance
        return buildStatus(ctx, svc)
    }

    /**
     * Runs [block] with the live service if it's connected/operational; otherwise returns the
     * standard service-not-active envelope as a JsonObject. Tools should wrap their entire
     * execute() body in this call.
     */
    suspend fun withService(
        block: suspend (RikkaAccessibilityService) -> JsonObject
    ): JsonObject {
        val resolved = resolveActiveService()
        val svc = resolved.service ?: return notActiveEnvelope(resolved.reason)
        return block(svc)
    }

    fun notActiveEnvelope(reason: String? = null): JsonObject = buildJsonObject {
        put("error", "AccessibilityService not active")
        if (reason != null) put("reason", reason)
        put("recovery", "Enable RikkaHub in Settings → Accessibility → Installed Apps")
    }

    private data class ResolvedService(
        val service: RikkaAccessibilityService?,
        val reason: String?,
    )

    private fun resolveActiveService(): ResolvedService {
        val svc = RikkaAccessibilityService.instance ?: return ResolvedService(null, null)
        if (!svc.isConnected) {
            return ResolvedService(null, "accessibility_connection_stale")
        }
        val ctx = svc.applicationContext ?: svc
        val status = buildStatus(ctx, svc)
        return if (status.running) {
            ResolvedService(svc, null)
        } else {
            ResolvedService(null, status.notActiveReason ?: "accessibility_not_active")
        }
    }

    private fun buildStatus(ctx: Context, svc: RikkaAccessibilityService?): AccessibilityServiceStatus {
        val instancePresent = svc != null
        val lifecycleConnected = svc?.isConnected == true
        val enabled = isEnabledInSettings(ctx)
        val systemBound = isSystemBound(ctx)
        val responsive = if (svc != null && lifecycleConnected && enabled && systemBound) {
            probeInteraction(svc)
        } else {
            null
        }
        return evaluateAccessibilityServiceStatus(
            AccessibilityServiceFacts(
                enabledInSettings = enabled,
                systemBound = systemBound,
                instancePresent = instancePresent,
                lifecycleConnected = lifecycleConnected,
                interactionResponsive = responsive,
                failureHint = svc?.connectionFailureHint,
            )
        )
    }

    private fun probeInteraction(svc: RikkaAccessibilityService): Boolean? {
        if (!svc.isConnected) return null
        val powerManager = svc.getSystemService(Context.POWER_SERVICE) as? PowerManager
        // With the screen off there may be no interactive windows to probe; do not treat that
        // as a connection failure (tools still fail closed via their own safety/root checks).
        if (powerManager != null && !powerManager.isInteractive) return null
        return svc.isInteractionResponsive()
    }
}
