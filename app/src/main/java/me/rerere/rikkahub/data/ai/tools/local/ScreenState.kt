package me.rerere.rikkahub.data.ai.tools.local

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.service.RikkaAccessibilityService

// Pure core of the post-action screen-state envelope. Everything in this section is
// JVM-testable: no framework calls, no Context.

/** FNV-1a 64-bit over the UTF-8 bytes of each part, order sensitive, with a separator
 *  fold between parts so ["ab","c"] and ["a","bc"] hash differently. */
internal fun fnv1a64(parts: Iterable<String>): Long {
    var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325, FNV offset basis
    val prime = 0x100000001b3L
    for (part in parts) {
        for (b in part.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toLong() and 0xff)
            hash *= prime
        }
        hash = hash xor 0x1f
        hash *= prime
    }
    return hash
}

/** The facts about one on-screen window that the surface heuristics need. */
internal data class SurfaceFacts(
    val pkg: String,
    val type: Int,
    val top: Int,
    val bottom: Int,
)

/** The notification shade (or quick settings) is a SystemUI-owned TYPE_SYSTEM window
 *  covering more than half the display height. Status bar alone is far smaller. */
internal fun shadeOpen(windows: List<SurfaceFacts>, displayHeight: Int): Boolean =
    windows.any {
        it.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
            it.pkg.contains("systemui") &&
            (it.bottom - it.top) > displayHeight / 2
    }

internal fun imeVisible(windows: List<SurfaceFacts>): Boolean =
    windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

/** Parses the "windowId:traversalIndex" node_id emitted by read_window_tree.
 *  Traversal indices are 1-based (the service counts nodes from 1). */
internal fun parseNodeId(raw: String): Pair<Int, Int>? {
    val parts = raw.split(":")
    if (parts.size != 2) return null
    val windowId = parts[0].toIntOrNull() ?: return null
    val traversalIndex = parts[1].toIntOrNull() ?: return null
    if (traversalIndex < 1) return null
    return windowId to traversalIndex
}

/** Negative coordinates are rejected earlier by the tools; this catches the far edges. */
internal fun coordsOutOfBounds(x: Double, y: Double, displayW: Int, displayH: Int): Boolean =
    x >= displayW || y >= displayH

/**
 * Waits until [quietMs] elapse with no window event, or [timeoutMs] total. [floor] is the
 * uptime at which the action was dispatched: the quiet window is measured from
 * max(lastEvent(), floor) so a stale lastEvent cannot satisfy the wait instantly.
 * Returns true if the UI went quiet, false on timeout.
 */
internal suspend fun awaitQuiet(
    quietMs: Long,
    timeoutMs: Long,
    now: () -> Long,
    lastEvent: () -> Long,
    floor: Long,
): Boolean {
    val start = now()
    while (true) {
        val n = now()
        if (n - maxOf(lastEvent(), floor) >= quietMs) return true
        if (n - start >= timeoutMs) return false
        delay(25)
    }
}

// Framework half: capture from the live service. Kept out of the pure core above so the
// core stays JVM-testable.

private const val SETTLE_QUIET_MS = 300L
private const val SETTLE_TIMEOUT_MS = 2_000L
private const val HASH_NODE_CAP = 500

internal fun surfaceFactsOf(svc: RikkaAccessibilityService): List<SurfaceFacts> =
    try {
        svc.windows.orEmpty().map { w ->
            val r = Rect()
            w.getBoundsInScreen(r)
            SurfaceFacts(
                pkg = w.root?.packageName?.toString().orEmpty(),
                type = w.type,
                top = r.top,
                bottom = r.bottom,
            )
        }
    } catch (t: Throwable) {
        Log.w("ScreenState", "getWindows failed: ${t::class.java.simpleName}")
        emptyList()
    }

/** Same predicate as WindowTreeTool.defaultFilter, expressed over the JVM-testable node. */
internal fun isDefaultHashNode(node: SafetyNode): Boolean {
    if (!node.isVisibleToUser) return false
    if (node.isClickable || node.isScrollable || node.isEditable) return true
    return !node.text.isNullOrEmpty() || !node.contentDescription.isNullOrEmpty()
}

