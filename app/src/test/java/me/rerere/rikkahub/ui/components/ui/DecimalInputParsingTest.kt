package me.rerere.rikkahub.ui.components.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        assertEquals("1.0", comma.text)
        assertEquals(0.7f, comma.commit!!, 0f)
        assertEquals(12, resolveNumberDraft(5, "12").commit!!)
        assertEquals("1.0", resolveNumberDraft(1.0f, "1,2,3").text)
        assertNull(resolveNumberDraft(1.0f, "1,2,3").commit)
    }

    @Test
    fun `blur falls back to real external value until caller echoes an accepted value`() {
        // Rejected commit: caller keeps 1.0, field must not stick on 5.0.
        val rejectedEdit = DraftTextState(text = "1.0", baseline = "1.0", focused = true)
            .onEdit("5")
        val rejected = resolveNumberBlur(rejectedEdit, 1.0f)
        assertEquals("1.0", rejected.draft.text)
        assertFalse(rejected.draft.focused)
        assertEquals(5.0f, rejected.commit!!, 0f)
        assertEquals("1.0", rejected.draft.syncExternal("1.0").text)

        // Clamped commit: caller clamps 2.0 to 1.0, field follows the echoed clamped value.
        val clampedEdit = DraftTextState(text = "0.5", baseline = "0.5", focused = true)
            .onEdit("2")
        val clamped = resolveNumberBlur(clampedEdit, 0.5f)
        assertEquals("0.5", clamped.draft.text)
        assertEquals(2.0f, clamped.commit!!, 0f)
        val clampedEcho = clamped.draft.syncExternal("1.0")
        assertEquals("1.0", clampedEcho.text)
        assertEquals("1.0", clampedEcho.baseline)

        // Async accepted commit: field stays on the old value until the new value arrives.
        val asyncEdit = DraftTextState(text = "1.0", baseline = "1.0", focused = true)
            .onEdit("2")
        val asyncBlur = resolveNumberBlur(asyncEdit, 1.0f)
        assertEquals("1.0", asyncBlur.draft.text)
        assertEquals("1.0", asyncBlur.draft.syncExternal("1.0").text)
        val asyncEcho = asyncBlur.draft.syncExternal("2.0")
        assertEquals("2.0", asyncEcho.text)
        assertEquals("2.0", asyncEcho.baseline)

        // Comma input still parses and commits, but only displays after the echo.
        val commaEdit = DraftTextState(text = "1.0", baseline = "1.0", focused = true)
            .onEdit("0,7")
        val commaBlur = resolveNumberBlur(commaEdit, 1.0f)
        assertEquals("1.0", commaBlur.draft.text)
        assertEquals(0.7f, commaBlur.commit!!, 0f)
        assertEquals("0.7", commaBlur.draft.syncExternal("0.7").text)
        val commaSame = resolveNumberBlur(commaEdit, 0.7f)
        assertEquals("0.7", commaSame.draft.text)
        assertNull(commaSame.commit)

        // Integer rejected commit and clamped echo.
        val intEdit = DraftTextState(text = "5", baseline = "5", focused = true).onEdit("12")
        val intBlur = resolveNumberBlur(intEdit, 5)
        assertEquals("5", intBlur.draft.text)
        assertEquals(12, intBlur.commit!!)
        assertEquals("10", intBlur.draft.syncExternal("10").text)
    }

    @Test
    fun `nullable decimal draft keeps external text until accepted or clears on blank`() {
        val accepted = resolveNullableDecimalDraft("0,05", externalValue = 1.0)
        assertEquals("1.0", accepted.text)
        assertTrue(accepted.hasCommit)
        assertEquals(0.05, accepted.commit!!, 0.0)

        val unchanged = resolveNullableDecimalDraft("0,05", externalValue = 0.05)
        assertEquals("0.05", unchanged.text)
        assertFalse(unchanged.hasCommit)

        val invalid = resolveNullableDecimalDraft("-", externalValue = 1.0)
        assertEquals("1.0", invalid.text)
        assertFalse(invalid.hasCommit)

        val cleared = resolveNullableDecimalDraft("  ", externalValue = 1.0)
        assertEquals("1.0", cleared.text)
        assertTrue(cleared.hasCommit)
        assertNull(cleared.commit)

        val alreadyCleared = resolveNullableDecimalDraft("", externalValue = null)
        assertEquals("", alreadyCleared.text)
        assertFalse(alreadyCleared.hasCommit)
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
