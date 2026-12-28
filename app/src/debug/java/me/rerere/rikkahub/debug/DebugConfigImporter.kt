package me.rerere.rikkahub.debug

import android.content.Context
import android.content.Intent
import java.io.File
import java.net.URI
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.datastore.AiLogLevel
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.service.TelegramBotService
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.search.SearchServiceOptions
import org.koin.core.context.GlobalContext

private enum class ProviderType { OPENAI, GOOGLE, CLAUDE }

private data class ModelSpec(
    val id: Uuid?,
    val modelId: String,
    val displayName: String?,
    val type: ModelType?,
    val abilities: List<ModelAbility>?,
    val tools: Set<BuiltInTools>?,
    val contextLength: Int?,
)

private data class ProviderSpec(
    val type: ProviderType,
    val id: Uuid?,
    val name: String?,
    val enabled: Boolean?,
    val apiKey: String?,
    val baseUrl: String?,
    val models: List<ModelSpec>?,
    val chatCompletionsPath: String? = null,
    val responsesPath: String? = null,
    val useResponseApi: Boolean? = null,
    val promptCaching: Boolean? = null,
    val includeHistoryReasoning: Boolean? = null,
    val vertexAI: Boolean? = null,
    val useServiceAccount: Boolean? = null,
    val privateKey: String? = null,
    val serviceAccountEmail: String? = null,
    val location: String? = null,
    val projectId: String? = null,
    val promptCacheTtl: ClaudePromptCacheTtl? = null,
)

private data class DefaultsSpec(
    val chatModel: String?,
    val fastModel: String?,
    val deepModelPresent: Boolean,
    val deepModel: String?,
)

private data class SearchServiceSpec(
    val type: String,
    val id: Uuid?,
    val apiKey: String?,
)

private data class SelectedSearch(
    val rawString: String?,
    val index: Int?,
)

private data class SearchSpec(
    val services: List<SearchServiceSpec>?,
    val selected: SelectedSearch?,
    val enableWebFetchTools: Boolean?,
)

private data class FlagsSpec(
    val botModeMigrated: Boolean?,
    val prootSetupCompleted: Boolean?,
    val developerMode: Boolean?,
    val aiLogLevel: AiLogLevel?,
)

private data class BotSpec(
    val name: String?,
    val soulPrompt: String?,
)

private data class AssistantSpec(
    val workspaceIdPresent: Boolean,
    val workspaceId: Uuid?,
    val workspaceName: String?,
    val enableWebSearch: Boolean?,
    val streamOutput: Boolean?,
    val enableMemory: Boolean?,
    val useGlobalMemory: Boolean?,
)

private data class TelegramSpec(
    val token: String?,
    val enabled: Boolean?,
    val defaultChatIdPresent: Boolean,
    val defaultChatId: Long?,
    val whitelist: Set<Long>?,
    val streamScreenshots: Boolean?,
    val assistantIdPresent: Boolean,
    val assistantId: String?,
    val start: Boolean?,
)

private data class ToolApprovalSpec(
    val permissionMode: ChatPermissionMode?,
    val allowBuiltInServerToolsInManual: Boolean?,
)

private data class ImportPlan(
    val providers: List<ProviderSpec>,
    val defaults: DefaultsSpec?,
    val search: SearchSpec?,
    val capabilityPacks: Set<CapabilityPack>?,
    val flags: FlagsSpec?,
    val bot: BotSpec?,
    val assistant: AssistantSpec?,
    val telegram: TelegramSpec?,
    val toolApproval: ToolApprovalSpec?,
)

private data class WorkspaceBinding(
    val change: Boolean,
    val id: Uuid?,
    val name: String?,
)

internal object DebugConfigImporter {
    private const val MAX_SECRET_LENGTH = 8192
    private const val MAX_URL_LENGTH = 2048
    private const val MAX_TEXT_LENGTH = 20_000

    private inline fun <reified T : Any> koinGet(): T? =
        runCatching { GlobalContext.get().get<T>() }.getOrNull()