/**
 * Hash of the filtered node tree. Stops after [cap] matching nodes (same cap semantics as
 * the previous svc.traverseTree(recycle=true) implementation) and recycles visited non-root
 * nodes through [SafetyNode.recycle].
 */
internal fun hashTree(root: SafetyNode, cap: Int = HASH_NODE_CAP): Long {
    val parts = mutableListOf<String>()
    ScreenSafetyGuard.walkSafetyTree(root) { node, _ ->
        if (parts.size >= cap) return@walkSafetyTree true
        if (isDefaultHashNode(node)) {
            val bounds = node.boundsInScreen()
            parts.add(
                "${node.className}|${node.text}|${node.contentDescription}|" +
                    "${bounds[0]},${bounds[1]},${bounds[2]},${bounds[3]}"
            )
            if (parts.size >= cap) return@walkSafetyTree true
        }
        false
    }
    return fnv1a64(parts)
}

/** Hash of the filtered node tree; null when there is no active window. */
internal fun treeHash(svc: RikkaAccessibilityService): Long? {
    val root = AccessibilityScreenSafetyTree(svc).rootInActiveWindow() ?: return null
    return hashTree(root)
}

/**
 * One combined safety + hash inspection of the active window. When protection is enabled,
 * the entire node tree is safety-checked in the same traversal that computes the change
 * hash (first [hashCap] matching nodes), so no sensitive field is skipped to bound hashing
 * and there is no second full-tree pass. Fails closed on keyguard / unknown foreground /
 * unreadable tree / guard exception.
 */
internal data class ScreenTreeSafety(
    val verdict: ScreenSafetyVerdict,
    val hash: Long?,
)

internal fun inspectActiveTree(
    tree: ScreenSafetyTree,
    toolName: String,
    config: ScreenSafetyConfig,
    hashCap: Int = HASH_NODE_CAP,
): ScreenTreeSafety {
    if (!config.enabled) {
        val hash = try {
            val root = tree.rootInActiveWindow() ?: return ScreenTreeSafety(ScreenSafetyVerdict.Allow, null)
            hashTree(root, hashCap)
        } catch (_: Throwable) {
            null
        }
        return ScreenTreeSafety(ScreenSafetyVerdict.Allow, hash)
    }
    val locked = try {
        tree.isKeyguardLocked()
    } catch (_: Throwable) {
        true
    }
    if (locked) {
        return ScreenTreeSafety(
            ScreenSafetyVerdict.Deny("keyguard_locked", "system_auth", null, toolName),
            null,
        )
    }
    val root = try {
        tree.rootInActiveWindow()
    } catch (_: Throwable) {
        return ScreenTreeSafety(
            ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName),
            null,
        )
    } ?: return ScreenTreeSafety(
        ScreenSafetyVerdict.Deny("unknown_foreground", "unknown", null, toolName),
        null,
    )
    val pkg = try {
        root.packageName
    } catch (_: Throwable) {
        return ScreenTreeSafety(
            ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName),
            null,
        )
    }
    val foreground = ScreenSafetyGuard.evaluateForeground(pkg, config, toolName)
    if (foreground is ScreenSafetyVerdict.Deny) {
        return ScreenTreeSafety(foreground, null)
    }
    val parts = mutableListOf<String>()
    var sensitive: SensitiveFieldReason? = null
    return try {
        ScreenSafetyGuard.walkSafetyTree(root) { node, _ ->
            val reason = ScreenSafetyGuard.sensitiveFieldReason(ScreenSafetyGuard.screenFieldFactsOf(node))
            if (reason != null) {
                sensitive = reason
                true
            } else {
                if (parts.size < hashCap && isDefaultHashNode(node)) {
                    val bounds = node.boundsInScreen()
                    parts.add(
                        "${node.className}|${node.text}|${node.contentDescription}|" +
                            "${bounds[0]},${bounds[1]},${bounds[2]},${bounds[3]}"
                    )
                }
                false
            }
        }
        val found = sensitive
        if (found != null) {
            ScreenTreeSafety(
                ScreenSafetyVerdict.Deny(
                    reason = "protected_field",
                    category = found.wire,
                    packageName = pkg?.takeIf { it.isNotBlank() },
                    toolName = toolName,
                ),
                null,
            )
        } else {
            ScreenTreeSafety(ScreenSafetyVerdict.Allow, fnv1a64(parts))
        }
    } catch (_: Throwable) {
        ScreenTreeSafety(
            ScreenSafetyVerdict.Deny(
                reason = "safety_check_failed",
                category = "guard_error",
                packageName = pkg?.takeIf { it.isNotBlank() },
                toolName = toolName,
            ),
            null,
        )
    }
}

