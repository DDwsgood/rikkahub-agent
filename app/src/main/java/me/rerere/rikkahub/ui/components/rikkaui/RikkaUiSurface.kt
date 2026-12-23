package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf

/**
 * Reactive Jetpack Compose runtime state container for a declarative `rikka-ui` surface.
 *
 * Uses Compose's [mutableStateMapOf] so state updates triggered by `<Slider>`, `<Segmented>`,
 * `<Button>`, `<Stepper>`, `<Toggle>`, or clickable `<card>`/`<svg>` recompose only the affected
 * subtrees at 0ms.
 */
internal class RikkaUiSurface(
    private val onToast: (String) -> Unit = {},
    private val onCopy: (String) -> Unit = {},
    private val onOpenUrl: (String) -> Unit = {},
) {
    private val state = mutableStateMapOf<String, Any?>()
    private val defaults = LinkedHashMap<String, Any?>()
    private var derived = LinkedHashMap<String, RikkaExpr>()
    private var templates = LinkedHashMap<String, RikkaNode.ElementNode>()
    private val computing = HashSet<String>()
    private var streaming = false
    val version = mutableIntStateOf(0)
    val rootScope = RikkaUiExpr.RikkaScope()
    private val builtins = RikkaUiExpr.createBuiltins()

    private val actionBuiltins: Map<String, RikkaUiExpr.SafeCallable> = mapOf(
        "reset" to RikkaUiExpr.SafeCallable { args ->
            if (args.isEmpty()) reset() else reset(*args.mapNotNull { it?.toString() }.toTypedArray())
            null
        },
        "toast" to RikkaUiExpr.SafeCallable { args ->
            args.firstOrNull()?.toString()?.takeIf { it.isNotBlank() }?.let(onToast)
            null
        },
        "copy" to RikkaUiExpr.SafeCallable { args ->
            args.firstOrNull()?.toString()?.let(onCopy)
            null
        },
        "open" to RikkaUiExpr.SafeCallable { args ->
            args.firstOrNull()?.toString()?.let(onOpenUrl)
            null
        },
    )

    val host: RikkaUiExpr.RikkaEvalHost = object : RikkaUiExpr.RikkaEvalHost {
        override fun lookup(name: String): Pair<Boolean, Any?> {
            if (state.containsKey(name)) return true to state[name]
            val dExpr = derived[name]
            if (dExpr != null) return true to computeDerived(name, dExpr)
            return false to null
        }

        override fun assign(name: String, value: Any?) {
            set(name, value)
        }

        override fun isComputed(name: String): Boolean = derived.containsKey(name)
        override val functions: Map<String, Any?> = builtins
        override val actions: Map<String, RikkaUiExpr.SafeCallable> = actionBuiltins
    }

    fun get(name: String): Any? = host.lookup(name).second

    fun set(name: String, value: Any?) {
        if (derived.containsKey(name)) return
        if (state.containsKey(name) && state[name] == value) return
        state[name] = value
        version.intValue++
    }

    fun reset(vararg names: String) {
        val targets = if (names.isEmpty()) defaults.keys.toList() else names.toList()
        var changed = false
        for (n in targets) {
            if (defaults.containsKey(n)) {
                state[n] = defaults[n]
                changed = true
            }
        }
        if (changed) version.intValue++
    }

    fun getTemplate(name: String): RikkaNode.ElementNode? = templates[name]

    fun snapshot(): Map<String, Any?> = state.toMap()

    private fun computeDerived(name: String, expr: RikkaExpr): Any? {
        if (!computing.add(name)) return null
        return try {
            RikkaUiExpr.evaluate(expr, rootScope, host)
        } catch (_: Throwable) {
            null
        } finally {
            computing.remove(name)
        }
    }

    /**
     * Reads `<state>`, `<derive>`, and `<define>` declarations from [doc].
     * Safe to invoke repeatedly during streaming: existing user-modified state is never overwritten.
     */
    fun update(doc: RikkaDoc) {
        streaming = doc.streaming
        val nextDerived = LinkedHashMap<String, RikkaExpr>()
        val nextTemplates = LinkedHashMap<String, RikkaNode.ElementNode>()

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
                            "state" -> node.attrs.forEach { attr ->
                                if (attr.name == "persist" || attr.name == "...") return@forEach
                                if (!defaults.containsKey(attr.name)) {
                                    val initVal = evalAttr(attr.value, rootScope)
                                    defaults[attr.name] = initVal
                                    if (!state.containsKey(attr.name)) {
                                        state[attr.name] = initVal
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
                            else -> visit(node.children)
                        }
                    }
                    else -> {}
                }
            }
        }
        visit(doc.children)
        derived = nextDerived
        templates = nextTemplates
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

    fun runHandler(expr: RikkaExpr, scope: RikkaUiExpr.RikkaScope = rootScope, eventValue: Any? = null) {
        try {
            if (expr is RikkaExpr.Arrow) {
                val fn = RikkaUiExpr.runAction(expr, scope, host) as? RikkaUiExpr.SafeCallable
                fn?.call(listOf(eventValue))
            } else {
                val local = scope.child()
                local.declare("\$value", eventValue)
                local.declare("\$event", mapOf("value" to eventValue))
                RikkaUiExpr.runAction(expr, local, host)
            }
        } catch (_: Throwable) {
            // Isolate action errors gracefully so UI never crashes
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
