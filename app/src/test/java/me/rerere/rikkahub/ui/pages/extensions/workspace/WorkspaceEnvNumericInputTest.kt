package me.rerere.rikkahub.ui.pages.extensions.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceEnvNumericInputTest {

    @Test
    fun `out of range input clamped onto current boundary restores canonical text without commit`() {
        val highTimeout = resolveEnvNumericInputOnFocusLost(
            text = "999",
            currentValue = 600L,
            normalize = ::normalizeWorkspaceCommandTimeoutSeconds,
        )
        assertEquals("600", highTimeout.displayText)
        assertNull("already at max must not emit redundant commit", highTimeout.valueToCommit)

        val lowTimeout = resolveEnvNumericInputOnFocusLost(
            text = "0",
            currentValue = 5L,
            normalize = ::normalizeWorkspaceCommandTimeoutSeconds,
        )
        assertEquals("5", lowTimeout.displayText)
        assertNull(lowTimeout.valueToCommit)

        val highStdout = resolveEnvNumericInputOnFocusLost(
            text = "999999",
            currentValue = 64_000L,
            normalize = ::normalizeWorkspaceMaxStdoutBytes,
        )
        assertEquals("64000", highStdout.displayText)
        assertNull(highStdout.valueToCommit)

        val lowStderr = resolveEnvNumericInputOnFocusLost(
            text = "0",
            currentValue = 500L,
            normalize = ::normalizeWorkspaceMaxStderrBytes,
        )
        assertEquals("500", lowStderr.displayText)
        assertNull(lowStderr.valueToCommit)
    }

    @Test
    fun `out of range input commits clamped canonical value`() {
        val timeout = resolveEnvNumericInputOnFocusLost(
            text = "999",
            currentValue = 60L,
            normalize = ::normalizeWorkspaceCommandTimeoutSeconds,
        )
        assertEquals("600", timeout.displayText)
        assertEquals(600L, timeout.valueToCommit)

        val stdout = resolveEnvNumericInputOnFocusLost(
            text = "1",
            currentValue = 8_000L,
            normalize = ::normalizeWorkspaceMaxStdoutBytes,
        )
        assertEquals("1000", stdout.displayText)
        assertEquals(1_000L, stdout.valueToCommit)

        val stderr = resolveEnvNumericInputOnFocusLost(
            text = "99999",
            currentValue = 2_000L,
            normalize = ::normalizeWorkspaceMaxStderrBytes,
        )
        assertEquals("16000", stderr.displayText)
        assertEquals(16_000L, stderr.valueToCommit)
    }

    @Test
    fun `valid changed input commits and unchanged or blank input restores text`() {
        val valid = resolveEnvNumericInputOnFocusLost(
            text = "45",
            currentValue = 60L,
            normalize = ::normalizeWorkspaceCommandTimeoutSeconds,
        )
        assertEquals("45", valid.displayText)
        assertEquals(45L, valid.valueToCommit)

        val unchanged = resolveEnvNumericInputOnFocusLost(
            text = "060",
            currentValue = 60L,
            normalize = ::normalizeWorkspaceCommandTimeoutSeconds,
        )
        assertEquals("60", unchanged.displayText)
        assertNull(unchanged.valueToCommit)

        val blank = resolveEnvNumericInputOnFocusLost(
            text = "",
            currentValue = 60L,
            normalize = ::normalizeWorkspaceCommandTimeoutSeconds,
        )
        assertEquals("60", blank.displayText)
        assertNull(blank.valueToCommit)
    }

    @Test
    fun `command timeout normalization handles overflow and respects bounds`() {
        assertEquals(5L, normalizeWorkspaceCommandTimeoutSeconds(0L))
        assertEquals(600L, normalizeWorkspaceCommandTimeoutSeconds(Long.MAX_VALUE))
        assertEquals(45L, normalizeWorkspaceCommandTimeoutSeconds(45L))
    }
}
