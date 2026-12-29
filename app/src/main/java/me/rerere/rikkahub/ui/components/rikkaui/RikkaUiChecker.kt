package me.rerere.rikkahub.ui.components.rikkaui

/**
 * Static validator, repair prompt generator, and plain-text projector for declarative `rikka-ui`.
 * Mirrors all safety & semantic checks validated in the 56-case robustness audit.
 */
internal data class RikkaCheckIssue(
    val code: String,
    val severity: DiagnosticSeverity,
    val message: String,
    val hint: String? = null,
    val line: Int = 1,
    val column: Int = 1,
)

internal data class RikkaCheckResult(
    val ok: Boolean,
    val errors: Int,
    val warnings: Int,
    val issues: List<RikkaCheckIssue>,
)

internal object RikkaUiChecker {
    val REPAIR_FATAL_CODES: Set<String> = setOf(
        "blocked-html", "blocked-style", "unclosed-element", "unclosed-tag",
        "unknown-tag", "unknown-component", "bad-expression", "invalid-range",
        "missing-prop", "wrong-type", "unknown-value", "too-many", "unexpected-children",
    )

    private val BLOCKED_URL_SCHEMES = Regex("""^\s*(?:javascript|vbscript|data\s*:\s*text/html)\s*:?""", RegexOption.IGNORE_CASE)

