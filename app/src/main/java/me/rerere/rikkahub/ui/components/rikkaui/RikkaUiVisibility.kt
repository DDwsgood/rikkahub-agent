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

    /** True when at least one rendered child remains visible under the current state. */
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
                is RikkaNode.ElementNode -> if (isElementVisible(node, surface, currentScope) &&
                    (node.svg || node.name !in RikkaUiTags.DECLARATION_TAGS)
                ) return true
                is RikkaNode.Markdown -> if (node.text.isNotBlank()) return true
                is RikkaNode.Text -> if (node.value.isNotBlank()) return true
                is RikkaNode.ExprNode,
                is RikkaNode.LegacyBlock,
                is RikkaNode.LegacyHtmlWidget,
                is RikkaNode.ArtifactRef,
                -> return true
                else -> {}
            }
        }
        return false
    }
}
