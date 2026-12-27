package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RikkaUiLatexAttrTest {

    private fun evalElementAttrs(source: String): Map<String, Any?> {
        val doc = RikkaUiParser.parse(source)
        val surface = RikkaUiSurface()
        surface.update(doc)
        val expanded = RikkaUiExpansion(surface).expand(doc.children)!!
        val element = expanded.filterIsInstance<RikkaNode.ElementNode>().last()
        return element.attrs.associate { attr ->
            attr.name to surface.evalAttr(attr.value, surface.rootScope)
        }
    }

    @Test
    fun `quoted attributes preserve LaTeX braces across dollar, double-dollar, paren, and bracket math`() {
        val doc = RikkaUiParser.parse(
            """
            <MetricRow
                label="${'$'}\frac{a}{b}${'$'}"
                value="${'$'}x^{10}${'$'}"
                sub="set ${'$'}\{1, 2, 3\}${'$'}"
            />
            """.trimIndent()
        )
        val el = doc.children.filterIsInstance<RikkaNode.ElementNode>().single()
        val attrMap = el.attrs.associateBy { it.name }

        assertTrue(attrMap["label"]?.value is RikkaAttrValue.Static)
        assertTrue(attrMap["value"]?.value is RikkaAttrValue.Static)
        assertTrue(attrMap["sub"]?.value is RikkaAttrValue.Static)

        assertEquals("""${'$'}\frac{a}{b}${'$'}""", (attrMap["label"]!!.value as RikkaAttrValue.Static).value)
        assertEquals("""${'$'}x^{10}${'$'}""", (attrMap["value"]!!.value as RikkaAttrValue.Static).value)
        assertEquals("""set ${'$'}\{1, 2, 3\}${'$'}""", (attrMap["sub"]!!.value as RikkaAttrValue.Static).value)

        val alt = evalElementAttrs(
            """
            <MetricRow
                label="\(\cancel{x} + \ce{H2O}\)"
                value="${'$'}${'$'}\sum_{i=1}^{n} i${'$'}${'$'}"
                sub="\[E = mc^2 \tag{1}\]"
            />
            """.trimIndent()
        )
        assertEquals("""\(\cancel{x} + \ce{H2O}\)""", alt["label"])
        assertEquals("""${'$'}${'$'}\sum_{i=1}^{n} i${'$'}${'$'}""", alt["value"])
        assertEquals("""\[E = mc^2 \tag{1}\]""", alt["sub"])
    }

    @Test
    fun `quoted attributes still interpolate dynamic expressions outside math and alongside currency`() {
        val evaluated = evalElementAttrs(
            """
            <state result={42} name="Widget" price={50} total={100} />
            <MetricRow
                label="${'$'}\frac{a}{b}${'$'} = {result}"
                value="Cost: ${'$'}50 for {name}"
                sub="${'$'}{price}/${'$'}{total} (${'$'}50 to ${'$'}100 for {name})"
            />
            """.trimIndent()
        )
        assertEquals("""${'$'}\frac{a}{b}${'$'} = 42""", evaluated["label"])
        assertEquals("Cost: \$50 for Widget", evaluated["value"])
        assertEquals("\$50/\$100 (\$50 to \$100 for Widget)", evaluated["sub"])
    }

    @Test
    fun `adjacent currency attributes do not bleed across closing quotes`() {
        val evaluated = evalElementAttrs(
            """<MetricRow label="${'$'}50" value="${'$'}100" />"""
        )
        assertEquals("\$50", evaluated["label"])
        assertEquals("\$100", evaluated["value"])
    }
}
