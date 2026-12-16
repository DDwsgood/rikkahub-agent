package me.rerere.rikkahub.data.ai.tools

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import kotlin.uuid.Uuid

private const val TAG = "ChatToolFactory"

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

class InvalidMcpServerNamesException(val names: List<String>) :
    IllegalStateException("Invalid MCP server names: ${names.joinToString(", ")}")

/** Creates the complete tool set for one generation run, including approval resumption. */
class ChatToolFactory(
    private val json: Json,
    private val memoryRepository: MemoryRepository,
    private val conversationRepository: ConversationRepository,
    private val localTools: LocalTools,
    private val mcpManager: McpManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
) {
    suspend fun createTools(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        workspaceCwd: String? = null,
        effectiveCapabilityPacks: Set<CapabilityPack>? = null,
        isTaskWorker: Boolean = false,
    ): List<Tool> {
        val raw = buildList {
            if (isTaskWorker) {
                // Workers are read-only on L1 memory (Single-Writer: Main Bot only).
                add(buildMemoryRecallTool { memoryRepository.getGlobalMemories() })
            } else if (assistant.enableMemory) {
                val memoryAssistantId = MemoryRepository.GLOBAL_MEMORY_ID
                addAll(
                    buildMemoryTools(
                        json = json,
                        onCreation = { content, category, pinned ->
                            memoryRepository.addMemory(memoryAssistantId, content, category = category, pinned = pinned)
                        },
                        onUpdate = { id, content, category, pinned ->
                            memoryRepository.updateContent(id, content, category = category, pinned = pinned)
                        },
                        onDelete = { id -> memoryRepository.deleteMemory(id) },
                    )
                )
            }
            if (shouldUseExternalWebSearch(assistant, model) || isTaskWorker) {
                if (me.rerere.ai.provider.BuiltInTools.Search !in model.tools) {
                    addAll(createSearchTools(settings))
                }
            }
            val options = if (effectiveCapabilityPacks != null) {
                CapabilityPackCatalog.localToolOptionsFor(effectiveCapabilityPacks)
            } else {
                assistant.localTools
            }
            addAll(localTools.getTools(options))
            if (!isTaskWorker && assistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepository, assistant.id))
            }
            val allowWorkspace = effectiveCapabilityPacks == null || CapabilityPack.WORKSPACE in effectiveCapabilityPacks
            if (allowWorkspace) {
                addAll(createWorkspaceToolsIfReady(assistant.workspaceId?.toString(), workspaceCwd))
            }
            if (assistant.enabledSkills.isNotEmpty()) {
                addAll(
                    createSkillTools(
                        enabledSkills = assistant.enabledSkills,
                        allSkills = skillManager.listSkills(),
                    )
                )
            }

            val allowMcp = effectiveCapabilityPacks == null || CapabilityPack.PRIVACY_EXTERNAL in effectiveCapabilityPacks
            if (allowMcp) {
                val mcpTools = validateMcpServerNames()
                mcpTools.forEach { (serverId, serverName, tool) ->
                    add(
                        Tool(
                            name = "mcp__${serverName}__${tool.name}",
                            description = tool.description ?: "",
                            parameters = { tool.inputSchema },
                            needsApproval = { tool.needsApproval },
                            execute = { mcpManager.callTool(assistant.id, serverId, tool.name, it.jsonObject) },
                        )
                    )
                }
            }
        }
        return if (effectiveCapabilityPacks != null) {
            raw.filter { CapabilityPackCatalog.isToolAllowedForPacks(it.name, effectiveCapabilityPacks) }
        } else {
            raw.filterNot { it.name == "browser_get_cookies" }
        }
    }

    /**
     * Validates that every enabled MCP server's name can form a valid `mcp__<name>__tool`
     * surface, throwing [InvalidMcpServerNamesException] otherwise. Returns the available
     * tools so callers that need them (like [createTools]) don't have to re-fetch them.
     */
    suspend fun validateMcpServerNames(): List<Triple<Uuid, String, McpTool>> {
        val mcpTools = mcpManager.getAllAvailableTools()
        val invalidNames = mcpTools
            .map { it.second }
            .distinct()
            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
        if (invalidNames.isNotEmpty()) {
            throw InvalidMcpServerNamesException(invalidNames)
        }
        return mcpTools
    }

    private suspend fun createWorkspaceToolsIfReady(workspaceId: String?, cwd: String?): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd)
    }
}
