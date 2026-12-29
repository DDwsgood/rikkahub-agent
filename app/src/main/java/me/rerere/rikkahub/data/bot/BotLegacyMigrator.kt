package me.rerere.rikkahub.data.bot

import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANTS
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANTS_IDS
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.TaskTemplate

private const val MIGRATOR_TAG = "BotLegacyMigrator"

/**
 * One-time, idempotent migration from legacy multi-assistant settings into the unified
 * single-Main-Bot + Task-Session architecture.
 *
 * Safe to call on every app startup:
 * - Once [Settings.botModeMigrated] is `true`, still guarantees the pinned
 *   [MAIN_BOT_CONVERSATION_ID] conversation and `task_sessions` row exist, normalizes restored
 *   legacy pointers/template bindings, and runs any pending versioned repair (old migrated
 *   installs / restored backups with [Settings.botMigrationVersion] below
 *   [CURRENT_MIGRATION_VERSION]), then returns.
 * - Otherwise converts legacy non-default assistants to [TaskTemplate] ([SubAgentProfile]) entries,
 *   infers global [Settings.enabledCapabilityPacks], unifies per-assistant memories into
 *   [MemoryRepository.GLOBAL_MEMORY_ID], ensures the Main Bot conversation and default assistant
 *   memory flags are configured, merges legacy assistant MCP server bindings into the pinned
 *   default assistant row (deduped; existing default bindings preserved), and marks
 *   `botModeMigrated = true` with the current migration version atomically.
 *
 * MCP migration note: in Bot mode every Task/scratchpad conversation resolves to the pinned
 * DEFAULT_ASSISTANT_ID row and filters available MCP tools through that row's `mcpServers`.
 * Import legacy bindings on first migration or when rebuilding a missing default row.
 * Preserve the configured bindings of an existing, migrated default. Main Bot itself still
 * never mounts MCP tools by runtime policy; PRIVACY_EXTERNAL is never auto-granted here.
 */
