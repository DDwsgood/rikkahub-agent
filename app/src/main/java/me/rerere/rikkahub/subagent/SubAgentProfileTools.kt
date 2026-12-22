package me.rerere.rikkahub.subagent

import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import kotlin.uuid.Uuid

private fun jsonText(obj: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(obj.toString()))

fun subagentProfileListTool(settingsStore: SettingsStore): Tool = Tool(
    name = "subagent_profile_list",
    description = "List all configured sub-agent profiles (including linked Assistant profiles, model overrides, enabled state, and timeout/trip defaults).",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        val settings = settingsStore.settingsFlow.first()
        val assistantNames = settings.assistants.associate { it.id to it.name }
        val modelNames = settings.providers.flatMap { it.models }.associate { it.id to "${it.displayName} (${it.modelId})" }
        jsonText(buildJsonObject {
            put("count", settings.subAgents.size)
            put("profiles", buildJsonArray {
                settings.subAgents.forEach { p ->
                    add(buildJsonObject {
                        put("id", p.id.toString())
                        put("name", p.name)
                        put("description", p.description)
                        put("enabled", p.enabled)
                        p.modelId?.let { mid ->
                            put("model_id", mid.toString())
                            modelNames[mid]?.let { put("model_display", it) }
                        }
                        p.assistantId?.let { aid ->
                            put("assistant_id", aid.toString())
                            assistantNames[aid]?.let { put("assistant_name", it) }
                        }
                        p.defaultTimeoutSeconds?.let { put("default_timeout_seconds", it) }
                        p.defaultMaxTrips?.let { put("default_max_trips", it) }
                        put("capability_packs", buildJsonArray {
                            p.capabilityPacks.orEmpty().map { it.wire }.sorted().forEach { add(JsonPrimitive(it)) }
                        })
                        p.modelTier?.let { put("model_tier", it.wire) }
                        p.workspaceCwd?.let { put("workspace_cwd", it) }
                        put("presentation_mode", p.presentationMode.wire)
                        put("system_prompt", p.systemPrompt)
                    })
                }
            })
        })
    },
)

