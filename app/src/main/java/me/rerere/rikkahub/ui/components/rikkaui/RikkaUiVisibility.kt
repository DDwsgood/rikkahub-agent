package me.rerere.rikkahub.ui.components.rikkaui

/**
 * Shared `show` visibility model for declarative `rikka-ui`.
 *
 * Visibility is evaluated live against the current scope/surface so that normal rendering,
 * composite children (`Tabs`/`Steps`/`list`), layout budget scans, text collection, template/slot
 * wrappers, and SVG drawing/hit-testing all agree on whether a node exists.
 */
internal object RikkaUiVisibility {
    fun isVisibleProps(props: Map<String, Any?>): Boolean =
        !props.containsKey("show") || RikkaUiExpr.isTruthy(props["show"])

    fun resolveProp(
        node: RikkaNode.ElementNode,
        prop: String,
        surface: RikkaUiSurface,
        scope: RikkaUiExpr.RikkaScope,
    ): Pair<Boolean, Any?> {
        var present = false
        var value: Any? = null
        val bindName = "bind:$prop"
        for (attr in node.attrs) {
            when {
                attr.name == prop || attr.name == bindName -> {
                    present = true
                    value = surface.evalAttr(attr.value, scope)
                }
                attr.name == "..." -> {
                    val spread = surface.evalAttr(attr.value, scope)
                    if (spread is Map<*, *> && spread.containsKey(prop)) {
                        present = true
                        value = spread[prop]
                    }
                }
            }
        }
        return present to value
    }

    fun isElementVisible(
        node: RikkaNode.ElementNode,
        surface: RikkaUiSurface,
        scope: RikkaUiExpr.RikkaScope,
    ): Boolean {
        val (present, value) = resolveProp(node, "show", surface, scope)
        return !present || RikkaUiExpr.isTruthy(value)
    }

    fun isScopedVisible(node: RikkaNode.Scoped, surface: RikkaUiSurface): Boolean {
        if (node.showAttrs.isEmpty()) return true
        val scope = node.showScope ?: node.scope
        var present = false
        var value: Any? = null
        for (attr in node.showAttrs) {
            when {
                attr.name == "show" || attr.name == "bind:show" -> {
                    present = true
                    value = surface.evalAttr(attr.value, scope)
                }
                attr.name == "..." -> {
                    val spread = surface.evalAttr(attr.value, scope)
                    if (spread is Map<*, *> && spread.containsKey("show")) {
                        present = true
                        value = spread["show"]
                    }
                }
            }
        }
        return !present || RikkaUiExpr.isTruthy(value)
    }

    /** Attrs that can carry `show` on a template instance or `<slot>` wrapper. */
    fun visibilityAttrs(node: RikkaNode.ElementNode): List<RikkaAttr> =
        node.attrs.filter { it.name == "show" || it.name == "bind:show" || it.name == "..." }

    /** True when any node in the tree mentions [name], even if currently hidden by `show`. */
    fun hasDeclaredElement(nodes: List<RikkaNode>, name: String): Boolean = nodes.any { node ->
        when (node) {
            is RikkaNode.ElementNode -> node.name == name || hasDeclaredElement(node.children, name)
            is RikkaNode.Scoped -> hasDeclaredElement(node.children, name)
            is RikkaNode.IfNode -> node.branches.any { hasDeclaredElement(it.children, name) }
            is RikkaNode.EachNode -> hasDeclaredElement(node.children, name) ||
                (node.empty?.let { hasDeclaredElement(it, name) } == true)
            else -> false
        }
    }

    private val SELF_VISIBLE_TAGS = setOf(
        "icon", "divider", "spacer", "image", "Media", "SearchImage",
        "card", "Collapsible", "Step", "Tab", "list-item",
        "Slider", "Segmented", "Button", "Stepper", "Toggle", "MetricRow",
        "Callout", "Progress", "Stat", "Flow", "Tree", "Sequence", "Plot",
        "Chart", "DataTable", "SourceList", "TextInput", "Flashcard", "Quiz",
        "QRCode", "Gauge", "Number", "CodeBlock", "Skeleton", "svg",
    )

    private val TEXT_ONLY_TAGS = setOf("text", "title", "link")

    /**
     * True when at least one node produces visible content under the current state.
     * Structural containers recurse into children instead of counting an empty wrapper.
     */
    fun hasVisibleNodes(
        nodes: List<RikkaNode>,
        surface: RikkaUiSurface,
        scope: RikkaUiExpr.RikkaScope,
    ): Boolean {
        var currentScope = scope
        var scopeOwned = false
        for (node in nodes) {
            when (node) {
                is RikkaNode.ConstNode -> {
                    if (!scopeOwned) {
                        currentScope = scope.child()
                        scopeOwned = true
                    }
                    RikkaUiExpr.declarePattern(currentScope, node.pattern, surface.evalExpr(node.expr, currentScope))
                }
                is RikkaNode.Scoped -> if (isScopedVisible(node, surface) &&
                    hasVisibleNodes(node.children, surface, node.scope)
                ) return true
                is RikkaNode.ElementNode -> {
                    if (!isElementVisible(node, surface, currentScope) ||
                        (!node.svg && node.name in RikkaUiTags.DECLARATION_TAGS)
                    ) continue
                    when (node.name) {
                        in TEXT_ONLY_TAGS -> if (collectPlainText(node.children, surface, currentScope).isNotBlank()) {
                            return true
                        }
                        "badge" -> {
                            val (iconPresent, iconValue) = resolveProp(node, "icon", surface, currentScope)
                            if ((iconPresent && iconValue?.toString()?.isNotBlank() == true) ||
                                collectPlainText(node.children, surface, currentScope).isNotBlank()
                            ) return true
                        }
                        "Tabs" -> {
                            val hasDeclaredTabs = hasDeclaredElement(node.children, "Tab")
                            if (!hasDeclaredTabs) {
                                val options = resolveProp(node, "options", surface, currentScope).second as? List<*>
                                if (!options.isNullOrEmpty()) return true
                            }
                            if (hasVisibleNodes(node.children, surface, currentScope)) return true
                        }
                        "box", "row", "grid", "grid-item", "list", "Steps" -> {
                            if (hasVisibleNodes(node.children, surface, currentScope)) return true
                        }
                        in SELF_VISIBLE_TAGS -> return true
                        else -> if (hasVisibleNodes(node.children, surface, currentScope)) return true
                    }
                }
                is RikkaNode.Markdown -> if (node.text.isNotBlank()) return true
                is RikkaNode.Text -> if (node.value.isNotBlank()) return true
                is RikkaNode.ExprNode -> {
                    val displayed = RikkaUiExpr.displayValue(surface.evalExpr(node.expr, currentScope))
                    if (!displayed.isNullOrBlank()) return true
                }
                is RikkaNode.LegacyBlock -> if (node.source.isNotBlank()) return true
                is RikkaNode.LegacyHtmlWidget, is RikkaNode.ArtifactRef -> return true
                else -> {}
            }
        }
        return false
    }
}
