package me.rerere.rikkahub.ui.components.rikkaui

import java.text.DecimalFormat
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh
import kotlin.math.truncate

/**
 * Sandboxed zero-eval expression tokenizer, parser, and step-limited interpreter for `rikka-ui`.
 * Supports arithmetic, comparisons, ternaries, template literals, optional chaining, arrow functions,
 * array/string/number methods, Math.*, IUI helpers, and multi-statement state mutations in actions.
 */
internal object RikkaUiExpr {
    private const val MAX_STEPS = 100_000
    private const val MAX_DEPTH = 64
    private const val MAX_STRING = 100_000
    private const val MAX_ARRAY = 10_000

    private val FORBIDDEN_KEYS = setOf("__proto__", "constructor", "prototype")
    private val MUTATORS = setOf("push", "pop", "shift", "unshift", "splice")

    // ===================== Brace Scanner =====================

    /** Finds the matching `}` for `{` at [openPos], skipping strings, templates, and comments. */
    fun findClosingBrace(src: String, openPos: Int): Int {
        if (openPos >= src.length || src[openPos] != '{') return -1
        var depth = 0
        var i = openPos
        val n = src.length
        while (i < n) {
            val ch = src[i]
            when (ch) {
                '\'', '"' -> {
                    i = skipQuoted(src, i, ch)
                    if (i < 0) return -1
                }
                '`' -> {
                    i = skipTemplate(src, i)
                    if (i < 0) return -1
                }
                '/' -> {
                    if (i + 1 < n && src[i + 1] == '/') {
                        val nl = src.indexOf('\n', i + 2)
                        i = if (nl < 0) n else nl + 1
                    } else if (i + 1 < n && src[i + 1] == '*') {
                        val end = src.indexOf("*/", i + 2)
                        if (end < 0) return -1
                        i = end + 2
                    } else {
                        i++
                    }
                }
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    depth--
                    if (depth == 0) return i
                    i++
                }
                else -> i++
            }
        }
        return -1
    }

    private fun skipQuoted(src: String, start: Int, quote: Char): Int {
        var i = start + 1
        val n = src.length
        while (i < n) {
            val c = src[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == quote) return i + 1
            if (c == '\n') return -1
            i++
        }
        return -1
    }

    private fun skipTemplate(src: String, start: Int): Int {
        var i = start + 1
        val n = src.length
        while (i < n) {
            val c = src[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == '`') return i + 1
            if (c == '$' && i + 1 < n && src[i + 1] == '{') {
                val close = findClosingBrace(src, i + 1)
                if (close < 0) return -1
                i = close + 1
                continue
            }
            i++
        }
        return -1
    }

    // ===================== Tokenizer =====================

    private enum class TokKind { NUM, STR, TPL, IDENT, PUNCT, EOF }

    private data class Tok(
        val kind: TokKind,
        val text: String,
        val pos: Int,
        val num: Double = 0.0,
        val tplQuasis: List<String> = emptyList(),
        val tplExprs: List<String> = emptyList(),
    )

    private val MULTI_PUNCT = listOf(
        "===", "!==", "...", "**=", "&&=", "||=", "??=",
        "==", "!=", "<=", ">=", "&&", "||", "??", "=>",
        "?.", "**", "++", "--", "+=", "-=", "*=", "/=", "%=",
    )

    private fun tokenize(src: String): List<Tok> {
        val out = mutableListOf<Tok>()
        var i = 0
        val n = src.length
        while (i < n) {
            val ch = src[i]
            if (ch.isWhitespace()) {
                i++
                continue
            }
            if (ch == '/' && i + 1 < n && src[i + 1] == '/') {
                val nl = src.indexOf('\n', i + 2)
                i = if (nl < 0) n else nl + 1
                continue
            }
            if (ch == '/' && i + 1 < n && src[i + 1] == '*') {
                val end = src.indexOf("*/", i + 2)
                if (end < 0) throw ExprSyntaxError("Unclosed comment", i, incomplete = true)
                i = end + 2
                continue
            }
            if (ch.isDigit() || (ch == '.' && i + 1 < n && src[i + 1].isDigit())) {
                val start = i
                if (ch == '0' && i + 1 < n && (src[i + 1] == 'x' || src[i + 1] == 'X')) {
                    i += 2
                    while (i < n && (src[i].isDigit() || src[i] in 'a'..'f' || src[i] in 'A'..'F')) i++
                    val raw = src.substring(start, i)
                    val v = raw.substring(2).toLongOrNull(16)?.toDouble()
                        ?: throw ExprSyntaxError("Bad hex number $raw", start)
                    out.add(Tok(TokKind.NUM, raw, start, num = v))
                } else {
                    while (i < n && (src[i].isDigit() || src[i] == '_')) i++
                    if (i < n && src[i] == '.' && (i + 1 >= n || src[i + 1] != '.')) {
                        i++
                        while (i < n && (src[i].isDigit() || src[i] == '_')) i++
                    }
                    if (i < n && (src[i] == 'e' || src[i] == 'E')) {
                        i++
                        if (i < n && (src[i] == '+' || src[i] == '-')) i++
                        while (i < n && src[i].isDigit()) i++
                    }
                    val raw = src.substring(start, i).replace("_", "")
                    val v = raw.toDoubleOrNull() ?: throw ExprSyntaxError("Bad number $raw", start)
                    out.add(Tok(TokKind.NUM, raw, start, num = v))
                }
                continue
            }
            if (ch == '\'' || ch == '"') {
                val start = i
                val sb = StringBuilder()
                i++
                var closed = false
                while (i < n) {
                    val c = src[i]
                    if (c == '\\' && i + 1 < n) {
                        sb.append(unescapeChar(src[i + 1]))
                        i += 2
                        continue
                    }
                    if (c == ch) {
                        closed = true
                        i++
                        break
                    }
                    sb.append(c)
                    i++
                }
                if (!closed) throw ExprSyntaxError("Unclosed string", start, incomplete = true)
                out.add(Tok(TokKind.STR, sb.toString(), start))
                continue
            }
            if (ch == '`') {
                val start = i
                i++
                val quasis = mutableListOf<String>()
                val exprs = mutableListOf<String>()
                val sb = StringBuilder()
                var closed = false
                while (i < n) {
                    val c = src[i]
                    if (c == '\\' && i + 1 < n) {
                        sb.append(unescapeChar(src[i + 1]))
                        i += 2
                        continue
                    }
                    if (c == '`') {
                        quasis.add(sb.toString())
                        closed = true
                        i++
                        break
                    }
                    if (c == '$' && i + 1 < n && src[i + 1] == '{') {
                        val close = findClosingBrace(src, i + 1)
                        if (close < 0) throw ExprSyntaxError("Unclosed template expression", i, incomplete = true)
                        quasis.add(sb.toString())
                        sb.clear()
                        exprs.add(src.substring(i + 2, close))
                        i = close + 1
                        continue
                    }
                    sb.append(c)
                    i++
                }
                if (!closed) throw ExprSyntaxError("Unclosed template string", start, incomplete = true)
                out.add(Tok(TokKind.TPL, "", start, tplQuasis = quasis, tplExprs = exprs))
                continue
            }
            if (ch.isLetter() || ch == '_' || ch == '$') {
                val start = i
                i++
                while (i < n && (src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '$')) i++
                out.add(Tok(TokKind.IDENT, src.substring(start, i), start))
                continue
            }
            val mp = MULTI_PUNCT.firstOrNull { src.startsWith(it, i) }
            if (mp != null) {
                out.add(Tok(TokKind.PUNCT, mp, i))
                i += mp.length
                continue
            }
            out.add(Tok(TokKind.PUNCT, ch.toString(), i))
            i++
        }
        out.add(Tok(TokKind.EOF, "", n))
        return out
    }

    private fun unescapeChar(c: Char): Char = when (c) {
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        '\\' -> '\\'
        '\'' -> '\''
        '"' -> '"'
        '`' -> '`'
        else -> c
    }

    // ===================== Parser =====================

    data class EachHeader(
        val list: RikkaExpr,
        val pattern: RikkaPattern,
        val index: String?,
        val key: RikkaExpr?,
    )

    fun parseExpression(src: String): RikkaExpr {
        val trimmed = src.trim()
        if (trimmed.isEmpty()) throw ExprSyntaxError("Empty expression", 0, incomplete = true)
        val parser = Parser(tokenize(trimmed))
        val expr = parser.parseExpr()
        if (parser.cur().kind != TokKind.EOF) {
            throw ExprSyntaxError("Unexpected token \"${parser.cur().text}\"", parser.cur().pos)
        }
        return expr
    }

    fun parseProgram(src: String): RikkaExpr {
        val trimmed = src.trim()
        if (trimmed.isEmpty()) throw ExprSyntaxError("Empty program", 0, incomplete = true)
        val parser = Parser(tokenize(trimmed))
        return parser.parseProgram()
    }

    fun parseEachHeader(header: String): EachHeader {
        val tokens = tokenize(header.trim())
        val parser = Parser(tokens)
        val list = parser.parseExpr()
        if (!parser.matchIdent("as")) {
            throw ExprSyntaxError("Expected \"as\" in {#each}", parser.cur().pos)
        }
        val pattern = parser.parsePattern()
        var index: String? = null
        if (parser.matchPunct(",")) {
            val id = parser.expectIdent("loop index")
            index = id
        }
        var key: RikkaExpr? = null
        if (parser.matchPunct("(")) {
            key = parser.parseExpr()
            parser.expectPunct(")")
        }
        if (parser.cur().kind != TokKind.EOF) {
            throw ExprSyntaxError("Unexpected token \"${parser.cur().text}\" in {#each}", parser.cur().pos)
        }
        return EachHeader(list, pattern, index, key)
    }

    private class Parser(private val tokens: List<Tok>) {
        private var pos = 0

        fun cur(): Tok = tokens[min(pos, tokens.lastIndex)]
        fun peek(offset: Int = 1): Tok = tokens[min(pos + offset, tokens.lastIndex)]
        fun next(): Tok = cur().also { if (pos < tokens.lastIndex) pos++ }

        fun isPunct(s: String): Boolean = cur().kind == TokKind.PUNCT && cur().text == s
        fun isIdent(s: String): Boolean = cur().kind == TokKind.IDENT && cur().text == s

        fun matchPunct(s: String): Boolean {
            if (!isPunct(s)) return false
            next()
            return true
        }

        fun matchIdent(s: String): Boolean {
            if (!isIdent(s)) return false
            next()
            return true
        }

        fun expectPunct(s: String) {
            if (!matchPunct(s)) {
                throw ExprSyntaxError("Expected \"$s\"", cur().pos, incomplete = cur().kind == TokKind.EOF)
            }
        }

        fun expectIdent(label: String): String {
            val t = cur()
            if (t.kind != TokKind.IDENT) {
                throw ExprSyntaxError("Expected $label", t.pos, incomplete = t.kind == TokKind.EOF)
            }
            next()
            return t.text
        }

        fun parseProgram(): RikkaExpr {
            val stmts = mutableListOf<RikkaExpr>()
            while (cur().kind != TokKind.EOF) {
                while (matchPunct(";")) { /* skip empty */ }
                if (cur().kind == TokKind.EOF) break
                stmts.add(parseStmt())
                matchPunct(";")
            }
            return when (stmts.size) {
                0 -> RikkaExpr.Literal(null)
                1 -> stmts[0]
                else -> RikkaExpr.Block(stmts)
            }
        }

        fun parseStmt(): RikkaExpr {
            if (isIdent("const") || isIdent("let") || isIdent("var")) {
                next()
                val pat = parsePattern()
                val init = if (matchPunct("=")) parseExpr() else null
                return RikkaExpr.LetStmt(pat, init)
            }
            if (isIdent("return")) {
                next()
                val arg = if (cur().kind == TokKind.EOF || isPunct(";") || isPunct("}")) null else parseExpr()
                return RikkaExpr.ReturnStmt(arg)
            }
            if (isIdent("if")) {
                next()
                expectPunct("(")
                val test = parseExpr()
                expectPunct(")")
                val thenB = parseBlockOrStmt()
                val elseB = if (matchIdent("else")) parseBlockOrStmt() else null
                return RikkaExpr.IfStmt(test, thenB, elseB)
            }
            if (isPunct("{")) {
                // Distinguish object literal `{ a: 1 }` from statement block `{ a = 1; }`
                if (looksLikeObjectLiteral()) return parseExpr()
                return parseBlock()
            }
            return parseExpr()
        }

        private fun parseBlockOrStmt(): RikkaExpr =
            if (isPunct("{") && !looksLikeObjectLiteral()) parseBlock() else parseStmt()

        private fun parseBlock(): RikkaExpr {
            expectPunct("{")
            val body = mutableListOf<RikkaExpr>()
            while (cur().kind != TokKind.EOF && !isPunct("}")) {
                while (matchPunct(";")) { /* skip */ }
                if (isPunct("}")) break
                body.add(parseStmt())
                matchPunct(";")
            }
            expectPunct("}")
            return RikkaExpr.Block(body)
        }

        private fun looksLikeObjectLiteral(): Boolean {
            if (!isPunct("{")) return false
            val p1 = peek(1)
            val p2 = peek(2)
            if (p1.kind == TokKind.PUNCT && p1.text == "}") return true
            if (p1.kind == TokKind.PUNCT && p1.text == "...") return true
            if ((p1.kind == TokKind.IDENT || p1.kind == TokKind.STR || p1.kind == TokKind.NUM) &&
                p2.kind == TokKind.PUNCT && p2.text == ":"
            ) return true
            return false
        }

        fun parsePattern(): RikkaPattern {
            if (matchPunct("{")) {
                val names = mutableListOf<String>()
                while (!isPunct("}") && cur().kind != TokKind.EOF) {
                    names.add(expectIdent("property name"))
                    if (!matchPunct(",")) break
                }
                expectPunct("}")
                return RikkaPattern.ObjectPattern(names)
            }
            if (matchPunct("[")) {
                val names = mutableListOf<String>()
                while (!isPunct("]") && cur().kind != TokKind.EOF) {
                    names.add(expectIdent("element name"))
                    if (!matchPunct(",")) break
                }
                expectPunct("]")
                return RikkaPattern.ArrayPattern(names)
            }
            return RikkaPattern.Ident(expectIdent("identifier"))
        }

        fun parseExpr(): RikkaExpr = parseAssign()

        private fun parseAssign(): RikkaExpr {
            // Arrow function checks: `x => ...` or `(...) => ...`
            tryParseArrow()?.let { return it }
            val left = parseCond()
            val t = cur()
            if (t.kind == TokKind.PUNCT && t.text in setOf("=", "+=", "-=", "*=", "/=", "%=", "**=", "&&=", "||=", "??=")) {
                next()
                val right = parseAssign()
                return RikkaExpr.Assign(t.text, left, right)
            }
            return left
        }

        private fun tryParseArrow(): RikkaExpr? {
            val saved = pos
            // Single ident arrow: `x => ...`
            if (cur().kind == TokKind.IDENT && peek(1).kind == TokKind.PUNCT && peek(1).text == "=>") {
                val id = next().text
                next() // consume =>
                val body = if (isPunct("{") && !looksLikeObjectLiteral()) parseBlock() else parseAssign()
                return RikkaExpr.Arrow(listOf(RikkaPattern.Ident(id)), body)
            }
            // Parenthesized params: `(a, b) => ...` or `() => ...`
            if (isPunct("(")) {
                try {
                    next()
                    val params = mutableListOf<RikkaPattern>()
                    if (!isPunct(")")) {
                        while (true) {
                            params.add(parsePattern())
                            if (!matchPunct(",")) break
                        }
                    }
                    if (matchPunct(")") && matchPunct("=>")) {
                        val body = if (isPunct("{") && !looksLikeObjectLiteral()) parseBlock() else parseAssign()
                        return RikkaExpr.Arrow(params, body)
                    }
                } catch (_: ExprSyntaxError) {
                    // backtrack
                }
                pos = saved
            }
            return null
        }

        private fun parseCond(): RikkaExpr {
            val test = parseNullish()
            if (matchPunct("?")) {
                val thenB = parseAssign()
                expectPunct(":")
                val elseB = parseAssign()
                return RikkaExpr.Cond(test, thenB, elseB)
            }
            return test
        }

        private fun parseNullish(): RikkaExpr {
            var left = parseOr()
            while (matchPunct("??")) left = RikkaExpr.Logical("??", left, parseOr())
            return left
        }

        private fun parseOr(): RikkaExpr {
            var left = parseAnd()
            while (matchPunct("||")) left = RikkaExpr.Logical("||", left, parseAnd())
            return left
        }

        private fun parseAnd(): RikkaExpr {
            var left = parseEq()
            while (matchPunct("&&")) left = RikkaExpr.Logical("&&", left, parseEq())
            return left
        }

        private fun parseEq(): RikkaExpr {
            var left = parseRel()
            while (cur().kind == TokKind.PUNCT && cur().text in setOf("==", "===", "!=", "!==")) {
                val op = next().text
                left = RikkaExpr.Binary(op, left, parseRel())
            }
            return left
        }

        private fun parseRel(): RikkaExpr {
            var left = parseAdd()
            while ((cur().kind == TokKind.PUNCT && cur().text in setOf("<", "<=", ">", ">=")) || isIdent("in")) {
                val op = next().text
                left = RikkaExpr.Binary(op, left, parseAdd())
            }
            return left
        }

        private fun parseAdd(): RikkaExpr {
            var left = parseMul()
            while (cur().kind == TokKind.PUNCT && (cur().text == "+" || cur().text == "-")) {
                val op = next().text
                left = RikkaExpr.Binary(op, left, parseMul())
            }
            return left
        }

        private fun parseMul(): RikkaExpr {
            var left = parsePow()
            while (cur().kind == TokKind.PUNCT && cur().text in setOf("*", "/", "%")) {
                val op = next().text
                left = RikkaExpr.Binary(op, left, parsePow())
            }
            return left
        }

        private fun parsePow(): RikkaExpr {
            val left = parseUnary()
            if (matchPunct("**")) return RikkaExpr.Binary("**", left, parsePow())
            return left
        }

        private fun parseUnary(): RikkaExpr {
            val t = cur()
            if (t.kind == TokKind.PUNCT && t.text in setOf("!", "-", "+")) {
                next()
                return RikkaExpr.Unary(t.text, parseUnary())
            }
            if (t.kind == TokKind.PUNCT && (t.text == "++" || t.text == "--")) {
                next()
                return RikkaExpr.Update(t.text, parsePostfix(), prefix = true)
            }
            if (isIdent("typeof") || isIdent("await")) {
                val op = next().text
                return RikkaExpr.Unary(op, parseUnary())
            }
            return parsePostfix()
        }

        private fun parsePostfix(): RikkaExpr {
            var expr = parsePrimary()
            while (true) {
                when {
                    matchPunct(".") -> {
                        val t = cur()
                        if (t.kind != TokKind.IDENT) {
                            throw ExprSyntaxError("Expected property name after \".\"", t.pos, incomplete = t.kind == TokKind.EOF)
                        }
                        next()
                        expr = RikkaExpr.Member(expr, t.text, null, computed = false, optional = false)
                    }
                    matchPunct("?.") -> {
                        when {
                            matchPunct("[") -> {
                                val prop = parseExpr()
                                expectPunct("]")
                                expr = RikkaExpr.Member(expr, null, prop, computed = true, optional = true)
                            }
                            matchPunct("(") -> {
                                val args = parseArgList()
                                expr = RikkaExpr.Call(expr, args, optional = true)
                            }
                            else -> {
                                val name = expectIdent("property name")
                                expr = RikkaExpr.Member(expr, name, null, computed = false, optional = true)
                            }
                        }
                    }
                    matchPunct("[") -> {
                        val prop = parseExpr()
                        expectPunct("]")
                        expr = RikkaExpr.Member(expr, null, prop, computed = true, optional = false)
                    }
                    matchPunct("(") -> {
                        val args = parseArgList()
                        expr = RikkaExpr.Call(expr, args, optional = false)
                    }
                    cur().kind == TokKind.PUNCT && (cur().text == "++" || cur().text == "--") -> {
                        val op = next().text
                        expr = RikkaExpr.Update(op, expr, prefix = false)
                    }
                    else -> return expr
                }
            }
        }

        private fun parseArgList(): List<RikkaArg> {
            val args = mutableListOf<RikkaArg>()
            if (!isPunct(")")) {
                while (true) {
                    if (matchPunct("...")) {
                        args.add(RikkaArg.Spread(parseExpr()))
                    } else {
                        args.add(RikkaArg.Value(parseExpr()))
                    }
                    if (!matchPunct(",")) break
                    if (isPunct(")")) break // trailing comma
                }
            }
            expectPunct(")")
            return args
        }

        private fun parsePrimary(): RikkaExpr {
            val t = cur()
            when (t.kind) {
                TokKind.NUM -> {
                    next()
                    return RikkaExpr.Literal(t.num)
                }
                TokKind.STR -> {
                    next()
                    return RikkaExpr.Literal(t.text)
                }
                TokKind.TPL -> {
                    next()
                    val parsedExprs = t.tplExprs.map { parseExpression(it) }
                    return RikkaExpr.TemplateStr(t.tplQuasis, parsedExprs)
                }
                TokKind.IDENT -> {
                    next()
                    return when (t.text) {
                        "true" -> RikkaExpr.Literal(true)
                        "false" -> RikkaExpr.Literal(false)
                        "null", "undefined" -> RikkaExpr.Literal(null)
                        else -> RikkaExpr.Ident(t.text)
                    }
                }
                TokKind.PUNCT -> when (t.text) {
                    "(" -> {
                        next()
                        val inner = parseExpr()
                        expectPunct(")")
                        return inner
                    }
                    "[" -> {
                        next()
                        val items = mutableListOf<RikkaArg>()
                        while (!isPunct("]") && cur().kind != TokKind.EOF) {
                            if (matchPunct("...")) items.add(RikkaArg.Spread(parseExpr()))
                            else items.add(RikkaArg.Value(parseExpr()))
                            if (!matchPunct(",")) break
                            if (isPunct("]")) break
                        }
                        expectPunct("]")
                        return RikkaExpr.ArrayLit(items)
                    }
                    "{" -> {
                        next()
                        val props = mutableListOf<RikkaObjProp>()
                        while (!isPunct("}") && cur().kind != TokKind.EOF) {
                            if (matchPunct("...")) {
                                props.add(RikkaObjProp.Spread(parseExpr()))
                            } else if (matchPunct("[")) {
                                val keyE = parseExpr()
                                expectPunct("]")
                                expectPunct(":")
                                val valE = parseExpr()
                                props.add(RikkaObjProp.Prop(null, keyE, computed = true, valE))
                            } else {
                                val kTok = cur()
                                val keyStr = when (kTok.kind) {
                                    TokKind.IDENT, TokKind.STR, TokKind.NUM -> {
                                        next()
                                        kTok.text
                                    }
                                    else -> throw ExprSyntaxError("Expected object key", kTok.pos)
                                }
                                if (matchPunct(":")) {
                                    props.add(RikkaObjProp.Prop(keyStr, null, computed = false, parseExpr()))
                                } else if (kTok.kind == TokKind.IDENT) {
                                    // Shorthand `{ x }`
                                    props.add(RikkaObjProp.Prop(keyStr, null, computed = false, RikkaExpr.Ident(keyStr)))
                                } else {
                                    throw ExprSyntaxError("Expected \":\" after key", cur().pos)
                                }
                            }
                            if (!matchPunct(",")) break
                            if (isPunct("}")) break
                        }
                        expectPunct("}")
                        return RikkaExpr.ObjectLit(props)
                    }
                    else -> throw ExprSyntaxError("Unexpected token \"${t.text}\"", t.pos)
                }
                TokKind.EOF -> throw ExprSyntaxError("Unexpected end of expression", t.pos, incomplete = true)
            }
        }
    }

    // ===================== Evaluator & Runtime =====================

    fun interface SafeCallable {
        fun call(args: List<Any?>): Any?
    }

    // Plot sampling must never execute closures captured in an event handler.
    fun interface PureArrow : SafeCallable

    /** Marker for `<define>` template-forwarded event handlers; only runnable inside active event handlers. */
    class TemplateActionHandler(private val invoke: (List<Any?>) -> Any?) : SafeCallable {
        override fun call(args: List<Any?>): Any? = invoke(args)
    }

    data class Alias(val scope: RikkaScope, val expr: RikkaExpr)

    class RikkaScope(
        val parent: RikkaScope? = null,
        val localFields: Map<String, String>? = parent?.localFields,
    ) {
        private val vars = HashMap<String, Any?>()
        private var aliases: HashMap<String, Alias>? = null

        fun declare(name: String, value: Any?, alias: Alias? = null): RikkaScope {
            vars[name] = value
            if (alias != null) {
                val map = aliases ?: HashMap<String, Alias>().also { aliases = it }
                map[name] = alias
            }
            return this
        }

        fun owner(name: String): RikkaScope? {
            var cur: RikkaScope? = this
            while (cur != null) {
                if (cur.vars.containsKey(name)) return cur
                cur = cur.parent
            }
            return null
        }

        fun read(name: String): Any? = vars[name]
        fun write(name: String, value: Any?) {
            vars[name] = value
        }

        fun aliasOf(name: String): Alias? = aliases?.get(name)
        fun child(): RikkaScope = RikkaScope(this)
    }

    interface RikkaEvalHost {
        fun lookup(name: String): Pair<Boolean, Any?>
        fun assign(name: String, value: Any?)
        fun isComputed(name: String): Boolean = false
        val functions: Map<String, Any?>
        val actions: Map<String, SafeCallable>
        fun warn(message: String) {}
    }

    private data class ReturnBox(val value: Any?)

    private class StepBudget {
        private var steps = 0
        fun tick() {
            if (++steps > MAX_STEPS) throw ExprRuntimeError("Expression step limit exceeded")
        }
    }

    // A single evaluation session shares one budget across derived lookups, nested callbacks,
    // pre-created closures and state-stored functions. Top-level Plot function lines each get a
    // fresh session so one heavy function cannot starve its siblings.
    private val activeBudget = ThreadLocal<StepBudget?>()

    private fun <T> withActiveBudget(budget: StepBudget, block: () -> T): T {
        val previous = activeBudget.get()
        activeBudget.set(budget)
        return try {
            block()
        } finally {
            if (previous == null) activeBudget.remove() else activeBudget.set(previous)
        }
    }

    internal fun <T> withFreshStepBudget(block: () -> T): T =
        withActiveBudget(StepBudget()) { block() }

    private fun <T> withSharedOrFreshBudget(block: (StepBudget) -> T): T {
        val existing = activeBudget.get()
        if (existing != null) return block(existing)
        val budget = StepBudget()
        return withActiveBudget(budget) { block(budget) }
    }

    // Recursion depth must cover calls across independently budgeted function closures.
    private val arrowCallDepth = ThreadLocal<Int>()

    private data class PureArrowDependencySnapshot(
        val expr: RikkaExpr.Arrow,
        val dependencies: Map<String, Any?>,
    )

    private data class HostFunctionDependency(val name: String)
    private data object UndefinedDependency
    private data class CyclicArrowDependency(val expr: RikkaExpr.Arrow)

    private class ArrowSnapshotContext {
        private val visitingArrows = java.util.IdentityHashMap<StablePureArrow, Boolean>()
        private val visitingContainers = java.util.IdentityHashMap<Any, Boolean>()
        private var depth = 0

        fun snapshotRoot(arrow: StablePureArrow): PureArrowDependencySnapshot {
            if (visitingArrows.put(arrow, true) != null) return PureArrowDependencySnapshot(arrow.node, emptyMap())
            depth++
            return try {
                arrow.snapshotIn(this)
            } finally {
                depth--
                visitingArrows.remove(arrow)
            }
        }

        fun normalize(value: Any?): Any? {
            if (depth >= 24) return value
            return when (value) {
                is StablePureArrow -> {
                    if (visitingArrows.put(value, true) != null) {
                        CyclicArrowDependency(value.node)
                    } else {
                        depth++
                        try {
                            value.snapshotIn(this)
                        } finally {
                            depth--
                            visitingArrows.remove(value)
                        }
                    }
                }
                is List<*> -> {
                    if (visitingContainers.put(value, true) != null) return value
                    depth++
                    try {
                        var out: ArrayList<Any?>? = null
                        var index = 0
                        for (item in value) {
                            val normalized = normalize(item)
                            val current = out
                            if (current == null) {
                                if (normalized !== item) {
                                    val copy = ArrayList<Any?>(value.size)
                                    for (i in 0 until index) copy.add(value[i])
                                    copy.add(normalized)
                                    out = copy
                                }
                            } else {
                                current.add(normalized)
                            }
                            index++
                        }
                        out ?: value
                    } finally {
                        depth--
                        visitingContainers.remove(value)
                    }
                }
                is Map<*, *> -> {
                    if (visitingContainers.put(value, true) != null) return value
                    depth++
                    try {
                        var changed = false
                        for (v in value.values) {
                            if (normalize(v) !== v) {
                                changed = true
                                break
                            }
                        }
                        if (!changed) {
                            value
                        } else {
                            val out = LinkedHashMap<Any?, Any?>(value.size)
                            for ((k, v) in value) out[k] = normalize(v)
                            out
                        }
                    } finally {
                        depth--
                        visitingContainers.remove(value)
                    }
                }
                else -> value
            }
        }
    }

    private class StablePureArrow(
        val node: RikkaExpr.Arrow,
        private val captured: RikkaScope,
        private val host: RikkaEvalHost,
        private val freeNames: Set<String>,
    ) : PureArrow {
        private val ownBudget = StepBudget()
        private val nodeHash = node.hashCode()

        override fun call(args: List<Any?>): Any? {
            val active = activeBudget.get()
            if (active != null) return invokeWithBudget(args, active)
            activeBudget.set(ownBudget)
            return try {
                invokeWithBudget(args, ownBudget)
            } finally {
                activeBudget.remove()
            }
        }

        private fun invokeWithBudget(args: List<Any?>, budget: StepBudget): Any? {
            val env = EvalEnv(host, actionMode = false, budget = budget)
            return invokeArrow(node, captured, args, env)
        }

        fun snapshotIn(ctx: ArrowSnapshotContext): PureArrowDependencySnapshot {
            if (freeNames.isEmpty()) return PureArrowDependencySnapshot(node, emptyMap())
            val out = LinkedHashMap<String, Any?>(freeNames.size)
            for (name in freeNames) {
                val owner = captured.owner(name)
                val raw: Any? = if (owner != null) {
                    owner.read(name)
                } else {
                    val (found, value) = host.lookup(name)
                    if (found) value
                    else if (host.functions.containsKey(name)) HostFunctionDependency(name)
                    else UndefinedDependency
                }
                out[name] = ctx.normalize(raw)
            }
            return PureArrowDependencySnapshot(node, out)
        }

        private fun liveSnapshot(): PureArrowDependencySnapshot =
            ArrowSnapshotContext().snapshotRoot(this)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is StablePureArrow) return false
            if (node != other.node) return false
            return liveSnapshot() == other.liveSnapshot()
        }

        override fun hashCode(): Int = nodeHash
    }

    private class EvalEnv(
        val host: RikkaEvalHost,
        val actionMode: Boolean,
        val budget: StepBudget,
    ) {
        var actionActive = actionMode

        fun tick() {
            budget.tick()
        }
    }

    fun evaluate(expr: RikkaExpr, scope: RikkaScope, host: RikkaEvalHost): Any? =
        withSharedOrFreshBudget { budget ->
            val env = EvalEnv(host, actionMode = false, budget = budget)
            unwrapReturn(evalNode(expr, scope, env))
        }

    fun runAction(expr: RikkaExpr, scope: RikkaScope, host: RikkaEvalHost, eventValue: Any? = null): Any? =
        withSharedOrFreshBudget { budget ->
            val env = EvalEnv(host, actionMode = true, budget = budget)
            try {
                val res = if (expr is RikkaExpr.Block) evalBlock(expr.body, scope, env) else evalNode(expr, scope, env)
                if ((expr is RikkaExpr.Arrow || res is TemplateActionHandler) && res is SafeCallable) {
                    res.call(listOf(eventValue))
                } else {
                    unwrapReturn(res)
                }
            } finally {
                // A callback stored by a handler must not retain its authority during later renders.
                env.actionActive = false
            }
        }

    private fun unwrapReturn(v: Any?): Any? = if (v is ReturnBox) v.value else v

    private fun checkSize(v: Any?): Any? {
        if (v is String && v.length > MAX_STRING) throw ExprRuntimeError("Text is too long")
        if (v is List<*> && v.size > MAX_ARRAY) throw ExprRuntimeError("List is too long")
        return v
    }

    fun toDouble(v: Any?): Double = when (v) {
        is Double -> v
        is Int -> v.toDouble()
        is Long -> v.toDouble()
        is Float -> v.toDouble()
        is Number -> v.toDouble()
        is Boolean -> if (v) 1.0 else 0.0
        is String -> v.trim().let { if (it.isEmpty()) 0.0 else it.toDoubleOrNull() ?: Double.NaN }
        null -> 0.0
        else -> Double.NaN
    }

    fun isTruthy(v: Any?): Boolean = when (v) {
        null -> false
        is Boolean -> v
        is Number -> {
            val d = v.toDouble()
            d != 0.0 && !d.isNaN()
        }
        is String -> v.isNotEmpty()
        else -> true
    }

    fun formatNum(d: Double): String {
        if (!d.isFinite()) return ""
        val asLong = d.toLong()
        return if (d == asLong.toDouble() && abs(d) < 1e15) asLong.toString() else d.toString()
    }

    fun displayValue(v: Any?): String? = when (v) {
        null, is Boolean, is SafeCallable -> null
        is String -> v
        is Number -> {
            val d = v.toDouble()
            if (!d.isFinite()) null else formatNum(d)
        }
        is List<*> -> v.mapNotNull { displayValue(it) }.joinToString(", ")
        else -> v.toString()
    }

    private fun jsToString(v: Any?): String = when (v) {
        null -> ""
        is String -> v
        is Boolean -> v.toString()
        is Number -> {
            val d = v.toDouble()
            when {
                d.isNaN() -> "NaN"
                d.isInfinite() -> if (d > 0) "Infinity" else "-Infinity"
                else -> formatNum(d)
            }
        }
        is List<*> -> v.joinToString(",") { jsToString(it) }
        else -> v.toString()
    }

    private fun evalBlock(body: List<RikkaExpr>, scope: RikkaScope, env: EvalEnv): Any? {
        var last: Any? = null
        for (stmt in body) {
            last = evalNode(stmt, scope, env)
            if (last is ReturnBox) return last
        }
        return last
    }

    private fun bindPattern(pat: RikkaPattern, value: Any?, scope: RikkaScope, alias: Alias? = null) {
        when (pat) {
            is RikkaPattern.Ident -> scope.declare(pat.name, value, alias)
            is RikkaPattern.ObjectPattern -> pat.names.forEach { key ->
                val propAlias = alias?.let {
                    Alias(it.scope, RikkaExpr.Member(it.expr, key, null, computed = false, optional = false))
                }
                scope.declare(key, getMember(value, key), propAlias)
            }
            is RikkaPattern.ArrayPattern -> pat.names.forEachIndexed { idx, name ->
                val elemAlias = alias?.let {
                    Alias(it.scope, RikkaExpr.Member(it.expr, null, RikkaExpr.Literal(idx.toDouble()), computed = true, optional = false))
                }
                scope.declare(name, getMember(value, idx), elemAlias)
            }
        }
    }

    fun declarePattern(scope: RikkaScope, pat: RikkaPattern, value: Any?, alias: Alias? = null) {
        bindPattern(pat, value, scope, alias)
    }

    private fun getMember(target: Any?, key: Any?): Any? {
        if (target == null || key == null) return null
        val name = jsToString(key)
        if (name in FORBIDDEN_KEYS) return null
        return when (target) {
            is List<*> -> {
                if (name == "length") target.size.toDouble()
                else {
                    val idx = toDouble(key)
                    if (idx.isFinite() && idx == floor(idx)) target.getOrNull(idx.toInt()) else null
                }
            }
            is String -> {
                if (name == "length") target.length.toDouble()
                else {
                    val idx = toDouble(key)
                    if (idx.isFinite() && idx == floor(idx)) target.getOrNull(idx.toInt())?.toString() else null
                }
            }
            is Map<*, *> -> target[name]
            else -> null
        }
    }

    private fun assignTo(target: RikkaExpr, value: Any?, scope: RikkaScope, env: EvalEnv) {
        if (!env.actionMode) {
            throw ExprRuntimeError("State can only change from an event handler")
        }
        when (target) {
            is RikkaExpr.Ident -> {
                val local = scope.owner(target.name)
                if (local != null) {
                    val alias = local.aliasOf(target.name)
                    local.write(target.name, value)
                    if (alias != null) assignTo(alias.expr, value, alias.scope, env)
                    return
                }
                if (env.host.isComputed(target.name)) {
                    env.host.warn("\"${target.name}\" is computed and can't be assigned")
                    return
                }
                env.host.assign(target.name, value)
            }
            is RikkaExpr.Member -> {
                val container = evalNode(target.obj, scope, env)
                val key = if (target.computed && target.propExpr != null) {
                    evalNode(target.propExpr, scope, env)
                } else {
                    target.propName
                }
                val keyStr = jsToString(key)
                if (keyStr in FORBIDDEN_KEYS) return
                when (container) {
                    is List<*> -> {
                        val idx = toDouble(key).toInt()
                        if (idx in container.indices) {
                            val copy = container.toMutableList()
                            copy[idx] = value
                            assignTo(target.obj, copy.toList(), scope, env)
                        }
                    }
                    is Map<*, *> -> {
                        val copy = LinkedHashMap<String, Any?>()
                        container.forEach { (k, v) -> if (k != null) copy[k.toString()] = v }
                        copy[keyStr] = value
                        assignTo(target.obj, copy, scope, env)
                    }
                }
            }
            else -> throw ExprRuntimeError("Invalid assignment target")
        }
    }

    private fun evalArgs(args: List<RikkaArg>, scope: RikkaScope, env: EvalEnv): List<Any?> {
        val out = mutableListOf<Any?>()
        for (a in args) {
            when (a) {
                is RikkaArg.Value -> out.add(evalNode(a.expr, scope, env))
                is RikkaArg.Spread -> {
                    val v = evalNode(a.arg, scope, env)
                    if (v is List<*>) out.addAll(v)
                }
            }
        }
        return out
    }

    private fun evalNode(node: RikkaExpr, scope: RikkaScope, env: EvalEnv): Any? {
        env.tick()
        return when (node) {
            is RikkaExpr.Literal -> node.value
            is RikkaExpr.Ident -> {
                val owner = scope.owner(node.name)
                if (owner != null) return owner.read(node.name)
                val (found, value) = env.host.lookup(node.name)
                if (found) return value
                if (env.host.functions.containsKey(node.name)) return env.host.functions[node.name]
                if (env.actionMode) env.host.actions[node.name]?.let { action ->
                    return SafeCallable { args -> if (env.actionActive) action.call(args) else null }
                }
                env.host.warn("\"${node.name}\" is not defined")
                null
            }
            is RikkaExpr.Member -> {
                val obj = evalNode(node.obj, scope, env)
                if (obj == null) return null
                val key = if (node.computed && node.propExpr != null) {
                    evalNode(node.propExpr, scope, env)
                } else {
                    node.propName
                }
                getMember(obj, key)
            }
            is RikkaExpr.ArrayLit -> {
                val out = mutableListOf<Any?>()
                for (item in node.items) {
                    when (item) {
                        is RikkaArg.Value -> out.add(evalNode(item.expr, scope, env))
                        is RikkaArg.Spread -> {
                            val v = evalNode(item.arg, scope, env)
                            if (v is List<*>) out.addAll(v)
                        }
                    }
                }
                checkSize(out.toList())
            }
            is RikkaExpr.ObjectLit -> {
                val map = LinkedHashMap<String, Any?>()
                for (prop in node.props) {
                    when (prop) {
                        is RikkaObjProp.Spread -> {
                            val v = evalNode(prop.arg, scope, env)
                            if (v is Map<*, *>) {
                                v.forEach { (k, mv) ->
                                    val ks = k?.toString()
                                    if (ks != null && ks !in FORBIDDEN_KEYS) map[ks] = mv
                                }
                            }
                        }
                        is RikkaObjProp.Prop -> {
                            val key = if (prop.computed && prop.keyExpr != null) {
                                jsToString(evalNode(prop.keyExpr, scope, env))
                            } else {
                                prop.key.orEmpty()
                            }
                            if (key !in FORBIDDEN_KEYS) {
                                map[key] = evalNode(prop.value, scope, env)
                            }
                        }
                    }
                }
                map
            }
            is RikkaExpr.TemplateStr -> {
                val sb = StringBuilder()
                for (i in node.quasis.indices) {
                    sb.append(node.quasis[i])
                    if (i < node.exprs.size) {
                        val v = evalNode(node.exprs[i], scope, env)
                        sb.append(displayValue(v) ?: if (v is Boolean) v.toString() else "")
                    }
                }
                checkSize(sb.toString())
            }
            is RikkaExpr.Call -> evalCall(node, scope, env)
            is RikkaExpr.Unary -> {
                val v = evalNode(node.arg, scope, env)
                when (node.op) {
                    "!" -> !isTruthy(v)
                    "-" -> -toDouble(v)
                    "+" -> toDouble(v)
                    "typeof" -> when (v) {
                        null -> "undefined"
                        is Boolean -> "boolean"
                        is Number -> "number"
                        is String -> "string"
                        is SafeCallable -> "function"
                        else -> "object"
                    }
                    "await" -> v
                    else -> null
                }
            }
            is RikkaExpr.Binary -> evalBinary(node.op, evalNode(node.left, scope, env), evalNode(node.right, scope, env))
            is RikkaExpr.Logical -> {
                val left = evalNode(node.left, scope, env)
                when (node.op) {
                    "&&" -> if (isTruthy(left)) evalNode(node.right, scope, env) else left
                    "||" -> if (isTruthy(left)) left else evalNode(node.right, scope, env)
                    "??" -> left ?: evalNode(node.right, scope, env)
                    else -> null
                }
            }
            is RikkaExpr.Cond -> if (isTruthy(evalNode(node.test, scope, env))) {
                evalNode(node.thenBranch, scope, env)
            } else {
                evalNode(node.elseBranch, scope, env)
            }
            is RikkaExpr.Arrow -> {
                val captured = scope
                if (env.actionMode) {
                    SafeCallable { args ->
                        if (!env.actionActive) null else invokeArrow(node, captured, args, env)
                    }
                } else {
                    StablePureArrow(node, captured, env.host, freeIdentifiers(node))
                }
            }
            is RikkaExpr.Assign -> {
                when (node.op) {
                    "&&=" -> {
                        val current = evalNode(node.target, scope, env)
                        if (!isTruthy(current)) current
                        else {
                            val nextVal = evalNode(node.value, scope, env)
                            assignTo(node.target, nextVal, scope, env)
                            nextVal
                        }
                    }
                    "||=" -> {
                        val current = evalNode(node.target, scope, env)
                        if (isTruthy(current)) current
                        else {
                            val nextVal = evalNode(node.value, scope, env)
                            assignTo(node.target, nextVal, scope, env)
                            nextVal
                        }
                    }
                    "??=" -> {
                        val current = evalNode(node.target, scope, env)
                        if (current != null) current
                        else {
                            val nextVal = evalNode(node.value, scope, env)
                            assignTo(node.target, nextVal, scope, env)
                            nextVal
                        }
                    }
                    "=" -> {
                        val nextVal = evalNode(node.value, scope, env)
                        assignTo(node.target, nextVal, scope, env)
                        nextVal
                    }
                    else -> {
                        val current = evalNode(node.target, scope, env)
                        val rhs = evalNode(node.value, scope, env)
                        val nextVal = evalBinary(node.op.dropLast(1), current, rhs)
                        assignTo(node.target, nextVal, scope, env)
                        nextVal
                    }
                }
            }
            is RikkaExpr.Update -> {
                val cur = toDouble(evalNode(node.target, scope, env))
                val next = if (node.op == "++") cur + 1.0 else cur - 1.0
                assignTo(node.target, next, scope, env)
                if (node.prefix) next else cur
            }
            is RikkaExpr.Block -> evalBlock(node.body, scope.child(), env)
            is RikkaExpr.IfStmt -> {
                if (isTruthy(evalNode(node.test, scope, env))) evalNode(node.thenBranch, scope, env)
                else node.elseBranch?.let { evalNode(it, scope, env) }
            }
            is RikkaExpr.ReturnStmt -> ReturnBox(node.arg?.let { evalNode(it, scope, env) })
            is RikkaExpr.LetStmt -> {
                bindPattern(node.pattern, node.init?.let { evalNode(it, scope, env) }, scope)
                null
            }
        }
    }

    private fun invokeArrow(
        node: RikkaExpr.Arrow,
        captured: RikkaScope,
        args: List<Any?>,
        env: EvalEnv,
    ): Any? {
        if (env.actionMode && !env.actionActive) return null
        val depth = arrowCallDepth.get() ?: 0
        if (depth >= MAX_DEPTH) throw ExprRuntimeError("Too much recursion")
        arrowCallDepth.set(depth + 1)
        try {
            val inner = captured.child()
            node.params.forEachIndexed { idx, pat -> bindPattern(pat, args.getOrNull(idx), inner) }
            val res = if (node.body is RikkaExpr.Block) {
                evalBlock(node.body.body, inner, env)
            } else {
                evalNode(node.body, inner, env)
            }
            return unwrapReturn(res)
        } finally {
            if (depth == 0) arrowCallDepth.remove() else arrowCallDepth.set(depth)
        }
    }

    /**
     * Live dependency snapshot for memoization: arrows compare and key by their expression plus
     * the current values of free identifiers. This keeps a state-stored closure invalidating when
     * captured state/clock dependencies change, while unrelated state/timer ticks stay equal.
     */
    internal fun plotKeyValue(value: Any?): Any? = ArrowSnapshotContext().normalize(value)

    private fun patternNames(pattern: RikkaPattern): List<String> = when (pattern) {
        is RikkaPattern.Ident -> listOf(pattern.name)
        is RikkaPattern.ObjectPattern -> pattern.names
        is RikkaPattern.ArrayPattern -> pattern.names
    }

    private fun freeIdentifiers(expr: RikkaExpr): Set<String> {
        val out = LinkedHashSet<String>()
        fun walk(e: RikkaExpr, shadowed: Set<String>) {
            when (e) {
                is RikkaExpr.Literal -> {}
                is RikkaExpr.Ident -> if (e.name !in shadowed) out.add(e.name)
                is RikkaExpr.Member -> {
                    walk(e.obj, shadowed)
                    if (e.computed && e.propExpr != null) walk(e.propExpr, shadowed)
                }
                is RikkaExpr.Call -> {
                    walk(e.callee, shadowed)
                    e.args.forEach { arg ->
                        walk(if (arg is RikkaArg.Spread) arg.arg else (arg as RikkaArg.Value).expr, shadowed)
                    }
                }
                is RikkaExpr.Unary -> walk(e.arg, shadowed)
                is RikkaExpr.Binary -> {
                    walk(e.left, shadowed)
                    walk(e.right, shadowed)
                }
                is RikkaExpr.Logical -> {
                    walk(e.left, shadowed)
                    walk(e.right, shadowed)
                }
                is RikkaExpr.Cond -> {
                    walk(e.test, shadowed)
                    walk(e.thenBranch, shadowed)
                    walk(e.elseBranch, shadowed)
                }
                is RikkaExpr.ArrayLit -> e.items.forEach { arg ->
                    walk(if (arg is RikkaArg.Spread) arg.arg else (arg as RikkaArg.Value).expr, shadowed)
                }
                is RikkaExpr.ObjectLit -> e.props.forEach { prop ->
                    when (prop) {
                        is RikkaObjProp.Spread -> walk(prop.arg, shadowed)
                        is RikkaObjProp.Prop -> {
                            if (prop.computed && prop.keyExpr != null) walk(prop.keyExpr, shadowed)
                            walk(prop.value, shadowed)
                        }
                    }
                }
                is RikkaExpr.TemplateStr -> e.exprs.forEach { walk(it, shadowed) }
                is RikkaExpr.Arrow -> {
                    val next = shadowed.toMutableSet()
                    e.params.forEach { next.addAll(patternNames(it)) }
                    walk(e.body, next)
                }
                is RikkaExpr.Block -> {
                    val next = shadowed.toMutableSet()
                    e.body.forEach { stmt ->
                        if (stmt is RikkaExpr.LetStmt) {
                            stmt.init?.let { walk(it, next) }
                            next.addAll(patternNames(stmt.pattern))
                        } else {
                            walk(stmt, next)
                        }
                    }
                }
                is RikkaExpr.IfStmt -> {
                    walk(e.test, shadowed)
                    walk(e.thenBranch, shadowed)
                    e.elseBranch?.let { walk(it, shadowed) }
                }
                is RikkaExpr.ReturnStmt -> e.arg?.let { walk(it, shadowed) }
                is RikkaExpr.Assign -> {
                    walk(e.target, shadowed)
                    walk(e.value, shadowed)
                }
                is RikkaExpr.Update -> walk(e.target, shadowed)
                is RikkaExpr.LetStmt -> e.init?.let { walk(it, shadowed) }
            }
        }
        walk(expr, emptySet())
        return out
    }

    private fun evalCall(node: RikkaExpr.Call, scope: RikkaScope, env: EvalEnv): Any? {
        val callee = node.callee
        if (callee is RikkaExpr.Member) {
            val target = evalNode(callee.obj, scope, env)
            if (target == null) return null
            val key = if (callee.computed && callee.propExpr != null) {
                jsToString(evalNode(callee.propExpr, scope, env))
            } else {
                callee.propName.orEmpty()
            }
            if (key in FORBIDDEN_KEYS) throw ExprRuntimeError("\"$key\" is not allowed")
            val args = evalArgs(node.args, scope, env)
            if (target is List<*> && key in MUTATORS) {
                if (!env.actionMode) throw ExprRuntimeError("$key() can only run from an event handler")
                val copy = target.toMutableList()
                val result: Any? = when (key) {
                    "push" -> {
                        copy.addAll(args)
                        copy.size.toDouble()
                    }
                    "pop" -> if (copy.isNotEmpty()) copy.removeAt(copy.lastIndex) else null
                    "shift" -> if (copy.isNotEmpty()) copy.removeAt(0) else null
                    "unshift" -> {
                        copy.addAll(0, args)
                        copy.size.toDouble()
                    }
                    "splice" -> {
                        val startRaw = toDouble(args.getOrNull(0)).toInt()
                        val start = if (startRaw < 0) max(0, copy.size + startRaw) else min(copy.size, startRaw)
                        val deleteCount = if (args.size >= 2) toDouble(args[1]).toInt().coerceIn(0, copy.size - start) else copy.size - start
                        val removed = mutableListOf<Any?>()
                        repeat(deleteCount) { removed.add(copy.removeAt(start)) }
                        if (args.size > 2) copy.addAll(start, args.drop(2))
                        removed.toList()
                    }
                    else -> null
                }
                checkSize(copy)
                assignTo(callee.obj, copy.toList(), scope, env)
                return result
            }
            invokeMethod(target, key, args)?.let { return checkSize(it.value) }
            val member = getMember(target, key)
            if (member == null && (node.optional || callee.optional)) return null
            if (member is SafeCallable) return member.call(args)
            throw ExprRuntimeError("$key is not a function")
        }
        val fn = evalNode(callee, scope, env)
        if (fn == null && node.optional) return null
        val args = evalArgs(node.args, scope, env)
        if (fn is SafeCallable) return fn.call(args)
        val label = if (callee is RikkaExpr.Ident) callee.name else "value"
        throw ExprRuntimeError("$label is not a function")
    }

    private data class MethodResult(val value: Any?)

    private fun requireFn(v: Any?, method: String): SafeCallable =
        v as? SafeCallable ?: throw ExprRuntimeError("$method needs a function")

    private fun invokeMethod(target: Any, key: String, args: List<Any?>): MethodResult? {
        when (target) {
            is List<*> -> {
                val res: Any? = when (key) {
                    "map" -> {
                        val fn = requireFn(args.getOrNull(0), "map")
                        target.mapIndexed { i, it -> fn.call(listOf(it, i.toDouble(), target)) }
                    }
                    "filter" -> {
                        val fn = requireFn(args.getOrNull(0), "filter")
                        target.filterIndexed { i, it -> isTruthy(fn.call(listOf(it, i.toDouble(), target))) }
                    }
                    "find" -> {
                        val fn = requireFn(args.getOrNull(0), "find")
                        target.withIndex().firstOrNull { (i, it) -> isTruthy(fn.call(listOf(it, i.toDouble(), target))) }?.value
                    }
                    "findIndex" -> {
                        val fn = requireFn(args.getOrNull(0), "findIndex")
                        target.withIndex().indexOfFirst { (i, it) -> isTruthy(fn.call(listOf(it, i.toDouble(), target))) }.toDouble()
                    }
                    "some" -> {
                        val fn = requireFn(args.getOrNull(0), "some")
                        target.withIndex().any { (i, it) -> isTruthy(fn.call(listOf(it, i.toDouble(), target))) }
                    }
                    "every" -> {
                        val fn = requireFn(args.getOrNull(0), "every")
                        target.withIndex().all { (i, it) -> isTruthy(fn.call(listOf(it, i.toDouble(), target))) }
                    }
                    "forEach" -> {
                        val fn = requireFn(args.getOrNull(0), "forEach")
                        target.forEachIndexed { i, it -> fn.call(listOf(it, i.toDouble(), target)) }
                        null
                    }
                    "flatMap" -> {
                        val fn = requireFn(args.getOrNull(0), "flatMap")
                        target.flatMapIndexed { i, it ->
                            val r = fn.call(listOf(it, i.toDouble(), target))
                            if (r is List<*>) r else listOf(r)
                        }
                    }
                    "reduce" -> {
                        val fn = requireFn(args.getOrNull(0), "reduce")
                        if (args.size >= 2) {
                            var acc = args[1]
                            target.forEachIndexed { i, it -> acc = fn.call(listOf(acc, it, i.toDouble())) }
                            acc
                        } else {
                            if (target.isEmpty()) null
                            else {
                                var acc = target[0]
                                for (i in 1 until target.size) acc = fn.call(listOf(acc, target[i], i.toDouble()))
                                acc
                            }
                        }
                    }
                    "includes" -> target.any { looseEqual(it, args.getOrNull(0)) || strictEqual(it, args.getOrNull(0)) }
                    "indexOf" -> target.indexOfFirst { strictEqual(it, args.getOrNull(0)) }.toDouble()
                    "slice" -> {
                        val len = target.size
                        val sRaw = if (args.isNotEmpty() && args[0] != null) toDouble(args[0]).toInt() else 0
                        val eRaw = if (args.size >= 2 && args[1] != null) toDouble(args[1]).toInt() else len
                        val s = (if (sRaw < 0) len + sRaw else sRaw).coerceIn(0, len)
                        val e = (if (eRaw < 0) len + eRaw else eRaw).coerceIn(s, len)
                        target.subList(s, e).toList()
                    }
                    "concat" -> buildList {
                        addAll(target)
                        for (a in args) if (a is List<*>) addAll(a) else add(a)
                    }
                    "join" -> {
                        val sep = if (args.isEmpty() || args[0] == null) "," else jsToString(args[0])
                        target.joinToString(sep) { if (it == null) "" else jsToString(it) }
                    }
                    "flat" -> {
                        val depth = if (args.isEmpty()) 1 else toDouble(args[0]).toInt().coerceIn(0, 8)
                        flattenList(target, depth)
                    }
                    "at" -> {
                        val i = toDouble(args.getOrNull(0)).toInt()
                        val idx = if (i < 0) target.size + i else i
                        target.getOrNull(idx)
                    }
                    "with" -> {
                        val i = toDouble(args.getOrNull(0)).toInt()
                        val idx = if (i < 0) target.size + i else i
                        val copy = target.toMutableList()
                        if (idx in copy.indices) copy[idx] = args.getOrNull(1)
                        copy.toList()
                    }
                    "sort", "toSorted" -> {
                        val cmp = args.getOrNull(0) as? SafeCallable
                        if (cmp != null) {
                            RikkaUiOrdering.sortedWithSafely(target) { a, b ->
                                val result = toDouble(cmp.call(listOf(a, b)))
                                when {
                                    result.isNaN() || result == 0.0 -> 0
                                    result > 0.0 -> 1
                                    else -> -1
                                }
                            }
                        } else {
                            RikkaUiOrdering.sortedByKey(target) { it }
                        }
                    }
                    "reverse", "toReversed" -> target.reversed()
                    else -> return null
                }
                return MethodResult(res)
            }
            is String -> {
                val res: Any? = when (key) {
                    "toUpperCase" -> target.uppercase(Locale.ROOT)
                    "toLowerCase" -> target.lowercase(Locale.ROOT)
                    "trim" -> target.trim()
                    "trimStart" -> target.trimStart()
                    "trimEnd" -> target.trimEnd()
                    "split" -> {
                        val sep = args.getOrNull(0)?.let { jsToString(it) }
                        if (sep == null) listOf(target)
                        else if (sep.isEmpty()) target.map { it.toString() }
                        else {
                            val parts = target.split(sep)
                            val lim = args.getOrNull(1)?.let { toDouble(it).toInt().coerceAtLeast(0) }
                            if (lim != null) parts.take(lim) else parts
                        }
                    }
                    "includes" -> target.contains(jsToString(args.getOrNull(0)))
                    "startsWith" -> target.startsWith(jsToString(args.getOrNull(0)))
                    "endsWith" -> target.endsWith(jsToString(args.getOrNull(0)))
                    "indexOf" -> target.indexOf(jsToString(args.getOrNull(0))).toDouble()
                    "lastIndexOf" -> target.lastIndexOf(jsToString(args.getOrNull(0))).toDouble()
                    "slice" -> {
                        val len = target.length
                        val sRaw = if (args.isNotEmpty() && args[0] != null) toDouble(args[0]).toInt() else 0
                        val eRaw = if (args.size >= 2 && args[1] != null) toDouble(args[1]).toInt() else len
                        val s = (if (sRaw < 0) len + sRaw else sRaw).coerceIn(0, len)
                        val e = (if (eRaw < 0) len + eRaw else eRaw).coerceIn(s, len)
                        target.substring(s, e)
                    }
                    "substring" -> {
                        val len = target.length
                        val a = toDouble(args.getOrNull(0)).toInt().coerceIn(0, len)
                        val b = if (args.size >= 2 && args[1] != null) toDouble(args[1]).toInt().coerceIn(0, len) else len
                        target.substring(min(a, b), max(a, b))
                    }
                    "replace" -> target.replaceFirst(jsToString(args.getOrNull(0)), jsToString(args.getOrNull(1)))
                    "replaceAll" -> target.replace(jsToString(args.getOrNull(0)), jsToString(args.getOrNull(1)))
                    "padStart" -> {
                        val len = toDouble(args.getOrNull(0)).toInt().coerceIn(0, 1000)
                        val fill = args.getOrNull(1)?.let { jsToString(it) }?.firstOrNull() ?: ' '
                        target.padStart(len, fill)
                    }
                    "padEnd" -> {
                        val len = toDouble(args.getOrNull(0)).toInt().coerceIn(0, 1000)
                        val fill = args.getOrNull(1)?.let { jsToString(it) }?.firstOrNull() ?: ' '
                        target.padEnd(len, fill)
                    }
                    "repeat" -> {
                        val times = floor(toDouble(args.getOrNull(0))).toInt().coerceAtLeast(0)
                        if (times.toLong() * target.length > MAX_STRING) throw ExprRuntimeError("Text is too long")
                        target.repeat(times)
                    }
                    "charAt" -> target.getOrNull(toDouble(args.getOrNull(0)).toInt())?.toString().orEmpty()
                    "at" -> {
                        val i = toDouble(args.getOrNull(0)).toInt()
                        target.getOrNull(if (i < 0) target.length + i else i)?.toString()
                    }
                    "concat" -> target + args.joinToString("") { jsToString(it) }
                    else -> return null
                }
                return MethodResult(res)
            }
            is Number -> {
                val d = target.toDouble()
                val res: Any? = when (key) {
                    "toFixed" -> {
                        val digits = toDouble(args.getOrNull(0) ?: 0).toInt().coerceIn(0, 20)
                        if (!d.isFinite()) d.toString() else String.format(Locale.US, "%.${digits}f", d)
                    }
                    "toPrecision" -> {
                        if (args.isEmpty()) formatNum(d)
                        else {
                            val sig = toDouble(args[0]).toInt().coerceIn(1, 21)
                            if (!d.isFinite()) d.toString() else String.format(Locale.US, "%.${sig}g", d)
                        }
                    }
                    "toString" -> formatNum(d)
                    "toLocaleString" -> if (!d.isFinite()) "" else DecimalFormat("#,##0.##").format(d)
                    else -> return null
                }
                return MethodResult(res)
            }
            else -> return null
        }
    }

    private fun flattenList(list: List<*>, depth: Int): List<Any?> {
        if (depth <= 0) return list.toList()
        val out = mutableListOf<Any?>()
        for (item in list) {
            if (item is List<*>) out.addAll(flattenList(item, depth - 1)) else out.add(item)
        }
        return out
    }

    private fun strictEqual(a: Any?, b: Any?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        if (a is Number && b is Number) return a.toDouble() == b.toDouble()
        return a == b
    }

    private fun looseEqual(a: Any?, b: Any?): Boolean {
        if (strictEqual(a, b)) return true
        if (a == null && b == null) return true
        if (a == null || b == null) return false
        if ((a is Number && b is String) || (a is String && b is Number)) {
            val da = toDouble(a)
            val db = toDouble(b)
            return !da.isNaN() && !db.isNaN() && da == db
        }
        return false
    }

    private fun evalBinary(op: String, left: Any?, right: Any?): Any? = when (op) {
        "+" -> {
            if (left is String || right is String) checkSize(jsToString(left) + jsToString(right))
            else toDouble(left) + toDouble(right)
        }
        "-" -> toDouble(left) - toDouble(right)
        "*" -> toDouble(left) * toDouble(right)
        "/" -> toDouble(left) / toDouble(right)
        "%" -> toDouble(left) % toDouble(right)
        "**" -> toDouble(left).pow(toDouble(right))
        "===" -> strictEqual(left, right)
        "!==" -> !strictEqual(left, right)
        "==" -> looseEqual(left, right)
        "!=" -> !looseEqual(left, right)
        "<" -> if (left is String && right is String) left < right else toDouble(left) < toDouble(right)
        "<=" -> if (left is String && right is String) left <= right else toDouble(left) <= toDouble(right)
        ">" -> if (left is String && right is String) left > right else toDouble(left) > toDouble(right)
        ">=" -> if (left is String && right is String) left >= right else toDouble(left) >= toDouble(right)
        "in" -> when (right) {
            is Map<*, *> -> right.containsKey(jsToString(left))
            is List<*> -> toDouble(left).toInt() in right.indices
            else -> false
        }
        else -> null
    }

    // ===================== Builtin Functions & Namespaces =====================

    fun createBuiltins(): Map<String, Any?> {
        val mathNs: Map<String, Any?> = mapOf(
            "PI" to PI,
            "E" to kotlin.math.E,
            "abs" to SafeCallable { abs(toDouble(it.getOrNull(0))) },
            "round" to SafeCallable { round(toDouble(it.getOrNull(0))) },
            "floor" to SafeCallable { floor(toDouble(it.getOrNull(0))) },
            "ceil" to SafeCallable { ceil(toDouble(it.getOrNull(0))) },
            "trunc" to SafeCallable { truncate(toDouble(it.getOrNull(0))) },
            "sign" to SafeCallable { sign(toDouble(it.getOrNull(0))) },
            "sqrt" to SafeCallable { sqrt(toDouble(it.getOrNull(0))) },
            "pow" to SafeCallable { toDouble(it.getOrNull(0)).pow(toDouble(it.getOrNull(1))) },
            "sin" to SafeCallable { sin(toDouble(it.getOrNull(0))) },
            "cos" to SafeCallable { cos(toDouble(it.getOrNull(0))) },
            "tan" to SafeCallable { tan(toDouble(it.getOrNull(0))) },
            "asin" to SafeCallable { asin(toDouble(it.getOrNull(0))) },
            "acos" to SafeCallable { acos(toDouble(it.getOrNull(0))) },
            "atan" to SafeCallable { atan(toDouble(it.getOrNull(0))) },
            "atan2" to SafeCallable { atan2(toDouble(it.getOrNull(0)), toDouble(it.getOrNull(1))) },
            "log" to SafeCallable { ln(toDouble(it.getOrNull(0))) },
            "log10" to SafeCallable { log10(toDouble(it.getOrNull(0))) },
            "log2" to SafeCallable { log2(toDouble(it.getOrNull(0))) },
            "log1p" to SafeCallable { ln1p(toDouble(it.getOrNull(0))) },
            "exp" to SafeCallable { exp(toDouble(it.getOrNull(0))) },
            "expm1" to SafeCallable { expm1(toDouble(it.getOrNull(0))) },
            "cbrt" to SafeCallable { cbrt(toDouble(it.getOrNull(0))) },
            "sinh" to SafeCallable { sinh(toDouble(it.getOrNull(0))) },
            "cosh" to SafeCallable { cosh(toDouble(it.getOrNull(0))) },
            "tanh" to SafeCallable { tanh(toDouble(it.getOrNull(0))) },
            "hypot" to SafeCallable { args ->
                var acc = 0.0
                for (a in args) acc = hypot(acc, toDouble(a))
                acc
            },
            "min" to SafeCallable { args ->
                if (args.isEmpty()) Double.POSITIVE_INFINITY
                else args.minOf { toDouble(it) }
            },
            "max" to SafeCallable { args ->
                if (args.isEmpty()) Double.NEGATIVE_INFINITY
                else args.maxOf { toDouble(it) }
            },
        )

        val objectNs: Map<String, Any?> = mapOf(
            "keys" to SafeCallable { args -> (args.getOrNull(0) as? Map<*, *>)?.keys?.map { it.toString() } ?: emptyList<String>() },
            "values" to SafeCallable { args -> (args.getOrNull(0) as? Map<*, *>)?.values?.toList() ?: emptyList<Any?>() },
            "entries" to SafeCallable { args ->
                (args.getOrNull(0) as? Map<*, *>)?.entries?.map { listOf(it.key?.toString(), it.value) } ?: emptyList<Any?>()
            },
        )

        val arrayNs: Map<String, Any?> = mapOf(
            "isArray" to SafeCallable { args -> args.getOrNull(0) is List<*> },
        )

        fun numbersFrom(args: List<Any?>): List<Double> {
            val flat = if (args.size == 1 && args[0] is List<*>) args[0] as List<*> else args
            return flat.map { toDouble(it) }.filter { it.isFinite() }
        }

        fun pickBy(item: Any?, selector: Any?): Any? = when (selector) {
            is SafeCallable -> selector.call(listOf(item))
            is String -> getMember(item, selector)
            else -> item
        }

        return mapOf(
            "Math" to mathNs,
            "Object" to objectNs,
            "Array" to arrayNs,
            "Number" to SafeCallable { args -> toDouble(args.getOrNull(0)) },
            "String" to SafeCallable { args -> jsToString(args.getOrNull(0)) },
            "Boolean" to SafeCallable { args -> isTruthy(args.getOrNull(0)) },
            "parseInt" to SafeCallable { args ->
                val raw = jsToString(args.getOrNull(0)).trimStart()
                if (raw.isEmpty()) return@SafeCallable Double.NaN
                var idx = 0
                val sign = when (raw[0]) {
                    '-' -> { idx++; -1.0 }
                    '+' -> { idx++; 1.0 }
                    else -> 1.0
                }
                val rawRadix = args.getOrNull(1)?.let {
                    val d = toDouble(it)
                    if (!d.isFinite()) 0 else d.toInt()
                } ?: 0
                var radix = rawRadix
                if (radix == 0) {
                    if (idx + 1 < raw.length && raw[idx] == '0' && (raw[idx + 1] == 'x' || raw[idx + 1] == 'X')) {
                        radix = 16
                        idx += 2
                    } else {
                        radix = 10
                    }
                } else {
                    if (radix !in 2..36) return@SafeCallable Double.NaN
                    if (radix == 16 && idx + 1 < raw.length && raw[idx] == '0' && (raw[idx + 1] == 'x' || raw[idx + 1] == 'X')) {
                        idx += 2
                    }
                }
                var acc = 0.0
                var digits = 0
                while (idx < raw.length) {
                    val c = raw[idx]
                    val d = when {
                        c in '0'..'9' -> c - '0'
                        c in 'a'..'z' -> 10 + (c - 'a')
                        c in 'A'..'Z' -> 10 + (c - 'A')
                        else -> -1
                    }
                    if (d < 0 || d >= radix) break
                    acc = acc * radix + d
                    digits++
                    idx++
                }
                if (digits == 0) Double.NaN else sign * acc
            },
            "parseFloat" to SafeCallable { args ->
                jsToString(args.getOrNull(0)).trim().toDoubleOrNull() ?: Double.NaN
            },
            "isNaN" to SafeCallable { args -> toDouble(args.getOrNull(0)).isNaN() },
            "isFinite" to SafeCallable { args -> toDouble(args.getOrNull(0)).isFinite() },
            "min" to SafeCallable { args -> numbersFrom(args).minOrNull() ?: 0.0 },
            "max" to SafeCallable { args -> numbersFrom(args).maxOrNull() ?: 0.0 },
            "sum" to SafeCallable { args -> numbersFrom(args).sum() },
            "avg" to SafeCallable { args ->
                val nums = numbersFrom(args)
                if (nums.isEmpty()) 0.0 else nums.sum() / nums.size
            },
            "round" to SafeCallable { args ->
                val v = toDouble(args.getOrNull(0))
                val d = args.getOrNull(1)?.let { toDouble(it).toInt().coerceIn(0, 10) } ?: 0
                if (!v.isFinite()) Double.NaN
                else if (d == 0) round(v)
                else {
                    val f = 10.0.pow(d)
                    round(v * f) / f
                }
            },
            "floor" to SafeCallable { floor(toDouble(it.getOrNull(0))) },
            "ceil" to SafeCallable { ceil(toDouble(it.getOrNull(0))) },
            "abs" to SafeCallable { abs(toDouble(it.getOrNull(0))) },
            "clamp" to SafeCallable { args ->
                val v = toDouble(args.getOrNull(0))
                val lo = toDouble(args.getOrNull(1))
                val hi = toDouble(args.getOrNull(2))
                if (lo <= hi) v.coerceIn(lo, hi) else v.coerceIn(hi, lo)
            },
            "lerp" to SafeCallable { args ->
                val a = toDouble(args.getOrNull(0))
                val b = toDouble(args.getOrNull(1))
                val t = toDouble(args.getOrNull(2))
                a + (b - a) * t
            },
            "inRange" to SafeCallable { args ->
                val v = toDouble(args.getOrNull(0))
                val pair = args.getOrNull(1) as? List<*>
                if (!v.isFinite() || pair == null || pair.size < 2) return@SafeCallable false
                val a = toDouble(pair[0])
                val b = toDouble(pair[1])
                if (!a.isFinite() || !b.isFinite()) return@SafeCallable false
                val lo = min(a, b)
                val hi = max(a, b)
                val bnd = normalizeIntervalBounds(args.getOrNull(2))
                val okLo = if (bnd.leftOpen) v > lo else v >= lo
                val okHi = if (bnd.rightOpen) v < hi else v <= hi
                okLo && okHi
            },
            "range" to SafeCallable { args ->
                val start: Int
                val end: Int
                val step: Int
                when (args.size) {
                    1 -> {
                        start = 0
                        end = toDouble(args[0]).toInt()
                        step = 1
                    }
                    else -> {
                        start = toDouble(args.getOrNull(0)).toInt()
                        end = toDouble(args.getOrNull(1)).toInt()
                        val rawStep = if (args.size >= 3) toDouble(args[2]).toInt() else if (start <= end) 1 else -1
                        step = if (rawStep == 0) 1 else rawStep
                    }
                }
                val out = mutableListOf<Double>()
                var cur = start
                while ((step > 0 && cur < end) || (step < 0 && cur > end)) {
                    out.add(cur.toDouble())
                    if (out.size >= MAX_ARRAY) break
                    cur += step
                }
                out.toList()
            },
            "num" to SafeCallable { args ->
                val v = toDouble(args.getOrNull(0))
                if (!v.isFinite()) "" else {
                    val d = args.getOrNull(1)?.let { toDouble(it).toInt().coerceIn(0, 6) }
                    if (d != null) {
                        val pattern = if (d == 0) "#,##0" else "#,##0." + "0".repeat(d)
                        DecimalFormat(pattern).format(v)
                    } else {
                        DecimalFormat("#,##0.##").format(v)
                    }
                }
            },
            "currency" to SafeCallable { args ->
                val v = toDouble(args.getOrNull(0))
                val sym = args.getOrNull(1)?.let { jsToString(it) } ?: "$"
                if (!v.isFinite()) "" else "$sym${DecimalFormat("#,##0.##").format(v)}"
            },
            "percent" to SafeCallable { args ->
                val ratio = toDouble(args.getOrNull(0))
                val d = args.getOrNull(1)?.let { toDouble(it).toInt().coerceIn(0, 4) } ?: 0
                if (!ratio.isFinite()) "" else String.format(Locale.US, "%.${d}f%%", ratio * 100.0)
            },
            "compact" to SafeCallable { args ->
                val v = toDouble(args.getOrNull(0))
                if (!v.isFinite()) "" else {
                    val a = abs(v)
                    when {
                        a >= 1e9 -> String.format(Locale.US, "%.1fB", v / 1e9)
                        a >= 1e6 -> String.format(Locale.US, "%.1fM", v / 1e6)
                        a >= 1e3 -> String.format(Locale.US, "%.1fK", v / 1e3)
                        else -> formatNum(v)
                    }
                }
            },
            "signed" to SafeCallable { args ->
                val v = toDouble(args.getOrNull(0))
                if (!v.isFinite()) "" else if (v > 0) "+${formatNum(v)}" else formatNum(v)
            },
            "plural" to SafeCallable { args ->
                val n = toDouble(args.getOrNull(0))
                val one = jsToString(args.getOrNull(1))
                val many = jsToString(args.getOrNull(2))
                if (n == 1.0) one else many
            },
            "sortBy" to SafeCallable { args ->
                val list = args.getOrNull(0) as? List<*> ?: return@SafeCallable emptyList<Any?>()
                val sel = args.getOrNull(1)
                val desc = args.getOrNull(2)?.let { jsToString(it).equals("desc", ignoreCase = true) } == true
                RikkaUiOrdering.sortedByKey(list, descending = desc) { pickBy(it, sel) }
            },
            "sumBy" to SafeCallable { args ->
                val list = args.getOrNull(0) as? List<*> ?: return@SafeCallable 0.0
                val sel = args.getOrNull(1)
                list.sumOf { toDouble(pickBy(it, sel)).let { d -> if (d.isFinite()) d else 0.0 } }
            },
            "unique" to SafeCallable { args ->
                val list = args.getOrNull(0) as? List<*> ?: return@SafeCallable emptyList<Any?>()
                list.distinct()
            },
            "without" to SafeCallable { args ->
                val list = args.getOrNull(0) as? List<*> ?: return@SafeCallable emptyList<Any?>()
                val target = args.getOrNull(1)
                list.filterNot { strictEqual(it, target) }
            },
            "toggle" to SafeCallable { args ->
                val list = args.getOrNull(0) as? List<*> ?: return@SafeCallable emptyList<Any?>()
                val item = args.getOrNull(1)
                if (list.any { strictEqual(it, item) }) list.filterNot { strictEqual(it, item) }
                else list + item
            },
            "chunk" to SafeCallable { args ->
                val list = args.getOrNull(0) as? List<*> ?: return@SafeCallable emptyList<Any?>()
                val size = toDouble(args.getOrNull(1)).roundToInt().coerceAtLeast(1)
                list.chunked(size)
            },
            "keys" to SafeCallable { args -> (args.getOrNull(0) as? Map<*, *>)?.keys?.map { it.toString() } ?: emptyList<String>() },
            "values" to SafeCallable { args -> (args.getOrNull(0) as? Map<*, *>)?.values?.toList() ?: emptyList<Any?>() },
            "entries" to SafeCallable { args ->
                (args.getOrNull(0) as? Map<*, *>)?.entries?.map { listOf(it.key?.toString(), it.value) } ?: emptyList<Any?>()
            },
        )
    }

    val BUILTIN_NAMES: Set<String> = createBuiltins().keys
}
