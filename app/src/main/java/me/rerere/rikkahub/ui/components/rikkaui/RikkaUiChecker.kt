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
        ("Callout" to "tone") to setOf("info", "success", "warning", "danger", "neutral"),
        ("Progress" to "tone") to setOf("accent", "success", "warning", "danger", "info"),
        ("Flow" to "layout") to setOf("flow", "tree", "auto"),
        ("SearchImage" to "kind") to me.rerere.rikkahub.ui.components.richtext.mediaKinds,
        ("Media" to "layout") to setOf("auto", "side", "stack"),
        ("Chart" to "type") to setOf("bar", "stacked-bar", "line", "area", "donut", "pie", "spark", "sparkline", "radar"),
        ("Step" to "status") to setOf("done", "active", "pending", "warn", "error"),
        ("TextInput" to "type") to setOf("text", "number", "search"),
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
                                                if (v.expr is RikkaExpr.Literal && v.expr.value != null) {
                                                    stateStaticVals[a.name] = v.expr.value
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

                        // Attribute checks
                        for (a in node.attrs) {
                            val an = a.name
                            if (an == "class" || an == "className" || an == "style" ||
                                an.startsWith("class:") || an.startsWith("style:")
                            ) {
                                add("blocked-style", DiagnosticSeverity.ERROR, "Raw CSS attribute \"$an\" on <$tag> is forbidden", node.pos)
                            }
                            val lowerAn = an.lowercase()
                            if (lowerAn == "href" || lowerAn == "xlink:href" || lowerAn == "src" || lowerAn == "poster") {
                                val candidate = extractLeadingUrlPrefix(a.value)
                                if (candidate != null && isBlockedUrl(candidate)) {
                                    add("blocked-url", DiagnosticSeverity.ERROR, "$an on <$tag> uses a blocked URL scheme", node.pos)
                                }
                            }
                            if ((an.startsWith("on:") || Regex("""^on[A-Z]""").containsMatchIn(an)) && a.value !is RikkaAttrValue.ExprVal) {
                                add("bad-handler", DiagnosticSeverity.ERROR, "Handler \"$an\" on <$tag> must be in braces {…}", node.pos)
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
                            "Plot" -> setOf("functions", "data", "fn")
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
                                        val ids = validateDiagramNodeList(
                                            tag, "nodes", staticAttrValue(nodesAttr), validateParent = true, issue = structuralIssue,
                                        )
                                        val edgesAttr = effectivePropAttr(node, "edges")
                                        if (edgesAttr != null) {
                                            validateDiagramEdgeList(
                                                tag, "edges", staticAttrValue(edgesAttr), ids, requireNonEmpty = false, issue = structuralIssue,
                                            )
                                        }
                                    }
                                    if (hasMeaningfulChildren(node.children)) {
                                        add("unexpected-children", DiagnosticSeverity.ERROR,
                                            "<$tag> ignores child content; place text outside the diagram or use alt", node.pos)
                                    }
                                }
                                "Sequence" -> {
                                    val participantsAttr = effectivePropAttr(node, "participants")
                                    val ids = if (participantsAttr != null) {
                                        validateDiagramNodeList(
                                            tag, "participants", staticAttrValue(participantsAttr),
                                            validateParent = false, issue = structuralIssue,
                                        )
                                    } else null
                                    val messagesAttr = effectivePropAttr(node, "messages")
                                    if (messagesAttr != null) {
                                        validateDiagramEdgeList(
                                            tag, "messages", staticAttrValue(messagesAttr), ids,
                                            requireNonEmpty = true, issue = structuralIssue,
                                        )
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
                                    val hasFunctions = fnAttr != null || (functionsAttr != null && (functions == null || functions > 0))
                                    val dataAttr = effectivePropAttr(node, "data")
                                    if (dataAttr != null) {
                                        validatePlotData(dataAttr, hasFunctions, structuralIssue)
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
                                else -> {}
                            }
                        }

                        // Static numeric range/step diagnostics (dynamic values are validated and clamped at runtime)
                        if (tag in setOf("Stepper", "Slider", "Gauge") && node.attrs.none { it.name == "..." }) {
                            // Mirror evalPropsMap: `prop` and `bind:prop` write the same key, last attribute wins.
                            val rawMinAttr = effectivePropAttr(node, "min")
                            val rawMaxAttr = effectivePropAttr(node, "max")
                            val rawValueAttr = effectivePropAttr(node, "value")
                            val rawStepAttr = effectivePropAttr(node, "step")
                            val staticValueAttr = staticNumber(rawValueAttr)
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
                            if (effectiveMin != null && effectiveMax != null && effectiveMin > effectiveMax) {
                                add(
                                    "invalid-range",
                                    DiagnosticSeverity.ERROR,
                                    "<$tag> min (${RikkaUiExpr.formatNum(effectiveMin)}) is greater than max (${RikkaUiExpr.formatNum(effectiveMax)})",
                                    node.pos,
                                    if (tag == "Stepper") {
                                        "Set min <= max; when min is above 99 provide an explicit max."
                                    } else {
                                        "Set min <= max."
                                    },
                                )
                            } else if (effectiveMin != null && effectiveMax != null &&
                                rawValueAttr != null && staticValueAttr != null && staticValueAttr.isFinite() &&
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
                            if (tag != "Gauge" && rawStepAttr != null) {
                                val staticStep = staticNumber(rawStepAttr)
                                if (staticStep != null && (!staticStep.isFinite() || staticStep <= 0.0)) {
                                    add(
                                        "invalid-step",
                                        DiagnosticSeverity.WARNING,
                                        "<$tag> step must be a finite number greater than 0",
                                        node.pos,
                                        "Invalid step values fall back to 1 at runtime.",
                                    )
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
            val sev = if (d.code in setOf("unclosed-element", "unknown-tag", "blocked-tag")) {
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
                        if (key == "fn") fnExpr = prop.value
                    }
                }
            }
            val fn = fnExpr
            when {
                fn != null -> validatePlotCallableExpr(fn, "Plot functions fn", issue)
                ambiguous -> null
                else -> {
                    issue("missing-prop", DiagnosticSeverity.ERROR, "Plot functions entries need an fn function")
                    false
                }
            }
        }
        else -> validatePlotCallableExpr(expr, "Plot functions entries", issue)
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
            if (expr.items.size > 4) {
                issue("too-many", DiagnosticSeverity.ERROR, "Plot supports at most 4 functions")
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
        if (static.size > 4) {
            issue("too-many", DiagnosticSeverity.ERROR, "Plot supports at most 4 functions")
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
