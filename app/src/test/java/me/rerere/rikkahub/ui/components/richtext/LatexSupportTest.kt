package me.rerere.rikkahub.ui.components.richtext

import com.hrm.latex.parser.LatexParser
import com.hrm.latex.parser.model.LatexNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatexSupportTest {

    private val parser = LatexParser()

    private fun LatexNode.collectAll(): List<LatexNode> =
        fold(mutableListOf()) { acc, node ->
            acc.add(node)
            acc
        }

    // -----------------------------------------------------------------------
    // 1. Real io.github.huarangmeng:latex-parser:1.9.1 AST verification
    // -----------------------------------------------------------------------

    @Test
    fun `latex-parser parses cancel, bcancel, and xcancel accents without errors`() {
        val result = parser.parseWithDiagnostics("""\cancel{x} + \bcancel{y} + \xcancel{z}""")
        assertTrue("Expected no parse errors, got: ${result.errors}", result.errors.isEmpty())

        val accents = result.document.collectAll().filterIsInstance<LatexNode.Accent>()
        val types = accents.map { it.accentType }.toSet()
        assertTrue(LatexNode.Accent.AccentType.CANCEL in types)
        assertTrue(LatexNode.Accent.AccentType.BCANCEL in types)
        assertTrue(LatexNode.Accent.AccentType.XCANCEL in types)
        assertTrue(result.document.collectAll().none { it is LatexNode.Error })
    }

    @Test
    fun `latex-parser parses tag and starred tag without errors`() {
        val numbered = parser.parseWithDiagnostics("""E = mc^2 \tag{1}""")
        assertTrue("Expected no parse errors, got: ${numbered.errors}", numbered.errors.isEmpty())
        val tagNode = numbered.document.collectAll().filterIsInstance<LatexNode.Tag>().single()
        assertFalse(tagNode.starred)

        val starred = parser.parseWithDiagnostics("""a + b \tag*{*}""")
        assertTrue("Expected no parse errors, got: ${starred.errors}", starred.errors.isEmpty())
        val starredTag = starred.document.collectAll().filterIsInstance<LatexNode.Tag>().single()
        assertTrue(starredTag.starred)
    }

    @Test
    fun `latex-parser parses chemical formulas, CJK text, and align environments without errors`() {
        val chem = parser.parseWithDiagnostics("""\ce{H2O}""")
        assertTrue("Expected no parse errors for \\ce, got: ${chem.errors}", chem.errors.isEmpty())
        val chemNodes = chem.document.collectAll()
        assertTrue("Expected subscript node for H2O", chemNodes.any { it is LatexNode.Subscript })
        assertTrue(chemNodes.none { it is LatexNode.Command && it.name == "ce" })

        val cjk = parser.parseWithDiagnostics("""\text{中文} + \alpha""")
        assertTrue("Expected no parse errors for CJK \\text, got: ${cjk.errors}", cjk.errors.isEmpty())
        val textModes = cjk.document.collectAll().filterIsInstance<LatexNode.TextMode>()
        assertTrue(
            "Expected TextMode containing 中文, got: $textModes",
            textModes.any { it.text.contains("中文") }
        )

        val aligned = parser.parseWithDiagnostics(
            """
            \begin{align}
            a &= b + c \\
            d &= e + f
            \end{align}
            """.trimIndent()
        )
        assertTrue("Expected no parse errors for align, got: ${aligned.errors}", aligned.errors.isEmpty())
        val alignedNode = aligned.document.collectAll().filterIsInstance<LatexNode.Aligned>().single()
        assertEquals(2, alignedNode.rows.size)
        assertEquals("align", alignedNode.envName)
    }

    // -----------------------------------------------------------------------
    // 2. processLatex delimiter stripping
    // -----------------------------------------------------------------------

    @Test
    fun `processLatex strips balanced math delimiters cleanly`() {
        assertEquals("x^2", processLatex("\$x^2\$"))
        assertEquals("E = mc^2", processLatex("\$\$E = mc^2\$\$"))
        assertEquals("a + b", processLatex("""\(a + b\)"""))
        assertEquals("""\frac{a}{b}""", processLatex("""\[\frac{a}{b}\]"""))
        assertEquals("x + y", processLatex("  x + y  "))
        assertEquals("""a \\ b""", processLatex("\$a \\\\ b\$"))
        assertEquals("\$", processLatex("\$"))
        assertEquals("\$\$", processLatex("\$\$"))
        assertEquals("""\$5\$""", processLatex("""\$5\$"""))
    }

    // -----------------------------------------------------------------------
    // 3. preprocessMarkdownLatex (shared by Markdown.kt and MarkdownNew.kt)
    // -----------------------------------------------------------------------

    @Test
    fun `preprocessMarkdownLatex converts paren and bracket delimiters and preserves align row breaks`() {
        val input = """
            Inline \(x^2 + 1\) and display:
            \[
            \begin{align}
            a &= b % comment to strip
            \\
            c &= 50\% + d
            \end{align}
            \]
        """.trimIndent()

        val output = preprocessMarkdownLatex(input)
        assertTrue("Expected inline math conversion", "\$x^2 + 1\$" in output)
        assertTrue(
            "Expected normalized block math preserving \\\\ and \\%, got: $output",
            """$$\begin{align} a &= b \\ c &= 50\% + d \end{align}$$""" in output
        )

        // Normalized align block must still parse into 2 rows with LatexParser
        val inner = processLatex("""$$\begin{align} a &= b \\ c &= 50\% + d \end{align}$$""")
        val parsed = parser.parseWithDiagnostics(inner)
        assertTrue(parsed.errors.isEmpty())
        val alignedNode = parsed.document.collectAll().filterIsInstance<LatexNode.Aligned>().single()
        assertEquals(2, alignedNode.rows.size)
    }

    @Test
    fun `preprocessMarkdownLatex preserves code blocks and inline code even after earlier replacements`() {
        val input = """
            First \(a + b\) shifts indices before code:
            `\[not_math\]` and `\(also_not_math\)`
            ```latex
            \(x\)
            \[y\]
            \begin{align}
            k &= 1
            \end{align}
            ```
            After code: \[z + 1\]
        """.trimIndent()

        val output = preprocessMarkdownLatex(input)
        assertTrue("\$a + b\$" in output)
        assertTrue("`\\[not_math\\]`" in output)
        assertTrue("`\\(also_not_math\\)`" in output)
        assertTrue("\\(x\\)\n\\[y\\]\n\\begin{align}" in output)
        assertTrue("\$\$z + 1\$\$" in output)
    }

    @Test
    fun `preprocessMarkdownLatex wraps bare display math environments without double wrapping`() {
        val bare = """
            Here is a derivation:
            \begin{align*}
            f(x) &= x^2 \\
            f'(x) &= 2x
            \end{align*}
            And an equation:
            \begin{equation}
            E = mc^2
            \end{equation}
        """.trimIndent()

        val output = preprocessMarkdownLatex(bare)
        assertTrue("""$$\begin{align*} f(x) &= x^2 \\ f'(x) &= 2x \end{align*}$$""" in output)
        assertTrue("""$$\begin{equation} E = mc^2 \end{equation}$$""" in output)

        // Already wrapped environment must not be double-wrapped
        val alreadyWrapped = """
            $$
            \begin{align}
            x &= 1 \\
            y &= 2
            \end{align}
            $$
        """.trimIndent()
        val wrappedOut = preprocessMarkdownLatex(alreadyWrapped)
        assertEquals("""$$\begin{align} x &= 1 \\ y &= 2 \end{align}$$""", wrappedOut)
    }

    @Test
    fun `preprocessMarkdownLatex does not let currency amounts swallow subsequent paren math`() {
        val input = """Costs $5 for \(x^2\) and $10 total."""
        val output = preprocessMarkdownLatex(input)
        assertEquals("""Costs $5 for ${'$'}x^2${'$'} and $10 total.""", output)
    }

    // -----------------------------------------------------------------------
    // 4. parseInlineMathSegments & mayContainLatex (for InlineMathText / Rikka-UI)
    // -----------------------------------------------------------------------

    @Test
    fun `mayContainLatex fast-paths plain text and detects all math delimiters`() {
        assertFalse(mayContainLatex("Plain title 123 (abc) [def]"))
        assertTrue(mayContainLatex("Value is \$x^2\$"))
        assertTrue(mayContainLatex("""Formula \(a + b\)"""))
        assertTrue(mayContainLatex("""Block \[E = mc^2\]"""))
    }

    @Test
    fun `parseInlineMathSegments handles inline, display, escaped dollar, currency, and code`() {
        assertEquals(
            listOf(
                MathSegment.Text("Area "),
                MathSegment.InlineMath("\$A = \\pi r^2\$", "A = \\pi r^2"),
                MathSegment.Text(" and "),
                MathSegment.InlineMath("""\(\alpha + \beta\)""", """\alpha + \beta"""),
            ),
            parseInlineMathSegments("""Area ${'$'}A = \pi r^2${'$'} and \(\alpha + \beta\)""")
        )

        assertEquals(
            listOf(
                MathSegment.DisplayMath("\$\$E = mc^2\$\$", "E = mc^2"),
                MathSegment.Text(" / "),
                MathSegment.DisplayMath("""\[\frac{1}{2}\]""", """\frac{1}{2}"""),
            ),
            parseInlineMathSegments("""${'$'}${'$'}E = mc^2${'$'}${'$'} / \[\frac{1}{2}\]""")
        )

        // Escaped \$ renders as literal $ and does not open math
        assertEquals(
            listOf(
                MathSegment.Text("Price \$5 and "),
                MathSegment.InlineMath("\$x^2\$", "x^2"),
            ),
            parseInlineMathSegments("""Price \$5 and ${'$'}x^2${'$'}""")
        )

        // Currency amounts stay plain text
        assertEquals(
            listOf(MathSegment.Text("Costs \$5 to \$10 (\$5/\$10)")),
            parseInlineMathSegments("Costs \$5 to \$10 (\$5/\$10)")
        )

        // Currency before actual inline math does not absorb the math
        assertEquals(
            listOf(
                MathSegment.Text("Costs \$5 and "),
                MathSegment.InlineMath("\$x\$", "x"),
            ),
            parseInlineMathSegments("Costs \$5 and \$x\$")
        )

        // Inline code spans and fenced code blocks stay plain text
        val codeText = "Use `\$x^2\$` or:\n```\n\$\$y\$\$\n```\nDone."
        assertEquals(
            listOf(MathSegment.Text(codeText)),
            parseInlineMathSegments(codeText)
        )
    }
}
