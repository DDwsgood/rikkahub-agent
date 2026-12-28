package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put

/**
 * Framework-free inputs describing the live state of the accessibility service.
 *
 * The process-local `RikkaAccessibilityService.instance` singleton can remain set after the system
 * marks the service crashed/unbound without delivering `onUnbind`, so instance presence alone is
 * not liveness. These facts separate:
 *  - `enabledInSettings`: the user's Settings.Secure entry (intent),
 *  - `systemBound`: AccessibilityManager's bound-service list (OS binding),
 *  - `instancePresent`: the in-process service object still exists,
 *  - `lifecycleConnected`: the service's own onServiceConnected/onUnbind/onDestroy state,
 *  - `interactionResponsive`: whether the service can currently reach interactive windows
 *    (`null` when not probed, e.g. screen off).
 */
internal data class AccessibilityServiceFacts(
    val enabledInSettings: Boolean,
    val systemBound: Boolean,
    val instancePresent: Boolean,
    val lifecycleConnected: Boolean,
    val interactionResponsive: Boolean? = null,
    val failureHint: String? = null,
)

data class AccessibilityServiceStatus(
    val enabled: Boolean,
    val systemBound: Boolean,
    val boundOrConnected: Boolean,
    val instancePresent: Boolean,
    val lifecycleConnected: Boolean,
    val responsive: Boolean?,
    val failureHint: String?,
    val running: Boolean,
    val crashedHint: Boolean,
    val notActiveReason: String?,
)

internal fun evaluateAccessibilityServiceStatus(
    facts: AccessibilityServiceFacts,
): AccessibilityServiceStatus {
    val connected = facts.instancePresent && facts.lifecycleConnected
    val responsive = if (connected) facts.interactionResponsive else null
    // Operational "running" requires all three layers: settings enabled, OS-bound, and a
    // connected in-process service whose interaction probe has not failed. `responsive == null`
    // (screen off / not probed) does not downgrade a connected service.
    val running = facts.enabledInSettings &&
        facts.systemBound &&
        connected &&
        responsive != false
    val boundOrConnected = facts.systemBound || connected
    val crashedHint = !running && (
        facts.enabledInSettings ||
            facts.instancePresent ||
            facts.systemBound ||
            facts.failureHint != null
        )
    val notActiveReason = when {
        running -> null
        !facts.enabledInSettings && !facts.systemBound && !facts.instancePresent -> "accessibility_disabled"
        facts.instancePresent && !facts.lifecycleConnected -> "accessibility_connection_stale"
        connected && responsive == false -> "accessibility_unresponsive"
        facts.enabledInSettings && !facts.systemBound && !connected -> "accessibility_not_bound"
        facts.enabledInSettings && facts.systemBound && !connected -> "accessibility_not_connected"
        !facts.enabledInSettings -> "accessibility_disabled"
        else -> "accessibility_not_active"
    }
    return AccessibilityServiceStatus(
        enabled = facts.enabledInSettings,
        systemBound = facts.systemBound,
        boundOrConnected = boundOrConnected,
        instancePresent = facts.instancePresent,
        lifecycleConnected = facts.lifecycleConnected,
        responsive = responsive,
        failureHint = facts.failureHint,
        running = running,
        crashedHint = crashedHint,
        notActiveReason = notActiveReason,
    )
}

/**
 * Adds the backward-compatible `accessibilityEnabled`/`accessibilityRunning` fields plus explicit
 * binding/liveness fields to STATUS.permissions. Existing consumers reading only the old booleans
 * keep working; `accessibilityRunning` now reflects the operational status (false when crashed or
 * unresponsive).
 */
internal fun JsonObjectBuilder.putAccessibilityServiceStatus(status: AccessibilityServiceStatus) {
    put("accessibilityEnabled", status.enabled)
    put("accessibilityRunning", status.running)
    put("accessibilityBoundOrConnected", status.boundOrConnected)
    put("accessibilityInstancePresent", status.instancePresent)
    put("accessibilityLifecycleConnected", status.lifecycleConnected)
    put("accessibilitySystemBound", status.systemBound)
    status.responsive?.let { put("accessibilityResponsive", it) }
    put("accessibilityCrashedHint", status.crashedHint)
    status.notActiveReason?.let { put("accessibilityNotActiveReason", it) }
    status.failureHint?.let { put("accessibilityFailureHint", it) }
}
