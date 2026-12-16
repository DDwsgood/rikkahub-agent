package me.rerere.rikkahub.data.bot

import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANTS
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANTS_IDS
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.TaskTemplate

private const val MIGRATOR_TAG = "BotLegacyMigrator"

/**
 * One-time, idempotent migration from legacy multi-assistant settings into the unified
 * single-Main-Bot + Task-Session architecture.
 *
 * Safe to call on every app startup:
 * - Once [Settings.botModeMigrated] is `true`, still guarantees the pinned
 *   [MAIN_BOT_CONVERSATION_ID] conversation and `task_sessions` row exist, then returns immediately.
 * - Otherwise converts legacy non-default assistants to [TaskTemplate] ([SubAgentProfile]) entries,
 *   infers global [Settings.enabledCapabilityPacks], unifies per-assistant memories into
 *   [MemoryRepository.GLOBAL_MEMORY_ID], ensures the Main Bot conversation and default assistant
 *   memory flags are configured, and marks `botModeMigrated = true` atomically.
 */
class BotLegacyMigrator internal constructor(
    private val readSettings: suspend () -> Settings,
    private val updateSettings: suspend ((Settings) -> Settings) -> Unit,
    private val memoryRepo: MemoryRepository,
    private val ensureMainBotConversationRow: suspend (botName: String) -> Unit,
    private val taskSessionRepo: TaskSessionRepository,
) {
    constructor(
        settingsStore: SettingsStore,
        memoryRepo: MemoryRepository,
        conversationRepo: ConversationRepository,
        taskSessionRepo: TaskSessionRepository,
    ) : this(
        readSettings = { settingsStore.awaitLoadedSettings() },
        updateSettings = { fn -> settingsStore.update(fn) },
        memoryRepo = memoryRepo,
        ensureMainBotConversationRow = { botName ->
            ensureConversationRow(conversationRepo, botName)
        },
        taskSessionRepo = taskSessionRepo,
    )

    private val migrationMutex = Mutex()

    suspend fun migrateIfNeeded() = migrationMutex.withLock {
        val loaded = readSettings()
        if (loaded.botModeMigrated) {
            ensureMainBotBootstrap(loaded)
            return@withLock
        }

        // Step 3 (run before flipping botModeMigrated so partial crashes remain retryable and idempotent):
        // Merge all per-assistant memories into __global__ with exact-text deduplication.
        // Never swallow migration failures and flip botModeMigrated=true; if unifying memories fails,
        // bail out cleanly so the next startup retries without silently losing legacy notes.
        val unifiedCount = try {
            memoryRepo.unifyAllMemoriesToGlobal()
        } catch (err: Throwable) {
            logSafe { Log.e(MIGRATOR_TAG, "unifyAllMemoriesToGlobal failed; deferring botModeMigrated", err) }
            ensureMainBotBootstrap(loaded)
            return@withLock
        }

        // Steps 1, 2, 4 (assistant settings), 5: atomic SettingsStore transaction.
        var finalSettings = loaded
        updateSettings { current ->
            val migrated = if (current.botModeMigrated) current else buildMigratedSettings(current)
            finalSettings = migrated
            migrated
        }

        // Step 4 (DB bootstrap): guarantee MAIN_BOT_CONVERSATION_ID exists in both conversations & task_sessions.
        ensureMainBotBootstrap(finalSettings)
        logSafe {
            Log.i(
                MIGRATOR_TAG,
                "Bot legacy migration complete: templates=${finalSettings.subAgents.size}, " +
                    "packs=${finalSettings.enabledCapabilityPacks.map { it.wire }}, unifiedMemories=$unifiedCount",
            )
        }
    }

    private suspend fun ensureMainBotBootstrap(settings: Settings) {
        val botTitle = settings.botName.trim().ifEmpty { DEFAULT_BOT_NAME }
        ensureMainBotConversationRow(botTitle)

        val existingSession = taskSessionRepo.getById(MAIN_BOT_CONVERSATION_ID)
        if (existingSession == null) {
            val now = System.currentTimeMillis()
            val resolvedModel = CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED)
            taskSessionRepo.upsert(
                TaskSession(
                    conversationId = MAIN_BOT_CONVERSATION_ID,
                    parentConversationId = null,
                    agentRunId = null,
                    sessionKind = SessionKind.MAIN_BOT,
                    triggerSource = TaskTriggerSource.USER_DISPATCH,
                    title = botTitle,
                    modelTier = ModelTier.BALANCED,
                    resolvedModelId = resolvedModel,
                    grantedPacks = settings.enabledCapabilityPacks,
                    presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                    status = TaskSessionStatus.RUNNING,
                    createdAtMs = now,
                    updatedAtMs = now,
                )
            )
        }
    }

    companion object {
        private const val DEFAULT_BOT_NAME = "Rikka Bot"

        private suspend fun ensureConversationRow(
            conversationRepo: ConversationRepository,
            botName: String,
        ) {
            if (conversationRepo.existsConversationById(MAIN_BOT_CONVERSATION_ID)) return
            conversationRepo.insertConversation(
                conversation = Conversation.ofId(
                    id = MAIN_BOT_CONVERSATION_ID,
                    assistantId = DEFAULT_ASSISTANT_ID,
                    newConversation = false,
                ).copy(
                    title = botName,
                    isPinned = true,
                ),
                updateSearchIndex = false,
            )
        }

        /**
         * Pure settings transformation for the one-time legacy migration.
         */
        internal fun buildMigratedSettings(settings: Settings): Settings {
            val existingTemplates = settings.subAgents
            val seenNames = existingTemplates
                .map { it.name.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toMutableSet()

            val convertedTemplates = mutableListOf<TaskTemplate>()
            settings.assistants
                .filter { it.id != DEFAULT_ASSISTANT_ID }
                .forEach { assistant ->
                    val rawName = assistant.name.trim()
                    val isUnnamedFactoryDefault = rawName.isEmpty() && assistant.id in DEFAULT_ASSISTANTS_IDS
                    if (isUnnamedFactoryDefault) return@forEach

                    val hasMeaningfulConfig = rawName.isNotEmpty() ||
                        assistant.systemPrompt.isNotBlank() ||
                        assistant.chatModelId != null ||
                        assistant.mcpServers.isNotEmpty() ||
                        assistant.localTools.size > 1
                    if (!hasMeaningfulConfig) return@forEach

                    val resolvedName = rawName.ifEmpty {
                        "Assistant ${assistant.id.toString().take(6)}"
                    }
                    if (!seenNames.add(resolvedName.lowercase())) return@forEach

                    val inferredPacks = CapabilityPackCatalog.migrateLegacyLocalTools(
                        options = assistant.localTools,
                        hasMcp = assistant.mcpServers.isNotEmpty(),
                    )
                    val summaryLine = assistant.systemPrompt
                        .lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.isNotEmpty() }
                        ?.take(120)
                        .orEmpty()

                    convertedTemplates += SubAgentProfile(
                        id = assistant.id,
                        name = resolvedName,
                        description = summaryLine,
                        systemPrompt = assistant.systemPrompt,
                        modelId = assistant.chatModelId,
                        enabled = true,
                        assistantId = assistant.id,
                        capabilityPacks = inferredPacks,
                        modelTier = if (assistant.chatModelId != null) ModelTier.CUSTOM else ModelTier.BALANCED,
                    )
                }

            val defaultAssistant = settings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
            val inferredGlobalPacks = defaultAssistant?.let {
                CapabilityPackCatalog.migrateLegacyLocalTools(
                    options = it.localTools,
                    hasMcp = it.mcpServers.isNotEmpty(),
                )
            } ?: setOf(CapabilityPack.WORKSPACE)

            val mergedGlobalPacks = buildSet {
                add(CapabilityPack.WORKSPACE)
                addAll(settings.enabledCapabilityPacks)
                addAll(inferredGlobalPacks)
            }

            val updatedAssistants = ensureDefaultAssistantConfigured(settings.assistants)

            return settings.copy(
                assistantId = DEFAULT_ASSISTANT_ID,
                assistants = updatedAssistants,
                subAgents = existingTemplates + convertedTemplates,
                enabledCapabilityPacks = mergedGlobalPacks,
                botModeMigrated = true,
            )
        }

        private fun ensureDefaultAssistantConfigured(assistants: List<Assistant>): List<Assistant> {
            val hasDefault = assistants.any { it.id == DEFAULT_ASSISTANT_ID }
            val baseList = if (hasDefault) {
                assistants
            } else {
                listOf(DEFAULT_ASSISTANTS.first()) + assistants
            }
            return baseList.map { assistant ->
                if (assistant.id == DEFAULT_ASSISTANT_ID) {
                    assistant.copy(
                        enableMemory = true,
                        useGlobalMemory = true,
                        enableRecentChatsReference = true,
                    )
                } else {
                    assistant
                }
            }
        }
    }
}

private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
