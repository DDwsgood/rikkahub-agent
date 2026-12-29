package me.rerere.rikkahub.ui.components.rikkaui

/**
 * Pure-Kotlin AST and schema registries for native declarative `rikka-ui`.
 * Zero Android dependencies so the parser, expression engine, and checker run on JVM unit tests.
 */
internal data class RikkaDoc(
    val children: List<RikkaNode>,
    val diagnostics: List<RikkaDiagnostic>,
    val complete: Boolean,
    val streaming: Boolean,
)

internal enum class DiagnosticSeverity { ERROR, WARNING }

internal data class RikkaDiagnostic(
    val severity: DiagnosticSeverity,
    val code: String,
    val message: String,
    val pos: Int,
)

internal enum class NodeOrigin { TAG, MARKDOWN }

internal sealed interface RikkaNode {
    /**
     * A bounded expansion of a loop iteration, template, or slot with its lexical scope.
     * [showAttrs]/[showScope] preserve `show` on a template instance or `<slot>` wrapper after
     * expansion, since those synthetic nodes no longer carry the original element attrs.
     */
    data class Scoped(
        val children: List<RikkaNode>,
        val scope: RikkaUiExpr.RikkaScope,
        val showAttrs: List<RikkaAttr> = emptyList(),
        val showScope: RikkaUiExpr.RikkaScope? = null,
    ) : RikkaNode

    data class Markdown(val text: String, val pos: Int = 0) : RikkaNode
    data class Text(val value: String) : RikkaNode
    data class ExprNode(val expr: RikkaExpr, val src: String, val pos: Int) : RikkaNode
    data class ConstNode(val pattern: RikkaPattern, val expr: RikkaExpr, val pos: Int) : RikkaNode
    data class IfBranch(val test: RikkaExpr?, val children: List<RikkaNode>)
    data class IfNode(val branches: List<IfBranch>, val pos: Int) : RikkaNode
    data class EachNode(
        val list: RikkaExpr,
        val pattern: RikkaPattern,
        val index: String?,
        val key: RikkaExpr?,
        val children: List<RikkaNode>,
        val empty: List<RikkaNode>?,
        val pos: Int,
    ) : RikkaNode

    data class ElementNode(
        val name: String,
        val attrs: List<RikkaAttr>,
        val children: List<RikkaNode>,
        val origin: NodeOrigin = NodeOrigin.TAG,
        val svg: Boolean = false,
        val pos: Int = 0,
        val closed: Boolean = true,
        val endExclusive: Int = -1,
    ) : RikkaNode

    /** Legacy HTML/CSS/JS fenced `rikka-ui` block routed to the sandboxed WebView fallback. */
    data class LegacyHtmlWidget(val html: String, val complete: Boolean) : RikkaNode
    data class LegacyBlock(val source: String) : RikkaNode

    /** Worker artifact reference `<artifact id="..." />` embedded inside a declarative surface. */
    data class ArtifactRef(val id: String) : RikkaNode
}

internal data class RikkaAttr(
    val name: String,
    val value: RikkaAttrValue,
)

internal sealed interface RikkaAttrValue {
    data class Static(val value: Any) : RikkaAttrValue
    data class ExprVal(val expr: RikkaExpr, val src: String) : RikkaAttrValue
    data class TemplateVal(val parts: List<TemplatePart>) : RikkaAttrValue
}

internal sealed interface TemplatePart {
    data class Lit(val text: String) : TemplatePart
    data class Dyn(val expr: RikkaExpr) : TemplatePart
}

internal sealed interface RikkaPattern {
    data class Ident(val name: String) : RikkaPattern
    data class ObjectPattern(val names: List<String>) : RikkaPattern
    data class ArrayPattern(val names: List<String>) : RikkaPattern
}

internal sealed interface RikkaArg {
    data class Value(val expr: RikkaExpr) : RikkaArg
    data class Spread(val arg: RikkaExpr) : RikkaArg
}

internal sealed interface RikkaObjProp {
    data class Prop(val key: String?, val keyExpr: RikkaExpr?, val computed: Boolean, val value: RikkaExpr) : RikkaObjProp
    data class Spread(val arg: RikkaExpr) : RikkaObjProp
}

internal sealed interface RikkaExpr {
    data class Literal(val value: Any?) : RikkaExpr
    data class Ident(val name: String) : RikkaExpr
    data class Member(
        val obj: RikkaExpr,
        val propName: String?,
        val propExpr: RikkaExpr?,
        val computed: Boolean,
        val optional: Boolean,
    ) : RikkaExpr

