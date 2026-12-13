package me.rerere.rikkahub.data.ai.config

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Human-readable, secret-redacting approval card renderer for `app_*` and `subagent_profile_*`
 * configuration tools. Mirrors [me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer].
 */
object AppConfigApprovalRenderer {

    private val SECRET_KEYS = setOf(
        "api_key",
        "apikey",
        "access_key_id",
        "proxy_password",
        "password",
        "web_server_access_password",
        "secret_key",
        "secret_access_key",
        "token",
    )

    fun isConfigTool(toolName: String): Boolean =
        toolName.startsWith("app_") || toolName.startsWith("subagent_profile_")

    fun render(toolName: String, args: JsonObject): String? = when (toolName) {
        "app_config_patch" -> buildString {
            appendLine("Update App Settings:")
            formatObjectLines(this, args, indent = "  ")
        }.trimEnd()

        "app_assistant_upsert" -> buildString {
            val name = args["name"]?.jsonPrimitive?.contentOrNull ?: args["id"]?.jsonPrimitive?.contentOrNull ?: "(assistant)"
            appendLine("Create / Update Assistant \"$name\":")
            formatObjectLines(this, args, indent = "  ")
        }.trimEnd()

        "app_assistant_delete" -> {
            val target = args["target"]?.jsonPrimitive?.contentOrNull ?: "(unknown)"
            "Delete Assistant \"$target\""
        }

        "app_provider_update" -> buildString {
            val target = args["provider"]?.jsonPrimitive?.contentOrNull ?: "(provider)"
            appendLine("Update Provider \"$target\":")
            formatObjectLines(this, args, indent = "  ")
        }.trimEnd()

        "app_search_service_manage" -> buildString {
            val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "update"
            appendLine("Search Service ($action):")
            formatObjectLines(this, args, indent = "  ")
        }.trimEnd()

        "app_quick_message_manage" -> buildString {
            val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "update"
            appendLine("Quick Message ($action):")
            formatObjectLines(this, args, indent = "  ")
        }.trimEnd()

        "app_open_system_setting" -> {
            val target = args["target"]?.jsonPrimitive?.contentOrNull ?: "(setting)"
            "Open Android system settings screen: $target"
        }

        "subagent_profile_upsert" -> buildString {
            val name = args["name"]?.jsonPrimitive?.contentOrNull ?: "(profile)"
            appendLine("Save Sub-Agent Profile \"$name\":")
            formatObjectLines(this, args, indent = "  ")
        }.trimEnd()

        "subagent_profile_delete" -> {
            val target = args["target"]?.jsonPrimitive?.contentOrNull ?: "(unknown)"
            "Delete Sub-Agent Profile \"$target\""
        }

        else -> null
    }

    private fun formatObjectLines(out: StringBuilder, obj: JsonObject, indent: String) {
        obj.entries.forEach { (key, value) ->
            val lower = key.lowercase()
            val isSecret = lower in SECRET_KEYS ||
                lower.contains("password") ||
                lower.contains("secret") ||
                lower.contains("access_key") ||
                lower.contains("token") ||
                lower.endsWith("_key")
            when {
                isSecret -> out.append(indent).append(key).append(": ***\n")
                value is JsonObject -> {
                    out.append(indent).append(key).append(":\n")
                    formatObjectLines(out, value, "$indent  ")
                }
                value is JsonArray -> {
                    val preview = value.joinToString(", ") { elem ->
                        if (elem is JsonPrimitive) elem.contentOrNull ?: elem.toString() else elem.toString()
                    }.take(180)
                    out.append(indent).append(key).append(": [").append(preview).append("]\n")
                }
                else -> {
                    val str = value.jsonPrimitive.contentOrNull ?: value.toString()
                    val clipped = if (str.length > 140) str.take(140) + "…" else str
                    out.append(indent).append(key).append(": ").append(clipped).append('\n')
                }
            }
        }
    }
}
