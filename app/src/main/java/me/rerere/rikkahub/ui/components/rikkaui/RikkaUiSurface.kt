package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import me.rerere.rikkahub.data.ai.tools.deviceTime
import java.time.ZonedDateTime

/**
 * Reactive Jetpack Compose runtime state container for a declarative `rikka-ui` surface.
 *
 * Uses Compose's [mutableStateMapOf] so state updates triggered by `<Slider>`, `<Segmented>`,
 * `<Button>`, `<Stepper>`, `<Toggle>`, or clickable `<card>`/`<svg>` recompose only the affected
 * subtrees at 0ms.
 */
internal enum class RikkaHandlerOrigin {
    USER_BUTTON,
    USER_GESTURE,
    TIMER_SYSTEM,
}

internal data class RikkaQueryDecl(
    val artifactId: String,
    val format: String?,
    val into: String,
    val defaultValue: Any?,
)

internal data class RikkaTimerDecl(
    val id: String,
    val intervalAttr: RikkaAttrValue?,
    val runningAttr: RikkaAttrValue?,
    val maxTicksAttr: RikkaAttrValue?,
    val onTickExpr: RikkaExpr,
)

internal enum class RikkaStateScope { SEGMENT, LOCAL, CONVERSATION }

internal fun RikkaNode.ElementNode.stateScope(): RikkaStateScope {
    val value = (attrs.firstOrNull { it.name == "scope" }?.value as? RikkaAttrValue.Static)?.value
    return when (value) {
        "local", "card" -> RikkaStateScope.LOCAL
        "conversation" -> RikkaStateScope.CONVERSATION
        else -> RikkaStateScope.SEGMENT
    }
}

internal data class RikkaPersistKey(val name: String, val shared: Boolean = false) {
    fun namespace(surface: String, conversation: String?): String? =
        if (shared) conversation?.let { "$it:shared" } else surface
}