    data class Call(val callee: RikkaExpr, val args: List<RikkaArg>, val optional: Boolean) : RikkaExpr
    data class Unary(val op: String, val arg: RikkaExpr) : RikkaExpr
    data class Binary(val op: String, val left: RikkaExpr, val right: RikkaExpr) : RikkaExpr
    data class Logical(val op: String, val left: RikkaExpr, val right: RikkaExpr) : RikkaExpr
    data class Cond(val test: RikkaExpr, val thenBranch: RikkaExpr, val elseBranch: RikkaExpr) : RikkaExpr
    data class ArrayLit(val items: List<RikkaArg>) : RikkaExpr
    data class ObjectLit(val props: List<RikkaObjProp>) : RikkaExpr
    data class TemplateStr(val quasis: List<String>, val exprs: List<RikkaExpr>) : RikkaExpr
    data class Arrow(val params: List<RikkaPattern>, val body: RikkaExpr) : RikkaExpr
    data class Assign(val op: String, val target: RikkaExpr, val value: RikkaExpr) : RikkaExpr
    data class Update(val op: String, val target: RikkaExpr, val prefix: Boolean) : RikkaExpr
    data class Block(val body: List<RikkaExpr>) : RikkaExpr
    data class IfStmt(val test: RikkaExpr, val thenBranch: RikkaExpr, val elseBranch: RikkaExpr?) : RikkaExpr
    data class ReturnStmt(val arg: RikkaExpr?) : RikkaExpr
    data class LetStmt(val pattern: RikkaPattern, val init: RikkaExpr?) : RikkaExpr
}

internal class ExprSyntaxError(
    message: String,
    val pos: Int,
    val incomplete: Boolean = false,
) : RuntimeException(message)

internal class ExprRuntimeError(message: String) : RuntimeException(message)

internal object RikkaUiTags {
    val PRIMITIVE_TAGS = setOf(
        "box", "row", "grid", "grid-item", "card",
        "text", "title", "badge", "icon", "divider", "spacer",
        "image", "link", "list", "list-item",
    )

    val DECLARATION_TAGS = setOf("state", "derive", "define", "style", "query", "timer")

    val CATALOG_COMPONENTS = setOf(
        "Slider", "DiscreteSlider", "ContinuousSlider", "Segmented", "Button", "Stepper", "Toggle",
        "MetricRow", "Callout", "Progress", "SearchImage", "SourceList",
        "Collapsible", "Tabs", "Tab", "TextInput", "Steps", "Step", "Flashcard", "Quiz",
    )

    val PRESET_COMPONENTS = setOf(
        "Chart", "Stat", "Number", "Skeleton", "CodeBlock", "DataTable",
        "QRCode", "Gauge", "Flow", "Tree", "Sequence", "Plot", "Media",
    )

    val ALL_COMPONENTS = CATALOG_COMPONENTS + PRESET_COMPONENTS

    private val canonicalNames = (PRIMITIVE_TAGS + DECLARATION_TAGS + ALL_COMPONENTS + "slot" + "svg")
        .associateBy { it.lowercase() }

    fun canonicalName(name: String): String = canonicalNames[name.lowercase()] ?: name

    val SVG_TAGS = setOf(
        "svg", "g", "path", "circle", "ellipse", "rect", "line", "polyline", "polygon",
        "tspan", "textPath", "defs", "linearGradient", "radialGradient", "stop",
        "clipPath", "mask", "pattern", "marker", "symbol", "use", "desc",
        "filter", "feGaussianBlur", "feDropShadow", "feOffset", "feBlend",
        "feColorMatrix", "feComposite", "feFlood", "feMerge", "feMergeNode",
    )

    val SVG_ONLY_NAMES = setOf("text", "title", "image", "a", "style", "switch")

    val BLOCKED_TAGS = setOf(
        "script", "iframe", "object", "embed", "meta", "base", "frame", "frameset",
        "applet", "noscript", "template", "animate", "animateTransform", "animateMotion",
        "set", "foreignObject",
    )

    val HTML_TAGS = setOf(
        "a", "abbr", "article", "aside", "b", "blockquote", "br", "button", "caption",
        "cite", "code", "col", "colgroup", "dd", "del", "details", "div", "dl", "dt",
        "em", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6",
        "header", "hr", "i", "img", "input", "ins", "kbd", "label", "li", "main", "mark",
        "meter", "nav", "ol", "option", "output", "p", "pre", "progress", "q", "s",
        "section", "select", "small", "span", "strong", "sub", "summary", "sup",
        "table", "tbody", "td", "textarea", "tfoot", "th", "thead", "time", "tr", "u", "ul", "wbr",
        "canvas",
    )

    val VOID_TAGS = setOf(
        "br", "hr", "img", "input", "col", "wbr",
        "divider", "spacer", "icon", "image", "slot", "state", "derive", "query", "timer",
    )

    val INLINE_TAGS = setOf(
        "badge", "icon", "link", "text", "Number",
    )

    val LEGACY_LAYER1_TAGS = setOf("kpi-grid", "media-card", "gallery", "link-card", "video-card")

    fun isComponentName(name: String): Boolean = name.isNotEmpty() && name[0] in 'A'..'Z'

    fun isKnownTag(name: String): Boolean =
        isComponentName(name) ||
            name in PRIMITIVE_TAGS ||
            name in DECLARATION_TAGS ||
            name in HTML_TAGS ||
            name in SVG_TAGS ||
            name in BLOCKED_TAGS ||
            name == "artifact" || name == "slot"
}
