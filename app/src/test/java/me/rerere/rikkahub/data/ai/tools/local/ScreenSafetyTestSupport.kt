package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.service.RikkaAccessibilityService

internal class TestSafetyNode(
    private val pkg: String? = "com.example.app",
    private val facts: ScreenFieldFacts = ScreenFieldFacts(),
    val children: List<TestSafetyNode> = emptyList(),
    private val visible: Boolean = true,
    private val clickable: Boolean = false,
    private val scrollable: Boolean = false,
    private val nodeText: String? = null,
    private val bounds: IntArray = intArrayOf(0, 0, 0, 0),
    private val packageThrows: Boolean = false,
    private val classNameThrows: Boolean = false,
    private val childCountThrows: Boolean = false,
    private val textThrows: Boolean = false,
) : SafetyNode {
    override val packageName: String? get() = if (packageThrows) throw IllegalStateException("pkg") else pkg
    override val isPassword: Boolean get() = facts.isPassword
    override val isEditable: Boolean get() = facts.isEditable
    override val isAccessibilityDataSensitive: Boolean get() = facts.isAccessibilityDataSensitive
    override val hintText: String? get() = facts.hint
    override val viewIdResourceName: String? get() = facts.viewId
    override val className: String? get() = if (classNameThrows) throw IllegalStateException("class") else facts.className
    override val contentDescription: String? get() = facts.contentDescription
    override val inputType: Int get() = facts.inputType ?: 0
    override val childCount: Int get() = if (childCountThrows) throw IllegalStateException("children") else children.size
    override val isVisibleToUser: Boolean get() = visible
    override val isClickable: Boolean get() = clickable
    override val isScrollable: Boolean get() = scrollable
    override val text: String? get() = if (textThrows) throw IllegalStateException("text") else nodeText

    override fun boundsInScreen(): IntArray = bounds.copyOf()
    override fun childAt(index: Int): SafetyNode? = children.getOrNull(index)

    var recycleCount: Int = 0
        private set

    override fun recycle() {
        recycleCount++
    }
}

internal class TestSafetyTree(
    var rootNode: SafetyNode? = null,
    var keyguardLocked: Boolean = false,
    var rootThrows: Boolean = false,
    var keyguardThrows: Boolean = false,
) : ScreenSafetyTree {
    var rootCalls: Int = 0
        private set

    override fun isKeyguardLocked(): Boolean =
        if (keyguardThrows) throw IllegalStateException("keyguard") else keyguardLocked

    override fun rootInActiveWindow(): SafetyNode? {
        rootCalls++
        if (rootThrows) throw IllegalStateException("root")
        return rootNode
    }
}

internal class RecordingStreamer : InteractiveToolStreamer {
    val calls = mutableListOf<String>()
    val contexts = mutableListOf<ToolInvocationContext?>()

    override suspend fun streamIfHeadless(
        invocationContext: ToolInvocationContext?,
        actionLabel: String,
    ) {
        contexts.add(invocationContext)
        calls.add(actionLabel)
    }
}

/**
 * In-process screen tool runtime backed by the real guard + withActionEnvelopeCore over a
 * fake [ScreenSafetyTree]. If the guard were to allow an action, the runtime throws instead
 * of invoking the tool's Android-dependent lambda, and records that it reached that point.
 */
internal class TreeScreenToolRuntime(
    private val tree: ScreenSafetyTree,
    private val onBlocked: (ScreenSafetyVerdict.Deny) -> JsonObject = { ScreenSafetyGuard.blockedEnvelope(it) },
) : ScreenToolRuntime {
    var runActionCalls: Int = 0
        private set
    var runRootCalls: Int = 0
        private set
    var actInvoked: Boolean = false
        private set
    var blockInvoked: Boolean = false
        private set

    override suspend fun runAction(
        toolName: String,
        safetyConfig: ScreenSafetyConfig,
        act: suspend (RikkaAccessibilityService) -> JsonObject,
    ): JsonObject {
        runActionCalls++
        return withActionEnvelopeCore(
            toolName = toolName,
            safetyConfig = safetyConfig,
            safety = TreeActionEnvelopeSafety(tree),
            now = { 0L },
            awaitQuietAfter = { true },
            screenState = { _, _ -> buildJsonObject { put("ok", true) } },
            onBlocked = onBlocked,
            logWarning = { _, _ -> },
            act = {
                actInvoked = true
                error("tool action must not run when screen safety denies")
            },
        )
    }

    override suspend fun runWithActiveWindow(
        toolName: String,
        safetyConfig: ScreenSafetyConfig,
        onNoActiveWindow: suspend (RikkaAccessibilityService) -> JsonObject,
        block: suspend (RikkaAccessibilityService, android.view.accessibility.AccessibilityNodeInfo) -> JsonObject,
    ): JsonObject {
        runRootCalls++
        val root = try {
            tree.rootInActiveWindow()
        } catch (_: Throwable) {
            null
        }
        if (root == null) {
            blockInvoked = true
            error("unexpected no-active-window path in guard denial test")
        }
        val verdict = ScreenSafetyGuard.evaluateRoot(tree, root, toolName, safetyConfig)
        if (verdict is ScreenSafetyVerdict.Deny) {
            return onBlocked(verdict)
        }
        blockInvoked = true
        error("tool window block must not run when screen safety denies")
    }
}
