package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.tools.DEFAULT_INITIAL_EXPOSED_TOOLS
import me.rerere.rikkahub.data.ai.tools.KNOWN_CONFIGURABLE_TOOLS
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.effectiveInitialExposedTools
import me.rerere.rikkahub.data.ai.tools.isCodeModeTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreToolExposureTest {
    @Test
    fun `default initial exposed tools only include codemode tools and exclude workspace, memory, termux`() {
        assertTrue("get_time_info" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertTrue("clipboard_tool" in DEFAULT_INITIAL_EXPOSED_TOOLS)

        // Non-codemode tools are always exposed directly and must NOT appear in initial exposure config.
        assertFalse("workspace_shell" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse("workspace_read_file" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse("workspace_write_file" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse("workspace_edit_file" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse("workspace_export_to_downloads" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse("termux_run_command" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse("memory_tool" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse("ask_user" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse("sdcard_read_file" in DEFAULT_INITIAL_EXPOSED_TOOLS)
        assertFalse(LocalToolOption.Battery in DIRECT_LOCAL_TOOL_OPTIONS)
        assertFalse(LocalToolOption.SmsSend in DIRECT_LOCAL_TOOL_OPTIONS)

        val configurableNames = KNOWN_CONFIGURABLE_TOOLS.map { it.first }.toSet()
        assertTrue(configurableNames.all { isCodeModeTool(it) })
        assertFalse("workspace_shell" in configurableNames)
        assertFalse("workspace_read_file" in configurableNames)
        assertFalse("termux_run_command" in configurableNames)
        assertFalse("memory_tool" in configurableNames)
        assertFalse("ask_user" in configurableNames)
    }

    @Test
    fun `effectiveInitialExposedTools honors user override and strips non-codemode tools`() {
        assertEquals(DEFAULT_INITIAL_EXPOSED_TOOLS, effectiveInitialExposedTools(null))
        val custom = setOf("ask_user", "workspace_shell", "termux_run_command", "sdcard_read_file", "mcp__s__ping")
        assertEquals(
            setOf("sdcard_read_file", "mcp__s__ping"),
            effectiveInitialExposedTools(custom),
        )
    }

    @Test
    fun `non-codemode tools are always selected as direct tools`() {
        assertEquals(
            setOf("ask_user", "termux_run_command", "workspace_shell", "workspace_read_file", "memory_tool"),
            selectDirectLocalToolNames(
                enabledOptions = setOf(
                    LocalToolOption.AskUser,
                    LocalToolOption.Files,
                    LocalToolOption.Termux,
                    LocalToolOption.Battery,
                    LocalToolOption.SmsSend,
                ),
                directOptionToolNames = setOf("ask_user", "termux_run_command"),
                availableToolNames = setOf(
                    "ask_user",
                    "sdcard_read_file",
                    "termux_run_command",
                    "workspace_shell",
                    "workspace_read_file",
                    "memory_tool",
                    "get_battery_status",
                    "send_sms",
                    "mcp__abc_git__status",
                ),
            ),
        )
    }
}
