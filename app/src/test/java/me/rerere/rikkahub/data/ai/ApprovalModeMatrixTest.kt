package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.approval.AutoApprovalPolicy
import me.rerere.rikkahub.data.ai.approval.ToolApprovalDecision
import me.rerere.rikkahub.data.ai.approval.ToolReviewAction
import me.rerere.rikkahub.data.ai.approval.ToolReviewRequest
import me.rerere.rikkahub.data.ai.approval.ToolReviewResult
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalModeMatrixTest {

    @Test
    fun `manual mode fails closed for sensitive tools when needsApproval flag is stale false`() {
        for (tool in listOf(
            "clipboard_tool",
            "get_location",
            "list_active_notifications",
            "list_recent_notifications",
            "read_window_tree",
            "find_node",
            "conversation_search",
            "recent_chats",
            "conversation_history",
            "workspace_manage",
            "workspace_status",
            "browser_handle_dialog",
            "browser_set_viewport",
            "new_unknown_tool",
        )) {
            assertFalse(
                "$tool must pause for approval in MANUAL",
                isAutoCallAllowed(
                    toolName = tool,
                    mode = ChatPermissionMode.MANUAL,
                    review = null,
                    effectiveNeedsApproval = false,
                    autoApproved = false,
                    args = JsonObject(emptyMap()),
                ),
            )
        }
        assertTrue(
            isAutoCallAllowed(
                toolName = "get_battery_status",
                mode = ChatPermissionMode.MANUAL,
                review = null,
                effectiveNeedsApproval = false,
                autoApproved = false,
                args = JsonObject(emptyMap()),
            ),
        )
        assertTrue(
            "Always Allow grant still covers eligible non-critical tools",
            isAutoCallAllowed(
                toolName = "clipboard_tool",
                mode = ChatPermissionMode.MANUAL,
                review = null,
                effectiveNeedsApproval = true,
                autoApproved = true,
            ),
        )
        assertFalse(
            "NO_ALWAYS_ALLOW tools ignore allow-list grants in interactive modes",
            isAutoCallAllowed(
                toolName = "mcp_add",
                mode = ChatPermissionMode.MANUAL,
                review = ToolReviewResult.allow("nope"),
                effectiveNeedsApproval = false,
                autoApproved = true,
            ),
        )
    }

    @Test
    fun `auto review delegates fail-closed classifications to the reviewer`() = runBlocking {
        val requests = mutableListOf<ToolReviewRequest>()
        val policy = AutoApprovalPolicy {
            requests += it
            ToolReviewResult.askUser("review_needed")
        }
        val cases = listOf(
            "clipboard_tool" to JsonObject(emptyMap()),
            "get_location" to JsonObject(emptyMap()),
            "read_window_tree" to JsonObject(emptyMap()),
            "conversation_search" to JsonObject(emptyMap()),
            "workspace_manage" to JsonObject(emptyMap()),
            "workspace_status" to JsonObject(emptyMap()),
            "browser_handle_dialog" to JsonObject(emptyMap()),
            "browser_set_viewport" to JsonObject(emptyMap()),
            "new_unknown_tool" to JsonObject(emptyMap()),
            "workspace_read_file" to buildJsonObject { put("path", "/workspace/.env") },
        )
        for ((tool, args) in cases) {
            val result = policy.review(tool, args, needsApproval = false, userIntent = "test")
            assertEquals("$tool must go to reviewer", ToolReviewAction.ASK_USER, result.action)
        }
        assertEquals(cases.size, requests.size)
    }

    @Test
    fun `auto review keeps safe read-only fast path and blocks NO_ALWAYS_ALLOW without review`() = runBlocking {
        var calls = 0
        val policy = AutoApprovalPolicy {
            calls++
            ToolReviewResult.allow("should_not_review_no_always")
        }
        val safe = policy.review("get_battery_status", JsonObject(emptyMap()), false, "status")
        assertEquals(ToolReviewAction.ALLOW, safe.action)
        assertEquals("locally_scoped_low_risk_tool", safe.reason)
        assertEquals(0, calls)

        for (tool in listOf("code_mode", "mcp_add", "browser_eval_js")) {
            val decision = policy.review(tool, JsonObject(emptyMap()), false, "do it")
            assertEquals("$tool must require explicit human approval", ToolReviewAction.ASK_USER, decision.action)
        }
        assertEquals("reviewer must not be called for NO_ALWAYS_ALLOW", 0, calls)
    }

    @Test
    fun `non interactive automation path fails closed for manual and critical tools`() = runBlocking {
        var reviewerCalls = 0
        val review: suspend () -> ToolReviewResult = {
            reviewerCalls++
            ToolReviewResult.allow("reviewed")
        }
        val manualSafe = ToolApprovalDecision.evaluateNonInteractive(
            mode = ChatPermissionMode.MANUAL,
            toolName = "get_time_info",
            args = JsonObject(emptyMap()),
            toolNeedsApproval = false,
            review = review,
        )
        assertEquals(ToolReviewAction.ALLOW, manualSafe.action)
        val manualSensitive = ToolApprovalDecision.evaluateNonInteractive(
            mode = ChatPermissionMode.MANUAL,
            toolName = "clipboard_tool",
            args = JsonObject(emptyMap()),
            toolNeedsApproval = false,
            review = review,
        )
        assertEquals(ToolReviewAction.ASK_USER, manualSensitive.action)
        val manualWorkspaceWrite = ToolApprovalDecision.evaluateNonInteractive(
            mode = ChatPermissionMode.MANUAL,
            toolName = "workspace_write_file",
            args = buildJsonObject { put("path", "/workspace/a.txt"); put("text", "x") },
            toolNeedsApproval = false,
            review = review,
        )
        assertEquals(ToolReviewAction.ASK_USER, manualWorkspaceWrite.action)
        assertEquals("MANUAL must not invoke model reviewer", 0, reviewerCalls)

        val autoSensitive = ToolApprovalDecision.evaluateNonInteractive(
            mode = ChatPermissionMode.AUTO_REVIEW,
            toolName = "clipboard_tool",
            args = JsonObject(emptyMap()),
            toolNeedsApproval = false,
            review = review,
        )
        assertEquals(ToolReviewAction.ALLOW, autoSensitive.action)
        assertEquals(1, reviewerCalls)

        val autoCritical = ToolApprovalDecision.evaluateNonInteractive(
            mode = ChatPermissionMode.AUTO_REVIEW,
            toolName = "mcp_add",
            args = JsonObject(emptyMap()),
            toolNeedsApproval = false,
            review = review,
        )
        assertEquals(ToolReviewAction.ASK_USER, autoCritical.action)
        assertEquals("NO_ALWAYS_ALLOW must not invoke reviewer", 1, reviewerCalls)

        val fullAccess = ToolApprovalDecision.evaluateNonInteractive(
            mode = ChatPermissionMode.FULL_ACCESS,
            toolName = "mcp_add",
            args = JsonObject(emptyMap()),
            toolNeedsApproval = true,
            review = review,
        )
        assertEquals(ToolReviewAction.ALLOW, fullAccess.action)

        val manualAlwaysAllowed = ToolApprovalDecision.evaluateNonInteractive(
            mode = ChatPermissionMode.MANUAL,
            toolName = "clipboard_tool",
            args = JsonObject(emptyMap()),
            toolNeedsApproval = false,
            autoApproved = true,
            review = review,
        )
        assertEquals(ToolReviewAction.ALLOW, manualAlwaysAllowed.action)

        val manualCriticalAlwaysAllowed = ToolApprovalDecision.evaluateNonInteractive(
            mode = ChatPermissionMode.MANUAL,
            toolName = "mcp_add",
            args = JsonObject(emptyMap()),
            toolNeedsApproval = false,
            autoApproved = true,
            review = review,
        )
        assertEquals(ToolReviewAction.ASK_USER, manualCriticalAlwaysAllowed.action)
        assertEquals("reviews must still only have run once", 1, reviewerCalls)
    }
}