internal class RikkaUiSurface(
    private val onToast: (String) -> Unit = {},
    private val onCopy: (String) -> Unit = {},
    private val onOpenUrl: (String) -> Unit = {},
    private val onReply: (text: String, immediate: Boolean) -> Unit = { _, _ -> },
    private val onDataDraft: (String) -> Unit = { onReply(it, false) },
    private val onInvalidData: () -> Unit = {},
    private val onIntent: (RikkaUiIntentSpec) -> Unit = {},
    private val onExportCard: (mode: String, payload: Any?) -> Unit = { _, _ -> },
    private val onLoadPersisted: (RikkaPersistKey) -> Map<String, Any?>? = { null },
    private val onSavePersisted: (RikkaPersistKey, Map<String, Any?>) -> Unit = { _, _ -> },
    private val onSnapshotChanged: (Map<String, Any?>) -> Unit = {},
    initialSnapshot: Map<String, Any?>? = null,
) {
    private val state = mutableStateMapOf<String, Any?>()
    private val defaults = LinkedHashMap<String, Any?>()
    private var derived = LinkedHashMap<String, RikkaExpr>()
    private var templates = LinkedHashMap<String, RikkaNode.ElementNode>()
    private val computing = HashSet<String>()
    private var streaming = false
    private var currentOrigin: RikkaHandlerOrigin = RikkaHandlerOrigin.USER_GESTURE
    private var currentCardExport: (() -> Unit)? = null
    private val persistedScopes = LinkedHashMap<RikkaPersistKey, MutableSet<String>>()
    private val loadedPersistKeys = HashMap<RikkaPersistKey, Map<String, Any?>>()
    private var handlerScope: RikkaUiExpr.RikkaScope? = null
    private var activeHandlerDepth = 0
    private val initialMemorySnapshot: Map<String, Any?> = initialSnapshot.orEmpty()
    private val runtimeWarningSet = LinkedHashSet<String>()

    /** Bounded, deduplicated snapshot of non-fatal runtime warnings emitted by controls or expressions. */
    val runtimeWarnings: List<String>
        get() = synchronized(runtimeWarningSet) { runtimeWarningSet.toList() }

    fun warnRuntime(message: String) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        synchronized(runtimeWarningSet) {
            if (runtimeWarningSet.size < 32) {
                runtimeWarningSet.add(trimmed)
            }
        }
    }

    var queries: List<RikkaQueryDecl> = emptyList()
        private set
    var timers: List<RikkaTimerDecl> = emptyList()
        private set
    var clocks: Map<String, Boolean> = emptyMap()
        private set
    private val clockValues = mutableStateMapOf<String, Map<String, Any>>()
    private val clockRevisionState = mutableIntStateOf(0)

    /** Read-only clock snapshot revision; reading it in composition subscribes to clock ticks. */
    val clockRevision: Int get() = clockRevisionState.intValue

    fun refreshClocks(now: ZonedDateTime) {
        val snapshot = deviceTime(now)
        var changed = false
        for ((name, seconds) in clocks) {
            val time = now.toLocalTime().withSecond(0).withNano(0).toString()
            val formatted = if (seconds) "$time:${now.second.toString().padStart(2, '0')}" else time
            val next = snapshot + ("time" to formatted)
            // clockValues is snapshot state: readers of that clock recompose without bumping
            // surface.version (which would rebuild expansion/plots on every tick).
            if (clockValues[name] != next) {
                clockValues[name] = next
                changed = true
            }
        }
        if (changed) clockRevisionState.intValue++
    }
    var primaryPersistKey: String? = null
        private set

    val version = mutableIntStateOf(0)
    val rootScope = RikkaUiExpr.RikkaScope()
    private val builtins = RikkaUiExpr.createBuiltins()
    private var declarationRevision = 0L
    private val derivedCache = HashMap<String, Any?>()
    private var derivedCacheKey: Pair<Int, Pair<Int, Long>>? = null

    private val actionBuiltins: Map<String, RikkaUiExpr.SafeCallable> = mapOf(
        // No tool discovery or arbitrary dispatch from model-authored UI.
        "tool" to RikkaUiExpr.SafeCallable { args ->
            if (currentOrigin != RikkaHandlerOrigin.USER_BUTTON || streaming) return@SafeCallable null
            when (args.firstOrNull()) {
                "get_time_info" -> deviceTime()
                else -> null
            }
        },
        "reset" to RikkaUiExpr.SafeCallable { args ->
            val locals = handlerScope?.localFields
            if (args.isEmpty() && locals != null) reset(*locals.values.toTypedArray())
            else reset(*args.mapNotNull { it?.toString() }.map { locals?.get(it) ?: it }.toTypedArray())
            null
        },
        "toast" to RikkaUiExpr.SafeCallable { args ->
            args.firstOrNull()?.toString()?.takeIf { it.isNotBlank() }?.let(onToast)
            null
        },
        "copy" to RikkaUiExpr.SafeCallable { args ->
            if (currentOrigin == RikkaHandlerOrigin.TIMER_SYSTEM) return@SafeCallable null
            args.firstOrNull()?.toString()?.let(onCopy)
            null
        },
        "open" to RikkaUiExpr.SafeCallable { args ->
            if (currentOrigin == RikkaHandlerOrigin.TIMER_SYSTEM) return@SafeCallable null
            args.firstOrNull()?.toString()?.let(onOpenUrl)
            null
        },
        "reply" to RikkaUiExpr.SafeCallable { args ->
            // Timers/non-user callbacks may never inject or send chat replies.
            if (currentOrigin == RikkaHandlerOrigin.TIMER_SYSTEM) return@SafeCallable null
            val text = args.getOrNull(0)?.toString()?.trim().orEmpty()
            if (text.isEmpty()) return@SafeCallable null
            val opts = args.getOrNull(1) as? Map<*, *>
            if (opts?.containsKey("data") == true) {
                // Never attach the entire surface implicitly, auto-send, or fall back to the clipboard.
                val data = RikkaUiDataBridge.encodeReplyData(opts["data"])
                if (data == null) onInvalidData() else onDataDraft("$text\n\n$data")
                return@SafeCallable null
            }
            val wantsImmediate = RikkaUiExpr.isTruthy(opts?.get("immediate"))
            // `immediate: true` is strictly gated to an explicit user `<Button>` click gesture.
            val allowImmediate = wantsImmediate && currentOrigin == RikkaHandlerOrigin.USER_BUTTON
            onReply(text, allowImmediate)
            null
        },
        "intent" to RikkaUiExpr.SafeCallable { args ->
            if (currentOrigin == RikkaHandlerOrigin.TIMER_SYSTEM) return@SafeCallable null
            val kind = args.getOrNull(0)?.toString()
            val payload = args.getOrNull(1) as? Map<*, *>
            val spec = RikkaUiIntentSpec.parse(kind, payload) ?: return@SafeCallable null
            onIntent(spec)
            null
        },
        "exportCard" to RikkaUiExpr.SafeCallable { args ->
            if (currentOrigin == RikkaHandlerOrigin.TIMER_SYSTEM) return@SafeCallable null
            val mode = args.getOrNull(0)?.toString()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "png"
            if (mode == "png" && currentCardExport != null) currentCardExport?.invoke()
            else onExportCard(mode, args.getOrNull(1))
            null
        },
    )

    val host: RikkaUiExpr.RikkaEvalHost = object : RikkaUiExpr.RikkaEvalHost {
        override fun lookup(name: String): Pair<Boolean, Any?> {
            if (name in clocks) {
                // Touch the revision state so readers observe ticks even before the first value exists.
                @Suppress("UNUSED_VARIABLE")
                val revision = clockRevisionState.intValue
                return true to clockValues[name]
            }
            if (state.containsKey(name)) return true to state[name]
            val dExpr = derived[name]
            if (dExpr != null) return true to computeDerived(name, dExpr)
            return false to null
        }

        override fun assign(name: String, value: Any?) {
            set(name, value)
        }

        override fun isComputed(name: String): Boolean = name in clocks || derived.containsKey(name)
        override val functions: Map<String, Any?> = builtins
        override val actions: Map<String, RikkaUiExpr.SafeCallable>
            get() = if (currentOrigin == RikkaHandlerOrigin.TIMER_SYSTEM) timerActions else actionBuiltins
        override fun warn(message: String) {
            warnRuntime(message)
        }
    }

    private val timerActions = actionBuiltins.mapValues { (name, action) ->
        if (name == "reset") action else RikkaUiExpr.SafeCallable { null }
    }

    fun get(name: String): Any? = host.lookup(name).second

    fun set(name: String, value: Any?) {
        if (name in clocks || derived.containsKey(name)) return
        if (state.containsKey(name) && state[name] == value) return
        state[name] = value
        version.intValue++
        notifyStateChanged(setOf(name))
    }

    fun reset(vararg names: String) {
        val targets = if (names.isEmpty()) defaults.keys.toList() else names.toList()
        val changedNames = mutableSetOf<String>()
        for (n in targets) {
            if (defaults.containsKey(n)) {
                state[n] = defaults[n]
                changedNames.add(n)
            }
        }
        if (changedNames.isNotEmpty()) {
            version.intValue++
            notifyStateChanged(changedNames)
        }
    }

    private fun notifyStateChanged(changedNames: Set<String>) {
        val snap = state.toMap()
        onSnapshotChanged(snap)
        for ((pKey, varNames) in persistedScopes) {
            if (changedNames.any { it in varNames }) {
                val subset = LinkedHashMap<String, Any?>()
                for (v in varNames) {
                    if ((!pKey.shared || v in changedNames) && state.containsKey(v)) subset[v] = state[v]
                }
                onSavePersisted(pKey, subset)
            }
        }
    }

    fun getTemplate(name: String): RikkaNode.ElementNode? = templates[name]

    fun snapshot(): Map<String, Any?> = state.toMap()

    val persistKeys: List<RikkaPersistKey> get() = persistedScopes.keys.toList()

    fun restorePersisted(key: RikkaPersistKey, values: Map<String, Any?>) {
        loadedPersistKeys[key] = values
        for (name in persistedScopes[key].orEmpty()) {
            if (name in values && state[name] != values[name]) {
                state[name] = values[name]
                version.intValue++
            }
        }
    }

    /** Bind only direct local declarations. Aliases reuse the normal assignment and bind paths. */
    fun localScope(
        owner: RikkaNode.ElementNode,
        parent: RikkaUiExpr.RikkaScope,
        instance: String,
    ): RikkaUiExpr.RikkaScope {
        val fields = linkedMapOf<String, String>()
        for (child in owner.children) {
            if (child !is RikkaNode.ElementNode || child.name != "state" ||
                child.stateScope() != RikkaStateScope.LOCAL) continue
            for (attr in child.attrs) {
                if (attr.name in setOf("scope", "persist", "...") || attr.name in fields) continue
                // ':' is not an identifier character in the expression language.
                val key = ":local:$instance:${attr.name}"
                fields[attr.name] = key
                if (key !in defaults) {
                    val initial = evalAttr(attr.value, parent)
                    defaults[key] = initial
                    state[key] = initialMemorySnapshot.getOrElse(key) { initial }
                }
            }
        }
        if (fields.isEmpty()) return parent
        val scope = RikkaUiExpr.RikkaScope(parent, fields)
        fields.forEach { (name, key) ->
            scope.declare(name, state[key], RikkaUiExpr.Alias(rootScope, RikkaExpr.Ident(key)))
        }
        return scope
    }

    private fun computeDerived(name: String, expr: RikkaExpr): Any? {
        val key = version.intValue to (clockRevisionState.intValue to declarationRevision)
        if (key != derivedCacheKey) {
            derivedCache.clear()
            derivedCacheKey = key
        }
        if (derivedCache.containsKey(name)) return derivedCache[name]
        if (!computing.add(name)) return null
        var succeeded = false
        val result = try {
            val value = RikkaUiExpr.evaluate(expr, rootScope, host)
            succeeded = true
            value
        } catch (_: Throwable) {
            null
        } finally {
            computing.remove(name)
        }
        if (succeeded) derivedCache[name] = result
        return result
    }

    /**
     * Reads `<state>`, `<derive>`, `<define>`, `<query>`, and `<timer>` declarations from [doc].
     * Safe to invoke repeatedly during streaming: existing user-modified state is never overwritten.
     */
    fun update(doc: RikkaDoc) {
        streaming = doc.streaming
        val nextDerived = LinkedHashMap<String, RikkaExpr>()
        val nextTemplates = LinkedHashMap<String, RikkaNode.ElementNode>()
        val nextQueries = mutableListOf<RikkaQueryDecl>()
        val nextTimers = mutableListOf<RikkaTimerDecl>()
        val nextClocks = linkedMapOf<String, Boolean>()
        var timerCounter = 0
        var declarationsChanged = false

        fun visit(nodes: List<RikkaNode>) {
            for (node in nodes) {
                when (node) {
                    is RikkaNode.IfNode -> node.branches.forEach { visit(it.children) }
                    is RikkaNode.ElementNode -> {
                        if (node.origin != NodeOrigin.TAG || node.svg) {
                            if (!node.svg) visit(node.children)
                            continue
                        }
                        when (node.name) {
                            "state" -> {
                                val scope = node.stateScope()
                                if (scope == RikkaStateScope.LOCAL) continue
                                val rawPersist = evalAttr(
                                    node.attrs.firstOrNull { it.name == "persist" }?.value,
                                    rootScope,
                                )?.toString()
                                val persistKey = RikkaUiDataBridge.sanitizePersistKey(rawPersist)?.let {
                                    RikkaPersistKey(it, shared = scope == RikkaStateScope.CONVERSATION)
                                }
                                if (persistKey != null && primaryPersistKey == null) {
                                    primaryPersistKey = persistKey.name
                                }
                                val persistedMap = persistKey?.let { loadedPersistKeys.getOrPut(it) { onLoadPersisted(it).orEmpty() } }
                                val scopeVars = persistKey?.let {
                                    persistedScopes.getOrPut(it) { linkedSetOf() }
                                }
                                node.attrs.forEach { attr ->
                                    if (attr.name == "persist" || attr.name == "scope" || attr.name == "...") return@forEach
                                    if (!defaults.containsKey(attr.name)) {
                                        scopeVars?.add(attr.name)
                                        declarationsChanged = true
                                        val initVal = evalAttr(attr.value, rootScope)
                                        defaults[attr.name] = initVal
                                        if (!state.containsKey(attr.name)) {
                                            val restored = when {
                                                persistedMap != null && persistedMap.containsKey(attr.name) -> persistedMap[attr.name]
                                                initialMemorySnapshot.containsKey(attr.name) -> initialMemorySnapshot[attr.name]
                                                else -> initVal
                                            }
                                            state[attr.name] = restored
                                        }
                                    }
                                }
                            }
                            "derive" -> node.attrs.forEach { attr ->
                                val v = attr.value
                                if (v is RikkaAttrValue.ExprVal) {
                                    nextDerived[attr.name] = v.expr
                                }
                            }
                            "define" -> {
                                val n = (node.attrs.firstOrNull { it.name == "name" }?.value as? RikkaAttrValue.Static)?.value?.toString()
                                if (!n.isNullOrBlank() && node.closed) nextTemplates[n] = node
                            }
                            "query" -> {
                                val artId = evalAttr(node.attrs.firstOrNull { it.name == "artifact" }?.value, rootScope)?.toString()?.trim().orEmpty()
                                val into = evalAttr(node.attrs.firstOrNull { it.name == "into" }?.value, rootScope)?.toString()?.trim().orEmpty()
                                if (node.attrs.any { it.name == "source" }) {
                                    fun fixed(key: String) = (node.attrs.firstOrNull { it.name == key }?.value as? RikkaAttrValue.Static)
                                        ?.value?.toString()?.trim()
                                    if (fixed("source") == "clock" && fixed("into") == into && into.isNotBlank() &&
                                        artId.isEmpty() && nextClocks.size < 8 && into !in nextClocks
                                    ) nextClocks[into] = fixed("refresh") == "second"
                                    continue
                                }
                                val format = evalAttr(node.attrs.firstOrNull { it.name == "format" }?.value, rootScope)?.toString()?.trim()
                                val defVal = node.attrs.firstOrNull { it.name == "default" }?.let { evalAttr(it.value, rootScope) }
                                    ?: emptyList<Any?>()
                                if (artId.isNotEmpty() && into.isNotEmpty()) {
                                    nextQueries.add(RikkaQueryDecl(artId, format, into, defVal))
                                    if (!defaults.containsKey(into)) {
                                        defaults[into] = defVal
                                        declarationsChanged = true
                                    }
                                    if (!state.containsKey(into)) {
                                        state[into] = defVal
                                        declarationsChanged = true
                                    }
                                }
                            }
                            "timer" -> {
                                val onTick = (node.attrs.firstOrNull { it.name == "on:tick" || it.name == "onTick" }?.value as? RikkaAttrValue.ExprVal)?.expr
                                if (onTick != null) {
                                    val id = evalAttr(node.attrs.firstOrNull { it.name == "id" }?.value, rootScope)?.toString()
                                        ?.takeIf { it.isNotBlank() } ?: "timer_${timerCounter++}"
                                    nextTimers.add(
                                        RikkaTimerDecl(
                                            id = id,
                                            intervalAttr = node.attrs.firstOrNull { it.name == "interval" }?.value,
                                            runningAttr = node.attrs.firstOrNull { it.name == "running" }?.value,
                                            maxTicksAttr = node.attrs.firstOrNull { it.name == "maxTicks" }?.value,
                                            onTickExpr = onTick,
                                        )
                                    )
                                }
                            }
                            else -> visit(node.children)
                        }
                    }
                    else -> {}
                }
            }
        }
        visit(doc.children)
        val filteredClocks = nextClocks.filterKeys { it !in defaults && it !in nextDerived }
        val derivedChanged = derived != nextDerived
        if (derivedChanged || declarationsChanged || clocks != filteredClocks) declarationRevision++
        derived = nextDerived
        templates = nextTemplates
        queries = nextQueries
        timers = nextTimers
        clocks = filteredClocks
    }

    fun evalExpr(expr: RikkaExpr, scope: RikkaUiExpr.RikkaScope = rootScope): Any? = try {
        RikkaUiExpr.evaluate(expr, scope, host)
    } catch (_: Throwable) {
        null
    }

    fun evalAttr(attr: RikkaAttrValue?, scope: RikkaUiExpr.RikkaScope = rootScope): Any? = when (attr) {
        null -> null
        is RikkaAttrValue.Static -> attr.value
        is RikkaAttrValue.ExprVal -> evalExpr(attr.expr, scope)
        is RikkaAttrValue.TemplateVal -> attr.parts.joinToString("") { part ->
            when (part) {
                is TemplatePart.Lit -> part.text
                is TemplatePart.Dyn -> RikkaUiExpr.displayValue(evalExpr(part.expr, scope)).orEmpty()
            }
        }
    }

    fun makeTemplateHandler(
        expr: RikkaExpr,
        callerScope: RikkaUiExpr.RikkaScope,
    ): RikkaUiExpr.TemplateActionHandler = RikkaUiExpr.TemplateActionHandler { args ->
        if (activeHandlerDepth <= 0) return@TemplateActionHandler null
        val ev = args.firstOrNull()
        runHandler(expr, callerScope, ev, currentOrigin, currentCardExport)
        null
    }

    fun runHandler(
        expr: RikkaExpr,
        scope: RikkaUiExpr.RikkaScope = rootScope,
        eventValue: Any? = null,
        origin: RikkaHandlerOrigin = RikkaHandlerOrigin.USER_GESTURE,
        exportPng: (() -> Unit)? = null,
    ) {
        val prevOrigin = currentOrigin
        val previousScope = handlerScope
        handlerScope = scope
        val previousExport = currentCardExport
        currentCardExport = exportPng
        currentOrigin = origin
        activeHandlerDepth++
        try {
            if (expr is RikkaExpr.Arrow) {
                RikkaUiExpr.runAction(expr, scope, host, eventValue)
            } else {
                val local = scope.child()
                local.declare("\$value", eventValue)
                local.declare("\$event", mapOf("value" to eventValue))
                RikkaUiExpr.runAction(expr, local, host, eventValue)
            }
        } catch (_: Throwable) {
            // Isolate action errors gracefully so UI never crashes
        } finally {
            activeHandlerDepth--
            currentOrigin = prevOrigin
            handlerScope = previousScope
            currentCardExport = previousExport
        }
    }

    fun writeBinding(expr: RikkaExpr, value: Any?, scope: RikkaUiExpr.RikkaScope = rootScope) {
        if (expr !is RikkaExpr.Ident && expr !is RikkaExpr.Member) return
        try {
            val local = scope.child()
            local.declare("\$next", value)
            val assign = RikkaExpr.Assign("=", expr, RikkaExpr.Ident("\$next"))
            RikkaUiExpr.runAction(assign, local, host)
        } catch (_: Throwable) {
            // Isolate bind write errors gracefully
        }
    }
}