    suspend fun importConfig(context: Context, intent: Intent): JsonObject {
        val startedAt = System.currentTimeMillis()
        val requestId = intent.getStringExtra("requestId")
        val deleteSource = intent.getBooleanExtra("deleteSource", true)
        var sourceFile: File? = null
        var sourceDeleted = false
        var sourceDeleteAttempted = false

        fun deleteSourceWithRetry(target: File): Boolean {
            repeat(2) {
                val deleted = runCatching { target.delete() }.getOrDefault(false)
                if (deleted || !target.exists()) return true
            }
            return !target.exists()
        }

        fun finalizeSourceDeletion(): Boolean {
            if (!deleteSource) return false
            if (sourceDeleteAttempted) return sourceDeleted
            sourceDeleteAttempted = true
            val target = sourceFile ?: return sourceDeleted
            val deleted = deleteSourceWithRetry(target)
            sourceDeleted = deleted
            if (deleted) sourceFile = null
            return deleted
        }

        try {
            val file = DebugBridgeSupport.resolveReadableConfig(context, intent.getStringExtra("path"))
            sourceFile = file
            val bytes = try {
                DebugBridgeSupport.readFileBounded(file, DebugBridgeSupport.MAX_CONFIG_BYTES.toInt())
            } catch (e: DebugBridgeException) {
                throw e
            } catch (_: Throwable) {
                throw DebugBridgeException("config_read_failed")
            }
            if (bytes.isEmpty()) throw DebugBridgeException("config_file_empty")
            if (bytes.size > DebugBridgeSupport.MAX_CONFIG_BYTES) {
                throw DebugBridgeException("config_file_too_large")
            }
            val text = String(bytes, Charsets.UTF_8)
            val rootElement = try {
                JsonInstant.parseToJsonElement(text)
            } catch (_: Throwable) {
                throw DebugBridgeException("invalid_config_json")
            }
            val root = rootElement as? JsonObject
                ?: throw DebugBridgeException("invalid_config", "root must be a JSON object")
            val plan = parsePlan(root)
            val workspaceBinding = resolveWorkspace(plan.assistant)

            val settingsStore = koinGet<SettingsStore>()
                ?: throw DebugBridgeException("invalid_state", "settings store unavailable")
            val applied = mutableListOf<String>()
            val providerSummaries = mutableListOf<JsonObject>()
            val warnings = mutableListOf<String>()
            var updatedSettings: Settings? = null
            var previousSettings: Settings? = null
            var settingsApplied = false
            var toolApprovalApplied = false
            var telegramPrefsApplied = false
            var toolApprovalBefore: Pair<ChatPermissionMode, Boolean>? = null
            var telegramBefore: TelegramBotConfig? = null
            var toolApprovalPrefs: ToolApprovalPreferences? = null
            var telegramPrefs: TelegramBotPreferences? = null
            var telegramStartRequested = false
            var telegramStartError: String? = null

            val settingsAppliedFields = mutableListOf<String>()
            val settingsProviderSummaries = mutableListOf<JsonObject>()
            try {
                settingsStore.update { current ->
                    previousSettings = current
                    val next = applySettings(
                        current = current,
                        plan = plan,
                        workspaceBinding = workspaceBinding,
                        applied = settingsAppliedFields,
                        providerSummaries = settingsProviderSummaries,
                        warnings = warnings,
                    )
                    updatedSettings = next
                    next
                }
                settingsApplied = true
                applied += settingsAppliedFields
                providerSummaries += settingsProviderSummaries

                plan.toolApproval?.let { spec ->
                    val prefs = koinGet<ToolApprovalPreferences>() ?: ToolApprovalPreferences(context)
                    toolApprovalPrefs = prefs
                    toolApprovalBefore = prefs.currentPermissionMode() to
                        prefs.currentAllowBuiltInServerToolsInManual()
                    spec.permissionMode?.let {
                        prefs.setPermissionMode(it)
                        toolApprovalApplied = true
                        applied += "toolApproval.permissionMode"
                    }
                    spec.allowBuiltInServerToolsInManual?.let {
                        prefs.setAllowBuiltInServerToolsInManual(it)
                        toolApprovalApplied = true
                        applied += "toolApproval.allowBuiltInServerToolsInManual"
                    }
                }

                plan.telegram?.let { spec ->
                    val prefs = koinGet<TelegramBotPreferences>() ?: TelegramBotPreferences(context)
                    telegramPrefs = prefs
                    telegramBefore = prefs.current()
                    prefs.update { cfg ->
                        cfg.copy(
                            token = spec.token ?: cfg.token,
                            enabled = spec.enabled ?: cfg.enabled,
                            defaultChatId = if (spec.defaultChatIdPresent) spec.defaultChatId else cfg.defaultChatId,
                            whitelist = spec.whitelist ?: cfg.whitelist,
                            streamScreenshots = spec.streamScreenshots ?: cfg.streamScreenshots,
                            assistantId = if (spec.assistantIdPresent) spec.assistantId else cfg.assistantId,
                        )
                    }
                    telegramPrefsApplied = true
                    if (spec.token != null) applied += "telegram.token"
                    if (spec.enabled != null) applied += "telegram.enabled"
                    if (spec.defaultChatIdPresent) applied += "telegram.defaultChatId"
                    if (spec.whitelist != null) applied += "telegram.whitelist"
                    if (spec.streamScreenshots != null) applied += "telegram.streamScreenshots"
                    if (spec.assistantIdPresent) applied += "telegram.assistantId"
                    if (spec.start != null) applied += "telegram.start"
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                val rolledBack = mutableListOf<String>()
                var rollbackFailed = false
                val settingsMaybeWritten = settingsApplied || updatedSettings != null
                if (settingsMaybeWritten) {
                    val before = previousSettings
                    if (before != null) {
                        val ok = runCatching { settingsStore.update { before } }.isSuccess
                        if (ok) {
                            rolledBack += "settings"
                            settingsApplied = false
                        } else {
                            rollbackFailed = true
                        }
                    } else {
                        rollbackFailed = true
                    }
                }
                if (toolApprovalApplied) {
                    val before = toolApprovalBefore
                    val prefs = toolApprovalPrefs
                    if (before != null && prefs != null) {
                        val modeRestored = runCatching { prefs.setPermissionMode(before.first) }.isSuccess
                        val allowRestored = runCatching {
                            prefs.setAllowBuiltInServerToolsInManual(before.second)
                        }.isSuccess
                        if (modeRestored && allowRestored) rolledBack += "toolApproval" else rollbackFailed = true
                    } else {
                        rollbackFailed = true
                    }
                }
                if (telegramPrefsApplied) {
                    val before = telegramBefore
                    val prefs = telegramPrefs
                    if (before != null && prefs != null) {
                        val ok = runCatching { prefs.update { before } }.isSuccess
                        if (ok) rolledBack += "telegram" else rollbackFailed = true
                    } else {
                        rollbackFailed = true
                    }
                }
                val errorCode: String
                val errorDetail: String?
                if (t is DebugBridgeException) {
                    errorCode = t.code
                    errorDetail = t.message?.takeIf { it != t.code }?.take(300)
                } else {
                    errorCode = "internal_error"
                    errorDetail = t::class.java.simpleName.ifBlank { "unknown" }
                }
                val deleted = finalizeSourceDeletion()
                if (deleteSource && !deleted) warnings += "source_delete_failed"
                if (rollbackFailed) warnings += "partial_apply_rollback_failed"
                val partialApplied = rollbackFailed && applied.isNotEmpty()
                val appliedSnapshot = applied.toList()
                val rolledBackSnapshot = rolledBack.toList()
                val warningSnapshot = warnings.toList()
                return DebugBridgeSupport.report(
                    action = DebugBridgeReceiver.ACTION_IMPORT_CONFIG,
                    requestId = requestId,
                    startedAtMs = startedAt,
                    ok = false,
                ) {
                    put("error", errorCode)
                    errorDetail?.takeIf { it.isNotBlank() }?.let { put("detail", it) }
                    put("partialApplied", partialApplied)
                    putJsonArray("appliedFields") { appliedSnapshot.forEach { add(it) } }
                    putJsonArray("rolledBackFields") { rolledBackSnapshot.forEach { add(it) } }
                    putJsonArray("warnings") { warningSnapshot.forEach { add(it) } }
                    put("sourceDeleted", deleted)
                    put("sourceRetained", !deleteSource)
                }
            }

            plan.telegram?.let { spec ->
                if (spec.enabled == false) {
                    // Disable import path: cancel Telegram-owned appScope generations before
                    // stopping the service (the service-scope watcher may not get to finish).
                    runCatching { TelegramBotService.cancelActiveTurnsForDisable() }
                    runCatching { TelegramBotService.stop(context) }
                }
                if (spec.start == true) {
                    telegramStartRequested = true
                    runCatching { TelegramBotService.start(context) }.onFailure {
                        telegramStartError = it::class.java.simpleName
                    }
                }
            }
            val toolApprovalSummary = if (plan.toolApproval != null) {
                summarizeToolApproval(toolApprovalPrefs)
            } else {
                null
            }
            val telegramSummary = if (plan.telegram != null) {
                summarizeTelegram(telegramPrefs, plan.telegram, telegramStartRequested, telegramStartError)
            } else {
                null
            }

            if (deleteSource) {
                val deleted = finalizeSourceDeletion()
                if (!deleted) warnings += "source_delete_failed"
            }
            val finalSettings = updatedSettings ?: settingsStore.awaitLoadedSettings()

            val defaultAssistant = finalSettings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
            val selectedChatModel = finalSettings.findModelById(finalSettings.chatModelId)
            val selectedFastModel = finalSettings.findModelById(finalSettings.fastModelId)
            val selectedDeepModel = finalSettings.deepModelId?.let { finalSettings.findModelById(it) }

            return DebugBridgeSupport.report(
                action = DebugBridgeReceiver.ACTION_IMPORT_CONFIG,
                requestId = requestId,
                startedAtMs = startedAt,
            ) {
                put("sourceFileName", file.name)
                put("sourceDeleted", sourceDeleted)
                put("sourceRetained", !deleteSource)
                putJsonArray("appliedFields") { applied.forEach { add(it) } }
                putJsonArray("providers") { providerSummaries.forEach { add(it) } }
                putJsonObject("defaults") {
                    put("chatModelId", finalSettings.chatModelId.toString())
                    selectedChatModel?.let {
                        put("chatModel", it.modelId)
                        put("chatModelDisplayName", it.displayName)
                    }
                    put("fastModelId", finalSettings.fastModelId.toString())
                    selectedFastModel?.let { put("fastModel", it.modelId) }
                    finalSettings.deepModelId?.let { put("deepModelId", it.toString()) }
                    selectedDeepModel?.let { put("deepModel", it.modelId) }
                }
                put(
                    "search",
                    DebugBridgeSupport.summarizeSearch(
                        finalSettings.searchServices,
                        finalSettings.searchServiceSelected,
                        finalSettings.enableWebFetchTools,
                    ),
                )
                putJsonArray("capabilityPacks") {
                    finalSettings.enabledCapabilityPacks.map { it.wire }.sorted().forEach { add(it) }
                }
                putJsonObject("flags") {
                    put("botModeMigrated", finalSettings.botModeMigrated)
                    put("prootSetupCompleted", finalSettings.prootSetupCompleted)
                    put("developerMode", finalSettings.developerMode)
                    put("aiLogLevel", finalSettings.aiLogLevel.preferenceName)
                }
                putJsonObject("assistant") {
                    put("id", DEFAULT_ASSISTANT_ID.toString())
                    defaultAssistant?.workspaceId?.let { put("workspaceId", it.toString()) }
                    resolvedWorkspaceName(finalSettings, workspaceBinding)?.let { put("workspaceName", it) }
                    defaultAssistant?.let {
                        put("enableWebSearch", it.enableWebSearch)
                        put("streamOutput", it.streamOutput)
                    }
                }
                toolApprovalSummary?.let { put("toolApproval", it) }
                telegramSummary?.let { put("telegram", it) }
                putJsonArray("warnings") { warnings.forEach { add(it) } }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            val hadSource = sourceFile != null
            val deleted = finalizeSourceDeletion()
            val warningSnapshot = mutableListOf<String>()
            if (hadSource && deleteSource && !deleted) warningSnapshot += "source_delete_failed"
            val errorCode: String
            val errorDetail: String?
            if (t is DebugBridgeException) {
                errorCode = t.code
                errorDetail = t.message?.takeIf { it != t.code }?.take(300)
            } else {
                errorCode = "internal_error"
                errorDetail = t::class.java.simpleName.ifBlank { "unknown" }
            }
            return DebugBridgeSupport.report(
                action = DebugBridgeReceiver.ACTION_IMPORT_CONFIG,
                requestId = requestId,
                startedAtMs = startedAt,
                ok = false,
            ) {
                put("error", errorCode)
                errorDetail?.takeIf { it.isNotBlank() }?.let { put("detail", it) }
                put("sourceDeleted", deleted)
                put("sourceRetained", !deleteSource)
                putJsonArray("warnings") { warningSnapshot.forEach { add(it) } }
            }
        } finally {
            val pendingSource = sourceFile
            if (deleteSource && !sourceDeleteAttempted && pendingSource != null) {
                sourceDeleteAttempted = true
                val deleted = deleteSourceWithRetry(pendingSource)
                if (deleted || !pendingSource.exists()) {
                    sourceDeleted = true
                    sourceFile = null
                }
            }
        }
    }

    private fun resolvedWorkspaceName(settings: Settings, binding: WorkspaceBinding): String? {
        val workspaceId = settings.assistants
            .firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
            ?.workspaceId
            ?: return null
        return binding.name?.takeIf { binding.id == workspaceId }
    }

    private fun parsePlan(root: JsonObject): ImportPlan {
        val version = root.optIntStrict("version", "version")
        if (version != null && version != 1) {
            throw DebugBridgeException("unsupported_config_version")
        }
        val providers = root.optArrayStrict("providers", "providers")?.mapIndexed { index, element ->
            val obj = element as? JsonObject
                ?: throw DebugBridgeException("invalid_config", "providers[$index] must be an object")
            parseProvider(obj, "providers[$index]")
        }.orEmpty()

        val defaults = root.optObjectStrict("defaults", "defaults")?.let { parseDefaults(it) }
        val search = root.optObjectStrict("search", "search")?.let { parseSearch(it) }
        val capabilityPacks = root.optArrayStrict("capabilityPacks", "capabilityPacks")?.let { array ->
            array.mapIndexed { index, element ->
                val primitive = element as? JsonPrimitive
                if (primitive == null || !primitive.isString) {
                    throw DebugBridgeException("invalid_config", "capabilityPacks[$index] must be a string")
                }
                val raw = primitive.content.trim()
                CapabilityPack.fromWire(raw)
                    ?: throw DebugBridgeException(
                        "invalid_config",
                        "capabilityPacks[$index] is not a known pack (workspace, browser_interact, phone_daily, screen_auto, privacy_external)",
                    )
            }.toSet()
        }
        val flags = root.optObjectStrict("flags", "flags")?.let { parseFlags(it) }
        val bot = root.optObjectStrict("bot", "bot")?.let { parseBot(it) }
        val assistant = root.optObjectStrict("assistant", "assistant")?.let { parseAssistant(it) }
        val telegram = root.optObjectStrict("telegram", "telegram")?.let { parseTelegram(it) }
        val toolApproval = root.optObjectStrict("toolApproval", "toolApproval")?.let { parseToolApproval(it) }

        return ImportPlan(
            providers = providers,
            defaults = defaults,
            search = search,
            capabilityPacks = capabilityPacks,
            flags = flags,
            bot = bot,
            assistant = assistant,
            telegram = telegram,
            toolApproval = toolApproval,
        )
    }

    private fun parseProvider(obj: JsonObject, path: String): ProviderSpec {
        val typeRaw = obj.optStringStrict("type", "$path.type")?.trim()?.lowercase() ?: "openai"
        val type = when (typeRaw) {
            "openai" -> ProviderType.OPENAI
            "google" -> ProviderType.GOOGLE
            "claude" -> ProviderType.CLAUDE
            else -> throw DebugBridgeException("invalid_config", "$path.type must be openai, google, or claude")
        }
        val id = obj.optStringStrict("id", "$path.id")?.let { parseUuid(it, "$path.id") }
        val name = obj.optStringStrict("name", "$path.name")?.let { cleanSingleLine(it, "$path.name", 120) }
        val enabled = obj.optBoolStrict("enabled", "$path.enabled")
        val apiKey = obj.optStringStrict("apiKey", "$path.apiKey")?.let { cleanSecret(it, "$path.apiKey") }
        val baseUrl = obj.optStringStrict("baseUrl", "$path.baseUrl")?.let { validateBaseUrl(it, "$path.baseUrl") }

        val modelsArray = obj.optArrayStrict("models", "$path.models")
        val singleModel = obj.optStringStrict("model", "$path.model")
        if (modelsArray != null && singleModel != null) {
            throw DebugBridgeException("invalid_config", "$path.models and $path.model cannot both be set")
        }
        val models = when {
            modelsArray != null -> modelsArray.mapIndexed { index, element ->
                val modelObj = element as? JsonObject
                    ?: throw DebugBridgeException("invalid_config", "$path.models[$index] must be an object")
                parseModel(modelObj, "$path.models[$index]")
            }

            singleModel != null -> listOf(
                ModelSpec(
                    id = null,
                    modelId = cleanModelId(singleModel, "$path.model"),
                    displayName = null,
                    type = null,
                    abilities = null,
                    tools = null,
                    contextLength = null,
                )
            )

            else -> null
        }

        return ProviderSpec(
            type = type,
            id = id,
            name = name,
            enabled = enabled,
            apiKey = apiKey,
            baseUrl = baseUrl,
            models = models,
            chatCompletionsPath = obj.optStringStrict("chatCompletionsPath", "$path.chatCompletionsPath")
                ?.let { validateApiPath(it, "$path.chatCompletionsPath") },
            responsesPath = obj.optStringStrict("responsesPath", "$path.responsesPath")
                ?.let { validateApiPath(it, "$path.responsesPath") },
            useResponseApi = obj.optBoolStrict("useResponseApi", "$path.useResponseApi"),
            promptCaching = obj.optBoolStrict("promptCaching", "$path.promptCaching"),
            includeHistoryReasoning = obj.optBoolStrict(
                "includeHistoryReasoning",
                "$path.includeHistoryReasoning",
            ),
            vertexAI = obj.optBoolStrict("vertexAI", "$path.vertexAI"),
            useServiceAccount = obj.optBoolStrict("useServiceAccount", "$path.useServiceAccount"),
            privateKey = obj.optStringStrict("privateKey", "$path.privateKey")?.let {
                cleanMultiline(it, "$path.privateKey", MAX_TEXT_LENGTH)
            },
            serviceAccountEmail = obj.optStringStrict("serviceAccountEmail", "$path.serviceAccountEmail")
                ?.let { cleanSingleLine(it, "$path.serviceAccountEmail", 320, allowBlank = true) },
            location = obj.optStringStrict("location", "$path.location")
                ?.let { cleanSingleLine(it, "$path.location", 120, allowBlank = true) },
            projectId = obj.optStringStrict("projectId", "$path.projectId")
                ?.let { cleanSingleLine(it, "$path.projectId", 200, allowBlank = true) },
            promptCacheTtl = obj.optStringStrict("promptCacheTtl", "$path.promptCacheTtl")?.let { raw ->
                when (raw.trim().lowercase()) {
                    "5m" -> ClaudePromptCacheTtl.FIVE_MINUTES
                    "1h" -> ClaudePromptCacheTtl.ONE_HOUR
                    else -> throw DebugBridgeException("invalid_config", "$path.promptCacheTtl must be 5m or 1h")
                }
            },
        )
    }

    private fun parseModel(obj: JsonObject, path: String): ModelSpec {
        val modelId = cleanModelId(obj.reqStringStrict("modelId", "$path.modelId"), "$path.modelId")
        val id = obj.optStringStrict("id", "$path.id")?.let { parseUuid(it, "$path.id") }
        val displayName = obj.optStringStrict("displayName", "$path.displayName")
            ?.let { cleanSingleLine(it, "$path.displayName", 200) }
        val type = obj.optStringStrict("type", "$path.type")?.let { raw ->
            ModelType.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
                ?: throw DebugBridgeException("invalid_config", "$path.type must be chat, image, or embedding")
        }
        val abilities = obj.optArrayStrict("abilities", "$path.abilities")?.mapIndexed { index, element ->
            val primitive = element as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw DebugBridgeException("invalid_config", "$path.abilities[$index] must be a string")
            }
            ModelAbility.entries.firstOrNull { it.name.equals(primitive.content.trim(), ignoreCase = true) }
                ?: throw DebugBridgeException("invalid_config", "$path.abilities[$index] must be tool or reasoning")
        }
        val tools = obj.optArrayStrict("tools", "$path.tools")?.mapIndexed { index, element ->
            val primitive = element as? JsonPrimitive
            if (primitive == null || !primitive.isString) {
                throw DebugBridgeException("invalid_config", "$path.tools[$index] must be a string")
            }
            when (primitive.content.trim().lowercase()) {
                "search" -> BuiltInTools.Search
                "url_context" -> BuiltInTools.UrlContext
                "image_generation" -> BuiltInTools.ImageGeneration
                else -> throw DebugBridgeException(
                    "invalid_config",
                    "$path.tools[$index] must be search, url_context, or image_generation",
                )
            }
        }?.toSet()
        val contextLength = obj.optIntStrict("contextLength", "$path.contextLength")?.also {
            if (it <= 0 || it > 10_000_000) {
                throw DebugBridgeException("invalid_config", "$path.contextLength must be a positive integer")
            }
        }
        return ModelSpec(
            id = id,
            modelId = modelId,
            displayName = displayName,
            type = type,
            abilities = abilities,
            tools = tools,
            contextLength = contextLength,
        )
    }

    private fun parseDefaults(obj: JsonObject): DefaultsSpec {
        val chatModel = obj.optStringStrict("chatModel", "defaults.chatModel")
            ?.let { cleanModelId(it, "defaults.chatModel") }
        val fastModel = obj.optStringStrict("fastModel", "defaults.fastModel")
            ?.let { cleanModelId(it, "defaults.fastModel") }
        val deepPresent = obj.containsKey("deepModel")
        val deepModel = if (obj.isExplicitNull("deepModel")) {
            null
        } else {
            obj.optStringStrict("deepModel", "defaults.deepModel")?.let { cleanModelId(it, "defaults.deepModel") }
        }
        return DefaultsSpec(
            chatModel = chatModel,
            fastModel = fastModel,
            deepModelPresent = deepPresent,
            deepModel = deepModel,
        )
    }

    private fun parseSearch(obj: JsonObject): SearchSpec {
        val services = obj.optArrayStrict("services", "search.services")?.let { array ->
            if (array.isEmpty()) {
                throw DebugBridgeException("invalid_config", "search.services must not be empty")
            }
            array.mapIndexed { index, element ->
                val serviceObj = element as? JsonObject
                    ?: throw DebugBridgeException("invalid_config", "search.services[$index] must be an object")
                val type = serviceObj.optStringStrict("type", "search.services[$index].type")
                    ?.trim()
                    ?.lowercase()
                    ?: throw DebugBridgeException("invalid_config", "search.services[$index].type is required")
                if (type != "exa" && type != "ollama") {
                    throw DebugBridgeException("invalid_config", "search.services[$index].type must be exa or ollama")
                }
                val id = serviceObj.optStringStrict("id", "search.services[$index].id")
                    ?.let { parseUuid(it, "search.services[$index].id") }
                val apiKey = serviceObj.optStringStrict("apiKey", "search.services[$index].apiKey")
                    ?.let { cleanSecret(it, "search.services[$index].apiKey") }
                SearchServiceSpec(type = type, id = id, apiKey = apiKey)
            }
        }
        val selected = obj["selected"]?.let { element ->
            if (element is JsonNull) {
                null
            } else {
                val primitive = element as? JsonPrimitive
                    ?: throw DebugBridgeException("invalid_config", "search.selected must be a string or index")
                if (primitive.isString) {
                    val value = primitive.content.trim()
                    if (value.isEmpty()) {
                        throw DebugBridgeException("invalid_config", "search.selected must not be blank")
                    }
                    SelectedSearch(rawString = value, index = null)
                } else {
                    val idx = primitive.intOrNull
                        ?: throw DebugBridgeException("invalid_config", "search.selected must be a string or index")
                    if (idx < 0) {
                        throw DebugBridgeException("invalid_config", "search.selected must not be negative")
                    }
                    SelectedSearch(rawString = null, index = idx)
                }
            }
        }
        return SearchSpec(
            services = services,
            selected = selected,
            enableWebFetchTools = obj.optBoolStrict("enableWebFetchTools", "search.enableWebFetchTools"),
        )
    }

    private fun parseFlags(obj: JsonObject): FlagsSpec = FlagsSpec(
        botModeMigrated = obj.optBoolStrict("botModeMigrated", "flags.botModeMigrated"),
        prootSetupCompleted = obj.optBoolStrict("prootSetupCompleted", "flags.prootSetupCompleted"),
        developerMode = obj.optBoolStrict("developerMode", "flags.developerMode"),
        aiLogLevel = obj.optStringStrict("aiLogLevel", "flags.aiLogLevel")?.let { raw ->
            val normalized = raw.trim().lowercase()
            AiLogLevel.entries.firstOrNull { it.preferenceName == normalized }
                ?: throw DebugBridgeException("invalid_config", "flags.aiLogLevel must be off, info, or debug")
        },
    )

    private fun parseBot(obj: JsonObject): BotSpec = BotSpec(
        name = obj.optStringStrict("name", "bot.name")?.let { cleanSingleLine(it, "bot.name", 120) },
        soulPrompt = obj.optStringStrict("soulPrompt", "bot.soulPrompt")
            ?.let { cleanMultiline(it, "bot.soulPrompt", MAX_TEXT_LENGTH) },
    )

    private fun parseAssistant(obj: JsonObject): AssistantSpec {
        val workspaceIdPresent = obj.containsKey("workspaceId")
        val workspaceId = if (obj.isExplicitNull("workspaceId")) {
            null
        } else {
            obj.optStringStrict("workspaceId", "assistant.workspaceId")
                ?.let { parseUuid(it, "assistant.workspaceId") }
        }
        val workspaceName = obj.optStringStrict("workspaceName", "assistant.workspaceName")
            ?.let { cleanSingleLine(it, "assistant.workspaceName", 120) }
        if (workspaceIdPresent && workspaceName != null) {
            throw DebugBridgeException(
                "invalid_config",
                "assistant.workspaceId and assistant.workspaceName cannot both be set",
            )
        }
        return AssistantSpec(
            workspaceIdPresent = workspaceIdPresent,
            workspaceId = workspaceId,
            workspaceName = workspaceName,
            enableWebSearch = obj.optBoolStrict("enableWebSearch", "assistant.enableWebSearch"),
            streamOutput = obj.optBoolStrict("streamOutput", "assistant.streamOutput"),
            enableMemory = obj.optBoolStrict("enableMemory", "assistant.enableMemory"),
            useGlobalMemory = obj.optBoolStrict("useGlobalMemory", "assistant.useGlobalMemory"),
        )
    }

    private fun parseTelegram(obj: JsonObject): TelegramSpec {
        val token = obj.optStringStrict("token", "telegram.token")?.let { cleanSecret(it, "telegram.token", 512) }
        val defaultChatIdPresent = obj.containsKey("defaultChatId")
        val defaultChatId = if (defaultChatIdPresent) {
            parseNullableLong(obj["defaultChatId"], "telegram.defaultChatId")
        } else {
            null
        }
        val whitelist = obj.optArrayStrict("whitelist", "telegram.whitelist")?.mapIndexed { index, element ->
            parseLongValue(element, "telegram.whitelist[$index]")
        }?.toSet()
        val assistantIdPresent = obj.containsKey("assistantId")
        val assistantId = if (assistantIdPresent) {
            if (obj.isExplicitNull("assistantId")) {
                null
            } else {
                obj.optStringStrict("assistantId", "telegram.assistantId")?.let { raw ->
                    parseUuid(raw, "telegram.assistantId").toString()
                }
            }
        } else {
            null
        }
        return TelegramSpec(
            token = token,
            enabled = obj.optBoolStrict("enabled", "telegram.enabled"),
            defaultChatIdPresent = defaultChatIdPresent,
            defaultChatId = defaultChatId,
            whitelist = whitelist,
            streamScreenshots = obj.optBoolStrict("streamScreenshots", "telegram.streamScreenshots"),
            assistantIdPresent = assistantIdPresent,
            assistantId = assistantId,
            start = obj.optBoolStrict("start", "telegram.start"),
        )
    }

    private fun parseToolApproval(obj: JsonObject): ToolApprovalSpec = ToolApprovalSpec(
        permissionMode = obj.optStringStrict("permissionMode", "toolApproval.permissionMode")?.let { raw ->
            val normalized = raw.trim().uppercase()
            ChatPermissionMode.entries.firstOrNull { it.name == normalized }
                ?: throw DebugBridgeException(
                    "invalid_config",
                    "toolApproval.permissionMode must be MANUAL, AUTO_REVIEW, or FULL_ACCESS",
                )
        },
        allowBuiltInServerToolsInManual = obj.optBoolStrict(
            "allowBuiltInServerToolsInManual",
            "toolApproval.allowBuiltInServerToolsInManual",
        ),
    )

    private fun parseNullableLong(element: JsonElement?, path: String): Long? {
        if (element == null || element is JsonNull) return null
        val primitive = element as? JsonPrimitive
            ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
        if (primitive.isString) {
            return primitive.contentOrNull?.trim()?.toLongOrNull()
                ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
        }
        return primitive.longOrNull
            ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
    }

    private fun parseLongValue(element: JsonElement, path: String): Long {
        val primitive = element as? JsonPrimitive
            ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
        if (primitive.isString) {
            return primitive.contentOrNull?.trim()?.toLongOrNull()
                ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
        }
        return primitive.longOrNull
            ?: throw DebugBridgeException("invalid_config", "$path must be an integer")
    }

    private fun parseUuid(raw: String, path: String): Uuid {
        val trimmed = raw.trim()
        return runCatching { Uuid.parse(trimmed) }.getOrNull()
            ?: throw DebugBridgeException("invalid_config", "$path must be a UUID")
    }

    private fun cleanSingleLine(
        raw: String,
        path: String,
        max: Int,
        allowBlank: Boolean = false,
    ): String {
        val value = raw.trim()
        if (!allowBlank && value.isEmpty()) {
            throw DebugBridgeException("invalid_config", "$path must not be blank")
        }
        if (value.length > max) throw DebugBridgeException("invalid_config", "$path is too long")
        if (value.any { it == '\n' || it == '\r' || it == '\u0000' || it.isISOControl() }) {
            throw DebugBridgeException("invalid_config", "$path contains invalid characters")
        }
        return value
    }

    private fun cleanMultiline(raw: String, path: String, max: Int): String {
        val value = raw.trim()
        if (value.length > max) throw DebugBridgeException("invalid_config", "$path is too long")
        if (value.contains('\u0000')) {
            throw DebugBridgeException("invalid_config", "$path contains invalid characters")
        }
        return value
    }

    private fun cleanSecret(raw: String, path: String, max: Int = MAX_SECRET_LENGTH): String {
        val value = raw.trim()
        if (value.length > max) throw DebugBridgeException("invalid_config", "$path is too long")
        if (value.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            throw DebugBridgeException("invalid_config", "$path contains invalid characters")
        }
        return value
    }

    private fun cleanModelId(raw: String, path: String): String {
        val value = raw.trim()
        if (value.isEmpty()) throw DebugBridgeException("invalid_config", "$path must not be blank")
        if (value.length > 200) throw DebugBridgeException("invalid_config", "$path is too long")
        if (value.any { it == '\n' || it == '\r' || it == '\u0000' || it.isISOControl() }) {
            throw DebugBridgeException("invalid_config", "$path contains invalid characters")
        }
        return value
    }

    private fun validateBaseUrl(raw: String, path: String): String {
        val value = cleanSingleLine(raw, path, MAX_URL_LENGTH)
        val uri = try {
            URI(value)
        } catch (_: Throwable) {
            throw DebugBridgeException("invalid_config", "$path must be a valid URL")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw DebugBridgeException("invalid_config", "$path must use http or https")
        }
        if (uri.host.isNullOrBlank()) {
            throw DebugBridgeException("invalid_config", "$path must include a host")
        }
        if (uri.userInfo != null) {
            throw DebugBridgeException("invalid_config", "$path must not include credentials")
        }
        return value
    }

    private fun validateApiPath(raw: String, path: String): String {
        val value = cleanSingleLine(raw, path, 512)
        if (!value.startsWith("/")) {
            throw DebugBridgeException("invalid_config", "$path must start with /")
        }
        return value
    }

    private suspend fun resolveWorkspace(spec: AssistantSpec?): WorkspaceBinding {
        if (spec == null) return WorkspaceBinding(false, null, null)
        if (spec.workspaceIdPresent) {
            if (spec.workspaceId == null) return WorkspaceBinding(true, null, null)
            val repo = koinGet<WorkspaceRepository>()
                ?: throw DebugBridgeException("invalid_state", "workspace repository unavailable")
            val workspace = repo.getById(spec.workspaceId.toString())
                ?: throw DebugBridgeException("invalid_config", "assistant.workspaceId does not match a workspace")
            return WorkspaceBinding(true, spec.workspaceId, workspace.name)
        }
        if (spec.workspaceName != null) {
            val repo = koinGet<WorkspaceRepository>()
                ?: throw DebugBridgeException("invalid_state", "workspace repository unavailable")
            val all = repo.getAll()
            val match = all.firstOrNull { it.name.trim() == spec.workspaceName }
                ?: all.firstOrNull { it.name.trim().equals(spec.workspaceName, ignoreCase = true) }
                ?: throw DebugBridgeException("invalid_config", "assistant.workspaceName does not match a workspace")
            val uuid = runCatching { Uuid.parse(match.id) }.getOrNull()
                ?: throw DebugBridgeException("invalid_state", "workspace id is not a UUID")
            return WorkspaceBinding(true, uuid, match.name)
        }
        return WorkspaceBinding(false, null, null)
    }

    private fun applySettings(
        current: Settings,
        plan: ImportPlan,
        workspaceBinding: WorkspaceBinding,
        applied: MutableList<String>,
        providerSummaries: MutableList<JsonObject>,
        warnings: MutableList<String>,
    ): Settings {
        var next = current

        if (plan.providers.isNotEmpty()) {
            var providers = next.providers.toMutableList()
            plan.providers.forEachIndexed { index, spec ->
                var existingIndex = -1
                if (spec.id != null) {
                    existingIndex = providers.indexOfFirst { it.id == spec.id }
                }
                if (existingIndex < 0 && spec.name != null) {
                    existingIndex = providers.indexOfFirst { it.name.trim().equals(spec.name, ignoreCase = true) }
                }
                val existing = providers.getOrNull(existingIndex)
                val providerId = spec.id ?: existing?.id ?: Uuid.random()
                val built = buildProvider(spec, existing, providerId)
                if (existingIndex >= 0) {
                    providers[existingIndex] = built
                } else {
                    providers.add(built)
                }
                applied += "providers[$index]"
                providerSummaries += DebugBridgeSupport.summarizeProvider(built)
            }
            next = next.copy(providers = providers)
        }

        plan.defaults?.let { defs ->
            fun resolveModelId(modelId: String, field: String): Uuid {
                val matches = next.providers.flatMap { provider ->
                    provider.models.filter { it.modelId == modelId }.map { provider to it }
                }
                if (matches.isEmpty()) {
                    throw DebugBridgeException(
                        "invalid_config",
                        "defaults.$field references a modelId that is not configured",
                    )
                }
                return (matches.firstOrNull { it.first.enabled } ?: matches.first()).second.id
            }
            var updated = next
            defs.chatModel?.let { modelId ->
                val uuid = resolveModelId(modelId, "chatModel")
                updated = updated.copy(
                    chatModelId = uuid,
                    assistants = updated.assistants.map { assistant ->
                        if (assistant.id == DEFAULT_ASSISTANT_ID) assistant.copy(chatModelId = uuid) else assistant
                    },
                )
                applied += "defaults.chatModel"
            }
            defs.fastModel?.let { modelId ->
                updated = updated.copy(fastModelId = resolveModelId(modelId, "fastModel"))
                applied += "defaults.fastModel"
            }
            if (defs.deepModelPresent) {
                val deepModel = defs.deepModel
                updated = if (deepModel == null) {
                    updated.copy(deepModelId = null)
                } else {
                    updated.copy(deepModelId = resolveModelId(deepModel, "deepModel"))
                }
                applied += "defaults.deepModel"
            }
            next = updated
        }

        plan.search?.let { spec ->
            var services = next.searchServices.toMutableList()
            spec.services?.forEachIndexed { index, serviceSpec ->
                val existingIndex = services.indexOfFirst {
                    DebugBridgeSupport.searchTypeName(it) == serviceSpec.type
                }
                val existing = services.getOrNull(existingIndex)
                val serviceId = serviceSpec.id ?: existing?.id ?: Uuid.random()
                val built = when (serviceSpec.type) {
                    "exa" -> SearchServiceOptions.ExaOptions(
                        id = serviceId,
                        apiKey = serviceSpec.apiKey
                            ?: (existing as? SearchServiceOptions.ExaOptions)?.apiKey
                            ?: "",
                    )

                    "ollama" -> SearchServiceOptions.OllamaOptions(
                        id = serviceId,
                        apiKey = serviceSpec.apiKey
                            ?: (existing as? SearchServiceOptions.OllamaOptions)?.apiKey
                            ?: "",
                    )

                    else -> throw DebugBridgeException("invalid_config", "search.services[$index].type unsupported")
                }
                if (existingIndex >= 0) {
                    services[existingIndex] = built
                } else {
                    services.add(built)
                }
                applied += "search.services[$index]"
            }
            var selectedIndex = next.searchServiceSelected
            spec.selected?.let { selected ->
                val selectedByIndex = selected.index
                selectedIndex = if (selectedByIndex != null) {
                    selectedByIndex
                } else {
                    val needle = selected.rawString.orEmpty()
                    services.indexOfFirst {
                        DebugBridgeSupport.searchTypeName(it).equals(needle, ignoreCase = true) ||
                            it.displayName.equals(needle, ignoreCase = true) ||
                            it.id.toString().equals(needle, ignoreCase = true)
                    }
                }
                if (selectedIndex !in services.indices) {
                    throw DebugBridgeException("invalid_config", "search.selected does not match a search service")
                }
                applied += "search.selected"
            }
            if (spec.enableWebFetchTools != null) applied += "search.enableWebFetchTools"
            next = next.copy(
                searchServices = services,
                searchServiceSelected = selectedIndex.coerceIn(0, maxOf(0, services.size - 1)),
                enableWebFetchTools = spec.enableWebFetchTools ?: next.enableWebFetchTools,
            )
        }

        plan.capabilityPacks?.let { packs ->
            next = next.copy(enabledCapabilityPacks = packs)
            applied += "capabilityPacks"
        }

        plan.flags?.let { flags ->
            var updated = next
            flags.botModeMigrated?.let {
                updated = updated.copy(
                    botModeMigrated = it,
                    assistantId = if (it) DEFAULT_ASSISTANT_ID else updated.assistantId,
                )
                applied += "flags.botModeMigrated"
            }
            flags.prootSetupCompleted?.let {
                updated = updated.copy(prootSetupCompleted = it)
                applied += "flags.prootSetupCompleted"
            }
            flags.developerMode?.let {
                updated = updated.copy(developerMode = it)
                applied += "flags.developerMode"
            }
            flags.aiLogLevel?.let {
                updated = updated.copy(aiLogLevel = it)
                applied += "flags.aiLogLevel"
            }
            next = updated
        }

        plan.bot?.let { bot ->
            bot.name?.let {
                next = next.copy(botName = it)
                applied += "bot.name"
            }
            bot.soulPrompt?.let {
                next = next.copy(botSoulPrompt = it)
                applied += "bot.soulPrompt"
            }
        }

        plan.assistant?.let { spec ->
            val currentAssistant = next.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
                ?: throw DebugBridgeException("invalid_state", "default assistant missing")
            val updatedAssistant = currentAssistant.copy(
                workspaceId = if (workspaceBinding.change) workspaceBinding.id else currentAssistant.workspaceId,
                enableWebSearch = spec.enableWebSearch ?: currentAssistant.enableWebSearch,
                streamOutput = spec.streamOutput ?: currentAssistant.streamOutput,
                enableMemory = spec.enableMemory ?: currentAssistant.enableMemory,
                useGlobalMemory = spec.useGlobalMemory ?: currentAssistant.useGlobalMemory,
            )
            next = next.copy(
                assistants = next.assistants.map {
                    if (it.id == DEFAULT_ASSISTANT_ID) updatedAssistant else it
                },
                assistantId = DEFAULT_ASSISTANT_ID,
            )
            if (workspaceBinding.change) applied += "assistant.workspaceId"
            if (spec.enableWebSearch != null) applied += "assistant.enableWebSearch"
            if (spec.streamOutput != null) applied += "assistant.streamOutput"
            if (spec.enableMemory != null) applied += "assistant.enableMemory"
            if (spec.useGlobalMemory != null) applied += "assistant.useGlobalMemory"
        }

        if (plan.providers.isNotEmpty() || plan.defaults != null) {
            val validIds = next.providers.flatMap { provider -> provider.models.map { it.id } }.toSet()
            val preferredModel = next.providers
                .asSequence()
                .filter { it.enabled }
                .flatMap { it.models.asSequence() }
                .firstOrNull()
                ?: next.providers.asSequence().flatMap { it.models.asSequence() }.firstOrNull()
            val fallbackId = preferredModel?.id
            fun repairRequired(currentId: Uuid, field: String): Uuid {
                if (currentId in validIds) return currentId
                val fallback = fallbackId ?: throw DebugBridgeException(
                    "invalid_config",
                    "no models configured; cannot repair dangling defaults.$field",
                )
                warnings += "defaults.${field}_repaired"
                return fallback
            }
            val repairedChat = repairRequired(next.chatModelId, "chatModel")
            val repairedFast = repairRequired(next.fastModelId, "fastModel")
            val repairedDeep = next.deepModelId?.let { repairRequired(it, "deepModel") }
            var repaired = next.copy(
                chatModelId = repairedChat,
                fastModelId = repairedFast,
                deepModelId = repairedDeep,
            )
            var clearedAssistantModel = false
            val repairedAssistants = repaired.assistants.map { assistant ->
                val assistantModel = assistant.chatModelId
                if (assistantModel != null && assistantModel !in validIds) {
                    clearedAssistantModel = true
                    assistant.copy(chatModelId = null)
                } else {
                    assistant
                }
            }
            if (clearedAssistantModel) {
                repaired = repaired.copy(assistants = repairedAssistants)
                warnings += "assistant.chatModelId_cleared"
            }
            next = repaired
        }

        return next
    }

    private fun buildProvider(
        spec: ProviderSpec,
        existing: ProviderSetting?,
        providerId: Uuid,
    ): ProviderSetting {
        val sameType = existing?.takeIf { matchesType(it, spec.type) }
        val enabled = spec.enabled ?: existing?.enabled ?: true
        val name = spec.name ?: existing?.name?.takeIf { it.isNotBlank() } ?: when (spec.type) {
            ProviderType.OPENAI -> "OpenAI"
            ProviderType.GOOGLE -> "Google"
            ProviderType.CLAUDE -> "Claude"
        }
        val previousModels = sameType?.models.orEmpty()
        val models = spec.models?.let { buildModels(it, previousModels) } ?: sameType?.models.orEmpty()

        return when (spec.type) {
            ProviderType.OPENAI -> {
                val base = sameType as? ProviderSetting.OpenAI
                if (base != null) {
                    base.copy(
                        id = providerId,
                        enabled = enabled,
                        name = name,
                        models = models,
                        apiKey = spec.apiKey ?: base.apiKey,
                        baseUrl = spec.baseUrl ?: base.baseUrl,
                        chatCompletionsPath = spec.chatCompletionsPath ?: base.chatCompletionsPath,
                        useResponseApi = spec.useResponseApi ?: base.useResponseApi,
                        promptCaching = spec.promptCaching ?: base.promptCaching,
                        includeHistoryReasoning = spec.includeHistoryReasoning ?: base.includeHistoryReasoning,
                        responsesPath = spec.responsesPath ?: base.responsesPath,
                    )
                } else {
                    ProviderSetting.OpenAI(
                        id = providerId,
                        enabled = enabled,
                        name = name,
                        models = models,
                        apiKey = spec.apiKey ?: "",
                        baseUrl = spec.baseUrl ?: "https://api.openai.com/v1",
                        chatCompletionsPath = spec.chatCompletionsPath ?: "/chat/completions",
                        useResponseApi = spec.useResponseApi ?: false,
                        promptCaching = spec.promptCaching ?: true,
                        includeHistoryReasoning = spec.includeHistoryReasoning ?: true,
                        responsesPath = spec.responsesPath ?: "/responses",
                    )
                }
            }

            ProviderType.GOOGLE -> {
                val base = sameType as? ProviderSetting.Google
                if (base != null) {
                    base.copy(
                        id = providerId,
                        enabled = enabled,
                        name = name,
                        models = models,
                        apiKey = spec.apiKey ?: base.apiKey,
                        baseUrl = spec.baseUrl ?: base.baseUrl,
                        vertexAI = spec.vertexAI ?: base.vertexAI,
                        useServiceAccount = spec.useServiceAccount ?: base.useServiceAccount,
                        privateKey = spec.privateKey ?: base.privateKey,
                        serviceAccountEmail = spec.serviceAccountEmail ?: base.serviceAccountEmail,
                        location = spec.location ?: base.location,
                        projectId = spec.projectId ?: base.projectId,
                    )
                } else {
                    ProviderSetting.Google(
                        id = providerId,
                        enabled = enabled,
                        name = name,
                        models = models,
                        apiKey = spec.apiKey ?: "",
                        baseUrl = spec.baseUrl ?: "https://generativelanguage.googleapis.com/v1beta",
                        vertexAI = spec.vertexAI ?: false,
                        useServiceAccount = spec.useServiceAccount ?: false,
                        privateKey = spec.privateKey ?: "",
                        serviceAccountEmail = spec.serviceAccountEmail ?: "",
                        location = spec.location ?: "us-central1",
                        projectId = spec.projectId ?: "",
                    )
                }
            }

            ProviderType.CLAUDE -> {
                val base = sameType as? ProviderSetting.Claude
                if (base != null) {
                    base.copy(
                        id = providerId,
                        enabled = enabled,
                        name = name,
                        models = models,
                        apiKey = spec.apiKey ?: base.apiKey,
                        baseUrl = spec.baseUrl ?: base.baseUrl,
                        promptCaching = spec.promptCaching ?: base.promptCaching,
                        promptCacheTtl = spec.promptCacheTtl ?: base.promptCacheTtl,
                    )
                } else {
                    ProviderSetting.Claude(
                        id = providerId,
                        enabled = enabled,
                        name = name,
                        models = models,
                        apiKey = spec.apiKey ?: "",
                        baseUrl = spec.baseUrl ?: "https://api.anthropic.com/v1",
                        promptCaching = spec.promptCaching ?: true,
                        promptCacheTtl = spec.promptCacheTtl ?: ClaudePromptCacheTtl.FIVE_MINUTES,
                    )
                }
            }
        }
    }

    private fun matchesType(provider: ProviderSetting, type: ProviderType): Boolean = when (type) {
        ProviderType.OPENAI -> provider is ProviderSetting.OpenAI
        ProviderType.GOOGLE -> provider is ProviderSetting.Google
        ProviderType.CLAUDE -> provider is ProviderSetting.Claude
    }

    private fun buildModels(specs: List<ModelSpec>, previous: List<Model>): List<Model> {
        val seenIds = mutableSetOf<Uuid>()
        val seenModelIds = mutableSetOf<String>()
        return specs.mapIndexed { index, spec ->
            val prev = if (spec.id != null) {
                previous.firstOrNull { it.id == spec.id }
            } else {
                previous.firstOrNull { it.modelId == spec.modelId }
            }
            val id = spec.id ?: prev?.id ?: Uuid.random()
            if (!seenIds.add(id)) {
                throw DebugBridgeException("invalid_config", "models[$index].id duplicates another model")
            }
            if (!seenModelIds.add(spec.modelId)) {
                throw DebugBridgeException("invalid_config", "models[$index].modelId duplicates another model")
            }
            Model(
                id = id,
                modelId = spec.modelId,
                displayName = spec.displayName
                    ?: prev?.displayName?.takeIf { it.isNotBlank() }
                    ?: spec.modelId,
                type = spec.type ?: prev?.type ?: ModelType.CHAT,
                abilities = spec.abilities ?: prev?.abilities ?: listOf(ModelAbility.TOOL),
                tools = spec.tools ?: prev?.tools ?: emptySet(),
                contextLength = spec.contextLength ?: prev?.contextLength,
                inputModalities = prev?.inputModalities ?: listOf(Modality.TEXT),
                outputModalities = prev?.outputModalities ?: listOf(Modality.TEXT),
            )
        }
    }

    private suspend fun summarizeToolApproval(prefs: ToolApprovalPreferences?): JsonObject? {
        prefs ?: return null
        val mode = runCatching { prefs.currentPermissionMode() }.getOrNull()
        val allowBuiltIn = runCatching { prefs.currentAllowBuiltInServerToolsInManual() }.getOrNull()
        return buildJsonObject {
            mode?.let { put("permissionMode", it.name) }
            allowBuiltIn?.let { put("allowBuiltInServerToolsInManual", it) }
        }
    }

    private suspend fun summarizeTelegram(
        prefs: TelegramBotPreferences?,
        spec: TelegramSpec?,
        startRequested: Boolean,
        startError: String?,
    ): JsonObject? {
        prefs ?: return null
        val current = runCatching { prefs.current() }.getOrNull()
        return buildJsonObject {
            put("configured", true)
            put("enabled", current?.enabled ?: spec?.enabled ?: false)
            put("tokenSet", current?.token?.isNotBlank() == true)
            put("whitelistCount", current?.whitelist?.size ?: 0)
            put("streamScreenshots", current?.streamScreenshots ?: true)
            put("serviceStartRequested", startRequested)
            if (startError != null) put("serviceStartError", startError)
        }
    }
}
