package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.termux.TermuxResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxToolTest {

    @Test
    fun `exit code 127 from command is preserved as success`() {
        val result = TermuxResult(stdout = "", stderr = "command not found: nope\n", exitCode = 127)
        val capture = result.toCaptureResult()
        assertTrue(capture is CaptureResult.Success)
        assertEquals(127, (capture as CaptureResult.Success).exitCode)
    }

    @Test
    fun `exit code 127 with shell start failure maps to other error`() {
        val result = TermuxResult(stdout = "", stderr = "Failed to start process: boom", exitCode = 127)
        val capture = result.toCaptureResult()
        assertTrue(capture is CaptureResult.OtherError)
    }

    @Test
    fun `timed out result maps to timeout`() {
        val result = TermuxResult(stdout = "", stderr = "[command timed out after 100ms]", exitCode = -1)
        assertEquals(CaptureResult.Timeout, result.toCaptureResult())
    }

    @Test
    fun `bash command argument parser handles option values and script starting with dash`() {
        assertEquals("echo hi", extractBashCommandArgument(arrayOf("-o", "pipefail", "-c", "echo hi")))
        assertEquals("pwd", extractBashCommandArgument(arrayOf("-lc", "pwd")))
        // bash -c -x script: the command string is "-x"; script is $0.
        assertEquals("-x", extractBashCommandArgument(arrayOf("-c", "-x", "script")))
        assertNull(extractBashCommandArgument(arrayOf("-x", "script.sh")))
        assertNull(extractBashCommandArgument(arrayOf("-c")))
    }

    @Test
    fun `shell quote escapes embedded single quotes`() {
        assertEquals("'a'\\''b'", shellQuoteArg("a'b"))
    }
}
