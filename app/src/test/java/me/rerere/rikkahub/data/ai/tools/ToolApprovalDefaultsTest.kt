package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.telegram.TELEGRAM_CONFIG_TOOL_NAMES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage for issue #42: launch_activity had no approval gate while its sibling launch_app
 * did. Asserts the fix without re-testing the whole [ToolApprovalDefaults] set.
 */
class ToolApprovalDefaultsTest {

    @Test
    fun `launch_activity requires approval, same as launch_app`() {
        assertTrue(ToolApprovalDefaults.requiresApproval("launch_activity"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("launch_activity"))
    }

    @Test
    fun `Telegram config tools are CRITICAL and never eligible for Always Allow or auto review`() {
        val expected = setOf(
            "telegram_set_token",
            "telegram_enable",
            "telegram_disable",
            "telegram_add_whitelist",
            "telegram_remove_whitelist",
            "telegram_set_default_chat",
            "telegram_set_assistant",
            "telegram_set_commands",
            "telegram_delete_commands",
        )
        assertTrue("config tool set must cover all required tools", TELEGRAM_CONFIG_TOOL_NAMES.containsAll(expected))
        for (tool in expected) {
            assertTrue("$tool must be in ALWAYS_ASK", tool in ToolApprovalDefaults.ALWAYS_ASK)
            assertTrue("$tool must be in NO_ALWAYS_ALLOW", tool in ToolApprovalDefaults.NO_ALWAYS_ALLOW)
            assertFalse("$tool must reject Always Allow", ToolApprovalDefaults.allowsAlwaysAllow(tool))
            assertEquals(
                "$tool must classify as CRITICAL",
                ToolApprovalDefaults.ToolApprovalClass.CRITICAL,
                ToolApprovalDefaults.classify(tool),
            )
            assertTrue(ToolApprovalDefaults.requiresApproval(tool))
        }
        // Outbound tools remain per-call approval-gated (destination/path guards enforce boundaries).
        for (tool in listOf("telegram_send_message", "telegram_send_photo", "telegram_send_document")) {
            assertTrue("$tool must require approval", ToolApprovalDefaults.requiresApproval(tool))
        }
    }
}
