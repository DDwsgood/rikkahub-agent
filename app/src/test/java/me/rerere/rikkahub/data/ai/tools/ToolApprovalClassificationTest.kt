package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.approval.ToolApprovalDecision
import me.rerere.rikkahub.data.ai.approval.ToolReviewAction
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ToolApprovalClassificationTest {

    @Test
    fun `fail closed classification requires approval for sensitive and unknown tools`() {
        val mustRequire = listOf(
            "clipboard_tool",
            "get_location",
            "get_telephony_info",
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
            "mcp__server__tool",
            "brand_new_unclassified_tool",
        )
        for (tool in mustRequire) {
            assertTrue("$tool must require approval", ToolApprovalDefaults.requiresApproval(tool))
        }
    }

    @Test
    fun `explicit safe read only exceptions stay free`() {
        val safe = listOf(
            "get_time_info",
            "get_battery_status",
            "get_wifi_info",
            "get_storage_info",
            "get_brightness",
            "get_volume",
            "get_audio_info",
            "get_media_status",
            "whisper_status",
            "keyboard_read_field",
            "keyboard_editor_info",
            "search_tools",
            "workflow_list",
            "workflow_get",
            "external_automation_status",
            "list_jobs",
            "memory_search",
            "mcp_list",
            "subagent_list",
            "task_list",
            "task_wait",
        )
        for (tool in safe) {
            assertFalse("$tool should be explicitly safe", ToolApprovalDefaults.requiresApproval(tool))
        }
    }

    @Test
    fun `workspace argument aware approval catches sensitive paths while ordinary root paths stay safe`() {
        val ordinaryRead = buildJsonObject { put("path", "/workspace/src/Main.kt") }
        val ordinaryWrite = buildJsonObject {
            put("path", "/tmp/note.txt")
            put("text", "normal notes")
        }
        assertFalse(ToolApprovalDefaults.requiresApproval("workspace_read_file", ordinaryRead))
        assertFalse(ToolApprovalDefaults.requiresApproval("workspace_write_file", ordinaryWrite))

        for (path in listOf(
            "/workspace/.env",
            "/workspace/.env.local",
            "/workspace/.ssh/id_ed25519",
            "/tmp/secrets/api.txt",
            "/sdcard/Download/report.txt",
            "/etc/passwd",
        )) {
            assertTrue(
                "sensitive/outside workspace path $path must require approval",
                ToolApprovalDefaults.requiresApproval(
                    "workspace_read_file",
                    buildJsonObject { put("path", path) },
                ),
            )
        }

        val conflicting = buildJsonObject {
            put("path", "/workspace/safe.txt")
            put("paths", buildJsonArray { add(JsonPrimitive("/workspace/.env")) })
        }
        assertTrue(
            ToolApprovalDefaults.requiresApproval("workspace_read_file", conflicting),
        )
        assertTrue(
            ToolApprovalDefaults.requiresApproval(
                "workspace_read_file",
                buildJsonObject { put("path", "/workspace/a\u0000b") },
            ),
        )
    }

    @Test
    fun `baseline web reads remain safe only for safe arguments`() {
        assertFalse(
            ToolApprovalDefaults.requiresApproval(
                "web_fetch",
                buildJsonObject {
                    put("url", "https://example.org/")
                    put("method", "GET")
                },
            ),
        )
        assertTrue(
            ToolApprovalDefaults.requiresApproval(
                "web_fetch",
                buildJsonObject {
                    put("url", "https://example.org/")
                    put("method", "POST")
                },
            ),
        )
        assertTrue(
            ToolApprovalDefaults.requiresApproval(
                "web_fetch",
                buildJsonObject {
                    put("url", "https://example.org/")
                    put("headers", buildJsonObject { put("Authorization", "Bearer synthetic") })
                },
            ),
        )
    }

    @Test
    fun `manual mode requires human approval regardless of stale tool declaration`() {
        val sensitive = listOf(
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
        )
        for (tool in sensitive) {
            assertTrue(
                "$tool must ask in MANUAL even when needsApproval=false",
                ToolApprovalDefaults.requiresHumanApprovalInManual(
                    toolName = tool,
                    args = JsonObject(emptyMap()),
                    toolNeedsApproval = false,
                ),
            )
        }
        assertFalse(
            ToolApprovalDefaults.requiresHumanApprovalInManual(
                "get_battery_status",
                JsonObject(emptyMap()),
                toolNeedsApproval = false,
            ),
        )
        assertTrue(
            ToolApprovalDefaults.requiresHumanApprovalInManual(
                "workspace_write_file",
                buildJsonObject { put("path", "/workspace/a.txt"); put("text", "x") },
                toolNeedsApproval = false,
            ),
        )
        assertFalse(
            ToolApprovalDefaults.requiresHumanApprovalInManual(
                "workspace_read_file",
                buildJsonObject { put("path", "/workspace/a.txt") },
                toolNeedsApproval = false,
            ),
        )
        assertTrue(
            ToolApprovalDefaults.requiresHumanApprovalInManual(
                "workspace_read_file",
                buildJsonObject { put("path", "/workspace/.env") },
                toolNeedsApproval = false,
            ),
        )
    }

    @Test
    fun `manual decision matrix blocks sensitive unknown and critical tools even with stale flags`() {
        fun allowed(toolName: String, args: JsonObject? = null, autoApproved: Boolean = false) =
            ToolApprovalDecision.evaluateInteractive(
                mode = ChatPermissionMode.MANUAL,
                toolName = toolName,
                args = args,
                review = null,
                effectiveNeedsApproval = false,
                autoApproved = autoApproved,
            ).action == ToolReviewAction.ALLOW

        assertTrue(allowed("get_battery_status"))
        assertTrue(
            allowed(
                "workspace_read_file",
                buildJsonObject { put("path", "/workspace/README.md") },
            ),
        )
        assertFalse(allowed("clipboard_tool"))
        assertFalse(allowed("get_location"))
        assertFalse(
            allowed(
                "workspace_read_file",
                buildJsonObject { put("path", "/workspace/.env") },
            ),
        )
        assertFalse(allowed("unknown_tool"))
        assertTrue(allowed("clipboard_tool", autoApproved = true))
        assertFalse(allowed("code_mode", autoApproved = true))
        assertFalse(allowed("mcp_add", autoApproved = true))
    }

    @Test
    fun `chat scope allow-list rejects NO_ALWAYS_ALLOW tools consistently with persistent grants`() {
        val conversationId = Uuid.random()
        try {
            ToolApprovalAllowList.grantForChat(conversationId, "code_mode")
            ToolApprovalAllowList.grantForChat(conversationId, "mcp_add")
            assertFalse(ToolApprovalAllowList.isAllowedForChat(conversationId, "code_mode"))
            assertFalse(ToolApprovalAllowList.isAllowedForChat(conversationId, "mcp_add"))

            ToolApprovalAllowList.grantForChat(conversationId, "clipboard_tool")
            assertTrue(ToolApprovalAllowList.isAllowedForChat(conversationId, "clipboard_tool"))
        } finally {
            ToolApprovalAllowList.clearChat(conversationId)
        }
    }
}
