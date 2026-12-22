package me.rerere.rikkahub.ui.components.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DraftFieldsTest {

    @Test
    fun `external update replaces unfocused draft`() {
        val initial = DraftTextState(text = "1.0", baseline = "1.0")
        val synced = initial.syncExternal("2.0")
        assertEquals("2.0", synced.text)
        assertEquals("2.0", synced.baseline)
        assertFalse(synced.isDirty)
    }

    @Test
    fun `external update still replaces an untouched focused draft`() {
        val untouched = DraftTextState(text = "1.0", baseline = "1.0").onFocusChanged(true)
        val synced = untouched.syncExternal("2.0")
        assertEquals(
            "untouched focused draft must follow external value so blur cannot restore stale text",
            "2.0",
            synced.text,
        )
        assertEquals("2.0", synced.baseline)
        assertTrue(synced.focused)
    }

    @Test
    fun `external update preserves dirty focused text but advances baseline`() {
        val editing = DraftTextState(text = "1.5", baseline = "1.0", focused = true)
        val synced = editing.syncExternal("2.0")
        assertEquals("user edit must not be clobbered while typing", "1.5", synced.text)
        assertEquals("baseline must advance to latest external value", "2.0", synced.baseline)
        assertTrue(synced.isDirty)

        val committed = editing.copy(text = "1.5").syncExternal("1.5")
        assertEquals("1.5", committed.text)
        assertEquals("1.5", committed.baseline)
        assertFalse(committed.isDirty)
        assertTrue("same external value must be a no-op", editing.syncExternal("1.0") == editing)
    }

    @Test
    fun `integer draft resolution reverts invalid clamps out of range and skips equal commits`() {
        assertEquals(IntDraftResolution("5", null), resolveIntDraft("", externalValue = 5, range = 0..9))
        assertEquals(IntDraftResolution("5", null), resolveIntDraft("abc", 5, range = 0..9))
        assertEquals(IntDraftResolution("9", 9), resolveIntDraft("42", 5, range = 0..9))
        assertEquals(IntDraftResolution("0", null), resolveIntDraft("-3", 0, range = 0..9))
        assertEquals(IntDraftResolution("5", null), resolveIntDraft("5", 5, range = 0..9))
        assertEquals(IntDraftResolution("7", 7), resolveIntDraft("007", 5, range = 0..9))
    }

    @Test
    fun `decimal draft resolution reverts non finite clamps and skips equal commits`() {
        assertEquals(
            DecimalDraftResolution("1.0", null),
            resolveDecimalDraft("not-a-number", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution("1.0", null),
            resolveDecimalDraft("NaN", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution("2.0", 2.0f),
            resolveDecimalDraft("9", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution("0.0", 0.0f),
            resolveDecimalDraft("-1", externalValue = 1.0f, range = 0f..2f),
        )
        assertEquals(
            DecimalDraftResolution("1.0", null),
            resolveDecimalDraft("1.0", externalValue = 1.0f, range = 0f..2f),
        )
    }

    @Test
    fun `blur reconciliation adopts async external value without writing stale draft back`() {
        val staleUntouched = DraftTextState(text = "1.0", baseline = "1.0", focused = true)
        val reconciled = staleUntouched.syncExternal("2.0")
        assertEquals("2.0", reconciled.text)
        assertNull(
            "untouched blur must not commit the stale value",
            resolveDecimalDraft(reconciled.text, externalValue = 2.0f, range = 0f..3f).commit,
        )

        val dirty = DraftTextState(text = "1.5", baseline = "1.0", focused = true).syncExternal("2.0")
        assertEquals("1.5", dirty.text)
        assertEquals(
            "dirty blur commits the user's edit, not the stale external text",
            1.5f,
            resolveDecimalDraft(dirty.text, externalValue = 2.0f, range = 0f..3f).commit,
        )
    }

    @Test
    fun `max tokens input filters digits parses positive values and clears on blur`() {
        assertEquals("1234567", filterMaxTokensInput("a12b34567890"))
        assertEquals(null, parseMaxTokensInput(""))
        assertEquals(null, parseMaxTokensInput("   "))
        assertEquals(null, parseMaxTokensInput("0"))
        assertEquals(42, parseMaxTokensInput("42"))
        assertEquals(1234567, parseMaxTokensInput("1234567"))

        assertEquals(
            MaxTokensDraftResolution(text = "", commit = true, value = null),
            resolveMaxTokensDraft("0", externalValue = 42),
        )
        assertEquals(
            MaxTokensDraftResolution(text = "", commit = false, value = null),
            resolveMaxTokensDraft("", externalValue = null),
        )
        assertEquals(
            MaxTokensDraftResolution(text = "42", commit = false, value = 42),
            resolveMaxTokensDraft("0042", externalValue = 42),
        )
        assertEquals(
            MaxTokensDraftResolution(text = "7", commit = true, value = 7),
            resolveMaxTokensDraft("7", externalValue = 5),
        )
    }
}
