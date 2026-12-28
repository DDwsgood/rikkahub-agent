package me.rerere.rikkahub.ui.components.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DecimalInputParsingTest {
    @Test
    fun `comma and dot are both accepted as decimal separators`() {
        assertEquals(0.7f, parseDecimalOrNull("0,7")!!, 0f)
        assertEquals(0.7f, parseDecimalOrNull("0.7")!!, 0f)
        assertEquals(1.234f, parseDecimalOrNull("1,234")!!, 0f)
        assertEquals(-0.5f, parseDecimalOrNull("-0,5")!!, 0f)
        assertEquals(0.5f, parseDecimalOrNull("+0.5")!!, 0f)
        assertEquals(12f, parseDecimalOrNull("12")!!, 0f)
    }

    @Test
    fun `surrounding whitespace is ignored`() {
        assertEquals(0.7f, parseDecimalOrNull("  0,7  ")!!, 0f)
        assertEquals(0.7f, parseDecimalOrNull("\t0,7\u00A0")!!, 0f)
        assertEquals(1.234f, parseDecimalOrNull("\n1,234\t")!!, 0f)
    }

    @Test
    fun `incomplete decimal entries remain parseable while typing`() {
        assertEquals(0f, parseDecimalOrNull("0,")!!, 0f)
        assertEquals(0f, parseDecimalOrNull("0.")!!, 0f)
        assertEquals(0.5f, parseDecimalOrNull(".5")!!, 0f)
        assertEquals(0.5f, parseDecimalOrNull(",5")!!, 0f)
        assertEquals(-0.5f, parseDecimalOrNull("-.5")!!, 0f)
        assertEquals(0.5f, parseDecimalOrNull("+.5")!!, 0f)
    }

    @Test
    fun `invalid and multiple separators are rejected without thousands misinterpretation`() {
        val invalid = listOf(
            "",
            "   ",
            ".",
            ",",
            "-",
            "+",
            "-.",
            "+.",
            "abc",
            "NaN",
            "Infinity",
            "1,2,3",
            "1.2,3",
            "1,2.3",
            "1..2",
            "1,234,567",
            "1 234",
            "1\u00A0234",
            "1e3",
            "0x1p0",
            "--1",
        )
        invalid.forEach { raw ->
            assertNull("expected null for \"$raw\"", parseDecimalOrNull(raw))
        }
        // A single comma is a decimal separator, not a thousands separator.
        assertEquals(1.234f, parseDecimalOrNull("1,234")!!, 0f)
    }

    @Test
    fun `double parser keeps precision and rejects non finite values`() {
        assertEquals(0.0000005, parseDecimalDoubleOrNull("0,0000005")!!, 0.0)
        assertEquals(1.234, parseDecimalDoubleOrNull(" 1,234 ")!!, 0.0)
        assertNull(parseDecimalDoubleOrNull("1,2,3"))
        assertNull(parseDecimalDoubleOrNull("9".repeat(400)))
    }

    @Test
    fun `float parser rejects overflow and non finite values`() {
        assertNull(parseDecimalOrNull("9".repeat(400)))
    }

    @Test
    fun `shared number input preserves focused draft through external echo updates`() {
        val typing = DraftTextState(text = "1.0", baseline = "1.0", focused = true)
            .onEdit("0")
        // Live commit updates the external value to 0.0; the focused dirty draft must survive.
        val echoed = typing.syncExternal("0.0")
        assertEquals("0", echoed.text)
        assertEquals("0.0", echoed.baseline)
        assertEquals("0.", echoed.onEdit("0.").syncExternal("0.0").text)
        assertEquals(-0.5f, resolveNumberDraft(1.0f, "-.5").commit!!, 0f)
        assertEquals("1.0", resolveNumberDraft(1.0f, "-").text)
        assertNull(resolveNumberDraft(1.0f, "-").commit)
        assertEquals("1.0", resolveNumberDraft(1.0f, "-.").text)
        assertNull(resolveNumberDraft(1.0f, "-.").commit)
        val comma = resolveNumberDraft(1.0f, "0,7")
        assertEquals("0.7", comma.text)
        assertEquals(0.7f, comma.commit!!, 0f)
        assertEquals(12, resolveNumberDraft(5, "12").commit!!)
        assertEquals("1.0", resolveNumberDraft(1.0f, "1,2,3").text)
        assertNull(resolveNumberDraft(1.0f, "1,2,3").commit)
    }

    @Test
    fun `decimal draft resolution accepts comma input and clamps into range`() {
        assertEquals(
            DecimalDraftResolution(text = "0.7", commit = 0.7f),
            resolveDecimalDraft("0,7", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution(text = "1.5", commit = 1.5f),
            resolveDecimalDraft("  1,5 ", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution(text = "2.0", commit = 2.0f),
            resolveDecimalDraft("2,5", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution(text = "1.0", commit = null),
            resolveDecimalDraft("1,2,3", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution(text = "1.0", commit = null),
            resolveDecimalDraft("1 234", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution(text = "1.0", commit = null),
            resolveDecimalDraft("-", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution(text = "1.0", commit = null),
            resolveDecimalDraft("-.", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution(text = "0.0", commit = 0.0f),
            resolveDecimalDraft("0,", externalValue = 1.0f, range = 0f..2f),
        )
    }
}
