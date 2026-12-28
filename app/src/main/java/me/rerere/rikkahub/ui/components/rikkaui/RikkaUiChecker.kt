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
        val deriveDecls = linkedMapOf<String, Pair<RikkaExpr, Int>>()
        val templates = linkedSetOf<String>()
        val clockDecls = linkedMapOf<String, Int>()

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
                                            is RikkaAttrValue.Static -> stateStaticVals[a.name] = v.value
                                            is RikkaAttrValue.ExprVal -> if (v.expr is RikkaExpr.Literal && v.expr.value != null) {
                                                stateStaticVals[a.name] = v.expr.value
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
                                }
                                "derive" -> node.attrs.forEach { a ->
                                    val v = a.value
                                    if (v !is RikkaAttrValue.ExprVal) {
                                        add("bad-expression", DiagnosticSeverity.ERROR, "<derive> \"${a.name}\" must be an expression in braces", node.pos)
                                    } else {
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

                        // Static numeric range/step diagnostics (dynamic values are validated and clamped at runtime)
                        if (tag == "Plot" && node.attrs.none { it.name == "..." }) {
                            for (axis in listOf("domain", "range")) {
                                val attr = effectivePropAttr(node, axis) as? RikkaAttrValue.ExprVal ?: continue
                                val pair = (attr.expr as? RikkaExpr.ArrayLit)?.items ?: continue
                                if (pair.any { it is RikkaArg.Spread }) continue
                                val bounds = pair.map { staticExprNumber((it as RikkaArg.Value).expr) }
                                val low = bounds.getOrNull(0)
                                val high = bounds.getOrNull(1)
                                if (bounds.size != 2 || low != null && high != null &&
                                    (!low.isFinite() || !high.isFinite() || low >= high)
                                ) add("invalid-range", DiagnosticSeverity.ERROR, "Plot $axis needs [minimum, maximum] in increasing order", node.pos)
                            }
                        }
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