/** Seam for [withActionEnvelopeCore] so the fail-closed action path is JVM-testable. */
internal interface ActionEnvelopeSafety {
    suspend fun preflight(toolName: String, config: ScreenSafetyConfig): ScreenSafetyVerdict
    suspend fun inspectTree(toolName: String, config: ScreenSafetyConfig): ScreenTreeSafety
}

internal class TreeActionEnvelopeSafety(
    private val tree: ScreenSafetyTree,
) : ActionEnvelopeSafety {
    override suspend fun preflight(toolName: String, config: ScreenSafetyConfig): ScreenSafetyVerdict =
        ScreenSafetyGuard.evaluateActiveScreen(tree, toolName, config)

    override suspend fun inspectTree(toolName: String, config: ScreenSafetyConfig): ScreenTreeSafety =
        inspectActiveTree(tree, toolName, config)
}

/**
 * Compact screen-state object. screenChanged: true/false when both hashes were captured,
 * null to omit the field (observation tools, capture failure). False-y fields are omitted
 * to save tokens; "display" is always present so the model knows the coordinate space.
 */
internal fun screenStateJson(
    svc: RikkaAccessibilityService,
    screenChanged: Boolean?,
    settleTimedOut: Boolean = false,
    safetyConfig: ScreenSafetyConfig = ScreenSafetyConfig(),
): JsonObject {
    val root = try { svc.rootInActiveWindow } catch (t: Throwable) { null }
    val windows = surfaceFactsOf(svc)
    val dm = svc.resources.displayMetrics
    val pm = svc.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val km = svc.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    val rootPackage = root?.packageName?.toString() ?: ""
    val protectedForeground = safetyConfig.enabled &&
        (rootPackage.isBlank() || ScreenSafetyGuard.isProtectedPackage(rootPackage, safetyConfig))
    return buildJsonObject {
        put("package", JsonPrimitive(rootPackage))
        if (protectedForeground) {
            // Never expose the window title of a protected app (it can contain account data).
            put("safety_protected", JsonPrimitive(true))
        } else {
            root?.window?.title?.toString()?.takeIf { it.isNotEmpty() }?.let {
                put("window", JsonPrimitive(it))
            }
        }
        if (shadeOpen(windows, dm.heightPixels)) put("shade_open", JsonPrimitive(true))
        if (imeVisible(windows)) put("ime_visible", JsonPrimitive(true))
        if (pm?.isInteractive == false) put("screen_on", JsonPrimitive(false))
        if (km?.isKeyguardLocked == true) put("keyguard_locked", JsonPrimitive(true))
        put("display", buildJsonObject {
            put("w", JsonPrimitive(dm.widthPixels))
            put("h", JsonPrimitive(dm.heightPixels))
        })
        if (screenChanged != null) put("screen_changed", JsonPrimitive(screenChanged))
        if (settleTimedOut) put("settle", JsonPrimitive("timeout"))
    }
}

/**
 * JVM-testable core of the action envelope. Safety checks fail closed: both the complete
 * preflight and the combined tree-inspection/hash pass must allow the action, otherwise
 * [act] is never invoked and a structured refusal envelope is returned. Any guard exception
 * becomes a `safety_check_failed` deny. When protection is disabled the safety layer
 * returns Allow and the action still runs while tree hashing is still populated for
 * screen_changed.
 */
