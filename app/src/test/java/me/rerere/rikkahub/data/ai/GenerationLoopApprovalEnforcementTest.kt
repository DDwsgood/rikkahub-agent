package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.approval.ToolReviewResult
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationLoopApprovalEnforcementTest {

    @Test
    fun `AUTO_REVIEW model ALLOW never executes NO_ALWAYS_ALLOW tools without human approval`() {
        for (tool in ToolApprovalDefaults.NO_ALWAYS_ALLOW) {
            assertFalse(
                "$tool must not execute via model ALLOW in AUTO_REVIEW",
                isAutoCallAllowed(
                    toolName = tool,
                    mode = ChatPermissionMode.AUTO_REVIEW,
                    review = ToolReviewResult.allow("model_allow"),
                    effectiveNeedsApproval = true,
                    autoApproved = false,
                ),
            )
            assertFalse(
                "$tool must not execute via chat/always allow in MANUAL",
                isAutoCallAllowed(
                    toolName = tool,
                    mode = ChatPermissionMode.MANUAL,
                    review = null,
                    effectiveNeedsApproval = true,
                    autoApproved = true,
                ),
            )
            assertTrue(
                "$tool keeps explicit FULL_ACCESS semantics",
                isAutoCallAllowed(
                    toolName = tool,
                    mode = ChatPermissionMode.FULL_ACCESS,
                    review = ToolReviewResult.allow("full_access"),
                    effectiveNeedsApproval = true,
                    autoApproved = false,
                ),
            )
            assertTrue(
                "$tool keeps unattended headless auto-approval semantics",
                isAutoCallAllowed(
                    toolName = tool,
                    mode = null,
                    review = null,
                    effectiveNeedsApproval = true,
                    autoApproved = true,
                ),
            )
        }
    }

    @Test
    fun `ordinary tools preserve AUTO_REVIEW and MANUAL approval behavior`() {
        assertTrue(
            isAutoCallAllowed(
                toolName = "search_web",
                mode = ChatPermissionMode.AUTO_REVIEW,
                review = ToolReviewResult.allow("safe"),
                effectiveNeedsApproval = false,
                autoApproved = false,
            ),
        )
        assertFalse(
            isAutoCallAllowed(
                toolName = "search_web",
                mode = ChatPermissionMode.AUTO_REVIEW,
                review = ToolReviewResult.askUser("unsure"),
                effectiveNeedsApproval = false,
                autoApproved = false,
            ),
        )
        assertTrue(
            isAutoCallAllowed(
                toolName = "get_battery_status",
                mode = ChatPermissionMode.MANUAL,
                review = null,
                effectiveNeedsApproval = false,
                autoApproved = false,
            ),
        )
        assertFalse(
            isAutoCallAllowed(
                toolName = "web_fetch",
                mode = ChatPermissionMode.MANUAL,
                review = null,
                effectiveNeedsApproval = true,
                autoApproved = false,
            ),
        )
        assertFalse(
            isAutoCallAllowed(
                toolName = "web_fetch",
                mode = ChatPermissionMode.AUTO_REVIEW,
                review = ToolReviewResult.askUser("permission_mode_changed"),
                effectiveNeedsApproval = true,
                autoApproved = true,
            ),
        )
    }
}
