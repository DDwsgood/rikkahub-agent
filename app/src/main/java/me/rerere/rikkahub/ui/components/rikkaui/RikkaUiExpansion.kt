package me.rerere.rikkahub.ui.components.rikkaui

/**
 * Resolve control flow once per surface update, before Compose, grid layout or SVG traversal.
 * The budget belongs to this pass, never to a recomposable or a draw callback. A null result
 * discards the entire partial tree so no truncated controls can be activated.
 */
internal class RikkaUiExpansion(private val surface: RikkaUiSurface) {
    private class TooLarge : RuntimeException()
    private class Slot(
        val nodes: List<RikkaNode>,
        val scope: RikkaUiExpr.RikkaScope,
        val outer: Slot?,
    )

    private var remaining = 2_048

    private fun evalEachList(value: Any?): List<Any?> = when (value) {
        is List<*> -> value.take(500)
        is Number -> List(value.toInt().coerceIn(0, 500)) { it.toDouble() }
        else -> emptyList()
    }

    fun expand(nodes: List<RikkaNode>): List<RikkaNode>? = try {
        visit(nodes, surface.rootScope, null, 0)
    } catch (_: TooLarge) {
        null
    }

    private fun visit(
        nodes: List<RikkaNode>,
        parent: RikkaUiExpr.RikkaScope,
        slot: Slot?,
        depth: Int,
        instance: String = "",
    ): List<RikkaNode> {
        if (depth > 80) throw TooLarge()
        val out = mutableListOf<RikkaNode>()
        var scope = parent
        for (node in nodes) {
            if (--remaining < 0) throw TooLarge()
            when (node) {
                is RikkaNode.ConstNode -> {
                    if (scope === parent) scope = parent.child()
                    RikkaUiExpr.declarePattern(scope, node.pattern, surface.evalExpr(node.expr, scope))
                    out.add(node)
                }
                is RikkaNode.IfNode -> {
                    val branch = node.branches.firstOrNull {
                        it.test == null || RikkaUiExpr.isTruthy(surface.evalExpr(it.test, scope))
                    }
                    if (branch != null) out.add(RikkaNode.Scoped(visit(branch.children, scope, slot, depth + 1, instance), scope))
                }
                is RikkaNode.EachNode -> {
                    val items = evalEachList(surface.evalExpr(node.list, scope))
                    if (items.isEmpty() && node.empty != null) {
                        out.add(RikkaNode.Scoped(visit(node.empty, scope, slot, depth + 1, instance), scope))
                    }
                    items.forEachIndexed { index, item ->
                        if (--remaining < 0) throw TooLarge()
                        val inner = scope.child()
                        val member = RikkaExpr.Member(node.list, null, RikkaExpr.Literal(index.toDouble()), true, false)
                        RikkaUiExpr.declarePattern(inner, node.pattern, item, RikkaUiExpr.Alias(scope, member))
                        node.index?.let { inner.declare(it, index.toDouble()) }
                        val path = "$instance/${node.pos}[$index]"
                        out.add(RikkaNode.Scoped(visit(node.children, inner, slot, depth + 1, path), inner))
                    }
                }
                is RikkaNode.ElementNode -> {
                    if (!node.svg && node.name in RikkaUiTags.DECLARATION_TAGS) continue
                    if (!node.svg && node.name == "slot") {
                        if (slot != null) {
                            val children = visit(slot.nodes, slot.scope, slot.outer, depth + 1, "$instance/${node.pos}")
                            out.add(
                                RikkaNode.Scoped(
                                    children = children,
                                    scope = slot.scope,
                                    showAttrs = RikkaUiVisibility.visibilityAttrs(node),
                                    showScope = scope,
                                )
                            )
                        }
                        continue
                    }
                    val template = if (node.svg) null else surface.getTemplate(node.name)
                    if (template != null) {
                        val inner = surface.rootScope.child()
                        val props = template.attrs.firstOrNull { it.name == "props" }?.value as? RikkaAttrValue.Static
                        props?.value?.toString()?.split(Regex("""[\s,]+"""))?.filter { it.isNotBlank() }
                            ?.forEach { inner.declare(it.removeSuffix("?"), null) }
                        for (attr in node.attrs) {
                            if (attr.name == "...") continue
                            when {
                                attr.name.startsWith("bind:") -> {
                                    val propName = attr.name.removePrefix("bind:")
                                    if (propName.isNotEmpty()) {
                                        val value = surface.evalAttr(attr.value, scope)
                                        val expr = (attr.value as? RikkaAttrValue.ExprVal)?.expr
                                        val alias = if (expr is RikkaExpr.Ident || expr is RikkaExpr.Member) {
                                            RikkaUiExpr.Alias(scope, expr)
                                        } else null
                                        inner.declare(propName, value, alias)
                                    }
                                }
                                attr.name.startsWith("on:") -> {
                                    val ev = attr.name.removePrefix("on:")
                                    val expr = (attr.value as? RikkaAttrValue.ExprVal)?.expr
                                    if (ev.isNotEmpty() && expr != null) {
                                        val camel = "on" + ev.replaceFirstChar { it.uppercaseChar() }
                                        inner.declare(camel, surface.makeTemplateHandler(expr, scope))
                                    }
                                }
                                attr.name.length > 2 && attr.name.startsWith("on") && attr.name[2].isUpperCase() -> {
                                    val expr = (attr.value as? RikkaAttrValue.ExprVal)?.expr
                                    if (expr != null) {
                                        inner.declare(attr.name, surface.makeTemplateHandler(expr, scope))
                                    }
                                }
                                ':' !in attr.name -> {
                                    inner.declare(attr.name, surface.evalAttr(attr.value, scope))
                                }
                            }
                        }
                        val path = "$instance/${node.pos}"
                        val local = surface.localScope(template, inner, path)
                        val children = visit(template.children, local, Slot(node.children, scope, slot), depth + 1, path)
                        out.add(
                            RikkaNode.Scoped(
                                children = children,
                                scope = local,
                                showAttrs = RikkaUiVisibility.visibilityAttrs(node),
                                showScope = scope,
                            )
                        )
                    } else if (!node.svg && node.name == "card") {
                        val local = surface.localScope(node, scope, "$instance/${node.pos}")
                        val card = node.copy(children = visit(node.children, local, slot, depth + 1, instance))
                        out.add(if (local === scope) card else RikkaNode.Scoped(listOf(card), local))
                    } else {
                        out.add(if (node.children.isEmpty()) node else node.copy(
                            children = visit(node.children, scope, slot, depth + 1, instance),
                        ))
                    }
                }
                else -> out.add(node)
            }
        }
        return out
    }
}