internal suspend fun withActionEnvelopeCore(
    toolName: String,
    safetyConfig: ScreenSafetyConfig,
    safety: ActionEnvelopeSafety,
    now: () -> Long,
    awaitQuietAfter: suspend (Long) -> Boolean,
    screenState: (Boolean?, Boolean) -> JsonObject,
    onBlocked: (ScreenSafetyVerdict.Deny) -> JsonObject,
    logWarning: (String, Throwable?) -> Unit = { _, _ -> },
    act: suspend () -> JsonObject,
): JsonObject {
    val preflight = try {
        safety.preflight(toolName, safetyConfig)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName)
    }
    if (preflight is ScreenSafetyVerdict.Deny) {
        return onBlocked(preflight)
    }

    // Second safety gate before any gesture/action: a false/inconsistent tree check must
    // block the action (fail closed), never merely skip the before-hash.
    val beforeCheck = try {
        safety.inspectTree(toolName, safetyConfig)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        ScreenTreeSafety(
            ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName),
            null,
        )
    }
    if (beforeCheck.verdict is ScreenSafetyVerdict.Deny) {
        return onBlocked(beforeCheck.verdict)
    }
    val before = beforeCheck.hash

    val actionStart = now()
    val result = try {
        act()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        logWarning("action threw: ${t::class.java.simpleName}", t)
        buildJsonObject {
            put("error", "tool_exception")
            put("message", t::class.java.simpleName)
        }
    }
    if (result.containsKey("error")) return result

    val quiet = awaitQuietAfter(actionStart)
    val afterCheck = try {
        safety.inspectTree(toolName, safetyConfig)
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        ScreenTreeSafety(
            ScreenSafetyVerdict.Deny("safety_check_failed", "guard_error", null, toolName),
            null,
        )
    }
    val after = if (afterCheck.verdict is ScreenSafetyVerdict.Allow) afterCheck.hash else null
    val changed = if (before != null && after != null) before != after else null
    val state = screenState(changed, !quiet)
    return JsonObject(result + ("after" to state))
}

/**
 * Wraps an action body: two fail-closed safety gates (complete active-screen preflight,
 * then a combined safety+hash tree inspection) precede the action; after the action waits
 * for UI quiet, captures the after-hash in one combined traversal and attaches state under
 * "after". Error results ("error" key present) pass through untouched. Never throws; envelope
 * capture failures degrade to screen_changed=null.
 */
internal suspend fun withActionEnvelope(
    svc: RikkaAccessibilityService,
    toolName: String = "screen_action",
    safetyConfig: ScreenSafetyConfig = ScreenSafetyConfig(),
    act: suspend (RikkaAccessibilityService) -> JsonObject,
): JsonObject {
    val tree = AccessibilityScreenSafetyTree(svc)
    return withActionEnvelopeCore(
        toolName = toolName,
        safetyConfig = safetyConfig,
        safety = TreeActionEnvelopeSafety(tree),
        now = { SystemClock.uptimeMillis() },
        awaitQuietAfter = { floor ->
            awaitQuiet(
                quietMs = SETTLE_QUIET_MS,
                timeoutMs = SETTLE_TIMEOUT_MS,
                now = { SystemClock.uptimeMillis() },
                lastEvent = { svc.lastWindowEventUptime },
                floor = floor,
            )
        },
        screenState = { changed, timedOut ->
            screenStateJson(
                svc = svc,
                screenChanged = changed,
                settleTimedOut = timedOut,
                safetyConfig = safetyConfig,
            )
        },
        onBlocked = { verdict -> ScreenSafetyGuard.blockedResult(svc, toolName, verdict) },
        logWarning = { message, t ->
            if (t != null) Log.w("ScreenState", message, t) else Log.w("ScreenState", message)
        },
        act = { act(svc) },
    )
}