    fun isBlockedUrl(raw: String?): Boolean {
        val cleaned = raw?.filter { it.code >= 0x20 }?.trim().orEmpty()
        if (cleaned.isEmpty()) return false
        return Regex("""^(?:javascript|vbscript)\s*:|^data\s*:\s*(?:text/html|image/svg\+xml)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(cleaned)
    }

    private fun extractLeadingUrlPrefix(attr: RikkaAttrValue): String? = when (attr) {
        is RikkaAttrValue.Static -> attr.value.toString()
        is RikkaAttrValue.TemplateVal -> attr.parts.takeWhile { it is TemplatePart.Lit }
            .joinToString("") { (it as TemplatePart.Lit).text }
        is RikkaAttrValue.ExprVal -> when (val expr = attr.expr) {
            is RikkaExpr.Literal -> expr.value?.toString()
            is RikkaExpr.TemplateStr -> expr.quasis.firstOrNull()
            else -> null
        }
    }

    private val REQUIRED_PROPS: Map<String, Set<String>> = mapOf(
        "Slider" to setOf("value", "min", "max"),
        "DiscreteSlider" to setOf("value", "min", "max", "step"),
        "ContinuousSlider" to setOf("value", "min", "max"),
        "Segmented" to setOf("value", "options"),
        "Stepper" to setOf("value"),
        "Toggle" to setOf("checked", "label"),
        "MetricRow" to setOf("label", "value"),
        "Progress" to setOf("value"),
        "SearchImage" to setOf("query"),
        "Flow" to setOf("nodes"),
        "Tree" to setOf("nodes"),
        "Sequence" to setOf("participants", "messages"),
        "SourceList" to setOf("items"),
        "Collapsible" to setOf("title"),
        "QRCode" to setOf("value"),
        "Gauge" to setOf("value"),
        "Flashcard" to setOf("front", "back"),
        "Quiz" to setOf("question", "options"),
    )

    private val ENUM_PROPS: Map<Pair<String, String>, Set<String>> = mapOf(
        ("Button" to "variant") to setOf("solid", "outline", "soft", "ghost"),
        ("Button" to "tone") to setOf("default", "accent", "success", "warning", "danger"),
        ("Button" to "size") to setOf("sm", "md"),
        ("Segmented" to "size") to setOf("sm", "md"),
        ("MetricRow" to "tone") to setOf("default", "accent", "info", "success", "warning", "danger", "muted"),
        ("Stat" to "tone") to setOf("default", "accent", "info", "success", "warning", "danger", "muted"),
        ("Callout" to "tone") to setOf("info", "accent", "success", "warning", "danger", "neutral"),
        ("Progress" to "tone") to setOf("accent", "success", "warning", "danger", "info"),
        ("Flow" to "layout") to setOf("flow", "tree", "auto"),
        ("Tree" to "layout") to setOf("auto", "tidy", "outline", "tree"),
        ("SearchImage" to "kind") to me.rerere.rikkahub.ui.components.richtext.mediaKinds,
        ("Media" to "layout") to setOf("auto", "side", "stack"),
        ("Chart" to "type") to setOf("bar", "stacked-bar", "line", "area", "donut", "pie", "spark", "sparkline", "radar"),
        ("Step" to "status") to setOf("done", "active", "pending", "warn", "error"),
        ("TextInput" to "type") to setOf("text", "number", "search"),
        ("Slider" to "scale") to setOf("linear", "log"),
        ("Slider" to "bounds") to setOf("[]", "()", "(]", "[)", "closed", "open", "left-open", "right-open", "open-closed", "closed-open"),
        ("ContinuousSlider" to "scale") to setOf("linear", "log"),
        ("ContinuousSlider" to "bounds") to setOf("[]", "()", "(]", "[)", "closed", "open", "left-open", "right-open", "open-closed", "closed-open"),
    )

    private val UNIVERSAL_PROPS = setOf("show", "key")
    private val SLIDER_KNOWN_PROPS = setOf(
        "value", "min", "max", "step", "label", "unit", "valueText", "marks", "presets",
        "bounds", "scale", "snaps", "snapTo", "fit", "minSpan", "pan",
    )
    private val KNOWN_PROPS: Map<String, Set<String>> = mapOf(
        "card" to setOf("padding", "gap", "variant", "radius", "align", "exportable", "pinnable"),
        "box" to setOf("gap", "padding", "background", "radius", "border", "direction", "align", "justify", "wrap", "width"),
        "row" to setOf("gap", "align", "justify", "wrap"),
        "grid" to setOf("columns", "minColumnWidth", "gap"),
        "grid-item" to setOf("span", "gap"),
        "title" to setOf("level", "size", "weight", "color", "tabular", "align"),
        "text" to setOf("size", "weight", "color", "tabular", "align", "italic", "mono", "strike", "truncate"),
        "badge" to setOf("color", "tone", "variant", "icon", "tabular"),
        "icon" to setOf("name", "size", "color", "variant"),
        "divider" to setOf("spacing", "vertical"),
        "spacer" to setOf("size"),
        "list" to setOf("marker", "gap"),
        "list-item" to setOf("icon"),
        "link" to setOf("href"),
        "image" to setOf("src", "ref", "alt", "ratio", "fit", "caption"),
        "slot" to emptySet(),
        "Slider" to SLIDER_KNOWN_PROPS,
        "DiscreteSlider" to SLIDER_KNOWN_PROPS,
        "ContinuousSlider" to SLIDER_KNOWN_PROPS,
        "Segmented" to setOf("value", "options", "block", "size"),
        "Button" to setOf("variant", "tone", "size", "icon", "disabled", "block"),
        "Stepper" to setOf("value", "min", "max", "step", "label", "unit", "fit"),
        "Toggle" to setOf("checked", "label", "description"),
        "TextInput" to setOf("value", "label", "type", "prefix", "suffix", "placeholder", "fit"),
        "Tabs" to setOf("value"),
        "Tab" to setOf("value", "label", "icon", "badge"),
        "Collapsible" to setOf("title", "badge", "icon", "defaultOpen", "open"),
        "Steps" to emptySet(),
        "Step" to setOf("title", "status", "time", "icon"),
        "Flashcard" to setOf("front", "back", "hint", "tag"),
        "Quiz" to setOf("question", "options", "answer", "explanation", "value"),
        "MetricRow" to setOf("label", "value", "sub", "icon", "tone"),
        "Callout" to setOf("tone", "title", "icon"),
        "Progress" to setOf("value", "max", "label", "valueText", "tone", "animate"),
        "Stat" to setOf("label", "value", "unit", "delta", "trend", "caption", "icon", "tone"),
        "Number" to setOf("value", "unit", "animate"),
        "Chart" to setOf("type", "data", "x", "y", "names", "colors", "color", "format", "goal", "goalLabel", "animate", "height", "unit", "title"),
        "Gauge" to setOf("value", "min", "max", "label", "zones", "animate", "unit"),
        "DataTable" to setOf("data", "columns", "sortable", "exportable"),
        "QRCode" to setOf("value", "label", "size"),
        "CodeBlock" to setOf("code", "lang"),
        "Skeleton" to setOf("height"),
        "Media" to setOf("src", "ref", "alt", "layout", "ratio", "fit", "caption"),
        "SearchImage" to setOf("query", "kind", "alt", "canonical", "context", "ratio", "fit"),
        "SourceList" to setOf("items"),
        "Flow" to setOf("nodes", "edges", "groups", "highlight", "direction", "routing", "layout", "selected", "alt", "title"),
        "Tree" to setOf("nodes", "edges", "groups", "highlight", "direction", "routing", "layout", "selected", "alt", "title"),
        "Sequence" to setOf("participants", "messages", "step", "activations", "reveal", "alt", "title"),
        "Plot" to setOf(
            "fn", "functions", "data", "series", "domain", "range",
            "xAxis", "yAxis", "xLabel", "yLabel", "xUnit", "yUnit", "xScale", "yScale",
            "xFormat", "yFormat", "xTicks", "yTicks", "grid", "axes", "legend",
            "points", "features", "asymptotes", "areas", "bands", "lines",
            "tangent", "aspect", "x", "fit", "label", "color", "tone", "mode",
            "interactive", "height", "alt", "title",
        ),
    )
    private val KNOWN_EVENTS: Map<String, Set<String>> = mapOf(
        "card" to setOf("click"),
        "box" to setOf("click"),
        "row" to setOf("click"),
        "Button" to setOf("click"),
        "Slider" to setOf("change"),
        "DiscreteSlider" to setOf("change"),
        "ContinuousSlider" to setOf("change"),
        "Segmented" to setOf("change"),
        "Stepper" to setOf("change"),
        "Toggle" to setOf("change"),
        "TextInput" to setOf("change"),
        "Tabs" to setOf("change"),
        "Collapsible" to setOf("change"),
        "Quiz" to setOf("change"),
        "Flow" to setOf("change"),
        "Tree" to setOf("change"),
        "Sequence" to setOf("change"),
        "Plot" to setOf("change"),
        "svg" to setOf("click", "drag"),
    )

    fun check(source: String?): RikkaCheckResult {
        val prepared = RikkaUiParser.prepare(source)
        val text = prepared.text
        val doc = RikkaUiParser.parse(text, streaming = false)
        val issues = mutableListOf<RikkaCheckIssue>()

        fun add(code: String, severity: DiagnosticSeverity, msg: String, pos: Int, hint: String? = null) {
            val (l, c) = RikkaUiParser.locate(text, pos)
            issues.add(RikkaCheckIssue(code, severity, msg, hint, l + prepared.lineOffset, c))
        }

        // 1. Collect declarations (<state>, <derive>, <define>)
        val stateDecls = linkedMapOf<String, Int>()
        val stateStaticVals = linkedMapOf<String, Any>()
        val stateStaticExprs = linkedMapOf<String, RikkaExpr>()
        val deriveDecls = linkedMapOf<String, Pair<RikkaExpr, Int>>()
        val templates = linkedSetOf<String>()
        val clockDecls = linkedMapOf<String, Int>()
        val queryIntoNames = linkedMapOf<String, Int>()

        fun collectDecls(nodes: List<RikkaNode>) {
            for (node in nodes) {
                when (node) {
                    is RikkaNode.IfNode -> node.branches.forEach { collectDecls(it.children) }
                    is RikkaNode.ElementNode -> {
                        if (node.origin == NodeOrigin.TAG && !node.svg) {
                            when (node.name) {
                                "state" -> node.attrs.forEach { a ->
                                    if (a.name == "persist" || a.name == "scope" || a.name == "...") return@forEach
                                    if (node.stateScope() == RikkaStateScope.LOCAL) return@forEach
                                    if (stateDecls.containsKey(a.name)) {
                                        add("duplicate-name", DiagnosticSeverity.WARNING, "\"${a.name}\" is declared twice", node.pos)
                                    } else {
                                        stateDecls[a.name] = node.pos
                                        when (val v = a.value) {
                                            is RikkaAttrValue.Static -> {
                                                stateStaticVals[a.name] = v.value
                                                stateStaticExprs[a.name] = RikkaExpr.Literal(v.value)
                                            }
                                            is RikkaAttrValue.ExprVal -> {
                                                stateStaticExprs[a.name] = v.expr
                                                val sv = staticExprValue(v.expr)
                                                if (sv !== DYNAMIC_STATIC && sv != null) {
                                                    stateStaticVals[a.name] = sv
                                                }
                                            }
                                            else -> {}
                                        }
                                    }
                                }
                                "query" -> if (node.attrs.any { it.name == "source" }) {
                                    fun fixed(key: String) = (effectivePropAttr(node, key) as? RikkaAttrValue.Static)
                                        ?.value?.toString()?.trim()
                                    val into = fixed("into")
                                    if (fixed("source") != "clock" || into.isNullOrBlank() ||
                                        !Regex("""^[\p{L}_$][\p{L}\p{N}_$]*$""").matches(into) ||
                                        node.attrs.any { it.name == "artifact" } ||
                                        (node.attrs.any { it.name == "refresh" } && fixed("refresh") !in setOf("minute", "second"))
                                    ) add("bad-expression", DiagnosticSeverity.ERROR,
                                        "Use <query source=\"clock\" into=\"now\" refresh=\"minute\" /> or refresh=\"second\"", node.pos)
                                    else if (into in clockDecls) {
                                        add("duplicate-name", DiagnosticSeverity.WARNING,
                                            "Clock \"$into\" is declared twice", node.pos)
                                    } else if (clockDecls.size >= 8) {
                                        add("bad-expression", DiagnosticSeverity.ERROR,
                                            "At most 8 clocks are supported per rikka-ui surface", node.pos)
                                    } else {
                                        clockDecls[into] = node.pos
                                    }
                                } else if (node.attrs.any { it.name == "artifact" }) {
                                    val artifactAttr = node.attrs.firstOrNull { it.name == "artifact" }?.value
                                    val artifactStatic = staticAttrValue(artifactAttr)
                                    val artifactText = artifactStatic?.toString()?.trim().orEmpty()
                                    val artifactUsable = artifactStatic === DYNAMIC_STATIC || artifactText.isNotEmpty()
                                    val intoStatic = staticAttrValue(node.attrs.firstOrNull { it.name == "into" }?.value)
                                    if (artifactUsable && intoStatic !== DYNAMIC_STATIC && intoStatic != null) {
                                        val into = intoStatic.toString().trim()
                                        if (into.isNotEmpty()) queryIntoNames[into] = node.pos
                                    }
                                }
                                "derive" -> node.attrs.forEach { a ->
                                    val v = a.value
                                    if (v !is RikkaAttrValue.ExprVal) {
                                        add("bad-expression", DiagnosticSeverity.ERROR, "<derive> \"${a.name}\" must be an expression in braces", node.pos)
                                    } else {
                                        if (deriveDecls.containsKey(a.name)) {
                                            add("duplicate-name", DiagnosticSeverity.WARNING, "\"${a.name}\" is declared twice", node.pos)
                                        }
                                        deriveDecls[a.name] = v.expr to node.pos
                                    }
                                }
                                "define" -> {
                                    val n = (node.attrs.firstOrNull { it.name == "name" }?.value as? RikkaAttrValue.Static)?.value?.toString()
                                    if (!n.isNullOrBlank() && RikkaUiTags.isComponentName(n)) templates.add(n)
                                }
                                else -> collectDecls(node.children)
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
        collectDecls(doc.children)
        for ((name, pos) in clockDecls) {
            val collides = stateDecls.containsKey(name) || deriveDecls.containsKey(name) || queryIntoNames.containsKey(name)
            if (collides) add("duplicate-name", DiagnosticSeverity.WARNING, "Clock \"$name\" collides with another declaration", pos)
        }
        for ((name, pair) in deriveDecls) {
            if (stateDecls.containsKey(name)) {
                add("duplicate-name", DiagnosticSeverity.WARNING, "Derived value \"$name\" collides with a state name", pair.second)
            }
        }

        // 2. Detect circular <derive> dependencies
        val deriveDeps = deriveDecls.mapValues { (_, pair) ->
            val refs = linkedSetOf<String>()
            if (pair.first !is RikkaExpr.Arrow) collectIdentRefs(pair.first, refs, emptySet())
            refs.filter { it in deriveDecls }.toSet()
        }
        val visiting = linkedSetOf<String>()
        val visited = hashSetOf<String>()
        val cycleReported = hashSetOf<String>()
        fun dfsDerive(name: String, stack: MutableList<String>) {
            if (name in visited) return
            if (name in visiting) {
                val startIdx = stack.indexOf(name).coerceAtLeast(0)
                val chain = stack.subList(startIdx, stack.size) + name
                for (m in chain) {
                    if (cycleReported.add(m)) {
                        add(
                            "bad-expression",
                            DiagnosticSeverity.ERROR,
                            "Derived value \"$m\" has a circular dependency (${chain.joinToString(" -> ")})",
                            deriveDecls[m]?.second ?: 0,
                            "Break the cycle so each <derive> depends only on <state> or earlier <derive> values.",
                        )
                    }
                }
                return
            }
            visiting.add(name)
            stack.add(name)
            for (dep in deriveDeps[name].orEmpty()) dfsDerive(dep, stack)
            stack.removeAt(stack.lastIndex)
            visiting.remove(name)
            visited.add(name)
        }
        for (name in deriveDecls.keys) dfsDerive(name, mutableListOf())

        // 3. Walk AST
        var drawn = false
        fun walk(nodes: List<RikkaNode>) {
            for (node in nodes) {
                when (node) {
                    is RikkaNode.Markdown -> if (node.text.isNotBlank()) drawn = true
                    is RikkaNode.Text -> if (node.value.isNotBlank()) drawn = true
                    is RikkaNode.ExprNode -> drawn = true
                    is RikkaNode.ConstNode -> {}
                    is RikkaNode.LegacyHtmlWidget -> drawn = true
                    is RikkaNode.LegacyBlock -> drawn = true
                    is RikkaNode.Scoped -> walk(node.children)
                    is RikkaNode.ArtifactRef -> drawn = true
                    is RikkaNode.IfNode -> node.branches.forEach { walk(it.children) }
                    is RikkaNode.EachNode -> {
                        walk(node.children)
                        node.empty?.let { walk(it) }
                    }
                    is RikkaNode.ElementNode -> {
                        val tag = node.name
                        if (node.svg && tag == "style") {
                            add("blocked-style", DiagnosticSeverity.ERROR, "<style> inside <svg> is forbidden in declarative rikka-ui", node.pos)
                            continue
                        }
                        if (!node.svg && tag == "style") {
                            add("blocked-style", DiagnosticSeverity.ERROR, "<style> raw CSS block is forbidden in declarative rikka-ui", node.pos)
                            continue
                        }
                        if (!node.svg && tag in RikkaUiTags.DECLARATION_TAGS) continue
                        drawn = true

                        if (!node.svg && tag in RikkaUiTags.HTML_TAGS && tag !in RikkaUiTags.PRIMITIVE_TAGS) {
                            add(
                                "blocked-html",
                                DiagnosticSeverity.ERROR,
                                "Raw HTML tag <$tag> is forbidden in declarative rikka-ui",
                                node.pos,
                                "Use semantic declarative tags (<card>, <box>, <row>, <grid>, <text>, <badge>, <Button>) instead.",
                            )
                            walk(node.children)
                            continue
                        }
                        if (RikkaUiTags.isComponentName(tag) &&
                            tag !in RikkaUiTags.ALL_COMPONENTS &&
                            tag !in templates
                        ) {
                            val lowerHint = if (tag.lowercase() in RikkaUiTags.PRIMITIVE_TAGS) {
                                "Write <${tag.lowercase()}> in lowercase."
                            } else null
                            add("unknown-component", DiagnosticSeverity.ERROR, "<$tag> is not a known rikka-ui component", node.pos, lowerHint)
                        }
                        if (!node.svg && (tag == "DiscreteSlider" || tag == "ContinuousSlider")) {
                            add("deprecated-component", DiagnosticSeverity.WARNING, "<$tag> is unified into <Slider>; use <Slider> with step=\"any\" / scale / bounds / snaps / fit", node.pos)
                        }

                        val knownProps = if (!node.svg) KNOWN_PROPS[tag] else null
                        val knownEvents = if (node.svg) KNOWN_EVENTS["svg"] else KNOWN_EVENTS[tag]

                        // Attribute checks
                        for (a in node.attrs) {
                            val an = a.name
                            if (an == "class" || an == "className" || an == "style" ||
                                an.startsWith("class:") || an.startsWith("style:")
                            ) {
                                add("blocked-style", DiagnosticSeverity.ERROR, "Raw CSS attribute \"$an\" on <$tag> is forbidden", node.pos)
                                continue
                            }
                            val lowerAn = an.lowercase()
                            if (lowerAn == "href" || lowerAn == "xlink:href" || lowerAn == "src" || lowerAn == "poster") {
                                val candidate = extractLeadingUrlPrefix(a.value)
                                if (candidate != null && isBlockedUrl(candidate)) {
                                    add("blocked-url", DiagnosticSeverity.ERROR, "$an on <$tag> uses a blocked URL scheme", node.pos)
                                }
                            }
                            val isEventAttr = an.startsWith("on:") || Regex("""^on[A-Z]""").containsMatchIn(an)
                            if (isEventAttr && a.value !is RikkaAttrValue.ExprVal) {
                                add("bad-handler", DiagnosticSeverity.ERROR, "Handler \"$an\" on <$tag> must be in braces {…}", node.pos)
                            }
                            if (an != "..." && tag !in templates) {
                                if (isEventAttr) {
                                    val evName = if (an.startsWith("on:")) an.removePrefix("on:").lowercase() else an.drop(2).lowercase()
                                    if (knownEvents != null && evName !in knownEvents) {
                                        add("unknown-prop", DiagnosticSeverity.WARNING, "Event \"$an\" is not supported on <$tag>", node.pos)
                                    } else if (!node.svg && knownProps != null && knownEvents == null) {
                                        add("unknown-prop", DiagnosticSeverity.WARNING, "Event \"$an\" is not supported on <$tag>", node.pos)
                                    }
                                } else if (!node.svg && knownProps != null) {
                                    val baseProp = an.removePrefix("bind:")
                                    if (baseProp !in UNIVERSAL_PROPS && baseProp !in knownProps) {
                                        add("unknown-prop", DiagnosticSeverity.WARNING, "Unknown attribute \"$an\" on <$tag> will be ignored", node.pos)
                                    }
                                }
                            }
                            val enumAllowed = if (tag in setOf("image", "SearchImage", "Media")) {
                                when (an) {
                                    "ratio" -> setOf("auto", "16:9", "4:3", "3:2", "1:1", "2:3")
                                    "fit" -> setOf("contain", "cover")
                                    else -> ENUM_PROPS[tag to an]
                                }
                            } else ENUM_PROPS[tag to an]
                            if (enumAllowed != null) {
                                val sv = (a.value as? RikkaAttrValue.Static)?.value?.toString()
                                if (sv != null && sv !in enumAllowed) {
                                    add(
                                        "wrong-type",
                                        DiagnosticSeverity.ERROR,
                                        "<$tag> takes ${enumAllowed.joinToString(" | ")} for \"$an\" (got \"$sv\")",
                                        node.pos,
                                    )
                                }
                            }
                        }

                        // Required props
                        val alternatives = if (node.svg) emptySet() else when (tag) {
                            "Plot" -> setOf("functions", "data", "fn", "series")
                            "Media", "image" -> setOf("ref", "src")
                            else -> emptySet()
                        }
                        if (alternatives.isNotEmpty() && node.attrs.none { it.name.removePrefix("bind:") in alternatives || it.name == "..." }) {
                            add("missing-prop", DiagnosticSeverity.ERROR, "<$tag> requires ${alternatives.joinToString(" or ")}", node.pos)
                        }
                        REQUIRED_PROPS[tag]?.forEach { req ->
                            val hasProp = node.attrs.any { it.name == req || it.name == "bind:$req" || it.name == "..." }
                            if (!hasProp) {
                                add("missing-prop", DiagnosticSeverity.ERROR, "<$tag> requires \"$req\"", node.pos)
                            }
                        }

                        val structuralIssue: (String, DiagnosticSeverity, String) -> Unit = { code, severity, message ->
                            add(code, severity, message, node.pos)
                        }
                        fun requireNonBlankStaticProperty(prop: String) {
                            val attr = effectivePropAttr(node, prop) ?: return
                            val value = staticAttrValue(attr)
                            if (value === DYNAMIC_STATIC) return
                            val text = when (value) {
                                is String -> value.trim()
                                is Number -> value.toDouble().takeIf { it.isFinite() }?.let { RikkaUiExpr.displayValue(value) }?.trim().orEmpty()
                                else -> ""
                            }
                            if (text.isEmpty()) {
                                add("missing-prop", DiagnosticSeverity.ERROR, "<$tag> \"$prop\" must not be empty", node.pos)
                            }
                        }

                        if (!node.svg && node.attrs.none { it.name == "..." }) {
                            when (tag) {
                                "Flow", "Tree" -> {
                                    val nodesAttr = effectivePropAttr(node, "nodes")
                                    if (nodesAttr != null) {
                                        val nodesStatic = staticAttrValue(nodesAttr)
                                        val ids = validateDiagramNodeList(
                                            tag, "nodes", nodesStatic, validateParent = true, issue = structuralIssue,
                                        )
                                        val edgesAttr = effectivePropAttr(node, "edges")
                                        val edgesStatic = edgesAttr?.let { staticAttrValue(it) }
                                        if (edgesAttr != null) {
                                            validateDiagramEdgeList(
                                                tag, "edges", edgesStatic, ids, requireNonEmpty = false, issue = structuralIssue,
                                            )
                                        }
                                        reviewGraphStyle(tag, node, nodesStatic, edgesStatic, structuralIssue)
                                    }
                                    if (hasMeaningfulChildren(node.children)) {
                                        add("unexpected-children", DiagnosticSeverity.ERROR,
                                            "<$tag> ignores child content; place text outside the diagram or use alt", node.pos)
                                    }
                                }
                                "Sequence" -> {
                                    val participantsAttr = effectivePropAttr(node, "participants")
                                    val pVal = participantsAttr?.let { staticAttrValue(it) }
                                    val ids = if (participantsAttr != null) {
                                        validateDiagramNodeList(
                                            tag, "participants", pVal,
                                            validateParent = false, issue = structuralIssue,
                                        )
                                    } else null
                                    if (pVal is List<*>) {
                                        if (pVal.size in 13..64) {
                                            structuralIssue("too-many", DiagnosticSeverity.ERROR, "<Sequence> supports at most 12 participants")
                                        }
                                        reviewNodeStyle(tag, pVal, structuralIssue)
                                    }
                                    val messagesAttr = effectivePropAttr(node, "messages")
                                    if (messagesAttr != null) {
                                        validateSequenceMessages(staticAttrValue(messagesAttr), ids, structuralIssue)
                                    }
                                    if (hasMeaningfulChildren(node.children)) {
                                        add("unexpected-children", DiagnosticSeverity.ERROR,
                                            "<$tag> ignores child content; place text outside the diagram or use alt", node.pos)
                                    }
                                }
                                "Plot" -> {
                                    val fnAttr = effectivePropAttr(node, "fn")
                                    if (fnAttr != null) {
                                        val fnExpr = (fnAttr as? RikkaAttrValue.ExprVal)?.expr
                                        if (fnExpr != null) {
                                            validatePlotCallableExpr(fnExpr, "Plot fn", structuralIssue)
                                        } else {
                                            val value = staticAttrValue(fnAttr)
                                            if (value !== DYNAMIC_STATIC) {
                                                add("wrong-type", DiagnosticSeverity.ERROR, "Plot fn must be a pure arrow function", node.pos)
                                            }
                                        }
                                    }
                                    val functionsAttr = effectivePropAttr(node, "functions")
                                    val functions = if (functionsAttr != null) {
                                        validatePlotFunctions(functionsAttr, structuralIssue)
                                    } else null
                                    val seriesAttr = effectivePropAttr(node, "series")
                                    if (seriesAttr != null) {
                                        validatePlotSeries(staticAttrValue(seriesAttr), structuralIssue)
                                    }
                                    reviewPlotStyle(node, structuralIssue)
                                    val hasFunctions = fnAttr != null || seriesAttr != null || (functionsAttr != null && (functions == null || functions > 0))
                                    val dataAttr = effectivePropAttr(node, "data")
                                    if (dataAttr != null) {
                                        validatePlotData(dataAttr, hasFunctions, structuralIssue)
                                    }
                                    val plotFitAttr = effectivePropAttr(node, "fit")
                                    if (plotFitAttr is RikkaAttrValue.ExprVal) {
                                        validatePlotCallableExpr(plotFitAttr.expr, "Plot fit", structuralIssue)
                                    }
                                    for (axis in listOf("domain", "range")) {
                                        val attr = effectivePropAttr(node, axis) ?: continue
                                        val value = staticAttrValue(attr)
                                        if (value === DYNAMIC_STATIC) continue
                                        if (value !is List<*>) {
                                            add("wrong-type", DiagnosticSeverity.ERROR, "Plot $axis needs [minimum, maximum]", node.pos)
                                            continue
                                        }
                                        if (value.size != 2) {
                                            add("invalid-range", DiagnosticSeverity.ERROR, "Plot $axis needs [minimum, maximum] in increasing order", node.pos)
                                            continue
                                        }
                                        val low = value[0]
                                        val high = value[1]
                                        if (low !== DYNAMIC_STATIC && high !== DYNAMIC_STATIC) {
                                            val lo = (low as? Number)?.toDouble() ?: Double.NaN
                                            val hi = (high as? Number)?.toDouble() ?: Double.NaN
                                            if (!lo.isFinite() || !hi.isFinite() || lo >= hi) {
                                                add("invalid-range", DiagnosticSeverity.ERROR, "Plot $axis needs [minimum, maximum] in increasing order", node.pos)
                                            }
                                        }
                                    }
                                    if (hasMeaningfulChildren(node.children)) {
                                        add("unexpected-children", DiagnosticSeverity.ERROR,
                                            "<$tag> ignores child content; place text outside the plot or use alt", node.pos)
                                    }
                                }
                                "Media", "image" -> {
                                    if (effectivePropAttr(node, "ref") != null) {
                                        requireNonBlankStaticProperty("ref")
                                    } else {
                                        requireNonBlankStaticProperty("src")
                                    }
                                }
                                "SearchImage" -> requireNonBlankStaticProperty("query")
                                "DataTable" -> validateDataTable(node, stateStaticExprs, structuralIssue)
                                "Chart" -> {
                                    val fmtAttr = effectivePropAttr(node, "format")
                                    if (fmtAttr is RikkaAttrValue.ExprVal) {
                                        validatePlotCallableExpr(fmtAttr.expr, "Chart format", structuralIssue)
                                    }
                                    val colAttr = effectivePropAttr(node, "color")
                                    if (colAttr is RikkaAttrValue.ExprVal && colAttr.expr is RikkaExpr.Arrow) {
                                        validatePlotCallableExpr(colAttr.expr, "Chart color", structuralIssue)
                                    }
                                }
                                "TextInput" -> {
                                    val fitAttr = effectivePropAttr(node, "fit")
                                    if (fitAttr is RikkaAttrValue.ExprVal) {
                                        validatePlotCallableExpr(fitAttr.expr, "TextInput fit", structuralIssue)
                                    }
                                }
                                else -> {}
                            }
                        }

                        // Static numeric range/step/scale/fit diagnostics (dynamic values are validated and clamped at runtime)
                        if (tag in setOf("Stepper", "Slider", "DiscreteSlider", "ContinuousSlider", "Gauge") && node.attrs.none { it.name == "..." }) {
                            val rawMinAttr = effectivePropAttr(node, "min")
                            val rawMaxAttr = effectivePropAttr(node, "max")
                            val rawValueAttr = effectivePropAttr(node, "value")
                            val rawStepAttr = effectivePropAttr(node, "step")
                            val scaleAttr = effectivePropAttr(node, "scale")
                            val boundsAttr = effectivePropAttr(node, "bounds")
                            val snapsAttr = effectivePropAttr(node, "snaps")
                            val snapToAttr = effectivePropAttr(node, "snapTo")
                            val fitAttr = effectivePropAttr(node, "fit")

                            val stepStaticVal = rawStepAttr?.let { staticAttrValue(it) }
                            val stepIsAny = stepStaticVal is String && stepStaticVal.trim().equals("any", ignoreCase = true)
                            val scaleStaticVal = scaleAttr?.let { staticAttrValue(it) }
                            val scaleIsFn = scaleAttr is RikkaAttrValue.ExprVal && scaleAttr.expr is RikkaExpr.Arrow
                            val isLogScale = scaleStaticVal is String && scaleStaticVal.trim().equals("log", ignoreCase = true)
                            val snapsIsFn = (snapsAttr is RikkaAttrValue.ExprVal &&
                                (snapsAttr.expr is RikkaExpr.Arrow ||
                                    (snapsAttr.expr is RikkaExpr.ArrayLit && snapsAttr.expr.items.any { it is RikkaArg.Value && it.expr is RikkaExpr.Arrow }))) ||
                                snapToAttr != null

                            val staticValueAttr = staticNumber(rawValueAttr)
                            var staticValAny = rawValueAttr?.let { staticAttrValue(it) }
                            if (staticValAny === DYNAMIC_STATIC && rawValueAttr is RikkaAttrValue.ExprVal &&
                                rawValueAttr.expr is RikkaExpr.Ident && stateStaticVals.containsKey(rawValueAttr.expr.name)
                            ) {
                                staticValAny = stateStaticVals[rawValueAttr.expr.name]
                            }
                            val rawCur = if (rawValueAttr == null) 0.0 else staticValueAttr
                            val stepperMinDefault = if (rawCur != null && rawCur.isFinite() && rawCur < 1.0) minOf(0.0, rawCur) else 0.0
                            val minStatic = staticNumber(rawMinAttr)
                            val maxStatic = staticNumber(rawMaxAttr)
                            fun fallbackMin(): Double? = if (tag == "Stepper") {
                                if (rawCur == null) null else stepperMinDefault
                            } else {
                                0.0
                            }
                            val effectiveMin: Double? = when {
                                rawMinAttr == null -> fallbackMin()
                                minStatic == null -> null
                                !minStatic.isFinite() -> fallbackMin()
                                else -> minStatic
                            }
                            val effectiveMax: Double? = when {
                                rawMaxAttr == null -> if (tag == "Stepper") 99.0 else 100.0
                                maxStatic == null -> null
                                !maxStatic.isFinite() -> if (tag == "Stepper") 99.0 else 100.0
                                else -> maxStatic
                            }
                            val strictRange = tag == "ContinuousSlider" || stepIsAny || isLogScale || scaleIsFn
                            if (effectiveMin != null && effectiveMax != null && (if (strictRange) effectiveMin >= effectiveMax else effectiveMin > effectiveMax)) {
                                add(
                                    "invalid-range",
                                    DiagnosticSeverity.ERROR,
                                    "<$tag> min (${RikkaUiExpr.formatNum(effectiveMin)}) ${if (strictRange) "must be less than" else "is greater than"} max (${RikkaUiExpr.formatNum(effectiveMax)})",
                                    node.pos,
                                    if (tag == "Stepper") {
                                        "Set min <= max; when min is above 99 provide an explicit max."
                                    } else if (strictRange) {
                                        "Set min < max."
                                    } else {
                                        "Set min <= max."
                                    },
                                )
                            } else if (effectiveMin != null && effectiveMax != null && rawValueAttr != null) {
                                if (staticValAny is List<*>) {
                                    val a = (staticValAny.getOrNull(0) as? Number)?.toDouble()?.takeIf { it.isFinite() }
                                    val b = (staticValAny.getOrNull(1) as? Number)?.toDouble()?.takeIf { it.isFinite() }
                                    if (staticValAny.size != 2) {
                                        add("invalid-range", DiagnosticSeverity.ERROR, "<$tag> interval value must be a 2-number array [start, end]", node.pos)
                                    } else if (a != null && b != null) {
                                        if (a > b) add("invalid-range", DiagnosticSeverity.WARNING, "<$tag> interval [${RikkaUiExpr.formatNum(a)}, ${RikkaUiExpr.formatNum(b)}] is inverted and will be sorted", node.pos)
                                        if (a < effectiveMin || b > effectiveMax) {
                                            add("value-out-of-range", DiagnosticSeverity.WARNING, "<$tag> interval is outside ${RikkaUiExpr.formatNum(effectiveMin)}..${RikkaUiExpr.formatNum(effectiveMax)}", node.pos)
                                        }
                                    }
                                } else if (staticValueAttr != null && staticValueAttr.isFinite() &&
                                    (staticValueAttr < effectiveMin || staticValueAttr > effectiveMax)
                                ) {
                                    add(
                                        "value-out-of-range",
                                        DiagnosticSeverity.WARNING,
                                        "<$tag> value (${RikkaUiExpr.formatNum(staticValueAttr)}) is outside ${RikkaUiExpr.formatNum(effectiveMin)}..${RikkaUiExpr.formatNum(effectiveMax)}",
                                        node.pos,
                                        "The control clamps out-of-range values; keep value within min..max.",
                                    )
                                }
                            }
                            val isSliderTag = tag == "Slider" || tag == "DiscreteSlider" || tag == "ContinuousSlider"
                            if (tag == "ContinuousSlider" && rawStepAttr != null && !stepIsAny) {
                                add("ignored-prop", DiagnosticSeverity.WARNING, "<ContinuousSlider> is continuous and does not use numeric step; use <Slider step=\"any\"> or <Slider step={n}>", node.pos)
                            } else if (tag != "Gauge" && rawStepAttr != null && !stepIsAny) {
                                val staticStep = staticNumber(rawStepAttr)
                                if (staticStep != null && (!staticStep.isFinite() || staticStep <= 0.0)) {
                                    add(
                                        "invalid-step",
                                        DiagnosticSeverity.WARNING,
                                        "<$tag> step must be a finite number greater than 0 or \"any\"",
                                        node.pos,
                                        "Invalid step values fall back to 1 at runtime.",
                                    )
                                } else if (isSliderTag && staticStep != null && effectiveMin != null && effectiveMax != null &&
                                    effectiveMax > effectiveMin && staticStep > (effectiveMax - effectiveMin) + 1e-9
                                ) {
                                    add(
                                        "invalid-step",
                                        DiagnosticSeverity.WARNING,
                                        "<$tag> step (${RikkaUiExpr.formatNum(staticStep)}) exceeds range span (${RikkaUiExpr.formatNum(effectiveMax - effectiveMin)})",
                                        node.pos,
                                        "Use a smaller step or step=\"any\" for continuous values.",
                                    )
                                }
                            } else if (tag == "Slider" && rawStepAttr == null && !isLogScale && !scaleIsFn && boundsAttr == null && !snapsIsFn &&
                                effectiveMin != null && effectiveMax != null && effectiveMax > effectiveMin && (effectiveMax - effectiveMin) <= 1.0
                            ) {
                                add(
                                    "invalid-step",
                                    DiagnosticSeverity.WARNING,
                                    "<Slider> range span (${RikkaUiExpr.formatNum(effectiveMax - effectiveMin)}) is <= 1 with default step 1; add step=\"any\" for continuous values or a smaller step",
                                    node.pos,
                                )
                            }
                            if (isSliderTag) {
                                if (isLogScale && effectiveMin != null && effectiveMin <= 0.0) {
                                    add("invalid-range", DiagnosticSeverity.ERROR, "<$tag> scale=\"log\" requires min > 0", node.pos)
                                }
                                if (scaleAttr is RikkaAttrValue.ExprVal && scaleAttr.expr is RikkaExpr.Arrow) {
                                    validatePlotCallableExpr(scaleAttr.expr, "$tag scale", structuralIssue)
                                }
                                if (snapsAttr is RikkaAttrValue.ExprVal) {
                                    when (val se = snapsAttr.expr) {
                                        is RikkaExpr.Arrow -> validatePlotCallableExpr(se, "$tag snaps", structuralIssue)
                                        is RikkaExpr.ArrayLit -> se.items.forEach { it ->
                                            if (it is RikkaArg.Value && it.expr is RikkaExpr.Arrow) validatePlotCallableExpr(it.expr, "$tag snaps entries", structuralIssue)
                                        }
                                        else -> {}
                                    }
                                }
                                if (snapToAttr != null) {
                                    add("deprecated-prop", DiagnosticSeverity.WARNING, "<$tag> snapTo is merged into snaps; prefer snaps={fn}", node.pos)
                                    if (snapToAttr is RikkaAttrValue.ExprVal) {
                                        when (val se = snapToAttr.expr) {
                                            is RikkaExpr.Arrow -> validatePlotCallableExpr(se, "$tag snapTo", structuralIssue)
                                            is RikkaExpr.ArrayLit -> se.items.forEach { it ->
                                                if (it is RikkaArg.Value) validatePlotCallableExpr(it.expr, "$tag snapTo entries", structuralIssue)
                                            }
                                            else -> {}
                                        }
                                    }
                                }
                            }
                            if ((isSliderTag || tag == "Stepper") && fitAttr is RikkaAttrValue.ExprVal) {
                                validatePlotCallableExpr(fitAttr.expr, "$tag fit", structuralIssue)
                            }
                            val rawMinSpanAttr = effectivePropAttr(node, "minSpan")
                            if (rawMinSpanAttr != null) {
                                val ms = staticNumber(rawMinSpanAttr)
                                if (ms != null && (!ms.isFinite() || ms <= 0.0)) {
                                    add("invalid-range", DiagnosticSeverity.WARNING, "<$tag> minSpan must be greater than 0", node.pos)
                                }
                            }
                        }

                        // Segmented initial state vs static options consistency
                        if (tag == "Segmented") {
                            val bindVal = node.attrs.firstOrNull { it.name == "bind:value" }?.value
                            val optVal = node.attrs.firstOrNull { it.name == "options" }?.value
                            if (bindVal is RikkaAttrValue.ExprVal &&
                                bindVal.expr is RikkaExpr.Ident &&
                                stateStaticVals.containsKey(bindVal.expr.name) &&
                                optVal is RikkaAttrValue.ExprVal &&
                                optVal.expr is RikkaExpr.ArrayLit
                            ) {
                                val initVal = stateStaticVals[bindVal.expr.name]
                                val staticOpts = extractStaticOptionValues(optVal.expr)
                                if (staticOpts != null && staticOpts.isNotEmpty() && staticOpts.none { it.toString() == initVal.toString() }) {
                                    add(
                                        "unknown-value",
                                        DiagnosticSeverity.ERROR,
                                        "<Segmented> binds \"${bindVal.expr.name}\" whose initial <state> ($initVal) matches none of options ${staticOpts}",
                                        node.pos,
                                        "Set <state ${bindVal.expr.name}=\"${staticOpts.first()}\" />.",
                                    )
                                }
                            }
                        }

                        walk(node.children)
                    }
                }
            }
        }
        walk(doc.children)

        // 4. Parser diagnostics
        for (d in doc.diagnostics) {
            val sev = if (d.code in setOf("unclosed-element", "unclosed-tag", "blocked-tag")) {
                DiagnosticSeverity.ERROR
            } else {
                d.severity
            }
            add(d.code, sev, d.message, d.pos)
        }

        if (!drawn && issues.none { it.severity == DiagnosticSeverity.ERROR }) {
            add("empty", DiagnosticSeverity.ERROR, "The UI draws nothing", 0)
        }

        val errCount = issues.count { it.severity == DiagnosticSeverity.ERROR }
        return RikkaCheckResult(
            ok = errCount == 0,
            errors = errCount,
            warnings = issues.size - errCount,
            issues = issues.sortedWith(compareBy({ it.line }, { it.column })),
        )
    }

    fun repairMessage(result: RikkaCheckResult, limit: Int = 12): String {
        val errors = result.issues.filter { it.severity == DiagnosticSeverity.ERROR }
        if (errors.isEmpty()) return ""
        val listed = errors.take(limit)
        return buildString {
            appendLine("The rikka-ui markup could not be rendered as written. Issues found:")
            listed.forEach { i ->
                append("- Line ${i.line}: ${i.message}.")
                if (!i.hint.isNullOrBlank()) append(" ${i.hint}")
                appendLine()
            }
            append("Fix these issues and output clean declarative rikka-ui markup (no raw HTML/CSS/JS).")
        }
    }

    /** Clean plain-text projection for non-Rich-UI channels (e.g. Telegram). */
    fun projectToPlainText(source: String?): String {
        val doc = RikkaUiParser.parse(source, streaming = false)
        val sb = StringBuilder()
        fun walk(nodes: List<RikkaNode>) {
            for (n in nodes) {
                when (n) {
                    is RikkaNode.Markdown -> sb.append(n.text.trim()).append('\n')
                    is RikkaNode.Text -> sb.append(n.value)
                    is RikkaNode.IfNode -> n.branches.firstOrNull()?.let { walk(it.children) }
                    is RikkaNode.ElementNode -> {
                        if (n.svg || n.name in RikkaUiTags.DECLARATION_TAGS) continue
                        when (n.name) {
                            "Flow", "Tree", "Sequence", "Plot", "Media", "SearchImage", "image" -> {
                                val summary = listOf("alt", "title", "caption", "query").firstNotNullOfOrNull {
                                    (effectivePropAttr(n, it) as? RikkaAttrValue.Static)?.value?.toString()?.takeIf(String::isNotBlank)
                                }
                                if (summary != null) sb.appendLine(summary)
                                walk(n.children)
                            }
                            "MetricRow" -> {
                                val l = (n.attrs.firstOrNull { it.name == "label" }?.value as? RikkaAttrValue.Static)?.value?.toString().orEmpty()
                                val v = (n.attrs.firstOrNull { it.name == "value" }?.value as? RikkaAttrValue.Static)?.value?.toString().orEmpty()
                                if (l.isNotEmpty() || v.isNotEmpty()) sb.append("- ").append(l).append(": ").append(v).append('\n')
                            }
                            "Stat" -> {
                                val l = (n.attrs.firstOrNull { it.name == "label" }?.value as? RikkaAttrValue.Static)?.value?.toString().orEmpty()
                                val v = (n.attrs.firstOrNull { it.name == "value" }?.value as? RikkaAttrValue.Static)?.value?.toString().orEmpty()
                                if (l.isNotEmpty() || v.isNotEmpty()) sb.append("- ").append(l).append(": ").append(v).append('\n')
                            }
                            "Callout" -> {
                                val t = (n.attrs.firstOrNull { it.name == "title" }?.value as? RikkaAttrValue.Static)?.value?.toString().orEmpty()
                                if (t.isNotEmpty()) sb.append("**").append(t).append("** ")
                                walk(n.children)
                                sb.append('\n')
                            }
                            "title" -> {
                                sb.append("\n**"); walk(n.children); sb.append("**\n")
                            }
                            "list-item" -> {
                                sb.append("- "); walk(n.children); sb.append('\n')
                            }
                            else -> {
                                walk(n.children)
                                if (n.name in setOf("card", "box", "row", "grid")) sb.append('\n')
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
        walk(doc.children)
        return sb.toString().replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    private val DYNAMIC_STATIC: Any = Any()

    /** Conservative static literal evaluation; returns [DYNAMIC_STATIC] when runtime-only values are involved. */
    private fun staticExprValue(expr: RikkaExpr): Any? = when (expr) {
        is RikkaExpr.Literal -> expr.value
        is RikkaExpr.TemplateStr -> if (expr.exprs.isEmpty()) expr.quasis.joinToString("") else DYNAMIC_STATIC
        is RikkaExpr.Unary -> when (expr.op) {
            "+", "-" -> {
                val inner = staticExprValue(expr.arg)
                if (inner === DYNAMIC_STATIC) {
                    DYNAMIC_STATIC
                } else {
                    val number = when (inner) {
                        null -> 0.0
                        is Number -> inner.toDouble()
                        is Boolean -> if (inner) 1.0 else 0.0
                        is String -> inner.trim().let { if (it.isEmpty()) 0.0 else it.toDoubleOrNull() ?: Double.NaN }
                        else -> Double.NaN
                    }
                    if (expr.op == "-") -number else number
                }
            }
            else -> DYNAMIC_STATIC
        }
        is RikkaExpr.ArrayLit -> {
            val out = mutableListOf<Any?>()
            var dynamic = false
            for (item in expr.items) {
                when (item) {
                    is RikkaArg.Value -> out.add(staticExprValue(item.expr))
                    is RikkaArg.Spread -> {
                        val spread = staticExprValue(item.arg)
                        if (spread is List<*>) {
                            for (entry in spread) out.add(entry)
                        } else {
                            dynamic = true
                            break
                        }
                    }
                }
            }
            if (dynamic) DYNAMIC_STATIC else out
        }
        is RikkaExpr.ObjectLit -> {
            val map = LinkedHashMap<String, Any?>()
            var dynamic = false
            for (prop in expr.props) {
                when (prop) {
                    is RikkaObjProp.Spread -> {
                        val spread = staticExprValue(prop.arg)
                        if (spread is Map<*, *>) {
                            spread.forEach { (k, v) -> if (k != null) map[k.toString()] = v }
                        } else {
                            dynamic = true
                            break
                        }
                    }
                    is RikkaObjProp.Prop -> {
                        val key = if (prop.computed) {
                            val kv = prop.keyExpr?.let { staticExprValue(it) }
                            if (kv === DYNAMIC_STATIC || kv == null) {
                                dynamic = true
                                break
                            }
                            RikkaUiExpr.displayValue(kv) ?: kv.toString()
                        } else {
                            prop.key
                        }
                        if (key != null) map[key] = staticExprValue(prop.value)
                    }
                }
            }
            if (dynamic) DYNAMIC_STATIC else map
        }
        else -> DYNAMIC_STATIC
    }

    private fun staticAttrValue(attr: RikkaAttrValue?): Any? = when (attr) {
        null -> DYNAMIC_STATIC
        is RikkaAttrValue.Static -> attr.value
        is RikkaAttrValue.ExprVal -> staticExprValue(attr.expr)
        is RikkaAttrValue.TemplateVal -> if (attr.parts.none { it is TemplatePart.Dyn }) {
            attr.parts.joinToString("") { (it as TemplatePart.Lit).text }
        } else {
            DYNAMIC_STATIC
        }
    }

    private fun diagramScalarText(value: Any?): String? = when (value) {
        is String -> value.trim().take(200).takeIf { it.isNotEmpty() }
        is Number -> {
            val d = value.toDouble()
            if (!d.isFinite()) null else RikkaUiExpr.displayValue(value)?.trim()?.take(200)?.takeIf { it.isNotEmpty() }
        }
        else -> null
    }

    private fun isPlotCoordinate(value: Any?): Boolean {
        val d = (value as? Number)?.toDouble() ?: return false
        return d.isFinite() && kotlin.math.abs(d) <= 1e100
    }

    private fun validateDiagramNodeList(
        tag: String,
        attrName: String,
        value: Any?,
        validateParent: Boolean,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ): Set<String>? {
        if (value === DYNAMIC_STATIC) return null
        if (value !is List<*>) {
            issue("wrong-type", DiagnosticSeverity.ERROR, "<$tag> $attrName must be a list of ids or objects")
            return null
        }
        if (value.isEmpty()) {
            issue("missing-prop", DiagnosticSeverity.ERROR, "<$tag> $attrName must contain at least one item")
            return emptySet()
        }
        if (value.size > 64) {
            issue("too-many", DiagnosticSeverity.ERROR, "<$tag> supports at most 64 $attrName entries")
        }
        var allStatic = true
        val ids = linkedSetOf<String>()
        val seen = hashSetOf<String>()
        val parents = mutableListOf<Pair<String, String>>()
        value.forEachIndexed { index, item ->
            if (item === DYNAMIC_STATIC) {
                allStatic = false
                return@forEachIndexed
            }
            if (item is Map<*, *>) {
                if (!item.containsKey("id")) {
                    issue("missing-prop", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} needs an id")
                    return@forEachIndexed
                }
                val idVal = item["id"]
                if (idVal === DYNAMIC_STATIC) {
                    allStatic = false
                    return@forEachIndexed
                }
                val id = diagramScalarText(idVal)
                if (id == null) {
                    issue("wrong-type", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} id must be a non-empty string or finite number")
                    return@forEachIndexed
                }
                if (!seen.add(id)) {
                    issue("duplicate-name", DiagnosticSeverity.WARNING, "<$tag> $attrName declares \"$id\" more than once")
                } else {
                    ids.add(id)
                }
                if (validateParent && item.containsKey("parent")) {
                    val parentVal = item["parent"]
                    if (parentVal === DYNAMIC_STATIC) {
                        allStatic = false
                    } else if (parentVal != null) {
                        val parent = diagramScalarText(parentVal)
                        if (parent == null) {
                            issue("wrong-type", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} parent must be a non-empty string or finite number")
                        } else if (id != parent) {
                            parents.add(id to parent)
                        }
                    }
                }
            } else {
                val id = diagramScalarText(item)
                if (id == null) {
                    issue("wrong-type", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} must be a non-empty string, finite number or object with id")
                    return@forEachIndexed
                }
                if (!seen.add(id)) {
                    issue("duplicate-name", DiagnosticSeverity.WARNING, "<$tag> $attrName declares \"$id\" more than once")
                } else {
                    ids.add(id)
                }
            }
        }
        if (validateParent && allStatic) {
            for ((child, parent) in parents) {
                if (parent !in ids) {
                    issue("unknown-value", DiagnosticSeverity.ERROR, "<$tag> node \"$child\" references unknown parent \"$parent\"")
                }
            }
        }
        return if (allStatic) ids else null
    }

    private fun validateDiagramEdgeList(
        tag: String,
        attrName: String,
        value: Any?,
        ids: Set<String>?,
        requireNonEmpty: Boolean,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        if (value === DYNAMIC_STATIC) return
        if (value !is List<*>) {
            issue("wrong-type", DiagnosticSeverity.ERROR, "<$tag> $attrName must be a list of {{ from, to }} objects")
            return
        }
        if (value.isEmpty()) {
            if (requireNonEmpty) {
                issue("missing-prop", DiagnosticSeverity.ERROR, "<$tag> $attrName must contain at least one item")
            }
            return
        }
        if (value.size > 128) {
            issue("too-many", DiagnosticSeverity.ERROR, "<$tag> supports at most 128 $attrName entries")
        }
        value.forEachIndexed { index, item ->
            if (item === DYNAMIC_STATIC) return@forEachIndexed
            if (item !is Map<*, *>) {
                issue("wrong-type", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} must be an object with from and to")
                return@forEachIndexed
            }
            val hasFrom = item.containsKey("from")
            val hasTo = item.containsKey("to")
            val fromVal = item["from"]
            val toVal = item["to"]
            if (!hasFrom || !hasTo || fromVal == null || toVal == null) {
                issue("missing-prop", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} needs from and to ids")
                return@forEachIndexed
            }
            if (fromVal === DYNAMIC_STATIC || toVal === DYNAMIC_STATIC) return@forEachIndexed
            val from = diagramScalarText(fromVal)
            val to = diagramScalarText(toVal)
            if (from == null || to == null) {
                issue("wrong-type", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} from/to must be non-empty strings or finite numbers")
                return@forEachIndexed
            }
            if (ids != null) {
                if (from !in ids) {
                    issue("unknown-value", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} references unknown source \"$from\"")
                }
                if (to !in ids) {
                    issue("unknown-value", DiagnosticSeverity.ERROR, "<$tag> $attrName entry ${index + 1} references unknown target \"$to\"")
                }
            }
        }
    }

    private fun isDefinitelyNonList(expr: RikkaExpr): Boolean = when (expr) {
        is RikkaExpr.Literal -> expr.value !is List<*>
        is RikkaExpr.TemplateStr -> true
        is RikkaExpr.ObjectLit -> true
        is RikkaExpr.Arrow -> true
        is RikkaExpr.Unary -> expr.op != "await"
        is RikkaExpr.Binary -> true
        is RikkaExpr.Cond -> isDefinitelyNonList(expr.thenBranch) && isDefinitelyNonList(expr.elseBranch)
        else -> false
    }

    private fun containsImpureOperation(expr: RikkaExpr): Boolean = when (expr) {
        is RikkaExpr.Assign, is RikkaExpr.Update -> true
        is RikkaExpr.Literal, is RikkaExpr.Ident -> false
        is RikkaExpr.Member -> containsImpureOperation(expr.obj) ||
            (expr.computed && expr.propExpr?.let { containsImpureOperation(it) } == true)
        is RikkaExpr.Call -> {
            val callee = expr.callee
            val mutator = if (callee is RikkaExpr.Member) {
                val key = if (callee.computed) {
                    callee.propExpr?.let { staticExprValue(it) }?.takeIf { it !== DYNAMIC_STATIC }
                        ?.let { RikkaUiExpr.displayValue(it) ?: it.toString() }
                } else {
                    callee.propName
                }
                key in setOf("push", "pop", "shift", "unshift", "splice") && !isDefinitelyNonList(callee.obj)
            } else false
            mutator || containsImpureOperation(callee) ||
                expr.args.any { arg ->
                    containsImpureOperation(if (arg is RikkaArg.Spread) arg.arg else (arg as RikkaArg.Value).expr)
                }
        }
        is RikkaExpr.Unary -> containsImpureOperation(expr.arg)
        is RikkaExpr.Binary -> containsImpureOperation(expr.left) || containsImpureOperation(expr.right)
        is RikkaExpr.Logical -> containsImpureOperation(expr.left) || containsImpureOperation(expr.right)
        is RikkaExpr.Cond -> containsImpureOperation(expr.test) ||
            containsImpureOperation(expr.thenBranch) || containsImpureOperation(expr.elseBranch)
        is RikkaExpr.ArrayLit -> expr.items.any { arg ->
            containsImpureOperation(if (arg is RikkaArg.Spread) arg.arg else (arg as RikkaArg.Value).expr)
        }
        is RikkaExpr.ObjectLit -> expr.props.any { prop ->
            when (prop) {
                is RikkaObjProp.Spread -> containsImpureOperation(prop.arg)
                is RikkaObjProp.Prop -> (prop.computed && prop.keyExpr?.let { containsImpureOperation(it) } == true) ||
                    containsImpureOperation(prop.value)
            }
        }
        is RikkaExpr.TemplateStr -> expr.exprs.any { containsImpureOperation(it) }
        is RikkaExpr.Arrow -> containsImpureOperation(expr.body)
        is RikkaExpr.Block -> expr.body.any { containsImpureOperation(it) }
        is RikkaExpr.IfStmt -> containsImpureOperation(expr.test) ||
            containsImpureOperation(expr.thenBranch) || (expr.elseBranch?.let { containsImpureOperation(it) } == true)
        is RikkaExpr.ReturnStmt -> expr.arg?.let { containsImpureOperation(it) } == true
        is RikkaExpr.LetStmt -> expr.init?.let { containsImpureOperation(it) } == true
    }

    private fun validatePlotCallableExpr(
        expr: RikkaExpr,
        label: String,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ): Boolean? {
        if (expr is RikkaExpr.Arrow) {
            if (containsImpureOperation(expr.body)) {
                issue("bad-expression", DiagnosticSeverity.ERROR, "$label must be pure and cannot modify state")
                return false
            }
            return true
        }
        val value = staticExprValue(expr)
        if (value === DYNAMIC_STATIC) return null
        issue("wrong-type", DiagnosticSeverity.ERROR, "$label must be a pure arrow function")
        return false
    }

    private fun validatePlotFunctionExpr(
        expr: RikkaExpr,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ): Boolean? = when (expr) {
        is RikkaExpr.Arrow -> validatePlotCallableExpr(expr, "Plot functions entries", issue)
        is RikkaExpr.ObjectLit -> {
            var fnExpr: RikkaExpr? = null
            var polarR: RikkaExpr? = null
            var paramX: RikkaExpr? = null
            var paramY: RikkaExpr? = null
            var ambiguous = false
            for (prop in expr.props) {
                when (prop) {
                    is RikkaObjProp.Spread -> ambiguous = true
                    is RikkaObjProp.Prop -> {
                        val key = if (prop.computed) {
                            val kv = prop.keyExpr?.let { staticExprValue(it) }
                            if (kv === DYNAMIC_STATIC) {
                                ambiguous = true
                                null
                            } else {
                                kv?.let { RikkaUiExpr.displayValue(it) ?: it.toString() }
                            }
                        } else {
                            prop.key
                        }
                        when (key) {
                            "fn" -> fnExpr = prop.value
                            "r" -> polarR = prop.value
                            "x" -> paramX = prop.value
                            "y" -> paramY = prop.value
                        }
                    }
                }
            }
            when {
                fnExpr != null -> validatePlotCallableExpr(fnExpr, "Plot functions fn", issue)
                polarR != null -> validatePlotCallableExpr(polarR, "Plot polar r", issue)
                paramX != null && paramY != null -> {
                    val okX = validatePlotCallableExpr(paramX, "Plot parametric x", issue)
                    val okY = validatePlotCallableExpr(paramY, "Plot parametric y", issue)
                    if (okX == false || okY == false) false else if (okX == true && okY == true) true else null
                }
                ambiguous -> null
                else -> {
                    issue("missing-prop", DiagnosticSeverity.ERROR, "Plot functions entries need an fn, r, or x/y function")
                    false
                }
            }
        }
        else -> validatePlotCallableExpr(expr, "Plot functions entries", issue)
    }

    private val VIZ_TONES = listOf(
        "neutral", "accent", "success", "warning", "danger", "info",
        "chart-1", "chart-2", "chart-3", "chart-4", "chart-5", "chart-6",
    )
    private val VIZ_TONE_ALIASES = setOf(
        "muted", "default", "primary", "ok", "warn", "err", "error", "foreground",
        "red", "green", "blue", "yellow", "gold", "orange", "amber", "cyan", "teal",
        "purple", "violet", "pink", "gray", "grey",
    )
    private val VIZ_SHAPES = listOf(
        "auto", "rect", "round", "pill", "circle", "diamond", "hexagon",
        "parallelogram", "cylinder", "document", "subroutine", "note", "actor",
    )
    private val VIZ_SHAPE_ALIASES = setOf(
        "rectangle", "process", "box", "rounded", "stadium", "terminal", "start", "end",
        "decision", "rhombus", "condition", "io", "input", "output", "database", "db",
        "storage", "doc", "file", "prepare", "module", "function", "person", "user", "comment",
    )
    private val VIZ_LINES = listOf("solid", "dashed", "dotted", "thick")
    private val VIZ_LINE_ALIASES = setOf("dash", "dot", "bold")
    private val VIZ_ARROWS = listOf("forward", "back", "both", "none")
    private val VIZ_ARROW_ALIASES = setOf(
        "->", "-->", "end", "single", "one", "to",
        "<-", "start", "backward", "from",
        "<->", "bidirectional", "double", "two",
        "--", "-", "false", "true",
    )
    private val VIZ_DIRECTIONS = listOf("auto", "down", "right", "up", "left")
    private val VIZ_DIRECTION_ALIASES = setOf("tb", "td", "vertical", "lr", "horizontal", "bt", "rl")
    private val VIZ_VARIANTS = listOf("soft", "solid", "outline")
    private val VIZ_SEQUENCE_BLOCKS = listOf("alt", "opt", "loop", "par", "critical", "break", "group")
    private val VIZ_SEQUENCE_BLOCK_ALIASES = setOf("else", "if", "parallel", "optional")
    private val VIZ_PLOT_SERIES_MODES = listOf("auto", "line", "points", "both", "step", "bars")
    private val VIZ_PLOT_FITS = listOf("none", "linear", "quadratic", "exponential", "power")
    private val VIZ_PLOT_FIT_ALIASES = setOf("exp", "poly2")
    private val VIZ_PLOT_FORMATS = listOf("auto", "pi", "percent", "sci")
    private val VIZ_PLOT_FEATURES = listOf("roots", "extrema", "inflections", "intersections", "intercepts", "all")
    private val VIZ_PLOT_MARKERS = listOf("solid", "open", "cross", "diamond", "square", "none")
    private val VIZ_PLOT_MARKER_ALIASES = setOf("hollow", "filled", "text")
    private val NODE_IGNORED_POSITION_KEYS = listOf("x", "y", "width", "height", "left", "top", "position")

    private fun reviewWord(
        issue: (String, DiagnosticSeverity, String) -> Unit,
        where: String,
        value: Any?,
        allowed: List<String>,
        aliases: Set<String> = emptySet(),
    ) {
        if (value == null || value === DYNAMIC_STATIC || value is Map<*, *> || value is List<*>) return
        val s = value.toString().trim().lowercase()
        if (s in allowed || s in aliases) return
        issue("unknown-style", DiagnosticSeverity.WARNING, "$where \"$value\" is not supported; use ${allowed.joinToString(" | ")}")
    }

    private fun reviewTone(
        issue: (String, DiagnosticSeverity, String) -> Unit,
        where: String,
        value: Any?,
    ) {
        if (value !is String || value.startsWith("#")) return
        reviewWord(issue, where, value, VIZ_TONES, VIZ_TONE_ALIASES)
    }

    private fun reviewEdgeStyle(
        where: String,
        row: Map<*, *>,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        reviewWord(issue, "$where line", row["line"] ?: row["style"], VIZ_LINES, VIZ_LINE_ALIASES)
        reviewWord(issue, "$where arrow", row["arrow"], VIZ_ARROWS, VIZ_ARROW_ALIASES)
        reviewTone(issue, "$where tone", row["tone"] ?: row["color"])
    }

    private fun reviewNodeStyle(
        tag: String,
        rows: Any?,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        if (rows !is List<*>) return
        var placed = false
        for (row in rows) {
            if (row !is Map<*, *>) continue
            val where = "<$tag> node \"${row["id"]}\""
            reviewWord(issue, "$where shape", row["shape"] ?: row["kind"], VIZ_SHAPES, VIZ_SHAPE_ALIASES)
            reviewWord(issue, "$where variant", row["variant"], VIZ_VARIANTS)
            reviewTone(issue, "$where tone", row["tone"] ?: row["color"])
            if (NODE_IGNORED_POSITION_KEYS.any { row[it] != null }) placed = true
        }
        if (placed) {
            issue("ignored-position", DiagnosticSeverity.WARNING, "<$tag> computes positions and sizes itself; x / y / width / height are ignored")
        }
    }

    private fun reviewGraphStyle(
        tag: String,
        node: RikkaNode.ElementNode,
        nodes: Any?,
        edges: Any?,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        fun read(name: String): Any? = effectivePropAttr(node, name)?.let { staticAttrValue(it) }
        reviewWord(issue, "<$tag> direction", read("direction"), VIZ_DIRECTIONS, VIZ_DIRECTION_ALIASES)
        reviewWord(issue, "<$tag> routing", read("routing"), listOf("auto", "orthogonal", "curved"))
        reviewNodeStyle(tag, nodes, issue)
        if (nodes is List<*>) {
            for (row in nodes) {
                if (row is Map<*, *> && row["parent"] != null) {
                    reviewEdgeStyle(
                        "<$tag> node \"${row["id"]}\"",
                        mapOf("line" to row["line"], "arrow" to row["arrow"]),
                        issue,
                    )
                }
            }
        }
        if (edges is List<*>) {
            edges.forEachIndexed { i, row ->
                if (row is Map<*, *>) reviewEdgeStyle("<$tag> edge ${i + 1}", row, issue)
            }
        }
        val groups = read("groups")
        if (groups is List<*>) {
            for (g in groups) {
                if (g !is Map<*, *>) continue
                val gId = g["id"]
                reviewTone(issue, "<$tag> group \"$gId\" tone", g["tone"])
                if (gId != null && gId !== DYNAMIC_STATIC && nodes is List<*> &&
                    nodes.none { n -> n is Map<*, *> && (n["group"] == gId || n["group"] === DYNAMIC_STATIC) }
                ) {
                    issue("unused-group", DiagnosticSeverity.WARNING, "<$tag> group \"$gId\" has no nodes; set group on its members")
                }
            }
        }
    }

    private fun validateSequenceMessages(
        value: Any?,
        ids: Set<String>?,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        if (value === DYNAMIC_STATIC || value !is List<*>) {
            validateDiagramEdgeList("Sequence", "messages", value, ids, requireNonEmpty = true, issue = issue)
            return
        }
        val flat = mutableListOf<Any?>()
        fun walk(rows: List<*>, depth: Int) {
            for (row in rows) {
                if (row is Map<*, *> && row["block"] != null) {
                    reviewWord(issue, "<Sequence> block", row["block"], VIZ_SEQUENCE_BLOCKS, VIZ_SEQUENCE_BLOCK_ALIASES)
                    reviewTone(issue, "<Sequence> block tone", row["tone"])
                    if (depth >= 4) {
                        issue("too-many", DiagnosticSeverity.ERROR, "<Sequence> blocks can nest at most 4 levels")
                        continue
                    }
                    val branchesVal = row["branches"]
                    val hasBranches = branchesVal != null && branchesVal != false
                    val parts: List<Any?> = if (branchesVal is List<*>) branchesVal else listOf(row)
                    for (part in parts) {
                        if (part === DYNAMIC_STATIC || branchesVal === DYNAMIC_STATIC) continue
                        if (part !is Map<*, *> || part["messages"] == null) {
                            issue(
                                "missing-prop",
                                DiagnosticSeverity.ERROR,
                                "<Sequence> ${row["block"]} block needs messages" + if (hasBranches) " in every branch" else " or branches",
                            )
                        } else {
                            val msgs = part["messages"]
                            if (msgs is List<*>) {
                                val hasActive = msgs.any { m -> m === DYNAMIC_STATIC || m !is Map<*, *> || m["divider"] == null }
                                if (!hasActive) {
                                    issue("empty-block", DiagnosticSeverity.WARNING, "<Sequence> ${row["block"]} block has no messages or notes")
                                }
                                walk(msgs, depth + 1)
                            } else if (msgs !== DYNAMIC_STATIC) {
                                issue("wrong-type", DiagnosticSeverity.ERROR, "<Sequence> block messages must be a list")
                            }
                        }
                    }
                } else if (row is Map<*, *> && row["note"] != null) {
                    reviewTone(issue, "<Sequence> note tone", row["tone"])
                    val overVal = row["over"]
                    val overList = when {
                        overVal is List<*> -> overVal
                        overVal == null -> emptyList()
                        else -> listOf(overVal)
                    }
                    for (id in overList) {
                        if (id !== DYNAMIC_STATIC && ids != null && diagramScalarText(id) !in ids) {
                            issue("unknown-value", DiagnosticSeverity.ERROR, "<Sequence> note references unknown participant \"$id\"")
                        }
                    }
                } else if (!(row is Map<*, *> && row["divider"] != null)) {
                    flat.add(row)
                }
            }
        }
        walk(value, 0)
        validateDiagramEdgeList("Sequence", "messages", flat, ids, requireNonEmpty = true, issue = issue)
        flat.forEachIndexed { i, row ->
            if (row !is Map<*, *>) return@forEachIndexed
            reviewEdgeStyle("<Sequence> message ${i + 1}", row, issue)
            reviewWord(issue, "<Sequence> message ${i + 1} kind", row["kind"], listOf("call", "return", "async", "lost"))
        }
    }

    private fun validatePlotSeries(
        value: Any?,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        if (value === DYNAMIC_STATIC) return
        if (value !is List<*> || value.isEmpty()) {
            issue("wrong-type", DiagnosticSeverity.ERROR, "Plot series must be a non-empty list of { data, label } objects")
            return
        }
        if (value.size > 6) issue("too-many", DiagnosticSeverity.ERROR, "Plot supports at most 6 series")
        value.forEachIndexed { i, row ->
            if (row === DYNAMIC_STATIC) return@forEachIndexed
            if (row !is Map<*, *> || row["data"] == null) {
                issue("missing-prop", DiagnosticSeverity.ERROR, "Plot series ${i + 1} needs data")
                return@forEachIndexed
            }
            val dataVal = row["data"]
            if (dataVal !== DYNAMIC_STATIC) {
                if (dataVal !is List<*>) {
                    issue("wrong-type", DiagnosticSeverity.ERROR, "Plot series ${i + 1} data must be a list of points")
                } else {
                    dataVal.take(1024).forEachIndexed { k, pt ->
                        if (pt !== DYNAMIC_STATIC) validatePlotPoint(pt, k, issue)
                    }
                }
            }
            reviewWord(issue, "Plot series ${i + 1} mode", row["mode"], VIZ_PLOT_SERIES_MODES)
            reviewWord(issue, "Plot series ${i + 1} fit", row["fit"], VIZ_PLOT_FITS, VIZ_PLOT_FIT_ALIASES)
            reviewTone(issue, "Plot series ${i + 1} tone", row["tone"])
        }
    }

    private fun reviewPlotStyle(
        node: RikkaNode.ElementNode,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        fun read(name: String): Any? = effectivePropAttr(node, name)?.let { staticAttrValue(it) }
        reviewWord(issue, "Plot grid", read("grid"), listOf("both", "x", "y", "minor", "none"), setOf("true", "false", "major", "off"))
        reviewWord(issue, "Plot axes", read("axes"), listOf("auto", "box", "cross", "none"))
        reviewWord(issue, "Plot legend", read("legend"), listOf("auto", "inline", "below", "none"), setOf("true", "false", "bottom"))
        reviewWord(issue, "Plot aspect", read("aspect"), listOf("auto", "equal"))
        val asympt = read("asymptotes")
        if (asympt is String) reviewWord(issue, "Plot asymptotes", asympt, listOf("auto", "none"))
        for (axis in listOf("xAxis", "yAxis")) {
            val v = read(axis)
            if (v != null && v !== DYNAMIC_STATIC && v !is Map<*, *>) {
                issue("wrong-type", DiagnosticSeverity.ERROR, "Plot $axis must be an object such as { label, unit }")
            } else if (v is Map<*, *>) {
                reviewWord(issue, "Plot $axis scale", v["scale"], listOf("linear", "log"))
                reviewWord(issue, "Plot $axis format", v["format"], VIZ_PLOT_FORMATS)
                val lo = (v["min"] as? Number)?.toDouble()?.takeIf { it.isFinite() }
                val hi = (v["max"] as? Number)?.toDouble()?.takeIf { it.isFinite() }
                if (lo != null && hi != null && lo >= hi) {
                    issue("invalid-range", DiagnosticSeverity.ERROR, "Plot $axis min must be less than max")
                }
                if ((v["scale"] as? String)?.trim()?.lowercase() == "log" &&
                    ((lo != null && lo <= 0.0) || (hi != null && hi <= 0.0))
                ) {
                    issue("invalid-range", DiagnosticSeverity.WARNING, "Plot $axis log scale requires positive bounds; non-positive bounds will be adjusted")
                }
            }
        }
        val features = read("features")
        val featureList = if (features is List<*>) features else listOf(features)
        for (f in featureList) reviewWord(issue, "Plot feature", f, VIZ_PLOT_FEATURES)
        for (name in listOf("points", "areas", "bands", "lines")) {
            val v = read(name)
            if (v != null && v !== DYNAMIC_STATIC && v !is List<*>) {
                issue("wrong-type", DiagnosticSeverity.ERROR, "Plot $name must be a list of objects")
            } else if (v is List<*>) {
                v.forEachIndexed { i, row ->
                    if (row !is Map<*, *>) return@forEachIndexed
                    reviewTone(issue, "Plot $name ${i + 1} tone", row["tone"] ?: row["color"])
                    if (name == "points") {
                        reviewWord(issue, "Plot point ${i + 1} marker", row["marker"] ?: row["style"], VIZ_PLOT_MARKERS, VIZ_PLOT_MARKER_ALIASES)
                    }
                    if (name == "areas") {
                        reviewWord(issue, "Plot area ${i + 1} pattern", row["pattern"], listOf("solid", "hatch"))
                    }
                    if (name == "lines") {
                        reviewWord(issue, "Plot line ${i + 1} line", row["line"], VIZ_LINES, VIZ_LINE_ALIASES)
                    }
                }
            }
        }
    }

    private fun validatePlotFunctions(
        attr: RikkaAttrValue,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ): Int? {
        val expr = (attr as? RikkaAttrValue.ExprVal)?.expr
        if (expr is RikkaExpr.ArrayLit) {
            if (expr.items.isEmpty()) {
                issue("missing-prop", DiagnosticSeverity.ERROR, "Plot functions must contain at least one function")
                return 0
            }
            if (expr.items.size > 6) {
                issue("too-many", DiagnosticSeverity.ERROR, "Plot supports at most 6 functions")
            }
            if (expr.items.any { it is RikkaArg.Spread }) return null
            var dynamic = false
            var valid = 0
            for (item in expr.items) {
                val valueExpr = (item as? RikkaArg.Value)?.expr ?: continue
                when (validatePlotFunctionExpr(valueExpr, issue)) {
                    true -> valid++
                    false -> {}
                    null -> dynamic = true
                }
            }
            return if (dynamic) null else valid
        }
        val static = staticAttrValue(attr)
        if (static === DYNAMIC_STATIC) return null
        if (static !is List<*>) {
            issue("wrong-type", DiagnosticSeverity.ERROR, "Plot functions must be a list of functions")
            return 0
        }
        if (static.isEmpty()) {
            issue("missing-prop", DiagnosticSeverity.ERROR, "Plot functions must contain at least one function")
            return 0
        }
        if (static.size > 6) {
            issue("too-many", DiagnosticSeverity.ERROR, "Plot supports at most 6 functions")
        }
        return 0
    }

    private fun validatePlotPoint(
        value: Any?,
        index: Int,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        when (value) {
            is Map<*, *> -> {
                val hasX = value.containsKey("x")
                val x = value["x"]
                when {
                    !hasX || x == null -> issue("missing-prop", DiagnosticSeverity.ERROR, "Plot data point ${index + 1} needs a numeric x")
                    x === DYNAMIC_STATIC -> {}
                    !isPlotCoordinate(x) -> issue("wrong-type", DiagnosticSeverity.ERROR, "Plot data point ${index + 1} x must be a finite number")
                }
                if (value.containsKey("y")) {
                    val y = value["y"]
                    if (y != null && y !== DYNAMIC_STATIC && !isPlotCoordinate(y)) {
                        issue("wrong-type", DiagnosticSeverity.ERROR, "Plot data point ${index + 1} y must be a finite number or null")
                    }
                }
            }
            is List<*> -> {
                val x = value.getOrNull(0)
                when {
                    value.isEmpty() || x == null -> issue("missing-prop", DiagnosticSeverity.ERROR, "Plot data point ${index + 1} needs a numeric x")
                    x === DYNAMIC_STATIC -> {}
                    !isPlotCoordinate(x) -> issue("wrong-type", DiagnosticSeverity.ERROR, "Plot data point ${index + 1} x must be a finite number")
                }
                if (value.size >= 2) {
                    val y = value[1]
                    if (y != null && y !== DYNAMIC_STATIC && !isPlotCoordinate(y)) {
                        issue("wrong-type", DiagnosticSeverity.ERROR, "Plot data point ${index + 1} y must be a finite number or null")
                    }
                }
            }
            else -> issue("wrong-type", DiagnosticSeverity.ERROR, "Plot data point ${index + 1} must be [x, y] or { x, y }")
        }
    }

    private fun validatePlotData(
        attr: RikkaAttrValue,
        hasFunctions: Boolean,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        val expr = (attr as? RikkaAttrValue.ExprVal)?.expr
        if (expr is RikkaExpr.ArrayLit) {
            if (expr.items.any { it is RikkaArg.Spread }) return
            if (expr.items.isEmpty()) {
                if (!hasFunctions) issue("missing-prop", DiagnosticSeverity.ERROR, "Plot data must contain at least one point")
                return
            }
            if (expr.items.size > 1024) {
                issue("too-many", DiagnosticSeverity.ERROR, "Plot supports at most 1024 data points")
            }
            expr.items.forEachIndexed { index, item ->
                val valueExpr = (item as? RikkaArg.Value)?.expr ?: return@forEachIndexed
                val value = staticExprValue(valueExpr)
                if (value !== DYNAMIC_STATIC) validatePlotPoint(value, index, issue)
            }
            return
        }
        val static = staticAttrValue(attr)
        if (static === DYNAMIC_STATIC) return
        if (static !is List<*>) {
            issue("wrong-type", DiagnosticSeverity.ERROR, "Plot data must be a list of [x, y] points")
            return
        }
        if (static.isEmpty()) {
            if (!hasFunctions) issue("missing-prop", DiagnosticSeverity.ERROR, "Plot data must contain at least one point")
            return
        }
        if (static.size > 1024) {
            issue("too-many", DiagnosticSeverity.ERROR, "Plot supports at most 1024 data points")
        }
        static.forEachIndexed { index, item ->
            if (item !== DYNAMIC_STATIC) validatePlotPoint(item, index, issue)
        }
    }

    private sealed class StaticListProbe {
        class AstItems(val items: List<RikkaArg>) : StaticListProbe()
        class Values(val values: List<*>) : StaticListProbe()
        object Dynamic : StaticListProbe()
        object Invalid : StaticListProbe()
    }

    private sealed class ColumnProbe {
        data class Key(val key: String) : ColumnProbe()
        object Dynamic : ColumnProbe()
        object MissingKey : ColumnProbe()
        object WrongType : ColumnProbe()
    }

    private fun probeStaticList(
        attr: RikkaAttrValue?,
        stateExprs: Map<String, RikkaExpr>,
    ): StaticListProbe {
        if (attr == null) return StaticListProbe.Dynamic
        val expr = when (attr) {
            is RikkaAttrValue.ExprVal -> when (val e = attr.expr) {
                is RikkaExpr.Ident -> stateExprs[e.name]
                else -> e
            }
            else -> null
        }
        if (expr is RikkaExpr.ArrayLit) {
            if (expr.items.none { it is RikkaArg.Spread }) {
                return StaticListProbe.AstItems(expr.items)
            }
            val value = staticExprValue(expr)
            return when {
                value === DYNAMIC_STATIC -> StaticListProbe.Dynamic
                value is List<*> -> StaticListProbe.Values(value)
                else -> StaticListProbe.Invalid
            }
        }
        val value = if (expr != null) staticExprValue(expr) else staticAttrValue(attr)
        return when {
            value === DYNAMIC_STATIC -> StaticListProbe.Dynamic
            value is List<*> -> StaticListProbe.Values(value)
            else -> StaticListProbe.Invalid
        }
    }

    private fun staticRowValueIsObject(expr: RikkaExpr): Boolean? = when (expr) {
        is RikkaExpr.ObjectLit -> true
        is RikkaExpr.ArrayLit -> false
        is RikkaExpr.TemplateStr -> false
        is RikkaExpr.Literal -> expr.value is Map<*, *>
        is RikkaExpr.Ident, is RikkaExpr.Call, is RikkaExpr.Member -> null
        else -> {
            val value = staticExprValue(expr)
            if (value === DYNAMIC_STATIC) null else value is Map<*, *>
        }
    }

    private fun columnKeyText(value: Any?): String? = when (value) {
        is String -> value
        is Number -> value.toString()
        is Boolean -> value.toString()
        else -> null
    }

    private fun probeColumnValue(value: Any?): ColumnProbe {
        if (value === DYNAMIC_STATIC) return ColumnProbe.Dynamic
        return when (value) {
            null -> ColumnProbe.WrongType
            is String -> if (value.isBlank()) ColumnProbe.WrongType else ColumnProbe.Key(value)
            is Map<*, *> -> {
                if (!value.containsKey("key")) {
                    ColumnProbe.MissingKey
                } else {
                    val rawKey = value["key"]
                    if (rawKey === DYNAMIC_STATIC) {
                        ColumnProbe.Dynamic
                    } else if (rawKey == null) {
                        ColumnProbe.MissingKey
                    } else {
                        val key = columnKeyText(rawKey)
                        if (key == null || key.isBlank()) ColumnProbe.WrongType else ColumnProbe.Key(key)
                    }
                }
            }
            else -> ColumnProbe.WrongType
        }
    }

    private fun probeColumnExpr(expr: RikkaExpr): ColumnProbe = when (expr) {
        is RikkaExpr.ObjectLit -> probeColumnObject(expr)
        else -> probeColumnValue(staticExprValue(expr))
    }

    private fun probeColumnObject(expr: RikkaExpr.ObjectLit): ColumnProbe {
        if (expr.props.any { it is RikkaObjProp.Spread }) return ColumnProbe.Dynamic
        var keyExpr: RikkaExpr? = null
        var ambiguous = false
        for (prop in expr.props) {
            if (prop !is RikkaObjProp.Prop) continue
            val keyName = if (prop.computed) {
                val keyValue = prop.keyExpr?.let { staticExprValue(it) }
                if (keyValue === DYNAMIC_STATIC) {
                    ambiguous = true
                    null
                } else {
                    RikkaUiExpr.displayValue(keyValue) ?: keyValue?.toString()
                }
            } else {
                prop.key
            }
            if (keyName == "key") keyExpr = prop.value
        }
        if (ambiguous) return ColumnProbe.Dynamic
        val key = keyExpr ?: return ColumnProbe.MissingKey
        val value = staticExprValue(key)
        return when {
            value === DYNAMIC_STATIC -> ColumnProbe.Dynamic
            value == null -> ColumnProbe.MissingKey
            else -> {
                val text = columnKeyText(value)
                if (text == null || text.isBlank()) ColumnProbe.WrongType else ColumnProbe.Key(text)
            }
        }
    }

    private fun validateColumnEntries(
        count: Int,
        probeAt: (Int) -> ColumnProbe,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        val seen = hashSetOf<String>()
        var wrongReported = false
        var missingReported = false
        for (index in 0 until count) {
            when (val probe = probeAt(index)) {
                is ColumnProbe.Key -> {
                    if (!seen.add(probe.key)) {
                        issue(
                            "duplicate-name",
                            DiagnosticSeverity.WARNING,
                            "<DataTable> columns declares \"${probe.key}\" more than once",
                        )
                    }
                }
                ColumnProbe.Dynamic -> {}
                ColumnProbe.MissingKey -> {
                    if (!missingReported) {
                        issue(
                            "missing-prop",
                            DiagnosticSeverity.ERROR,
                            "<DataTable> column ${index + 1} needs a key",
                        )
                        missingReported = true
                    }
                }
                ColumnProbe.WrongType -> {
                    if (!wrongReported) {
                        issue(
                            "wrong-type",
                            DiagnosticSeverity.ERROR,
                            "<DataTable> column ${index + 1} must be a non-empty string or { key, label } object",
                        )
                        wrongReported = true
                    }
                }
            }
        }
    }

    private fun validateDataTable(
        node: RikkaNode.ElementNode,
        stateExprs: Map<String, RikkaExpr>,
        issue: (String, DiagnosticSeverity, String) -> Unit,
    ) {
        val dataAttr = effectivePropAttr(node, "data")
        val columnsAttr = effectivePropAttr(node, "columns")
        val dataProbe = if (dataAttr != null) probeStaticList(dataAttr, stateExprs) else null

        if (dataProbe != null) {
            when (dataProbe) {
                is StaticListProbe.Invalid -> issue(
                    "wrong-type",
                    DiagnosticSeverity.ERROR,
                    "<DataTable> data must be a list of row objects",
                )
                is StaticListProbe.AstItems -> {
                    val count = dataProbe.items.size
                    if (count > RikkaUiDataTablePolicy.MAX_ROWS) {
                        issue(
                            "too-many",
                            DiagnosticSeverity.ERROR,
                            "<DataTable> supports at most ${RikkaUiDataTablePolicy.MAX_ROWS} rows (got $count)",
                        )
                    } else {
                        var reported = false
                        for ((index, arg) in dataProbe.items.withIndex()) {
                            if (arg !is RikkaArg.Value) continue
                            if (staticRowValueIsObject(arg.expr) == false && !reported) {
                                issue(
                                    "wrong-type",
                                    DiagnosticSeverity.ERROR,
                                    "<DataTable> data row ${index + 1} must be an object",
                                )
                                reported = true
                            }
                        }
                    }
                }
                is StaticListProbe.Values -> {
                    val count = dataProbe.values.size
                    if (count > RikkaUiDataTablePolicy.MAX_ROWS) {
                        issue(
                            "too-many",
                            DiagnosticSeverity.ERROR,
                            "<DataTable> supports at most ${RikkaUiDataTablePolicy.MAX_ROWS} rows (got $count)",
                        )
                    } else {
                        var reported = false
                        dataProbe.values.forEachIndexed { index, item ->
                            if (item === DYNAMIC_STATIC) return@forEachIndexed
                            if (item !is Map<*, *> && !reported) {
                                issue(
                                    "wrong-type",
                                    DiagnosticSeverity.ERROR,
                                    "<DataTable> data row ${index + 1} must be an object",
                                )
                                reported = true
                            }
                        }
                    }
                }
                StaticListProbe.Dynamic -> {}
            }
        }

        val columnsProbe = columnsAttr?.let { probeStaticList(it, stateExprs) }
        if (columnsProbe != null) {
            when (columnsProbe) {
                is StaticListProbe.Invalid -> issue(
                    "wrong-type",
                    DiagnosticSeverity.ERROR,
                    "<DataTable> columns must be a list of strings or { key, label } objects",
                )
                is StaticListProbe.AstItems -> {
                    val items = columnsProbe.items
                    val count = items.size
                    if (count == 0) {
                        issue(
                            "missing-prop",
                            DiagnosticSeverity.ERROR,
                            "<DataTable> columns must contain at least one column",
                        )
                    }
                    if (count > RikkaUiDataTablePolicy.MAX_COLUMNS) {
                        issue(
                            "too-many",
                            DiagnosticSeverity.ERROR,
                            "<DataTable> supports at most ${RikkaUiDataTablePolicy.MAX_COLUMNS} columns (got $count)",
                        )
                    }
                    val inspect = minOf(count, RikkaUiDataTablePolicy.MAX_COLUMNS + 1)
                    validateColumnEntries(
                        count = inspect,
                        probeAt = { index ->
                            val arg = items[index]
                            if (arg is RikkaArg.Value) probeColumnExpr(arg.expr) else ColumnProbe.Dynamic
                        },
                        issue = issue,
                    )
                    for (index in 0 until inspect) {
                        val arg = items[index] as? RikkaArg.Value ?: continue
                        val obj = arg.expr as? RikkaExpr.ObjectLit ?: continue
                        for (prop in obj.props) {
                            if (prop !is RikkaObjProp.Prop || prop.computed) continue
                            if (prop.key == "format") {
                                validatePlotCallableExpr(prop.value, "DataTable column format", issue)
                            } else if (prop.key == "color" && prop.value is RikkaExpr.Arrow) {
                                validatePlotCallableExpr(prop.value, "DataTable column color", issue)
                            }
                        }
                    }
                }
                is StaticListProbe.Values -> {
                    val values = columnsProbe.values
                    val count = values.size
                    if (count == 0) {
                        issue(
                            "missing-prop",
                            DiagnosticSeverity.ERROR,
                            "<DataTable> columns must contain at least one column",
                        )
                    }
                    if (count > RikkaUiDataTablePolicy.MAX_COLUMNS) {
                        issue(
                            "too-many",
                            DiagnosticSeverity.ERROR,
                            "<DataTable> supports at most ${RikkaUiDataTablePolicy.MAX_COLUMNS} columns (got $count)",
                        )
                    }
                    val inspect = minOf(count, RikkaUiDataTablePolicy.MAX_COLUMNS + 1)
                    validateColumnEntries(
                        count = inspect,
                        probeAt = { index -> probeColumnValue(values[index]) },
                        issue = issue,
                    )
                }
                StaticListProbe.Dynamic -> {}
            }
        } else {
            // No explicit columns: the renderer infers them from the first row's keys.
            val firstRow: Any? = when (val probe = dataProbe) {
                is StaticListProbe.AstItems -> {
                    val first = probe.items.firstOrNull()
                    if (first is RikkaArg.Value) {
                        val value = staticExprValue(first.expr)
                        value.takeIf { it !== DYNAMIC_STATIC }
                    } else null
                }
                is StaticListProbe.Values -> probe.values.firstOrNull()?.takeIf { it !== DYNAMIC_STATIC }
                else -> null
            }
            if (firstRow is Map<*, *>) {
                val count = firstRow.size
                when {
                    count == 0 -> issue(
                        "missing-prop",
                        DiagnosticSeverity.ERROR,
                        "<DataTable> needs at least one column",
                    )
                    count > RikkaUiDataTablePolicy.MAX_COLUMNS -> issue(
                        "too-many",
                        DiagnosticSeverity.ERROR,
                        "<DataTable> supports at most ${RikkaUiDataTablePolicy.MAX_COLUMNS} columns (got $count)",
                    )
                }
            }
        }
    }

    private fun hasMeaningfulChildren(nodes: List<RikkaNode>): Boolean = nodes.any { node ->
        when (node) {
            is RikkaNode.Markdown -> node.text.isNotBlank()
            is RikkaNode.Text -> node.value.isNotBlank()
            is RikkaNode.ExprNode, is RikkaNode.ArtifactRef, is RikkaNode.LegacyBlock, is RikkaNode.LegacyHtmlWidget -> true
            is RikkaNode.ConstNode -> false
            is RikkaNode.Scoped -> hasMeaningfulChildren(node.children)
            is RikkaNode.IfNode -> node.branches.any { hasMeaningfulChildren(it.children) }
            is RikkaNode.EachNode -> hasMeaningfulChildren(node.children) ||
                (node.empty?.let { hasMeaningfulChildren(it) } == true)
            is RikkaNode.ElementNode -> node.name !in RikkaUiTags.DECLARATION_TAGS
        }
    }

    /**
     * Resolve the attribute that wins for [prop] at runtime in `evalPropsMap`:
     * plain `prop` and `bind:prop` target the same key, and the last matching attribute overwrites earlier ones.
     * Returns null only when neither form is present.
     */
    private fun effectivePropAttr(node: RikkaNode.ElementNode, prop: String): RikkaAttrValue? {
        var resolved: RikkaAttrValue? = null
        for (attr in node.attrs) {
            if (attr.name == prop || attr.name == "bind:$prop") resolved = attr.value
        }
        return resolved
    }

    private fun staticValueNumber(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is Boolean -> if (value) 1.0 else 0.0
        is String -> staticStringNumber(value)
        else -> null
    }

    private fun staticStringNumber(raw: String): Double? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0.0
        return trimmed.toDoubleOrNull() ?: Double.NaN
    }

    private fun staticExprNumber(expr: RikkaExpr): Double? = when (expr) {
        is RikkaExpr.Literal -> staticValueNumber(expr.value)
        is RikkaExpr.Unary -> when (expr.op) {
            "-" -> staticExprNumber(expr.arg)?.let { -it }
            "+" -> staticExprNumber(expr.arg)
            else -> null
        }
        is RikkaExpr.TemplateStr -> if (expr.exprs.isEmpty()) {
            staticStringNumber(expr.quasis.joinToString(""))
        } else {
            null
        }
        else -> null
    }

    private fun staticNumber(attr: RikkaAttrValue?): Double? = when (attr) {
        null -> null
        is RikkaAttrValue.Static -> staticValueNumber(attr.value)
        is RikkaAttrValue.ExprVal -> staticExprNumber(attr.expr)
        is RikkaAttrValue.TemplateVal -> if (attr.parts.none { it is TemplatePart.Dyn }) {
            staticStringNumber(attr.parts.joinToString("") { (it as TemplatePart.Lit).text })
        } else {
            null
        }
    }

    private fun extractStaticOptionValues(arr: RikkaExpr.ArrayLit): List<Any>? {
        val out = mutableListOf<Any>()
        for (item in arr.items) {
            if (item !is RikkaArg.Value) return null
            when (val e = item.expr) {
                is RikkaExpr.Literal -> if (e.value != null) out.add(e.value) else return null
                is RikkaExpr.ObjectLit -> {
                    val vp = e.props.firstOrNull { it is RikkaObjProp.Prop && it.key == "value" } as? RikkaObjProp.Prop
                    val lit = vp?.value as? RikkaExpr.Literal
                    if (lit?.value != null) out.add(lit.value) else return null
                }
                else -> return null
            }
        }
        return out
    }

    private fun collectIdentRefs(expr: RikkaExpr, out: MutableSet<String>, shadowed: Set<String>) {
        when (expr) {
            is RikkaExpr.Ident -> if (expr.name !in shadowed) out.add(expr.name)
            is RikkaExpr.Member -> {
                collectIdentRefs(expr.obj, out, shadowed)
                if (expr.computed && expr.propExpr != null) collectIdentRefs(expr.propExpr, out, shadowed)
            }
            is RikkaExpr.Call -> {
                collectIdentRefs(expr.callee, out, shadowed)
                expr.args.forEach { a ->
                    collectIdentRefs(if (a is RikkaArg.Spread) a.arg else (a as RikkaArg.Value).expr, out, shadowed)
                }
            }
            is RikkaExpr.Unary -> collectIdentRefs(expr.arg, out, shadowed)
            is RikkaExpr.Binary -> {
                collectIdentRefs(expr.left, out, shadowed)
                collectIdentRefs(expr.right, out, shadowed)
            }
            is RikkaExpr.Logical -> {
                collectIdentRefs(expr.left, out, shadowed)
                collectIdentRefs(expr.right, out, shadowed)
            }
            is RikkaExpr.Cond -> {
                collectIdentRefs(expr.test, out, shadowed)
                collectIdentRefs(expr.thenBranch, out, shadowed)
                collectIdentRefs(expr.elseBranch, out, shadowed)
            }
            is RikkaExpr.ArrayLit -> expr.items.forEach { a ->
                collectIdentRefs(if (a is RikkaArg.Spread) a.arg else (a as RikkaArg.Value).expr, out, shadowed)
            }
            is RikkaExpr.ObjectLit -> expr.props.forEach { p ->
                when (p) {
                    is RikkaObjProp.Spread -> collectIdentRefs(p.arg, out, shadowed)
                    is RikkaObjProp.Prop -> {
                        if (p.computed && p.keyExpr != null) collectIdentRefs(p.keyExpr, out, shadowed)
                        collectIdentRefs(p.value, out, shadowed)
                    }
                }
            }
            is RikkaExpr.TemplateStr -> expr.exprs.forEach { collectIdentRefs(it, out, shadowed) }
            is RikkaExpr.Arrow -> {
                val next = shadowed.toMutableSet()
                expr.params.forEach { p ->
                    when (p) {
                        is RikkaPattern.Ident -> next.add(p.name)
                        is RikkaPattern.ObjectPattern -> next.addAll(p.names)
                        is RikkaPattern.ArrayPattern -> next.addAll(p.names)
                    }
                }
                collectIdentRefs(expr.body, out, next)
            }
            is RikkaExpr.Block -> {
                val next = shadowed.toMutableSet()
                expr.body.forEach { s ->
                    if (s is RikkaExpr.LetStmt) {
                        s.init?.let { collectIdentRefs(it, out, next) }
                        when (val p = s.pattern) {
                            is RikkaPattern.Ident -> next.add(p.name)
                            is RikkaPattern.ObjectPattern -> next.addAll(p.names)
                            is RikkaPattern.ArrayPattern -> next.addAll(p.names)
                        }
                    } else {
                        collectIdentRefs(s, out, next)
                    }
                }
            }
            is RikkaExpr.IfStmt -> {
                collectIdentRefs(expr.test, out, shadowed)
                collectIdentRefs(expr.thenBranch, out, shadowed)
                expr.elseBranch?.let { collectIdentRefs(it, out, shadowed) }
            }
            is RikkaExpr.ReturnStmt -> expr.arg?.let { collectIdentRefs(it, out, shadowed) }
            is RikkaExpr.Assign -> collectIdentRefs(expr.value, out, shadowed)
            is RikkaExpr.Update -> collectIdentRefs(expr.target, out, shadowed)
            is RikkaExpr.LetStmt -> expr.init?.let { collectIdentRefs(it, out, shadowed) }
            is RikkaExpr.Literal -> {}
        }
    }
}
