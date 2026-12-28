package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeApprovalUnifiedTest {

    @Test
    fun `code mode inner gate is fail closed for unknown tools and blocks NO_ALWAYS_ALLOW grants`() {
        assertTrue(
            isCodeModeInnerToolAllowed(
                toolName = "get_time_info",
                needsApproval = false,
                approvedByUser = false,
                allowCodeModeInnerTools = false,
                isHeadless = false,
                isInnerToolAutoApproved = { false },
            ),
        )
        // Fail-closed default: an unclassified tool is gated even when the stale tool
        // declaration reports needsApproval=false. No explicit user/allow-list grant is present.
        assertFalse(
            isCodeModeInnerToolAllowed(
                toolName = "unclassified_tool",
                needsApproval = false,
                approvedByUser = false,
                allowCodeModeInnerTools = false,
                isHeadless = false,
                isInnerToolAutoApproved = { false },
            ),
        )
        // An explicit user allow-list grant remains an intentional exception for non-critical
        // gated tools (and is still blocked for NO_ALWAYS_ALLOW tools below).
        assertTrue(
            isCodeModeInnerToolAllowed(
                toolName = "send_sms",
                needsApproval = true,
                approvedByUser = false,
                allowCodeModeInnerTools = false,
                isHeadless = false,
                isInnerToolAutoApproved = { true },
            ),
        )
        for (tool in listOf("mcp_add", "browser_eval_js", "mcp_set_enabled", "code_mode")) {
            assertFalse(
                "$tool must not inherit outer script approval",
                isCodeModeInnerToolAllowed(
                    toolName = tool,
                    needsApproval = true,
                    approvedByUser = true,
                    allowCodeModeInnerTools = false,
                    isHeadless = false,
                    isInnerToolAutoApproved = { true },
                ),
            )
            assertTrue(
                "$tool remains allowed in FULL_ACCESS",
                isCodeModeInnerToolAllowed(
                    toolName = tool,
                    needsApproval = true,
                    approvedByUser = false,
                    allowCodeModeInnerTools = true,
                    isHeadless = false,
                    isInnerToolAutoApproved = { false },
                ),
            )
            assertTrue(
                "$tool remains allowed in unattended headless runs",
                isCodeModeInnerToolAllowed(
                    toolName = tool,
                    needsApproval = true,
                    approvedByUser = false,
                    allowCodeModeInnerTools = false,
                    isHeadless = true,
                    isInnerToolAutoApproved = { false },
                ),
            )
        }
        assertTrue(
            "ordinary explicitly approved inner tool remains allowed",
            isCodeModeInnerToolAllowed(
                toolName = "send_sms",
                needsApproval = true,
                approvedByUser = true,
                allowCodeModeInnerTools = false,
                isHeadless = false,
                isInnerToolAutoApproved = { false },
            ),
        )
    }

    @Test
    fun `static analyzer fails closed for unclassified tools and runtime-argument web_fetch`() {
        val tools = mapOf(
            "get_time_info" to testTool("get_time_info", approval = false),
            "web_fetch" to testTool("web_fetch", approval = false),
            "mcp_add" to testTool("mcp_add", approval = false),
        )
        assertFalse(
            CodeModeApprovalAnalyzer.requiresApproval("1 + 2", tools, { false }),
        )
        assertFalse(
            CodeModeApprovalAnalyzer.requiresApproval(
                "tools.get_time_info({})",
                tools,
                { false },
            ),
        )
        assertTrue(
            "unlisted tool reference must require approval",
            CodeModeApprovalAnalyzer.requiresApproval(
                "tools.not_in_table({})",
                tools,
                { false },
            ),
        )
        assertTrue(
            "web_fetch direct call cannot be proven safe from static args",
            CodeModeApprovalAnalyzer.requiresApproval(
                """tools.web_fetch({ url: "https://example.org", method: "POST" })""",
                tools,
                { false },
            ),
        )
        assertFalse(
            "auto-approved web_fetch may skip wrapper approval",
            CodeModeApprovalAnalyzer.requiresApproval(
                """tools.web_fetch({ url: "https://example.org" })""",
                tools,
                { it == "web_fetch" },
            ),
        )
        assertTrue(
            "NO_ALWAYS_ALLOW inner tool always requires approval interactively",
            CodeModeApprovalAnalyzer.requiresApproval(
                "tools.mcp_add({})",
                tools,
                { true },
            ),
        )
    }

    @Test
    fun `runtime web_fetch args are checked via centralized classification`() {
        assertTrue(
            "plain GET baseline read is allowed by the centralized safe classification",
            isCodeModeInnerToolAllowedWithArgs(
                toolName = "web_fetch",
                args = buildJsonObject {
                    put("url", "https://example.org")
                    put("method", "GET")
                },
                needsApproval = false,
                approvedByUser = false,
                allowCodeModeInnerTools = false,
                isHeadless = false,
                isInnerToolAutoApproved = { false },
            ),
        )
        assertFalse(
            "POST with body requires explicit approval",
            isCodeModeInnerToolAllowedWithArgs(
                toolName = "web_fetch",
                args = buildJsonObject {
                    put("url", "https://example.org")
                    put("method", "POST")
                    put("body", "payload")
                },
                needsApproval = false,
                approvedByUser = false,
                allowCodeModeInnerTools = false,
                isHeadless = false,
                isInnerToolAutoApproved = { false },
            ),
        )
    }

    private fun testTool(name: String, approval: Boolean) = me.rerere.ai.core.Tool(
        name = name,
        description = "",
        needsApproval = { approval },
        execute = { emptyList() },
    )
}