class BotLegacyMigrator internal constructor(
    private val readSettings: suspend () -> Settings,
    private val updateSettings: suspend ((Settings) -> Settings) -> Unit,
    private val memoryRepo: MemoryRepository,
    private val ensureMainBotConversationRow: suspend (botName: String) -> Unit,
    private val taskSessionRepo: TaskSessionRepository,
    private val scheduledJobRepo: ScheduledJobRepository? = null,
    private val cronJobScheduler: CronJobScheduler? = null,
) {
    constructor(
        settingsStore: SettingsStore,
        memoryRepo: MemoryRepository,
        conversationRepo: ConversationRepository,
        taskSessionRepo: TaskSessionRepository,
        scheduledJobRepo: ScheduledJobRepository? = null,
        cronJobScheduler: CronJobScheduler? = null,
    ) : this(
        readSettings = { settingsStore.awaitLoadedSettings() },
        updateSettings = { fn -> settingsStore.update(fn) },
        memoryRepo = memoryRepo,
        ensureMainBotConversationRow = { botName ->
            ensureConversationRow(conversationRepo, botName)
        },
        taskSessionRepo = taskSessionRepo,
        scheduledJobRepo = scheduledJobRepo,
        cronJobScheduler = cronJobScheduler,
    )

    private val migrationMutex = Mutex()

    suspend fun migrateIfNeeded() = migrationMutex.withLock {
        // Fail closed when settings cannot be read yet / are uninitialized: running the
        // migration against dummy/defaults would persist wrong assistants, packs and rows.
        val loaded = try {
            readSettings()
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logSafe { Log.e(MIGRATOR_TAG, "BotLegacyMigrator deferred: settings unavailable", t) }
            return@withLock
        }
        if (loaded.init) {
            logSafe { Log.w(MIGRATOR_TAG, "BotLegacyMigrator deferred: settings are not loaded yet") }
            return@withLock
        }
        if (loaded.botModeMigrated) {
            // Restored/imported settings can pair botModeMigrated=true with a stale legacy
            // assistant pointer, legacy template bindings, or a missing default row; older
            // installs/backups also lack the versioned MCP-binding repair. Normalize and repair
            // them once, preserving every other user-authored field.
            val needsNormalization = loaded.assistantId != DEFAULT_ASSISTANT_ID ||
                loaded.subAgents.any { it.assistantId != null } ||
                loaded.assistants.none { it.id == DEFAULT_ASSISTANT_ID }
            val needsVersionRepair = loaded.botMigrationVersion < CURRENT_MIGRATION_VERSION
            var bootstrapSettings = loaded
            if (needsNormalization || needsVersionRepair) {
                updateSettings { current ->
                    val normalized = if (current.botModeMigrated) {
                        normalizeAndRepairBotModeSettings(current)
                    } else {
                        current
                    }
                    bootstrapSettings = normalized
                    normalized
                }
            }
            ensureMainBotBootstrap(bootstrapSettings)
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
            val migrated = if (current.botModeMigrated) {
                normalizeAndRepairBotModeSettings(current)
            } else {
                buildMigratedSettings(current)
            }
            finalSettings = migrated
            migrated
        }

        // Step 4 (DB bootstrap): guarantee MAIN_BOT_CONVERSATION_ID exists in both conversations & task_sessions.
        ensureMainBotBootstrap(finalSettings)
        logSafe {
            Log.i(
                MIGRATOR_TAG,
                "Bot legacy migration complete: version=${finalSettings.botMigrationVersion}, " +
                    "templates=${finalSettings.subAgents.size}, " +
                    "packs=${finalSettings.enabledCapabilityPacks.map { it.wire }}, unifiedMemories=$unifiedCount",
            )
        }
    }

    private suspend fun ensureMainBotBootstrap(settings: Settings) {
        val botTitle = settings.botName.trim().ifEmpty { DEFAULT_BOT_NAME }
        ensureMainBotConversationRow(botTitle)

        val existingSession = taskSessionRepo.getById(MAIN_BOT_CONVERSATION_ID)
        val now = System.currentTimeMillis()
        val resolvedModel = CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED)
        if (existingSession == null) {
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
        } else {
            // Refresh the Main Bot snapshot row from current settings on every startup while
            // preserving runtime ledger/status/timestamps (never overwrite running state).
            val refreshed = existingSession.copy(
                title = botTitle,
                modelTier = ModelTier.BALANCED,
                resolvedModelId = resolvedModel,
                grantedPacks = settings.enabledCapabilityPacks,
                presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                updatedAtMs = now,
            )
            if (refreshed != existingSession) {
                taskSessionRepo.upsert(refreshed)
            }
        }

        // Pin legacy scheduled jobs to the Main Bot while preserving every user-authored job
        // field (name, prompt/actions, schedule, bounds, enabled state, tags, history).
        ensureScheduledJobsPinnedToMainBot()

        // Idempotently seed the built-in periodic Memory Curation scheduled job (cannot be deleted;
        // user can adjust interval, edit prompt, or disable it like any normal scheduled job).
        ensureSystemMemoryCurationJob()
    }

    private suspend fun ensureScheduledJobsPinnedToMainBot() {
        val repo = scheduledJobRepo ?: return
        runCatching {
            val mainAssistantId = DEFAULT_ASSISTANT_ID.toString()
            repo.getAll()
                .filter { it.assistantId != mainAssistantId }
                .forEach { job ->
                    repo.upsert(job.copy(assistantId = mainAssistantId))
                }
        }.onFailure { err ->
            logSafe { Log.w(MIGRATOR_TAG, "ensureScheduledJobsPinnedToMainBot failed", err) }
        }
    }

    private suspend fun ensureSystemMemoryCurationJob() {
        val repo = scheduledJobRepo ?: return
        runCatching {
            val now = System.currentTimeMillis()
            val existing = repo.getById(SYSTEM_MEMORY_CURATION_JOB_ID)
            if (existing == null) {
                val defaultJob = MemoryCurationPrompts.buildDefaultScheduledJob(
                    assistantId = DEFAULT_ASSISTANT_ID.toString(),
                    nowMs = now,
                )
                repo.upsert(defaultJob)
                cronJobScheduler?.schedule(defaultJob)
                return
            }
            val repairedExpr = repairLegacyMemoryCurationCronExpression(existing.cronExpression)
            val currentNextIfEnabled = CronJobScheduler.nextRunMs(existing.copy(enabled = true), now)
            if (repairedExpr != null || currentNextIfEnabled == null) {
                // Repair malformed unitless `@every <seconds>` persisted by earlier builds while
                // preserving the user's `enabled` toggle, custom prompt, and run history.
                val fixedCron = repairedExpr ?: DEFAULT_MEMORY_CURATION_CRON
                val repairedBase = existing.copy(
                    cronExpression = fixedCron,
                    nextRunAtMs = null,
                )
                val repairedNext = if (repairedBase.enabled) {
                    CronJobScheduler.nextRunMs(repairedBase, now)
                } else {
                    null
                }
                val repaired = repairedBase.copy(nextRunAtMs = repairedNext)
                repo.upsert(repaired)
                if (repaired.enabled) {
                    cronJobScheduler?.schedule(repaired)
                }
            } else if (existing.enabled && existing.nextRunAtMs == null) {
                cronJobScheduler?.schedule(existing)
            }
        }.onFailure { err ->
            logSafe { Log.w(MIGRATOR_TAG, "ensureSystemMemoryCurationJob failed", err) }
        }
    }

    companion object {
        /**
         * Version history:
         *  1 (implicit, `botModeMigrated = true`): legacy multi-assistant -> single Main Bot.
         *  2: merge MCP bindings on first migration or when reconstructing a missing default.
         */
        internal const val CURRENT_MIGRATION_VERSION = 2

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
            // Fresh installs default to WORKSPACE (Settings.enabledCapabilityPacks default), and
            // pre-pack legacy settings decode with that same default. migrateLegacyLocalTools()
            // still reports WORKSPACE as its baseline, but do not re-add it when the user's
            // existing global set has explicitly removed it.
            val existingGlobalPacks = settings.enabledCapabilityPacks
            fun inferredPacksFor(
                options: Collection<LocalToolOption>,
                hasMcp: Boolean,
            ): Set<CapabilityPack> {
                val inferred = CapabilityPackCatalog.migrateLegacyLocalTools(
                    options = options,
                    hasMcp = hasMcp,
                )
                return if (CapabilityPack.WORKSPACE in existingGlobalPacks) {
                    inferred
                } else {
                    inferred - CapabilityPack.WORKSPACE
                }
            }

            val existingTemplates = settings.subAgents.map { template ->
                if (template.assistantId != null) template.copy(assistantId = null) else template
            }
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

                    val inferredPacks = inferredPacksFor(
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
                        // Template execution is pinned to the Main Bot; never carry a legacy
                        // assistant binding into migrated templates.
                        assistantId = null,
                        capabilityPacks = inferredPacks,
                        modelTier = if (assistant.chatModelId != null) ModelTier.CUSTOM else ModelTier.BALANCED,
                    )
                }

            val defaultAssistant = settings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
            val inferredGlobalPacks = defaultAssistant?.let {
                inferredPacksFor(
                    options = it.localTools,
                    hasMcp = it.mcpServers.isNotEmpty(),
                )
            } ?: emptySet()

            // Other inferred packs reflect legacy per-assistant tool settings; high-risk packs
            // (screen_auto/privacy_external) are still never auto-granted (see
            // migrateLegacyLocalTools()). MCP server IDs are preserved on the pinned default
            // row below, but enabling PRIVACY_EXTERNAL stays an explicit user decision.
            val mergedGlobalPacks = existingGlobalPacks + inferredGlobalPacks

            val updatedAssistants = mergeLegacyMcpBindingsIntoDefault(settings.assistants)

            return settings.copy(
                assistantId = DEFAULT_ASSISTANT_ID,
                assistants = updatedAssistants,
                subAgents = existingTemplates + convertedTemplates,
                enabledCapabilityPacks = mergedGlobalPacks,
                botModeMigrated = true,
                botMigrationVersion = CURRENT_MIGRATION_VERSION,
            )
        }

        /**
         * Merges every legacy non-default assistant's MCP server bindings into the pinned
         * default assistant row, deduplicating server IDs. Conflict policy: the default row's
         * existing bindings and every other field are preserved (union, never overwrite); the
         * legacy rows themselves are left untouched. Never re-merge into an existing
         * migrated default: missing bindings may be deliberate user edits.
         */
        internal fun mergeLegacyMcpBindingsIntoDefault(assistants: List<Assistant>): List<Assistant> {
            val withDefault = ensureDefaultAssistantConfigured(assistants)
            val legacyBindings = assistants
                .asSequence()
                .filter { it.id != DEFAULT_ASSISTANT_ID }
                .flatMap { it.mcpServers.asSequence() }
                .toSet()
            if (legacyBindings.isEmpty()) return withDefault
            return withDefault.map { assistant ->
                if (assistant.id != DEFAULT_ASSISTANT_ID) {
                    assistant
                } else {
                    val merged = assistant.mcpServers + legacyBindings
                    if (merged == assistant.mcpServers) assistant else assistant.copy(mcpServers = merged)
                }
            }
        }

        /**
         * Normalizes restored/imported Bot-mode settings and applies any pending versioned
         * migration repair atomically. Version >= [CURRENT_MIGRATION_VERSION] is left intact
         * (including future versions), except for the pointer/template/default-row shape.
         */
        private fun normalizeAndRepairBotModeSettings(settings: Settings): Settings {
            val normalized = normalizeBotModeSettings(settings)
            if (normalized.botMigrationVersion >= CURRENT_MIGRATION_VERSION) return normalized
            return normalized.copy(
                // On an already migrated installation an empty or smaller set can be an
                // explicit user choice. Only reconstruct bindings when the row was missing.
                assistants = if (settings.assistants.none { it.id == DEFAULT_ASSISTANT_ID }) {
                    mergeLegacyMcpBindingsIntoDefault(normalized.assistants)
                } else {
                    normalized.assistants
                },
                botMigrationVersion = CURRENT_MIGRATION_VERSION,
            )
        }

        private fun normalizeBotModeSettings(settings: Settings): Settings {
            val needsPin = settings.assistantId != DEFAULT_ASSISTANT_ID
            val needsTemplateCleanup = settings.subAgents.any { it.assistantId != null }
            val hasDefault = settings.assistants.any { it.id == DEFAULT_ASSISTANT_ID }
            if (!needsPin && !needsTemplateCleanup && hasDefault) return settings
            return settings.copy(
                assistantId = if (needsPin) DEFAULT_ASSISTANT_ID else settings.assistantId,
                subAgents = if (needsTemplateCleanup) {
                    settings.subAgents.map { template ->
                        if (template.assistantId != null) template.copy(assistantId = null) else template
                    }
                } else {
                    settings.subAgents
                },
                assistants = if (hasDefault) {
                    settings.assistants
                } else {
                    ensureDefaultAssistantConfigured(settings.assistants)
                },
            )
        }

        private fun ensureDefaultAssistantConfigured(assistants: List<Assistant>): List<Assistant> {
            val hasDefault = assistants.any { it.id == DEFAULT_ASSISTANT_ID }
            if (hasDefault) {
                // Respect user's existing opt-outs (enableMemory / useGlobalMemory / enableRecentChatsReference)
                // during migration instead of silently flipping disabled privacy toggles back ON.
                return assistants
            }
            val freshDefault = DEFAULT_ASSISTANTS.first().copy(
                enableMemory = true,
                useGlobalMemory = true,
                enableRecentChatsReference = true,
            )
            return listOf(freshDefault) + assistants
        }
    }
}

private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
