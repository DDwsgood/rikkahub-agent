package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.browser.BrowserToolDefaults
import me.rerere.rikkahub.data.preferences.TermuxDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimeoutInputStateTest {

    private val clamp10To60: (Long) -> Long = { it.coerceIn(10L, 60L) }

    @Test
    fun `blank and non numeric input restore canonical text without commit`() {
        val blank = resolveTimeoutInputOnFocusLost("", currentValue = 30L, normalize = clamp10To60)
        assertEquals("30", blank.displayText)
        assertNull(blank.valueToCommit)

        val nonNumeric = resolveTimeoutInputOnFocusLost("abc", currentValue = 30L, normalize = clamp10To60)
        assertEquals("30", nonNumeric.displayText)
        assertNull(nonNumeric.valueToCommit)
    }

    @Test
    fun `unchanged value restores canonical text without commit`() {
        val result = resolveTimeoutInputOnFocusLost("030", currentValue = 30L, normalize = clamp10To60)
        assertEquals("30", result.displayText)
        assertNull(result.valueToCommit)
    }

    @Test
    fun `valid different value commits canonical value and displays it`() {
        val result = resolveTimeoutInputOnFocusLost("45", currentValue = 30L, normalize = clamp10To60)
        assertEquals("45", result.displayText)
        assertEquals(45L, result.valueToCommit)
    }

    @Test
    fun `out of range input clamped back onto current max restores canonical text without commit`() {
        // Regression: current value is already at the upper bound. Submitting a larger value
        // persists the same clamped value, so remember(currentValue) never re-seeds and the
        // field used to keep showing the invalid entered value.
        val result = resolveTimeoutInputOnFocusLost("999", currentValue = 60L, normalize = clamp10To60)
        assertEquals("60", result.displayText)
        assertNull(result.valueToCommit)
    }

    @Test
    fun `out of range input clamped back onto current min restores canonical text without commit`() {
        val result = resolveTimeoutInputOnFocusLost("1", currentValue = 10L, normalize = clamp10To60)
        assertEquals("10", result.displayText)
        assertNull(result.valueToCommit)
    }

    @Test
    fun `out of range input from a non boundary current value commits clamped bound and displays it`() {
        val high = resolveTimeoutInputOnFocusLost("999", currentValue = 30L, normalize = clamp10To60)
        assertEquals("60", high.displayText)
        assertEquals(60L, high.valueToCommit)

        val low = resolveTimeoutInputOnFocusLost("1", currentValue = 30L, normalize = clamp10To60)
        assertEquals("10", low.displayText)
        assertEquals(10L, low.valueToCommit)
    }

    @Test
    fun `boundary value equal to current value does not emit a redundant commit`() {
        val result = resolveTimeoutInputOnFocusLost("60", currentValue = 60L, normalize = clamp10To60)
        assertEquals("60", result.displayText)
        assertNull(result.valueToCommit)
    }

    @Test
    fun `clampTimeoutDisplayValue matches browser per tool seconds semantics`() {
        assertEquals(10L, clampTimeoutDisplayValue(0L, 1_000L, BrowserToolDefaults::clampPerToolTimeoutMs))
        assertEquals(30L, clampTimeoutDisplayValue(30L, 1_000L, BrowserToolDefaults::clampPerToolTimeoutMs))
        assertEquals(600L, clampTimeoutDisplayValue(9_999L, 1_000L, BrowserToolDefaults::clampPerToolTimeoutMs))
        assertEquals(
            BrowserToolDefaults.MAX_PER_TOOL_TIMEOUT_MS / 1_000L,
            clampTimeoutDisplayValue(Long.MAX_VALUE, 1_000L, BrowserToolDefaults::clampPerToolTimeoutMs),
        )
    }

    @Test
    fun `clampTimeoutDisplayValue matches browser single task minutes semantics`() {
        assertEquals(1L, clampTimeoutDisplayValue(0L, 60_000L, BrowserToolDefaults::clampSingleTaskTimeoutMs))
        assertEquals(5L, clampTimeoutDisplayValue(5L, 60_000L, BrowserToolDefaults::clampSingleTaskTimeoutMs))
        assertEquals(60L, clampTimeoutDisplayValue(999L, 60_000L, BrowserToolDefaults::clampSingleTaskTimeoutMs))
        assertEquals(
            BrowserToolDefaults.MAX_SINGLE_TASK_TIMEOUT_MS / 60_000L,
            clampTimeoutDisplayValue(Long.MAX_VALUE, 60_000L, BrowserToolDefaults::clampSingleTaskTimeoutMs),
        )
    }

    @Test
    fun `clampTimeoutDisplayValue matches termux verify timeout seconds semantics`() {
        assertEquals(3L, clampTimeoutDisplayValue(0L, 1_000L, TermuxDefaults::clampVerifyTimeoutMs))
        assertEquals(8L, clampTimeoutDisplayValue(8L, 1_000L, TermuxDefaults::clampVerifyTimeoutMs))
        assertEquals(30L, clampTimeoutDisplayValue(999L, 1_000L, TermuxDefaults::clampVerifyTimeoutMs))
        assertEquals(
            TermuxDefaults.MAX_VERIFY_TIMEOUT_MS / 1_000L,
            clampTimeoutDisplayValue(Long.MAX_VALUE, 1_000L, TermuxDefaults::clampVerifyTimeoutMs),
        )
    }
}