fun subagentProfileUpsertTool(settingsStore: SettingsStore): Tool = Tool(
    name = "subagent_profile_upsert",
    description = "Create or update a named sub-agent profile. Matches existing profile by `id` or case-insensitive `name`. Can bind a full Assistant profile (`assistant_id` or `assistant_name`) so the sub-agent inherits that assistant's tools, skills, MCP servers, and workspace.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string"); put("description", "Optional existing profile UUID to update") })
                put("name", buildJsonObject { put("type", "string"); put("description", "Unique specialist name (e.g. 'researcher', 'coder')") })
                put("description", buildJsonObject { put("type", "string"); put("description", "Short summary of when to delegate to this sub-agent") })
                put("system_prompt", buildJsonObject { put("type", "string"); put("description", "Additional instructions prepended to tasks dispatched to this profile") })
                put("model_id", buildJsonObject { put("type", "string"); put("description", "Optional model UUID, modelId, or display name; pass empty string to clear") })
                put("assistant_id", buildJsonObject { put("type", "string"); put("description", "Optional Assistant UUID or exact name to bind full profile; pass empty string to clear") })
                put("enabled", buildJsonObject { put("type", "boolean"); put("description", "Whether this profile is active for dispatch (default true)") })
                put("default_timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Optional default timeout in seconds (>=10)") })
                put("default_max_trips", buildJsonObject { put("type", "integer"); put("description", "Optional default max trips (1..30)") })
                put("capability_packs", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            me.rerere.rikkahub.data.bot.CapabilityPack.entries.forEach { add(JsonPrimitive(it.wire)) }
                        })
                    })
                    put("description", "Replace template capability packs (workspace/browser_interact/phone_daily/screen_auto/privacy_external).")
                })
                put("model_tier", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add(JsonPrimitive("fast")); add(JsonPrimitive("balanced")); add(JsonPrimitive("deep")); add(JsonPrimitive("custom")) })
                })
                put("workspace_cwd", buildJsonObject { put("type", "string"); put("description", "Optional default /workspace cwd; empty string clears") })
                put("presentation_mode", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add(JsonPrimitive("internal_report")); add(JsonPrimitive("direct_deliverable")) })
                })
            },
            required = listOf("name"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val obj = input.jsonObject
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name.isEmpty()) {
            return@Tool jsonText(buildJsonObject {
                put("error", "invalid_name")
                put("detail", "name is required and must not be blank")
            })
        }
        val idArg = obj["id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val parsedId = idArg?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (idArg != null && parsedId == null) {
            return@Tool jsonText(buildJsonObject {
                put("error", "invalid_id")
                put("detail", "id '$idArg' is not a valid UUID")
            })
        }

        val hasModelArg = obj.containsKey("model_id")
        val rawModel = obj["model_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val hasAssistantArg = obj.containsKey("assistant_id")
        val rawAsst = obj["assistant_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

        var errorCode: String? = null
        var errorDetail: String? = null
        var savedProfile: SubAgentProfile? = null
        var wasUpdated = false

        // Perform lookup, validation, and dedupe atomically inside settingsStore.update so
        // concurrent upserts cannot insert duplicate-named profiles.
        settingsStore.update { latest ->
            val existingById = parsedId?.let { id -> latest.subAgents.firstOrNull { it.id == id } }
            val existingByName = latest.subAgents.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (existingById != null && existingByName != null && existingById.id != existingByName.id) {
                errorCode = "duplicate_name"
                errorDetail = "Another sub-agent profile already uses the name '$name'."
                return@update latest
            }
            val existing = existingById ?: existingByName

            val resolvedModelId: Uuid? = if (!hasModelArg) {
                existing?.modelId
            } else if (rawModel.isEmpty()) {
                null
            } else {
                when (val res = SubAgentModelResolver.resolve(rawModel, latest.providers)) {
                    is SubAgentModelResolver.Result.Resolved -> res.modelId
                    is SubAgentModelResolver.Result.Inherit -> null
                    is SubAgentModelResolver.Result.Failed -> {
                        errorCode = "invalid_model"
                        errorDetail = res.message
                        return@update latest
                    }
                }
            }

            val resolvedAssistantId: Uuid? = if (!hasAssistantArg) {
                existing?.assistantId
            } else if (rawAsst.isEmpty()) {
                null
            } else {
                val asstUuid = runCatching { Uuid.parse(rawAsst) }.getOrNull()
                val found = latest.assistants.firstOrNull {
                    (asstUuid != null && it.id == asstUuid) || it.name.equals(rawAsst, ignoreCase = true)
                }
                if (found == null) {
                    errorCode = "assistant_not_found"
                    errorDetail = "No assistant matched '$rawAsst'"
                    return@update latest
                }
                found.id
            }

            val parsedPacks: Set<me.rerere.rikkahub.data.bot.CapabilityPack>? =
                (obj["capability_packs"] as? kotlinx.serialization.json.JsonArray)?.let { arr ->
                    val parsed = linkedSetOf<me.rerere.rikkahub.data.bot.CapabilityPack>()
                    val unknown = mutableListOf<String>()
                    arr.forEach { el ->
                        val raw = el.jsonPrimitive.contentOrNull?.trim().orEmpty()
                        if (raw.isEmpty()) return@forEach
                        val pack = me.rerere.rikkahub.data.bot.CapabilityPack.fromWire(raw)
                        if (pack != null) parsed += pack else unknown += raw
                    }
                    if (unknown.isNotEmpty()) {
                        errorCode = "invalid_capability_pack"
                        errorDetail = "Unknown capability packs: ${unknown.joinToString(", ")}"
                        return@update latest
                    }
                    parsed
                }
            val parsedTier: me.rerere.rikkahub.data.bot.ModelTier? =
                obj["model_tier"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { me.rerere.rikkahub.data.bot.ModelTier.fromWire(it) }
            val parsedPresentation: me.rerere.rikkahub.data.bot.TaskPresentationMode? =
                obj["presentation_mode"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { me.rerere.rikkahub.data.bot.TaskPresentationMode.fromWire(it) }
            val target = SubAgentProfile(
                id = existing?.id ?: parsedId ?: Uuid.random(),
                name = name,
                description = obj["description"]?.jsonPrimitive?.contentOrNull ?: existing?.description.orEmpty(),
                systemPrompt = obj["system_prompt"]?.jsonPrimitive?.contentOrNull ?: existing?.systemPrompt.orEmpty(),
                modelId = resolvedModelId,
                enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: existing?.enabled ?: true,
                assistantId = resolvedAssistantId,
                defaultTimeoutSeconds = if (obj.containsKey("default_timeout_seconds")) {
                    obj["default_timeout_seconds"]?.jsonPrimitive?.intOrNull?.coerceIn(10, 3600)
                } else {
                    existing?.defaultTimeoutSeconds
                },
                defaultMaxTrips = if (obj.containsKey("default_max_trips")) {
                    obj["default_max_trips"]?.jsonPrimitive?.intOrNull?.coerceIn(1, SubAgentDefaults.MAX_MAX_TRIPS)
                } else {
                    existing?.defaultMaxTrips
                },
                capabilityPacks = parsedPacks ?: existing?.capabilityPacks ?: setOf(me.rerere.rikkahub.data.bot.CapabilityPack.WORKSPACE),
                modelTier = parsedTier ?: existing?.modelTier ?: me.rerere.rikkahub.data.bot.ModelTier.BALANCED,
                workspaceCwd = if (obj.containsKey("workspace_cwd")) {
                    obj["workspace_cwd"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    existing?.workspaceCwd
                },
                presentationMode = parsedPresentation ?: existing?.presentationMode
                    ?: me.rerere.rikkahub.data.bot.TaskPresentationMode.INTERNAL_REPORT,
            )
            savedProfile = target
            wasUpdated = existing != null

            val idx = latest.subAgents.indexOfFirst { it.id == target.id }
            val next = if (idx >= 0) {
                latest.subAgents.toMutableList().apply { set(idx, target) }
            } else {
                latest.subAgents + target
            }
            latest.copy(subAgents = next)
        }

        if (errorCode != null) {
            return@Tool jsonText(buildJsonObject {
                put("error", errorCode!!)
                put("detail", errorDetail.orEmpty())
            })
        }
        val target = savedProfile!!
        jsonText(buildJsonObject {
            put("success", true)
            put("action", if (wasUpdated) "updated" else "created")
            put("id", target.id.toString())
            put("name", target.name)
            put("enabled", target.enabled)
            target.assistantId?.let { put("assistant_id", it.toString()) }
            target.modelId?.let { put("model_id", it.toString()) }
        })
    },
)

fun subagentProfileDeleteTool(settingsStore: SettingsStore): Tool = Tool(
    name = "subagent_profile_delete",
    description = "Delete a configured sub-agent profile by `id` or case-insensitive `name`.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("target", buildJsonObject { put("type", "string"); put("description", "Profile UUID or name") })
            },
            required = listOf("target"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val key = input.jsonObject["target"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (key.isEmpty()) {
            return@Tool jsonText(buildJsonObject {
                put("error", "missing_target")
                put("detail", "target (id or name) is required")
            })
        }
        val keyUuid = runCatching { Uuid.parse(key) }.getOrNull()
        var deletedName: String? = null
        settingsStore.update { latest ->
            val found = latest.subAgents.firstOrNull {
                (keyUuid != null && it.id == keyUuid) || it.name.equals(key, ignoreCase = true)
            }
            if (found != null) {
                deletedName = found.name
                latest.copy(subAgents = latest.subAgents.filterNot { it.id == found.id })
            } else {
                latest
            }
        }
        if (deletedName == null) {
            jsonText(buildJsonObject {
                put("error", "profile_not_found")
                put("detail", "No sub-agent profile matched '$key'")
            })
        } else {
            jsonText(buildJsonObject {
                put("success", true)
                put("deleted_name", deletedName)
            })
        }
    },
)
