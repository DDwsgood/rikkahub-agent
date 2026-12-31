package me.rerere.rikkahub.data.datastore

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.IOException
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.preferencesDataStoreFile
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ModelsDevCatalog
import me.rerere.ai.provider.resolveCapabilities
import kotlinx.coroutines.flow.combine
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.AppStartupGate
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.gemini.DENIED_MODEL_IDS
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.LEARNING_MODE_PROMPT
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV1Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV2Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV3Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV4Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV5Migration
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.ContextArchiveSettings
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import me.rerere.rikkahub.data.sync.RecoveryCodeException
import me.rerere.rikkahub.data.sync.RecoveryErrors
import me.rerere.rikkahub.data.sync.RecoveryFileOps
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

enum class AutoCompactionThresholdMode {
    PERCENT,
    TOKENS,
}

/** Default automatic compaction summary target as a percentage of the active context. */
const val DEFAULT_CONTEXT_COMPACTION_TARGET_PERCENT = 1

private const val TAG = "PreferencesStore"

/** Keep a few recent recovery backups per category without unbounded private-storage growth. */
internal const val MAX_SETTINGS_RECOVERY_BACKUPS = 3

private fun ensureRecoveryDirectory(root: File) {
    if (RecoveryFileOps.existsNoFollow(root)) {
        check(RecoveryFileOps.isDirectoryNoFollow(root)) {
            "Settings recovery directory is not a real directory"
        }
    } else {
        check(root.mkdirs() && RecoveryFileOps.isDirectoryNoFollow(root)) {
            "Cannot create settings backup directory"
        }
    }
    runCatching {
        root.setReadable(true, true)
        root.setWritable(true, true)
        root.setExecutable(true, true)
    }
}

/**
 * Per-entry tolerant decode for the persisted `providers` list.
 *
 * Why this exists: the providers list is stored in DataStore as a single JSON array of
 * polymorphic [ProviderSetting] entries. A single-shot `decodeFromString<List<ProviderSetting>>`
 * throws on the entire list as soon as one element has an unknown polymorphic discriminator.
 *
 * Concrete trigger that motivated this: the never-shipped Phase-22A scaffolding seeded a
 * `"type":"local_llamacpp"` entry into DEFAULT_PROVIDERS for early test installs. Deleting
 * the `LlamaCppLocal` subclass would otherwise make decode-of-list throw on those entries
 * → user loses ALL their saved providers (API keys, custom models, the lot).
 *
 * Per-entry decode lets surviving entries land while the unknown one is logged and skipped.
 * Keep this even though `local_llamacpp` now ships: it's good hygiene for any future
 * polymorphic schema change (renamed types, removed types, etc).
 */
private fun logSettingsFieldDecodeFailure(field: String, error: Throwable) {
    // SerializationException messages embed the raw JSON input (which may contain API keys or
    // credentials), so only the field name plus safe code/type summary is logged.
    RecoveryErrors.logWarning(TAG, "decode_$field", error)
}

private fun decodeProvidersTolerant(raw: String): List<ProviderSetting> {
    if (raw.isBlank()) return emptyList()
    val array = runCatching {
        JsonInstant.parseToJsonElement(raw) as? JsonArray
    }.getOrNull() ?: return emptyList()
    return array.mapNotNull { element ->
        try {
            JsonInstant.decodeFromJsonElement<ProviderSetting>(element)
        } catch (e: SerializationException) {
            RecoveryErrors.logWarning(TAG, "decode_provider_entry", e)
            null
        }
    }
}

/**
 * Favorites are an ordered set of model UUIDs: drop entries that no longer reference an
 * existing model and keep only the first occurrence of each remaining UUID. Applying this on
 * every decode/read/write cleans legacy duplicated data and keeps LazyColumn keys unique.
 */
internal fun normalizeFavoriteModels(
    favoriteModels: List<Uuid>,
    providers: List<ProviderSetting>,
): List<Uuid> {
    val validModelIds = providers.flatMap { it.models }.mapTo(HashSet()) { it.id }
    return favoriteModels.filter { it in validModelIds }.distinct()
}

/**
 * Toggle a favorite against the authoritative settings passed to the transaction, never a
 * composition-time snapshot. Deduplicates while toggling on and removes all occurrences off.
 */
internal fun Settings.toggleFavoriteModel(modelId: Uuid): Settings = copy(
    favoriteModels = if (modelId in favoriteModels) {
        favoriteModels.filter { it != modelId }
    } else {
        favoriteModels.distinct() + modelId
    }
)

/**
 * Reorders the visible subset [visibleIds] inside the full [favoriteModels] list by moving
 * [fromId] to [toId]'s position. Non-visible favorites (other picker model types, or removed
 * models still awaiting normalization) keep their original slots, and duplicates are removed
 * preserving first-seen order. IDs avoid stale UI indices moving the wrong model after a
 * concurrent settings update.
 */
internal fun reorderFavoriteModels(
    favoriteModels: List<Uuid>,
    visibleIds: Collection<Uuid>,
    fromId: Uuid,
    toId: Uuid,
): List<Uuid> {
    val normalized = favoriteModels.distinct()
    if (fromId == toId) return normalized
    val visibleSet = visibleIds.toSet()
    val visible = normalized.filter { it in visibleSet }
    val fromIndex = visible.indexOf(fromId)
    val toIndex = visible.indexOf(toId)
    if (fromIndex < 0 || toIndex < 0) return normalized
    val reorderedVisible = visible.toMutableList().apply {
        add(toIndex, removeAt(fromIndex))
    }
    val iterator = reorderedVisible.iterator()
    return normalized.map { id -> if (id in visibleSet) iterator.next() else id }
}

/**
 * `models` transform for the GeminiOAuth normalization branch below: de-duplicate by id, then
 * drop any entry whose modelId is in [DENIED_MODEL_IDS].
 *
 * The fetch-side filter in `GeminiProvider.fetchAvailableModels` only stops
 * `gemini-3.1-pro-high` being re-added; a copy already persisted before that filter existed
 * survives the merge in `mergeCodexModels` untouched. This runs on every settings load, so it
 * evicts the stale entry read-side, without a migration or rewriting the persisted JSON.
 */
private fun dropDeniedGeminiOAuthModels(models: List<Model>): List<Model> =
    models.distinctBy { model -> model.id }.filterNot { model -> model.modelId in DENIED_MODEL_IDS }

private const val SETTINGS_STORE_NAME = "settings"

private fun settingsMigrations(): List<DataMigration<Preferences>> = listOf(
    PreferenceStoreV1Migration(),
    PreferenceStoreV2Migration(),
    PreferenceStoreV3Migration(),
    PreferenceStoreV4Migration(),
    PreferenceStoreV5Migration(),
)

private val Context.settingsStore by preferencesDataStore(
    name = SETTINGS_STORE_NAME,
    produceMigrations = { settingsMigrations() },
)

/** Delay before reading the settings file again after a failure: 1 s, doubling up to 30 s. */
internal fun settingsReadRetryDelayMs(attempt: Long): Long =
    (1_000L shl attempt.coerceIn(0L, 5L).toInt()).coerceAtMost(30_000L)

/** Maximum retries after the initial read failure before surfacing a transient read error. */
internal const val MAX_SETTINGS_READ_RETRIES = 2

/** Explicit state of the persisted settings load, distinct from the UI placeholder dummy value. */
sealed interface SettingsLoadState {
    /** No real settings have been read yet (cold start / AppStartupGate still closed). */
    data object Loading : SettingsLoadState

    /** Real, normalized persisted settings are available. */
    data class Loaded(val settings: Settings) : SettingsLoadState

    /** A transient IO read failed and the loader is backing off before retrying. */
    data class Retrying(val attempt: Int, val error: IOException) : SettingsLoadState

    /**
     * Reading settings failed terminally. [corrupted] marks a deterministic parse/corruption
     * failure that is never retried; [retryable] marks a transient IO failure after the bounded
     * retry budget (a later read/restart may recover).
     */
    data class Failed(
        val error: Throwable,
        val retryable: Boolean,
        val corrupted: Boolean,
    ) : SettingsLoadState
}

class SettingsStore internal constructor(
    private val dataStore: DataStore<Preferences>?,
    scope: CoroutineScope,
    private val settingsFlowRawOverride: Flow<Settings>?,
    private val settingsFile: File? = null,
    private val corruptedSettingsDir: File? = null,
) : KoinComponent {

    constructor(context: Context, scope: AppScope) : this(
        dataStore = context.settingsStore,
        scope = scope,
        settingsFlowRawOverride = null,
        settingsFile = context.preferencesDataStoreFile(SETTINGS_STORE_NAME),
        corruptedSettingsDir = File(context.noBackupFilesDir, "settings-recovery"),
    )

    /**
     * Side effect run on every settings emission. The production default invalidates the shared
     * Pebble template cache through Koin; JVM unit tests that build a [SettingsStore] directly
     * override it, because a real [PebbleEngine] cannot be constructed off-device (its
     * constructor binds slf4j-android, which calls `android.util.Log`).
     */
    internal var onSettingsEmitted: () -> Unit = {
        // Tests may construct SettingsStore directly and replace this hook after construction;
        // the eagerly started flow can emit before that replacement while Koin is not started.
        runCatching { get<PebbleEngine>().templateCache.invalidateAll() }
    }

    /**
     * Test seam invoked inside the non-cancellable preservation block right after the pre-reset
     * backup directory is created/registered and before the block returns to its caller context.
     */
    @Volatile
    internal var beforeResetPreserveReturnHook: (suspend () -> Unit)? = null

    companion object {
        // 版本号
        val VERSION = intPreferencesKey("data_version")

        // UI设置
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_ID = stringPreferencesKey("theme_id")
        val CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        val DISPLAY_SETTING = stringPreferencesKey("display_setting")
        val NETWORK_SETTING = stringPreferencesKey("network_setting")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")

        // 模型选择
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val SELECT_MODEL = stringPreferencesKey("chat_model")
        val FAST_MODEL = stringPreferencesKey("fast_model")
        val DEEP_MODEL = stringPreferencesKey("deep_model")
        val FAST_MODEL_REASONING_LEVEL = stringPreferencesKey("fast_model_reasoning_level")
        val DEEP_MODEL_REASONING_LEVEL = stringPreferencesKey("deep_model_reasoning_level")
        val DEFAULT_CHAT_REASONING = stringPreferencesKey("default_chat_reasoning")
        val MODEL_REASONING_LEVELS = stringPreferencesKey("model_reasoning_levels")
        val RECENT_CHAT_MODELS = stringPreferencesKey("recent_chat_models")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val ENABLE_SUGGESTION = booleanPreferencesKey("enable_suggestion")
        val SUGGESTION_MODEL = stringPreferencesKey("suggestion_model")
        val LEGACY_APPROVAL_DECISION_MODEL = stringPreferencesKey("approval_decision_model")
        val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
        val TITLE_PROMPT = stringPreferencesKey("title_prompt")
        val TRANSLATION_PROMPT = stringPreferencesKey("translation_prompt")
        val TRANSLATE_THINKING_BUDGET = intPreferencesKey("translate_thinking_budget")
        val SUGGESTION_PROMPT = stringPreferencesKey("suggestion_prompt")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")
        val ENABLE_AUTO_COMPACTION = booleanPreferencesKey("enable_auto_compaction")
        val CONTEXT_ARCHIVE = stringPreferencesKey("context_archive")
        val AUTO_COMPACTION_THRESHOLD_MODE = stringPreferencesKey("auto_compaction_threshold_mode")
        val AUTO_COMPACTION_THRESHOLD_PERCENT = intPreferencesKey("auto_compaction_threshold_percent")
        val AUTO_COMPACTION_THRESHOLD_TOKENS_K = intPreferencesKey("auto_compaction_threshold_tokens_k")
        val AUTO_COMPACTION_KEEP_RECENT_TOOL_CALLS = intPreferencesKey("auto_compaction_keep_recent_tool_calls")
        val CONTEXT_COMPACTION_TARGET_TOKENS_K = intPreferencesKey("context_compaction_target_tokens_k")
        val RESPONSE_STREAM_MAX_RETRIES = intPreferencesKey("response_stream_max_retries")

        // 提供商
        val PROVIDERS = stringPreferencesKey("providers")
        // IDs of built-in providers the user explicitly deleted; the re-seed pass
        // skips these so deletions are sticky across app restarts.
        val DELETED_BUILTIN_PROVIDER_IDS = stringPreferencesKey("deleted_builtin_provider_ids")
        // Names of bundled skills the user explicitly deleted; the seed pass skips these
        // (see Settings.deletedBundledSkills). Missing key -> emptySet(), no migration.
        val DELETED_BUNDLED_SKILLS = stringPreferencesKey("deleted_bundled_skills")
        // Bundled default-on skills already auto-seeded once (see Settings.autoEnabledDefaultSkills).
        val AUTO_ENABLED_DEFAULT_SKILLS = stringPreferencesKey("auto_enabled_default_skills")

        // 助手
        val SELECT_ASSISTANT = stringPreferencesKey("select_assistant")
        val ASSISTANTS = stringPreferencesKey("assistants")
        val ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")

        // 搜索
        val SEARCH_SERVICES = stringPreferencesKey("search_services")
        val SEARCH_COMMON = stringPreferencesKey("search_common")
        val SEARCH_SELECTED = intPreferencesKey("search_selected")
        val ENABLE_WEB_FETCH_TOOLS = booleanPreferencesKey("enable_web_fetch_tools")

        // MCP
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")

        // 子代理
        val SUB_AGENTS = stringPreferencesKey("sub_agents")

        // WebDAV
        val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")

        // S3
        val S3_CONFIG = stringPreferencesKey("s3_config")

        // TTS
        val TTS_PROVIDERS = stringPreferencesKey("tts_providers")
        val SELECTED_TTS_PROVIDER = stringPreferencesKey("selected_tts_provider")
        val DEFAULT_TTS_PLAYBACK_SPEED = floatPreferencesKey("default_tts_playback_speed")

        // ASR
        val ASR_PROVIDERS = stringPreferencesKey("asr_providers")
        val SELECTED_ASR_PROVIDER = stringPreferencesKey("selected_asr_provider")

        // Web Server
        val WEB_SERVER_ENABLED = booleanPreferencesKey("web_server_enabled")
        val WEB_SERVER_PORT = intPreferencesKey("web_server_port")
        val WEB_SERVER_JWT_ENABLED = booleanPreferencesKey("web_server_jwt_enabled")
        val WEB_SERVER_ACCESS_PASSWORD = stringPreferencesKey("web_server_access_password")
        val WEB_SERVER_LOCALHOST_ONLY = booleanPreferencesKey("web_server_localhost_only")

        // AI logging
        val AI_LOG_LEVEL = stringPreferencesKey("ai_log_level")

        // 后台保活（可选常驻 FGS + wakelock，Settings → Scheduled jobs）
        val KEEPALIVE_ENABLED = booleanPreferencesKey("keepalive_enabled")

        // 定时任务触发时从锁屏全屏拉起（默认关，Settings → Scheduled jobs）
        val SCHEDULED_JOB_WAKE_ON_LOCK_SCREEN = booleanPreferencesKey("scheduled_job_wake_on_lock_screen")

        // 提示词注入
        val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
        val LOREBOOKS = stringPreferencesKey("lorebooks")
        val QUICK_MESSAGES = stringPreferencesKey("quick_messages")

        // 备份提醒
        val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")

        // 统计
        val LAUNCH_COUNT = intPreferencesKey("launch_count")

        // 赞助提醒
        val SPONSOR_ALERT_DISMISSED_AT = intPreferencesKey("sponsor_alert_dismissed_at")

        // 初始工具暴露：key 不存在或损坏表示使用默认集合(null)；"[]" 表示显式空集合
        val INITIAL_EXPOSED_TOOLS = stringPreferencesKey("initial_exposed_tools")

        // Bot 单主会话架构配置
        val BOT_MODE_MIGRATED = booleanPreferencesKey("bot_mode_migrated")
        val BOT_MIGRATION_VERSION = intPreferencesKey("bot_migration_version")
        val BOT_NAME = stringPreferencesKey("bot_name")
        val BOT_SOUL_PROMPT = stringPreferencesKey("bot_soul_prompt")
        val ENABLED_CAPABILITY_PACKS = stringPreferencesKey("enabled_capability_packs")
        val PROOT_SETUP_COMPLETED = booleanPreferencesKey("proot_setup_completed")
        val TELEGRAM_UNIFIED_MAIN_THREAD = booleanPreferencesKey("telegram_unified_main_thread")
        val CRON_PROACTIVE_BRIEFING_ONLY = booleanPreferencesKey("cron_proactive_briefing_only")

        /**
         * Threshold above which a raw persisted string field is treated as oversized in Safe Mode.
         * Normal usage never approaches this; at this size decoding/encoding the whole Settings JSON
         * can run the process out of memory.
         */
        const val LARGE_SETTINGS_FIELD_MIN_CHARS = 5_000_000

        /**
         * String-valued settings keys that Safe Mode may inspect and reset. Kept as an explicit
         * allow-list so raw key-level recovery only touches known settings fields.
         */
        internal val STORED_SETTINGS_FIELDS: List<Preferences.Key<String>> = listOf(
            THEME_ID, CUSTOM_THEMES, DISPLAY_SETTING, NETWORK_SETTING,
            FAVORITE_MODELS, SELECT_MODEL, FAST_MODEL, DEEP_MODEL,
            FAST_MODEL_REASONING_LEVEL, DEEP_MODEL_REASONING_LEVEL, DEFAULT_CHAT_REASONING,
            MODEL_REASONING_LEVELS, RECENT_CHAT_MODELS, TRANSLATE_MODEL, SUGGESTION_MODEL,
            LEGACY_APPROVAL_DECISION_MODEL, IMAGE_GENERATION_MODEL, TITLE_PROMPT,
            TRANSLATION_PROMPT, SUGGESTION_PROMPT, OCR_MODEL, OCR_PROMPT, COMPRESS_MODEL,
            COMPRESS_PROMPT, CONTEXT_ARCHIVE, AUTO_COMPACTION_THRESHOLD_MODE,
            PROVIDERS, DELETED_BUILTIN_PROVIDER_IDS, DELETED_BUNDLED_SKILLS,
            AUTO_ENABLED_DEFAULT_SKILLS, SELECT_ASSISTANT, ASSISTANTS, ASSISTANT_TAGS,
            SEARCH_SERVICES, SEARCH_COMMON, MCP_SERVERS, SUB_AGENTS, WEBDAV_CONFIG, S3_CONFIG,
            TTS_PROVIDERS, SELECTED_TTS_PROVIDER, ASR_PROVIDERS, SELECTED_ASR_PROVIDER,
            WEB_SERVER_ACCESS_PASSWORD, AI_LOG_LEVEL, MODE_INJECTIONS, LOREBOOKS,
            QUICK_MESSAGES, BACKUP_REMINDER_CONFIG, INITIAL_EXPOSED_TOOLS, BOT_NAME,
            BOT_SOUL_PROMPT, ENABLED_CAPABILITY_PACKS,
        )

        /** Raw DataStore file for settings, used by Safe Mode export even when it cannot decode. */
        internal fun preferencesFile(context: Context): File =
            context.preferencesDataStoreFile(SETTINGS_STORE_NAME)

        /** Core fields every serialized Settings backup (current or legacy) contains. Used
         *  to reject empty/dummy documents now that `init` is carried as a verifiable JSON
         *  field as well. */
        private val REQUIRED_BACKUP_SETTINGS_FIELDS = setOf("providers", "assistants")

        /**
         * Validates a settings.json backup payload and decodes it. Rejects non-objects,
         * missing required fields (e.g. `{}`), explicit uninitialized markers
         * (`{"init":true}`) and legacy serialized `Settings.dummy()` documents.
         */
        internal fun parseValidatedRestoreSettings(json: Json, settingsJson: String): Settings {
            fun invalid(message: String): Nothing =
                throw IllegalArgumentException(message, RecoveryCodeException("invalid_settings_json"))
            val root = runCatching { json.parseToJsonElement(settingsJson) }.getOrNull() as? JsonObject
                ?: invalid("Backup settings.json is not a valid settings object")
            root["init"]?.let { initElement ->
                val explicitFalse = initElement is JsonPrimitive &&
                    !initElement.isString &&
                    initElement.content == "false"
                if (!explicitFalse) invalid("Backup contains uninitialized settings")
            }
            val missing = REQUIRED_BACKUP_SETTINGS_FIELDS.filterNot { it in root }
            if (missing.isNotEmpty()) {
                invalid("Backup contains uninitialized settings (missing required fields: ${missing.joinToString()})")
            }
            val settings = try {
                json.decodeFromString<Settings>(settingsJson)
            } catch (_: SerializationException) {
                // kotlinx.serialization error messages embed the JSON input (which may contain
                // API keys), so replace the message/cause with a code-only exception.
                invalid("Backup settings.json is invalid")
            } catch (_: IllegalArgumentException) {
                invalid("Backup settings.json is invalid")
            }
            if (settings.init) invalid("Backup contains uninitialized settings")
            return settings
        }

        /** Keep only the newest [maxPerPrefix] `pre-reset-*` and `corrupted-*` dirs. */
        internal fun pruneRecoveryBackups(
            root: File,
            maxPerPrefix: Int = MAX_SETTINGS_RECOVERY_BACKUPS,
        ) {
            if (maxPerPrefix <= 0 || !RecoveryFileOps.isDirectoryNoFollow(root)) return
            val entries = runCatching { root.listFiles()?.toList().orEmpty() }.getOrDefault(emptyList())
            val grouped = entries.filter { file ->
                val name = file.name
                name.startsWith("pre-reset-") || name.startsWith("corrupted-")
            }.groupBy { file ->
                if (file.name.startsWith("pre-reset-")) "pre-reset-" else "corrupted-"
            }
            for ((prefix, items) in grouped) {
                val sorted = items.sortedWith(
                    compareByDescending<File> { backupTimestamp(prefix, it.name) }
                        .thenByDescending { it.lastModified() }
                        .thenByDescending { it.name },
                )
                sorted.drop(maxPerPrefix).forEach { stale ->
                    if (Files.isSymbolicLink(stale.toPath())) {
                        runCatching { Files.deleteIfExists(stale.toPath()) }
                    } else {
                        RecoveryFileOps.deleteRecursivelyNoFollow(stale)
                    }
                }
            }
        }

        private fun backupTimestamp(prefix: String, name: String): Long =
            name.removePrefix(prefix).substringBefore('-').toLongOrNull() ?: 0L

        /** Startup cleanup for stale recovery backups (keeps the most recent per category). */
        internal fun pruneRecoveryBackupsOnStartup(context: Context) {
            val root = File(context.noBackupFilesDir, "settings-recovery")
            runCatching { pruneRecoveryBackups(root) }
        }

        // Uses the same DataStore singleton without starting settings flows or requiring Koin.
        internal suspend fun restoreBeforeInitialization(context: Context, settings: Settings) {
            require(!settings.init) { "Cannot restore uninitialized settings" }
            restoreInto(
                dataStore = context.settingsStore,
                settingsFile = context.preferencesDataStoreFile(SETTINGS_STORE_NAME),
                // Next to the failed restores, so it is purged with them after the same retention.
                corruptedOriginalsDir = File(context.noBackupFilesDir, "backup-restore/failed-settings-${Uuid.random()}"),
                settings = settings.normalizeForRestore(),
            )
        }

        /**
         * Captures the pre-restore settings state so a failed backup restore can put settings back
         * after later steps (ownership or the FTS marker) fail. Healthy preferences roll back via
         * the live DataStore so its cache and file stay consistent; a corrupt/unreadable original
         * file keeps its exact bytes for raw restoration. Transient IO errors propagate so the
         * restore fails before changing any live state.
         */
        internal suspend fun captureRestoreSnapshot(
            context: Context,
        ): SettingsRestoreSnapshot = captureRestoreSnapshot(
            dataStore = context.settingsStore,
            settingsFile = context.preferencesDataStoreFile(SETTINGS_STORE_NAME),
        )

        internal suspend fun captureRestoreSnapshot(
            dataStore: DataStore<Preferences>,
            settingsFile: File,
        ): SettingsRestoreSnapshot = withContext(Dispatchers.IO) {
            val fileExisted = settingsFile.isFile
            val originalBytes = if (fileExisted) settingsFile.readBytes() else null
            val preferences = try {
                dataStore.data.first()
            } catch (e: CorruptionException) {
                null
            }
            SettingsRestoreSnapshot(
                preferences = preferences,
                originalFileBytes = originalBytes,
                originalFileExisted = fileExisted,
            )
        }

        internal suspend fun rollbackRestore(
            context: Context,
            snapshot: SettingsRestoreSnapshot,
        ) = rollbackRestore(
            dataStore = context.settingsStore,
            settingsFile = context.preferencesDataStoreFile(SETTINGS_STORE_NAME),
            snapshot = snapshot,
        )

        internal suspend fun rollbackRestore(
            dataStore: DataStore<Preferences>,
            settingsFile: File,
            snapshot: SettingsRestoreSnapshot,
        ) {
            withContext(NonCancellable + Dispatchers.IO) {
                val oldPreferences = snapshot.preferences
                if (oldPreferences != null) {
                    dataStore.edit { mutablePreferences ->
                        mutablePreferences.clear()
                        mutablePreferences += oldPreferences
                    }
                    return@withContext
                }
                // The original file was unreadable (for example corrupt), so restore its
                // exact bytes without interpreting them through DataStore.
                if (snapshot.originalFileExisted && snapshot.originalFileBytes != null) {
                    val parent = settingsFile.parentFile
                    check(parent == null || parent.isDirectory || parent.mkdirs()) {
                        "Cannot roll back settings file"
                    }
                    val temporary = File(parent, "rollback-${Uuid.random()}.preferences_pb")
                    try {
                        FileOutputStream(temporary).use { output ->
                            output.write(snapshot.originalFileBytes)
                            output.fd.sync()
                        }
                        Files.move(
                            temporary.toPath(), settingsFile.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                        )
                    } finally {
                        temporary.delete()
                    }
                } else {
                    Files.deleteIfExists(settingsFile.toPath())
                }
            }
        }

        internal class SettingsRestoreSnapshot(
            internal val preferences: Preferences?,
            internal val originalFileBytes: ByteArray?,
            internal val originalFileExisted: Boolean,
        )

        /**
         * A normal write reads the old file first, which a corrupted one can never pass. The new
         * file is then built next to it by a separate store and moved over it atomically; the
         * failed read left nothing cached in [dataStore], so its next read sees the new file.
         * The original is kept in [corruptedOriginalsDir], and until the final move it is untouched.
         */
        internal suspend fun restoreInto(
            dataStore: DataStore<Preferences>,
            settingsFile: File,
            corruptedOriginalsDir: File,
            settings: Settings,
        ) {
            // The whole copy/build/atomic-move sequence must finish even if the caller is
            // cancelled mid-way; otherwise a half-replaced settings file / temp file could be
            // left behind. The original file stays untouched until the final ATOMIC_MOVE.
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    persistSettings(dataStore, settings)
                    return@withContext
                } catch (e: CorruptionException) {
                    runCatching { RecoveryErrors.logWarning(TAG, "restore_corrupted_settings", e) }
                }
                check(corruptedOriginalsDir.isDirectory || corruptedOriginalsDir.mkdirs()) {
                    "Cannot keep the corrupted settings file"
                }
                settingsFile.copyTo(File(corruptedOriginalsDir, settingsFile.name))
                val replacement = File(settingsFile.parentFile, "restore-${Uuid.random()}.preferences_pb")
                try {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    try {
                        persistSettings(
                            PreferenceDataStoreFactory.create(
                                migrations = settingsMigrations(),
                                scope = scope,
                                produceFile = { replacement },
                            ),
                            settings,
                        )
                    } finally {
                        withContext(NonCancellable) { scope.coroutineContext.job.cancelAndJoin() }
                    }
                    Files.move(
                        replacement.toPath(), settingsFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                    )
                } finally {
                    replacement.delete()
                }
            }
        }

        private suspend fun persistSettings(dataStore: DataStore<Preferences>, settings: Settings) {
            dataStore.edit { preferences -> writeAllSettings(preferences, settings) }
        }

        /** Writes every [Settings] field into [MutablePreferences] using the keys above. */
        private fun writeAllSettings(
            preferences: androidx.datastore.preferences.core.MutablePreferences,
            settings: Settings,
        ) {
            preferences[DYNAMIC_COLOR] = settings.dynamicColor
            preferences[THEME_ID] = settings.themeId
            preferences[CUSTOM_THEMES] = JsonInstant.encodeToString(settings.customThemes)
            preferences[DEVELOPER_MODE] = BuildConfig.DEBUG && settings.developerMode
            preferences[DISPLAY_SETTING] = JsonInstant.encodeToString(
                settings.displaySetting.copy(
                    pasteLongTextThreshold = settings.displaySetting.pasteLongTextThreshold.coerceIn(100, 10000)
                )
            )
            preferences[NETWORK_SETTING] = JsonInstant.encodeToString(settings.networkSetting)

            preferences[FAVORITE_MODELS] = JsonInstant.encodeToString(
                normalizeFavoriteModels(settings.favoriteModels, settings.providers)
            )
            preferences[SELECT_MODEL] = settings.chatModelId.toString()
            preferences[FAST_MODEL] = settings.fastModelId.toString()
            settings.deepModelId?.let {
                preferences[DEEP_MODEL] = it.toString()
            } ?: preferences.remove(DEEP_MODEL)
            preferences[FAST_MODEL_REASONING_LEVEL] = settings.fastModelReasoningLevel.name
            preferences[DEEP_MODEL_REASONING_LEVEL] = settings.deepModelReasoningLevel.name
            preferences[DEFAULT_CHAT_REASONING] = settings.defaultChatReasoning.name
            preferences[MODEL_REASONING_LEVELS] = JsonInstant.encodeToString(settings.modelReasoningLevels)
            preferences[RECENT_CHAT_MODELS] = JsonInstant.encodeToString(settings.recentChatModelIds)
            preferences[TRANSLATE_MODEL] = settings.translateModeId.toString()
            preferences[ENABLE_SUGGESTION] = settings.enableSuggestion
            preferences[IMAGE_GENERATION_MODEL] = settings.imageGenerationModelId.toString()
            preferences[TITLE_PROMPT] = settings.titlePrompt
            preferences[TRANSLATION_PROMPT] = settings.translatePrompt
            preferences[TRANSLATE_THINKING_BUDGET] = settings.translateThinkingBudget
            preferences[SUGGESTION_PROMPT] = settings.suggestionPrompt
            preferences[OCR_MODEL] = settings.ocrModelId.toString()
            preferences[OCR_PROMPT] = settings.ocrPrompt
            preferences[COMPRESS_MODEL] = settings.compressModelId.toString()
            preferences[COMPRESS_PROMPT] = settings.compressPrompt
            preferences[ENABLE_AUTO_COMPACTION] = settings.enableAutoCompaction
            preferences[CONTEXT_ARCHIVE] =
                JsonInstant.encodeToString(settings.contextArchive.normalized())
            preferences[AUTO_COMPACTION_THRESHOLD_MODE] = settings.autoCompactionThresholdMode.name
            preferences[AUTO_COMPACTION_THRESHOLD_PERCENT] =
                settings.autoCompactionThresholdPercent.coerceIn(5, 95)
            preferences[AUTO_COMPACTION_THRESHOLD_TOKENS_K] =
                settings.autoCompactionThresholdTokensK.coerceIn(1, Int.MAX_VALUE / 1_000)
            preferences[AUTO_COMPACTION_KEEP_RECENT_TOOL_CALLS] =
                settings.autoCompactionKeepRecentToolCalls.coerceIn(0, 1_000)
            settings.contextCompactionTargetTokensK?.let { targetTokensK ->
                preferences[CONTEXT_COMPACTION_TARGET_TOKENS_K] =
                    targetTokensK.coerceIn(1, Int.MAX_VALUE / 1_000)
            } ?: preferences.remove(CONTEXT_COMPACTION_TARGET_TOKENS_K)
            preferences[RESPONSE_STREAM_MAX_RETRIES] = settings.responseStreamMaxRetries.coerceIn(0, 10)

            preferences[PROVIDERS] = JsonInstant.encodeToString(settings.providers)
            preferences[DELETED_BUILTIN_PROVIDER_IDS] = JsonInstant.encodeToString(
                settings.deletedBuiltInProviderIds.map { it.toString() }.toSet()
            )
            preferences[DELETED_BUNDLED_SKILLS] = JsonInstant.encodeToString(settings.deletedBundledSkills)
            preferences[AUTO_ENABLED_DEFAULT_SKILLS] = JsonInstant.encodeToString(settings.autoEnabledDefaultSkills)

            preferences[ASSISTANTS] = JsonInstant.encodeToString(settings.assistants)
            preferences[SELECT_ASSISTANT] = settings.assistantId.toString()
            preferences[ASSISTANT_TAGS] = JsonInstant.encodeToString(settings.assistantTags)

            preferences[SEARCH_SERVICES] = JsonInstant.encodeToString(settings.searchServices)
            preferences[SEARCH_COMMON] = JsonInstant.encodeToString(settings.searchCommonOptions)
            // maxOf(0, size - 1) guards the empty-list case: a persisted "[]" for
            // search_services leaves searchServices empty (the ?: default only fires on a
            // missing key, not on an empty array), and coerceIn(0, -1) throws
            // IllegalArgumentException because min > max, crashing every settings write.
            preferences[SEARCH_SELECTED] =
                settings.searchServiceSelected.coerceIn(0, maxOf(0, settings.searchServices.size - 1))
            preferences[ENABLE_WEB_FETCH_TOOLS] = settings.enableWebFetchTools

            preferences[MCP_SERVERS] = JsonInstant.encodeToString(settings.mcpServers)
            preferences[SUB_AGENTS] = JsonInstant.encodeToString(settings.subAgents)
            preferences[WEBDAV_CONFIG] = JsonInstant.encodeToString(settings.webDavConfig)
            preferences[S3_CONFIG] = JsonInstant.encodeToString(settings.s3Config)
            preferences[TTS_PROVIDERS] = JsonInstant.encodeToString(settings.ttsProviders)
            settings.selectedTTSProviderId?.let {
                preferences[SELECTED_TTS_PROVIDER] = it.toString()
            } ?: preferences.remove(SELECTED_TTS_PROVIDER)
            preferences[DEFAULT_TTS_PLAYBACK_SPEED] = settings.defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f)
            preferences[ASR_PROVIDERS] = JsonInstant.encodeToString(settings.asrProviders)
            settings.selectedASRProviderId?.let {
                preferences[SELECTED_ASR_PROVIDER] = it.toString()
            } ?: preferences.remove(SELECTED_ASR_PROVIDER)
            preferences[MODE_INJECTIONS] = JsonInstant.encodeToString(settings.modeInjections)
            preferences[LOREBOOKS] = JsonInstant.encodeToString(settings.lorebooks)
            preferences[QUICK_MESSAGES] = JsonInstant.encodeToString(settings.quickMessages)
            preferences[WEB_SERVER_ENABLED] = settings.webServerEnabled
            preferences[WEB_SERVER_PORT] = settings.webServerPort
            preferences[WEB_SERVER_JWT_ENABLED] = settings.webServerJwtEnabled
            preferences[WEB_SERVER_ACCESS_PASSWORD] = settings.webServerAccessPassword
            preferences[WEB_SERVER_LOCALHOST_ONLY] = settings.webServerLocalhostOnly
            preferences[AI_LOG_LEVEL] = (if (BuildConfig.DEBUG) settings.aiLogLevel else AiLogLevel.OFF).preferenceName
            // Fork-only reliability switches (scheduled-job keepalive); upstream's
            // persistSettings never carried these two keys.
            preferences[KEEPALIVE_ENABLED] = settings.keepaliveEnabled
            preferences[SCHEDULED_JOB_WAKE_ON_LOCK_SCREEN] = settings.scheduledJobWakeOnLockScreen
            preferences[BACKUP_REMINDER_CONFIG] = JsonInstant.encodeToString(settings.backupReminderConfig)
            preferences[LAUNCH_COUNT] = settings.launchCount
            preferences[SPONSOR_ALERT_DISMISSED_AT] = settings.sponsorAlertDismissedAt
            settings.initialExposedTools?.let { tools ->
                preferences[INITIAL_EXPOSED_TOOLS] = JsonInstant.encodeToString(tools)
            } ?: preferences.remove(INITIAL_EXPOSED_TOOLS)
            preferences[BOT_MODE_MIGRATED] = settings.botModeMigrated
            preferences[BOT_MIGRATION_VERSION] = settings.botMigrationVersion
            preferences[BOT_NAME] = settings.botName
            preferences[BOT_SOUL_PROMPT] = settings.botSoulPrompt
            preferences[ENABLED_CAPABILITY_PACKS] = JsonInstant.encodeToString(
                settings.enabledCapabilityPacks.map { it.wire }.sorted()
            )
            preferences[PROOT_SETUP_COMPLETED] = settings.prootSetupCompleted
            preferences[TELEGRAM_UNIFIED_MAIN_THREAD] = settings.telegramUnifiedMainThread
            preferences[CRON_PROACTIVE_BRIEFING_ONLY] = settings.cronProactiveBriefingOnly
        }
    }

    private fun decodeNormalizedSettings(preferences: androidx.datastore.preferences.core.Preferences): Settings {
        val raw = Settings(
                favoriteModels = preferences[FAVORITE_MODELS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<Uuid>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("favoriteModels", it)
                        emptyList()
                    }
                } ?: emptyList(),
                chatModelId = preferences[SELECT_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelId = preferences[FAST_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_AUTO_MODEL_ID,
                deepModelId = preferences[DEEP_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                fastModelReasoningLevel = preferences[FAST_MODEL_REASONING_LEVEL]
                    ?.let { value -> ReasoningLevel.entries.find { it.name == value } }
                    ?: ReasoningLevel.AUTO,
                deepModelReasoningLevel = preferences[DEEP_MODEL_REASONING_LEVEL]
                    ?.let { value -> ReasoningLevel.entries.find { it.name == value } }
                    ?: ReasoningLevel.AUTO,
                defaultChatReasoning = ReasoningLevel.entries.find { it.name == preferences[DEFAULT_CHAT_REASONING] }
                    ?: ReasoningLevel.AUTO,
                modelReasoningLevels = runCatching {
                    JsonInstant.decodeFromString<Map<Uuid, ReasoningLevel>>(preferences[MODEL_REASONING_LEVELS] ?: "{}")
                }.getOrDefault(emptyMap()),
                recentChatModelIds = runCatching {
                    JsonInstant.decodeFromString<List<Uuid>>(preferences[RECENT_CHAT_MODELS] ?: "[]")
                }.getOrDefault(emptyList()),
                translateModeId = preferences[TRANSLATE_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_AUTO_MODEL_ID,
                enableSuggestion = preferences[ENABLE_SUGGESTION] != false,
                imageGenerationModelId = preferences[IMAGE_GENERATION_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: Uuid.random(),
                titlePrompt = preferences[TITLE_PROMPT] ?: DEFAULT_TITLE_PROMPT,
                translatePrompt = preferences[TRANSLATION_PROMPT] ?: DEFAULT_TRANSLATION_PROMPT,
                translateThinkingBudget = preferences[TRANSLATE_THINKING_BUDGET] ?: 0,
                suggestionPrompt = preferences[SUGGESTION_PROMPT] ?: DEFAULT_SUGGESTION_PROMPT,
                ocrModelId = preferences[OCR_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: Uuid.random(),
                ocrPrompt = preferences[OCR_PROMPT] ?: DEFAULT_OCR_PROMPT,
                compressModelId = preferences[COMPRESS_MODEL]?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: DEFAULT_AUTO_MODEL_ID,
                compressPrompt = preferences[COMPRESS_PROMPT] ?: DEFAULT_COMPRESS_PROMPT,
                assistantId = preferences[SELECT_ASSISTANT]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_ASSISTANT_ID,
                enableAutoCompaction = preferences[ENABLE_AUTO_COMPACTION] != false,
                contextArchive = preferences[CONTEXT_ARCHIVE]
                    ?.let { raw ->
                        runCatching { JsonInstant.decodeFromString<ContextArchiveSettings>(raw) }.getOrNull()
                    }
                    ?.normalized()
                    ?: ContextArchiveSettings(),
                autoCompactionThresholdMode = preferences[AUTO_COMPACTION_THRESHOLD_MODE]
                    ?.let { value -> runCatching { AutoCompactionThresholdMode.valueOf(value) }.getOrNull() }
                    ?: AutoCompactionThresholdMode.PERCENT,
                autoCompactionThresholdPercent = (preferences[AUTO_COMPACTION_THRESHOLD_PERCENT] ?: 80)
                    .coerceIn(5, 95),
                autoCompactionThresholdTokensK = (preferences[AUTO_COMPACTION_THRESHOLD_TOKENS_K] ?: 8)
                    .coerceIn(1, Int.MAX_VALUE / 1_000),
                autoCompactionKeepRecentToolCalls =
                    (preferences[AUTO_COMPACTION_KEEP_RECENT_TOOL_CALLS] ?: 5).coerceIn(0, 1_000),
                contextCompactionTargetTokensK = preferences[CONTEXT_COMPACTION_TARGET_TOKENS_K]
                    ?.coerceIn(1, Int.MAX_VALUE / 1_000),
                responseStreamMaxRetries = (preferences[RESPONSE_STREAM_MAX_RETRIES] ?: 5)
                    .coerceIn(0, 10),
                assistantTags = preferences[ASSISTANT_TAGS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<Tag>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("assistantTags", it)
                        emptyList()
                    }
                } ?: emptyList(),
                providers = decodeProvidersTolerant(preferences[PROVIDERS] ?: "[]"),
                deletedBuiltInProviderIds = preferences[DELETED_BUILTIN_PROVIDER_IDS]
                    ?.let { raw ->
                        runCatching {
                            JsonInstant.decodeFromString<Set<String>>(raw)
                                .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
                                .toSet()
                        }.getOrNull()
                    } ?: emptySet(),
                deletedBundledSkills = preferences[DELETED_BUNDLED_SKILLS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<Set<String>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("deletedBundledSkills", it)
                        emptySet()
                    }
                } ?: emptySet(),
                autoEnabledDefaultSkills = preferences[AUTO_ENABLED_DEFAULT_SKILLS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<Set<String>>(raw) }.getOrElse { error ->
                        runCatching { logSettingsFieldDecodeFailure("autoEnabledDefaultSkills", error) }
                        emptySet()
                    }
                } ?: emptySet(),
                assistants = runCatching {
                    JsonInstant.decodeFromString<List<Assistant>>(preferences[ASSISTANTS] ?: "[]")
                }.getOrElse {
                    logSettingsFieldDecodeFailure("assistants", it)
                    emptyList()
                },
                dynamicColor = preferences[DYNAMIC_COLOR] != false,
                themeId = preferences[THEME_ID] ?: PresetThemes[0].id,
                customThemes = preferences[CUSTOM_THEMES]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<CustomTheme>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("customThemes", it)
                        emptyList()
                    }
                } ?: emptyList(),
                developerMode = BuildConfig.DEBUG && preferences[DEVELOPER_MODE] == true,
                displaySetting = runCatching {
                    JsonInstant.decodeFromString<DisplaySetting>(preferences[DISPLAY_SETTING] ?: "{}")
                }.getOrElse {
                    logSettingsFieldDecodeFailure("displaySetting", it)
                    DisplaySetting()
                },
                networkSetting = runCatching {
                    JsonInstant.decodeFromString<NetworkSetting>(preferences[NETWORK_SETTING] ?: "{}")
                }.getOrElse {
                    logSettingsFieldDecodeFailure("networkSetting", it)
                    NetworkSetting()
                },
                searchServices = preferences[SEARCH_SERVICES]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<SearchServiceOptions>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("searchServices", it)
                        listOf(SearchServiceOptions.DEFAULT)
                    }
                } ?: listOf(SearchServiceOptions.DEFAULT),
                searchCommonOptions = preferences[SEARCH_COMMON]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<SearchCommonOptions>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("searchCommonOptions", it)
                        SearchCommonOptions()
                    }
                } ?: SearchCommonOptions(),
                searchServiceSelected = preferences[SEARCH_SELECTED] ?: 0,
                enableWebFetchTools = preferences[ENABLE_WEB_FETCH_TOOLS] != false,
                mcpServers = preferences[MCP_SERVERS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<McpServerConfig>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("mcpServers", it)
                        emptyList()
                    }
                } ?: emptyList(),
                // #36: key absent -> emptyList(), exactly like mcpServers above - the
                // whole migration for an existing install that predates this field.
                subAgents = preferences[SUB_AGENTS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<SubAgentProfile>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("subAgents", it)
                        emptyList()
                    }
                } ?: emptyList(),
                webDavConfig = preferences[WEBDAV_CONFIG]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<WebDavConfig>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("webDavConfig", it)
                        WebDavConfig()
                    }
                } ?: WebDavConfig(),
                s3Config = preferences[S3_CONFIG]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<S3Config>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("s3Config", it)
                        S3Config()
                    }
                } ?: S3Config(),
                ttsProviders = preferences[TTS_PROVIDERS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<TTSProviderSetting>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("ttsProviders", it)
                        emptyList()
                    }
                } ?: emptyList(),
                selectedTTSProviderId = preferences[SELECTED_TTS_PROVIDER]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: DEFAULT_SYSTEM_TTS_ID,
                defaultTTSPlaybackSpeed = preferences[DEFAULT_TTS_PLAYBACK_SPEED]?.coerceIn(0.5f, 2.0f) ?: 1.0f,
                asrProviders = preferences[ASR_PROVIDERS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<ASRProviderSetting>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("asrProviders", it)
                        emptyList()
                    }
                } ?: emptyList(),
                selectedASRProviderId = preferences[SELECTED_ASR_PROVIDER]?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                modeInjections = preferences[MODE_INJECTIONS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<PromptInjection.ModeInjection>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("modeInjections", it)
                        emptyList()
                    }
                } ?: emptyList(),
                lorebooks = preferences[LOREBOOKS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<Lorebook>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("lorebooks", it)
                        emptyList()
                    }
                } ?: emptyList(),
                quickMessages = preferences[QUICK_MESSAGES]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<List<QuickMessage>>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("quickMessages", it)
                        emptyList()
                    }
                } ?: emptyList(),
                webServerEnabled = preferences[WEB_SERVER_ENABLED] == true,
                webServerPort = preferences[WEB_SERVER_PORT] ?: 8080,
                webServerJwtEnabled = preferences[WEB_SERVER_JWT_ENABLED] == true,
                webServerAccessPassword = preferences[WEB_SERVER_ACCESS_PASSWORD] ?: "",
                webServerLocalhostOnly = preferences[WEB_SERVER_LOCALHOST_ONLY] == true,
                aiLogLevel = if (BuildConfig.DEBUG) AiLogLevel.fromPreference(preferences[AI_LOG_LEVEL]) else AiLogLevel.OFF,
                keepaliveEnabled = preferences[KEEPALIVE_ENABLED] == true,
                scheduledJobWakeOnLockScreen = preferences[SCHEDULED_JOB_WAKE_ON_LOCK_SCREEN] == true,
                backupReminderConfig = preferences[BACKUP_REMINDER_CONFIG]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<BackupReminderConfig>(raw) }.getOrElse {
                        logSettingsFieldDecodeFailure("backupReminderConfig", it)
                        BackupReminderConfig()
                    }
                } ?: BackupReminderConfig(),
                launchCount = preferences[LAUNCH_COUNT] ?: 0,
                sponsorAlertDismissedAt = preferences[SPONSOR_ALERT_DISMISSED_AT] ?: 0,
                initialExposedTools = preferences[INITIAL_EXPOSED_TOOLS]?.let { raw ->
                    runCatching { JsonInstant.decodeFromString<Set<String>>(raw) }
                        .onFailure { error ->
                            runCatching {
                                logSettingsFieldDecodeFailure("initialExposedTools", error)
                            }
                        }
                        .getOrNull()
                },
                botModeMigrated = preferences[BOT_MODE_MIGRATED] == true,
                // Absent key means an old install/backup from before versioned Bot migrations;
                // BotLegacyMigrator repairs and stamps it on the next startup.
                botMigrationVersion = preferences[BOT_MIGRATION_VERSION] ?: 0,
                botName = preferences[BOT_NAME]?.takeIf { it.isNotBlank() } ?: "Rikka Bot",
                botSoulPrompt = preferences[BOT_SOUL_PROMPT] ?: "",
                enabledCapabilityPacks = preferences[ENABLED_CAPABILITY_PACKS]?.let { rawPacks ->
                    runCatching {
                        JsonInstant.decodeFromString<List<String>>(rawPacks)
                            .mapNotNull(me.rerere.rikkahub.data.bot.CapabilityPack::fromWire)
                            .toSet()
                    }.getOrNull()
                } ?: setOf(me.rerere.rikkahub.data.bot.CapabilityPack.WORKSPACE),
                prootSetupCompleted = preferences[PROOT_SETUP_COMPLETED] == true,
                telegramUnifiedMainThread = preferences[TELEGRAM_UNIFIED_MAIN_THREAD] != false,
                cronProactiveBriefingOnly = preferences[CRON_PROACTIVE_BRIEFING_ONLY] != false,
            )

        val deletedDefaultIds = raw.deletedBuiltInProviderIds
        var providers = raw.providers.ifEmpty {
            DEFAULT_PROVIDERS.filter { p -> p.id !in deletedDefaultIds }
        }.toMutableList()
        val aicoreIndex = providers.indexOfFirst { it is ProviderSetting.AICore }
        if (aicoreIndex > 0) {
            val aicoreRow = providers.removeAt(aicoreIndex)
            providers.add(0, aicoreRow)
        }
        DEFAULT_PROVIDERS.forEach { defaultProvider ->
            if (defaultProvider.id in deletedDefaultIds) return@forEach
            if (providers.none { it.id == defaultProvider.id }) {
                when (defaultProvider) {
                    is ProviderSetting.AICore -> providers.add(0, defaultProvider.copyProvider())
                    is ProviderSetting.LiteRtLocal -> {
                        val insertAt = providers.indexOfFirst { it is ProviderSetting.AICore } + 1
                        providers.add(insertAt, defaultProvider.copyProvider())
                    }
                    is ProviderSetting.LlamaCppLocal -> {
                        val insertAt = providers.indexOfFirst { it is ProviderSetting.LiteRtLocal }
                            .let { if (it >= 0) it + 1 else providers.indexOfFirst { p -> p is ProviderSetting.AICore } + 1 }
                        providers.add(insertAt, defaultProvider.copyProvider())
                    }
                    else -> providers.add(defaultProvider.copyProvider())
                }
            }
        }
        providers = providers.map { provider ->
            val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
            if (defaultProvider != null) {
                provider.copyProvider(
                    builtIn = defaultProvider.builtIn,
                    description = defaultProvider.description,
                    shortDescription = defaultProvider.shortDescription,
                )
            } else provider
        }.toMutableList()
        var assistants = raw.assistants.ifEmpty { DEFAULT_ASSISTANTS }.toMutableList()
        DEFAULT_ASSISTANTS.forEach { defaultAssistant ->
            if (assistants.none { it.id == defaultAssistant.id }) {
                assistants.add(defaultAssistant.copy())
            }
        }
        assistants = assistants.map { assistant ->
            val updatedPrompt = if (assistant.id == DEFAULT_INFO_ASSISTANT_ID && assistant.systemPrompt == LEGACY_INFO_PROMPT) {
                assistant.copy(systemPrompt = DEFAULT_INFO_PROMPT)
            } else assistant
            // Strip legacy RikkaHub single-agent `agent-core` & `autonomous-agent` skills so they
            // never pollute Main Bot / Task Session system prompts.
            val cleanedSkills = updatedPrompt.enabledSkills - "agent-core" - "autonomous-agent"
            if (cleanedSkills != updatedPrompt.enabledSkills) {
                updatedPrompt.copy(enabledSkills = cleanedSkills)
            } else {
                updatedPrompt
            }
        }.toMutableList()
        val newAutoEnabled = raw.autoEnabledDefaultSkills + DEFAULT_AUTO_ENABLED_SKILLS
        val ttsProviders = raw.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }.toMutableList()
        DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
            if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
                ttsProviders.add(defaultTTSProvider.copyProvider())
            }
        }
        val settings = raw.copy(
            providers = providers,
            assistants = assistants,
            autoEnabledDefaultSkills = newAutoEnabled,
            ttsProviders = ttsProviders,
        )

        val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
        val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
        val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
        val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
        val asrProviders = settings.asrProviders.distinctBy { it.id }
        return settings.copy(
            providers = settings.providers.distinctBy { it.id }.map { provider ->
                when (provider) {
                    is ProviderSetting.OpenAI -> provider.copy(models = provider.models.distinctBy { it.id })
                    is ProviderSetting.Google -> provider.copy(models = provider.models.distinctBy { it.id })
                    is ProviderSetting.Claude -> provider.copy(models = provider.models.distinctBy { it.id })
                    is ProviderSetting.AICore -> provider.copy(models = provider.models.distinctBy { it.id })
                    is ProviderSetting.LiteRtLocal -> provider.copy(models = provider.models.distinctBy { it.id })
                    is ProviderSetting.LlamaCppLocal -> provider.copy(models = provider.models.distinctBy { it.id })
                    is ProviderSetting.Codex -> provider.copy(models = provider.models.distinctBy { it.id })
                    is ProviderSetting.Grok -> provider.copy(models = provider.models.distinctBy { it.id })
                    is ProviderSetting.GeminiOAuth -> provider.copy(models = provider.models.distinctBy { it.id })
                }
            },
            assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
                assistant.copy(
                    mcpServers = assistant.mcpServers.filter { it in validMcpServerIds }.toSet(),
                    modeInjectionIds = assistant.modeInjectionIds.filter { it in validModeInjectionIds }.toSet(),
                    lorebookIds = assistant.lorebookIds.filter { it in validLorebookIds }.toSet(),
                    quickMessageIds = assistant.quickMessageIds.filter { it in validQuickMessageIds }.toSet(),
                )
            },
            ttsProviders = settings.ttsProviders.distinctBy { it.id },
            asrProviders = asrProviders,
            selectedASRProviderId = settings.selectedASRProviderId
                ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
                ?: asrProviders.firstOrNull()?.id,
            favoriteModels = normalizeFavoriteModels(settings.favoriteModels, settings.providers),
            modeInjections = settings.modeInjections.distinctBy { it.id },
            lorebooks = settings.lorebooks.distinctBy { it.id },
            quickMessages = settings.quickMessages.distinctBy { it.id },
        ).withChatReasoning(importLegacy = preferences[MODEL_REASONING_LEVELS] == null)
    }

    private val _settingsLoadState = MutableStateFlow<SettingsLoadState>(SettingsLoadState.Loading)

    /** Explicit load/error state; never reports the dummy placeholder as loaded. */
    val settingsLoadState: StateFlow<SettingsLoadState> = _settingsLoadState.asStateFlow()

    private val settingsCollectorScope: CoroutineScope = scope
    private val settingsCollectorLock = Any()
    @Volatile
    private var settingsCollectorJob: Job? = null
    private val _settingsFlow = MutableStateFlow(Settings.dummy())

    /** UI-visible settings flow. Kept in sync with [settingsFlowRaw] and restartable after failure/recovery. */
    val settingsFlow: StateFlow<Settings> = _settingsFlow.asStateFlow()

    private fun markSettingsLoaded(settings: Settings) {
        if (!settings.init) {
            _settingsLoadState.value = SettingsLoadState.Loaded(settings)
        }
    }

    private fun markSettingsRetrying(error: IOException, attempt: Int) {
        _settingsLoadState.value = SettingsLoadState.Retrying(attempt = attempt, error = error)
    }

    private fun markSettingsFailed(error: Throwable, retryable: Boolean) {
        val corrupted = error is CorruptionException || error is SerializationException
        _settingsLoadState.value = SettingsLoadState.Failed(
            error = error,
            retryable = retryable && !corrupted,
            corrupted = corrupted,
        )
    }

    private val settingsSourceFlow: Flow<Settings> = settingsFlowRawOverride ?: flow {
        // Never read the old preferences file while a pending backup restore is installing
        // a replacement (the restore writes DataStore before this gate opens).
        AppStartupGate.awaitReady()
        var consecutiveFailures = 0
        while (true) {
            var readFailure: Throwable? = null
            dataStore!!.data
                .map { preferences -> decodeNormalizedSettings(preferences) }
                .catch { exception ->
                    if (exception is CancellationException) throw exception
                    readFailure = exception
                }
                .collect { settings ->
                    consecutiveFailures = 0
                    emit(settings)
                }
            val failure = readFailure ?: return@flow
            when (failure) {
                is CorruptionException -> {
                    // Deterministic corruption: never retry as if transient and never fall back
                    // to default/dummy settings silently. The original file stays untouched for
                    // explicit backup restore / recovery.
                    runCatching {
                        Log.e(
                            TAG,
                            "Settings DataStore is corrupted; failing closed without retry " +
                                "(type=${failure::class.java.simpleName})",
                        )
                    }
                    markSettingsFailed(failure, retryable = false)
                    throw failure
                }
                is IOException -> {
                    if (consecutiveFailures >= MAX_SETTINGS_READ_RETRIES) {
                        runCatching {
                            Log.e(
                                TAG,
                                "Failed to read settings DataStore after retries; failing closed " +
                                    "(type=${failure::class.java.simpleName})",
                            )
                        }
                        markSettingsFailed(failure, retryable = true)
                        throw failure
                    }
                    val retryAttempt = consecutiveFailures + 1
                    runCatching {
                        Log.w(
                            TAG,
                            "Failed to read settings DataStore; retry $retryAttempt " +
                                "(type=${failure::class.java.simpleName})",
                        )
                    }
                    markSettingsRetrying(failure, retryAttempt)
                    delay(settingsReadRetryDelayMs(consecutiveFailures.toLong()))
                    consecutiveFailures++
                }
                else -> {
                    // Deterministic decode/serialization failure: terminal, not transient IO.
                    runCatching {
                        Log.e(
                            TAG,
                            "Failed to decode settings DataStore; failing closed " +
                                "(type=${failure::class.java.simpleName})",
                        )
                    }
                    markSettingsFailed(failure, retryable = false)
                    throw failure
                }
            }
        }
    }

    /**
     * Raw persisted string fields whose stored length is at least [minChars], largest first.
     *
     * Reads only `Preferences` string lengths and never decodes [Settings], so Safe Mode can find
     * data that would run the process out of memory while decoding/encoding the full settings JSON.
     * Read failures (corruption, transient IO) emit an empty list instead of crashing the UI.
     */
    fun largeStoredFieldsFlow(minChars: Int): Flow<List<Pair<String, Int>>> {
        val store = dataStore ?: return flow { emit(emptyList<Pair<String, Int>>()) }
        return flow {
            // Never inspect the old preferences while a pending backup restore is installing
            // a replacement; wait for the startup gate before reading any raw field length.
            try {
                AppStartupGate.awaitReady()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                runCatching {
                    Log.w(TAG, "Settings startup gate failed before field scan (type=${t::class.java.simpleName})")
                }
                emit(emptyList<Pair<String, Int>>())
                return@flow
            }
            emitAll(
                store.data
                    .map { preferences ->
                        STORED_SETTINGS_FIELDS
                            .mapNotNull { key ->
                                preferences[key]?.let { value -> key.name to value.length }
                            }
                            .filter { (_, chars) -> chars >= minChars }
                            .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
                    }
                    .distinctUntilChanged()
                    .catch { exception ->
                        if (exception is CancellationException) throw exception
                        runCatching { RecoveryErrors.logWarning(TAG, "inspect_stored_fields", exception) }
                        emit(emptyList<Pair<String, Int>>())
                    },
            )
        }
    }

    /**
     * Resets one stored string settings field to its default by removing only its raw DataStore
     * key. Does not decode or re-encode the whole [Settings] document, avoiding the OOM loop that
     * oversized fields cause. Before mutating, the raw settings file is copied atomically to
     * [corruptedSettingsDir] so clearing is never a silent loss. Unknown keys are a no-op.
     */
    suspend fun resetStoredField(keyName: String) {
        val key = STORED_SETTINGS_FIELDS.firstOrNull { it.name == keyName } ?: return
        transformLock.withLock {
            AppStartupGate.awaitReady()
            val store = dataStore ?: error("Settings DataStore is unavailable")
            val backupRef = AtomicReference<File?>(null)
            try {
                currentCoroutineContext().ensureActive()
                preserveSettingsFileBeforeReset { backupDir ->
                    // Register inside the non-cancellable block before it returns: if the caller's
                    // job is cancelled at the withContext return boundary (prompt cancellation), the
                    // result is discarded, so only this reference lets us remove the new backup.
                    backupRef.set(backupDir)
                }
                store.edit { preferences ->
                    preferences.remove(key)
                }
            } catch (t: Throwable) {
                // A failed/cancelled preserve or edit must not leave an orphan pre-reset backup.
                backupRef.getAndSet(null)?.let { backupDir ->
                    withContext(NonCancellable) {
                        withContext(Dispatchers.IO) {
                            RecoveryFileOps.deleteRecursivelyNoFollow(backupDir)
                        }
                    }
                }
                throw t
            }
            // The edit succeeded; finish pruning/collector restart even across a cancellation edge.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    val root = corruptedSettingsDir ?: settingsFile?.parentFile?.let { File(it, "settings-recovery") }
                    if (root != null) SettingsStore.pruneRecoveryBackups(root)
                }
                if (settingsCollectorJob?.isActive != true) {
                    startSettingsCollectorIfNeeded()
                }
            }
        }
    }

    private suspend fun preserveSettingsFileBeforeReset(onBackupCreated: (File) -> Unit): File? {
        val file = settingsFile ?: return null
        if (!RecoveryFileOps.isRegularFileNoFollow(file)) return null
        val root = corruptedSettingsDir ?: File(file.parentFile, "settings-recovery")
        return withContext(NonCancellable + Dispatchers.IO) {
            ensureRecoveryDirectory(root)
            val backupDir = RecoveryFileOps.createUniqueDirectory(
                root,
                "pre-reset-${System.currentTimeMillis()}-",
            )
            try {
                val backupFile = File(backupDir, file.name)
                val temp = RecoveryFileOps.createUniqueNonExistentFile(backupDir, ".tmp-", ".part")
                try {
                    RecoveryFileOps.copyFileNoFollow(file, temp, sync = true)
                    check(
                        !RecoveryFileOps.existsNoFollow(backupFile) &&
                            !Files.isSymbolicLink(backupFile.toPath()),
                    ) { "Settings backup target already exists" }
                    try {
                        Files.move(temp.toPath(), backupFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        Files.move(temp.toPath(), backupFile.toPath())
                    }
                    runCatching {
                        FileChannel.open(backupDir.toPath(), StandardOpenOption.READ).use { it.force(true) }
                    }
                } catch (t: Throwable) {
                    RecoveryFileOps.deleteRecursivelyNoFollow(temp)
                    throw t
                }
                onBackupCreated(backupDir)
                beforeResetPreserveReturnHook?.invoke()
                backupDir
            } catch (t: Throwable) {
                RecoveryFileOps.deleteRecursivelyNoFollow(backupDir)
                throw IllegalStateException("Cannot preserve settings file before reset", t)
            }
        }
    }

    val settingsFlowRaw = settingsSourceFlow
        .map { settings ->
            // 去重并清理无效引用
            val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
            val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
            val asrProviders = settings.asrProviders.distinctBy { it.id }
            settings.copy(
                providers = settings.providers.distinctBy { it.id }.map { provider ->
                    when (provider) {
                        is ProviderSetting.OpenAI -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Google -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Claude -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.AICore -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.LiteRtLocal -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.LlamaCppLocal -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Codex -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Grok -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.GeminiOAuth -> provider.copy(
                            models = dropDeniedGeminiOAuthModels(provider.models)
                        )
                    }
                },
                assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
                    assistant.copy(
                        // 过滤掉不存在的 MCP 服务器 ID
                        mcpServers = assistant.mcpServers.filter { serverId ->
                            serverId in validMcpServerIds
                        }.toSet(),
                        // 过滤掉不存在的模式注入 ID
                        modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                            id in validModeInjectionIds
                        }.toSet(),
                        // 过滤掉不存在的 Lorebook ID
                        lorebookIds = assistant.lorebookIds.filter { id ->
                            id in validLorebookIds
                        }.toSet(),
                        // 过滤掉不存在的快捷消息 ID
                        quickMessageIds = assistant.quickMessageIds.filter { id ->
                            id in validQuickMessageIds
                        }.toSet()
                    )
                },
                ttsProviders = settings.ttsProviders.distinctBy { it.id },
                asrProviders = asrProviders,
                selectedASRProviderId = settings.selectedASRProviderId
                    ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
                    ?: asrProviders.firstOrNull()?.id,
                favoriteModels = normalizeFavoriteModels(settings.favoriteModels, settings.providers),
                modeInjections = settings.modeInjections.distinctBy { it.id },
                lorebooks = settings.lorebooks.distinctBy { it.id },
                quickMessages = settings.quickMessages.distinctBy { it.id },
            )
        }
        .catch { exception ->
            if (exception is CancellationException) throw exception
            markSettingsFailed(exception, retryable = exception is IOException)
            throw exception
        }
        .onEach { settings ->
            markSettingsLoaded(settings)
            onSettingsEmitted()
        }

    private fun resolveModelsForDisplay(settings: Settings): Settings =
        // Resolve previously saved models too. Reading the catalog must not trigger a DataStore write.
        settings.copy(providers = settings.providers.map { provider ->
            val models = provider.models.map { model ->
                val source = model.providerOverwrite ?: provider
                if (model.manualCapabilities != null || ModelsDevCatalog.lookup(source, model.modelId) != null || model.advertised != null) {
                    model.resolveCapabilities(source)
                } else model
            }
            if (models == provider.models) provider else provider.copyProvider(models = models)
        })

    private val mappedSettingsFlow: Flow<Settings> = settingsFlowRaw
        .combine(ModelsDevCatalog.revision) { settings, _ -> resolveModelsForDisplay(settings) }
        .distinctUntilChanged()

    private fun startSettingsCollectorIfNeeded() {
        synchronized(settingsCollectorLock) {
            if (settingsCollectorJob?.isActive == true) return
            settingsCollectorJob = settingsCollectorScope.launch {
                try {
                    mappedSettingsFlow.collect { value ->
                        _settingsFlow.value = value
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    // settingsFlowRaw/settingsLoadState already recorded the terminal error.
                    // The collector exits here and is restarted explicitly by retry/recovery.
                    runCatching {
                        Log.e(
                            TAG,
                            "settingsFlow collector stopped type=${t::class.java.simpleName}",
                        )
                    }
                }
            }
        }
    }

    private fun stopSettingsCollector() {
        synchronized(settingsCollectorLock) {
            settingsCollectorJob?.cancel()
            settingsCollectorJob = null
        }
    }

    init {
        startSettingsCollectorIfNeeded()
    }

    /**
     * 返回已加载的真实设置；冷启动时 settingsFlow 仍为 dummy 则挂起等待 DataStore 首个真实值。
     * 设置加载终止失败时 fail-closed 抛错；取消异常始终原样传播。
     */
    suspend fun awaitLoadedSettings(): Settings {
        // Fail fast for deterministic failures (e.g. CorruptionException) even when a stale
        // cached value exists: fail-closed must not silently keep using old data.
        val failure = settingsLoadState.value as? SettingsLoadState.Failed
        if (failure != null && !failure.retryable) throw failure.error
        val cached = settingsFlow.value
        if (!cached.init && failure == null) return cached
        // Filter out the dummy sentinel: an uninitialized placeholder is never a loaded config.
        val loaded = resolveModelsForDisplay(settingsFlowRaw.first { !it.init })
        if (settingsCollectorJob?.isActive != true) {
            // A previous terminal/transient failure ended the background collector; keep the
            // flow consistent with this successful retry and restart collection.
            _settingsFlow.value = loaded
            startSettingsCollectorIfNeeded()
        }
        return loaded
    }

    /**
     * Safe variant for UI/callers that must not crash on unavailable/corrupted settings.
     * CancellationException still propagates; other failures are returned as [Result.failure].
     */
    suspend fun awaitLoadedSettingsResult(): Result<Settings> = try {
        val loaded = awaitLoadedSettings().takeIf { !it.init }
            ?: error("Settings are not loaded")
        Result.success(loaded)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private suspend fun reloadSettingsAfterFailure(requireCorrupted: Boolean): Result<Settings> {
        val failed = settingsLoadState.value as? SettingsLoadState.Failed
            ?: return Result.failure(IllegalStateException("Settings load is not in a failed state"))
        if (requireCorrupted && !failed.corrupted) {
            return Result.failure(IllegalStateException("Settings load is not in a corrupted failure state"))
        }
        if (!requireCorrupted && failed.corrupted) {
            return Result.failure(
                IllegalStateException("Corrupted settings require explicit recovery instead of a retry")
            )
        }
        return try {
            stopSettingsCollector()
            // Keep the Failed state visible until the fresh read succeeds (settingsFlowRaw's
            // onEach marks Loaded) or fails again (its catch updates Failed), so the recovery
            // screen never flashes the dummy UI mid-operation.
            val loaded = settingsFlowRaw.first { !it.init }
            withContext(NonCancellable) {
                _settingsFlow.value = resolveModelsForDisplay(loaded)
                startSettingsCollectorIfNeeded()
            }
            Result.success(loaded)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /** Retry a retryable (non-corrupted) failed load and keep settingsFlow/state consistent. */
    suspend fun retryLoadingSettings(): Result<Settings> =
        reloadSettingsAfterFailure(requireCorrupted = false)

    /**
     * Explicit, user/recovery-triggered reset for a corrupted settings file. Preserves the
     * corrupted original under noBackupFilesDir, atomically installs a fresh normalized
     * default file, immediately updates [settingsFlow] (restarting its collector), and
     * best-effort runs the post-recovery Bot bootstrap. Never called automatically on read
     * failure.
     */
    suspend fun recoverCorruptedSettings(): Result<Settings> {
        val failed = settingsLoadState.value as? SettingsLoadState.Failed
        if (failed?.corrupted != true) {
            return Result.failure(IllegalStateException("Settings load is not in a corrupted failure state"))
        }
        val file = settingsFile ?: return Result.failure(IllegalStateException("Settings file path is unavailable"))
        val originalsRoot = corruptedSettingsDir
            ?: return Result.failure(IllegalStateException("Corrupted settings recovery directory is unavailable"))
        val dataStore = dataStore
            ?: return Result.failure(IllegalStateException("DataStore is unavailable"))
        return try {
            val originalsDir = File(
                originalsRoot,
                "corrupted-${System.currentTimeMillis()}-${Uuid.random().toString().take(8)}",
            )
            withContext(NonCancellable + Dispatchers.IO) {
                SettingsStore.restoreInto(
                    dataStore = dataStore,
                    settingsFile = file,
                    corruptedOriginalsDir = originalsDir,
                    settings = Settings().normalizeForRestore(),
                )
            }
            val recovered = reloadSettingsAfterFailure(requireCorrupted = true)
            if (recovered.isSuccess) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { pruneRecoveryBackups(originalsRoot) }
                }
                withContext(NonCancellable) {
                    runPostRecoveryBootstrap()
                }
            }
            recovered
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun runPostRecoveryBootstrap() {
        try {
            val hook = postRecoveryBootstrapHook
            if (hook != null) {
                hook()
                return
            }
            val migrator = org.koin.java.KoinJavaComponent.getKoin()
                .get<me.rerere.rikkahub.data.bot.BotLegacyMigrator>()
            migrator.migrateIfNeeded()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            runCatching { RecoveryErrors.logWarning(TAG, "post_recovery_bootstrap", t) }
        }
    }

    /** Test seam to observe/participate in the post-recovery Bot migration. */
    internal var postRecoveryBootstrapHook: (suspend () -> Unit)? = null

    internal class WebAccess(val enabled: Boolean, val password: String)

    /** Read the current policy without decoding unrelated settings on each web request/event. */
    internal suspend fun readWebAccess(): WebAccess {
        AppStartupGate.awaitReady()
        val prefs = dataStore?.data?.first()
        if (prefs != null) {
            return WebAccess(prefs[WEB_SERVER_JWT_ENABLED] == true, prefs[WEB_SERVER_ACCESS_PASSWORD].orEmpty())
        }
        val settings = settingsFlowRaw.first()
        check(!settings.init) { "Web server settings are unavailable" }
        return WebAccess(settings.webServerJwtEnabled, settings.webServerAccessPassword)
    }

    /**
     * Full-settings replacement explicitly reserved for whole-backup restore (WebDAV / S3).
     * Ordinary UI and service code MUST use transactional `update { latest -> ... }` instead so
     * concurrent background mutations (OAuth refresh, provider/MCP edits, etc.) are never clobbered.
     */
    suspend fun replaceAllForRestore(settings: Settings) {
        if (settings.init) {
            Log.w(TAG, "Cannot restore dummy settings")
            return
        }
        transformLock.withLock {
            updateInternal(settings.normalizeForRestore())
        }
    }


    /**
     * Unlocked full-write path: every caller must already hold [transformLock].
     * Publishes ONLY via DataStore (single authoritative publisher into [settingsFlow]).
     */
    private suspend fun updateInternal(settings: Settings) {
        if (settings.init) {
            Log.w(TAG, "Refusing to persist dummy settings")
            return
        }
        AppStartupGate.awaitReady()
        dataStore!!.edit { preferences ->
            writeAllSettings(preferences, settings)
        }
    }

    /** Serialises every settings write. Inside `dataStore.edit`, the transform reads the live
     *  transactional on-disk preferences directly (and fails if disk read fails) rather than
     *  relying on an in-memory snapshot that could be stale or fallback-defaulted. */
    private val transformLock = kotlinx.coroutines.sync.Mutex()

    suspend fun update(fn: (Settings) -> Settings) {
        transformLock.withLock {
            AppStartupGate.awaitReady()
            dataStore!!.edit { preferences ->
                val base = decodeNormalizedSettings(preferences)
                val updated = fn(base)
                if (updated.init) {
                    Log.w(TAG, "Cannot update dummy settings via transform")
                    return@edit
                }
                writeAllSettings(preferences, updated)
            }
        }
    }

    /**
     * Transactional update that also returns the normalized settings actually persisted by this
     * write (or null when the transform refuses to write dummy settings). Callers that need a
     * canonical post-write snapshot under concurrency (e.g. Web favorite-models response) should
     * use this instead of the pre-update snapshot.
     */
    suspend fun updateAndGet(fn: (Settings) -> Settings): Settings? {
        return transformLock.withLock {
            AppStartupGate.awaitReady()
            var wrote = false
            val finalPreferences = dataStore!!.edit { preferences ->
                val base = decodeNormalizedSettings(preferences)
                val updated = fn(base)
                if (updated.init) {
                    // android.util.Log is not available in plain JVM unit tests; keep the
                    // production diagnostic best-effort without failing the refusal path.
                    runCatching { Log.w(TAG, "Cannot update dummy settings via transform") }
                    return@edit
                }
                writeAllSettings(preferences, updated)
                wrote = true
            }
            if (wrote) decodeNormalizedSettings(finalPreferences) else null
        }
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        transformLock.withLock {
            AppStartupGate.awaitReady()
            dataStore!!.edit { preferences ->
                preferences[SELECT_ASSISTANT] = assistantId.toString()
            }
        }
    }

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid) {
        update { settings ->
            val previous = settings.getAssistantById(assistantId)?.chatModelId ?: settings.chatModelId
            settings.rememberChatModel(previous).rememberChatModel(modelId).copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(chatModelId = modelId)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, reasoningLevel: ReasoningLevel) {
        update { settings ->
            val assistant = settings.getAssistantById(assistantId) ?: return@update settings
            val modelId = assistant.chatModelId ?: settings.chatModelId
            settings.copy(modelReasoningLevels = settings.modelReasoningLevels + (modelId to reasoningLevel))
        }
    }

    suspend fun updateAssistantWebSearch(assistantId: Uuid, enabled: Boolean) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(enableWebSearch = enabled)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantMcpServers(assistantId: Uuid, mcpServers: Set<Uuid>) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(mcpServers = mcpServers)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantInjections(
        assistantId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        quickMessageIds: Set<Uuid> = emptySet(),
    ) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                            quickMessageIds = quickMessageIds,
                        )
                    } else {
                        assistant
                    }
                }
            )
        }
    }
}

@Serializable
data class Settings(
    /** Runtime cold-start sentinel and a verifiable marker in serialized backups. */
    val init: Boolean = false,
    val dynamicColor: Boolean = true,
    val themeId: String = PresetThemes[0].id,
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val networkSetting: NetworkSetting = NetworkSetting(),
    val favoriteModels: List<Uuid> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    val fastModelId: Uuid = Uuid.random(),
    val deepModelId: Uuid? = null,
    val fastModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val deepModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val defaultChatReasoning: ReasoningLevel = ReasoningLevel.AUTO,
    val modelReasoningLevels: Map<Uuid, ReasoningLevel> = emptyMap(),
    val recentChatModelIds: List<Uuid> = emptyList(),
    val imageGenerationModelId: Uuid = Uuid.random(),
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    val enableSuggestion: Boolean = true,
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    val ocrModelId: Uuid = Uuid.random(),
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val compressModelId: Uuid = Uuid.random(),
    val compressPrompt: String = DEFAULT_COMPRESS_PROMPT,
    val enableAutoCompaction: Boolean = true,
    val contextArchive: ContextArchiveSettings = ContextArchiveSettings(),
    val autoCompactionThresholdMode: AutoCompactionThresholdMode = AutoCompactionThresholdMode.PERCENT,
    val autoCompactionThresholdPercent: Int = 80,
    val autoCompactionThresholdTokensK: Int = 8,
    /** Number of most-recent executed tool calls kept raw during the first automatic pass. */
    val autoCompactionKeepRecentToolCalls: Int = 5,
    /**
     * Null uses [DEFAULT_CONTEXT_COMPACTION_TARGET_PERCENT] of the active context. A non-null
     * value is an explicit summary target stored in thousands of tokens for easy mobile editing.
     */
    val contextCompactionTargetTokensK: Int? = null,
    /** Additional attempts for Response API streams that fail before yielding content. */
    val responseStreamMaxRetries: Int = 5,
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    /**
     * IDs of built-in providers the user explicitly removed via long-press. The re-seed
     * pass on settings load skips these so deletions stick across app restarts. Without
     * this gate, deleting a default provider would just re-add it on next read.
     */
    val deletedBuiltInProviderIds: Set<Uuid> = emptySet(),
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    /**
     * Names of bundled default-on skills (see [DEFAULT_AUTO_ENABLED_SKILLS]) that have already
     * been seeded into the default assistants' enabledSkills exactly once. Mirrors
     * [deletedBuiltInProviderIds]: it lets a newly-shipped skill auto-enable on upgrade while
     * still respecting a later deliberate user-disable - once a name is recorded here it is
     * never re-added, so toggling it off sticks across launches.
     */
    val autoEnabledDefaultSkills: Set<String> = emptySet(),
    /**
     * Names of bundled skills the user explicitly deleted via [SkillManager.deleteSkill].
     * Recorded outside the skill directory (deletion wipes that directory, sentinel and
     * all), so [SkillManager.seedDefaultSkillsIfNeeded] can tell "never seeded" apart from
     * "seeded, then deleted" and skip re-creating it. A deliberate reinstall through the
     * skill catalog removes the name again.
     */
    val deletedBundledSkills: Set<String> = emptySet(),
    val assistantTags: List<Tag> = emptyList(),
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val enableWebFetchTools: Boolean = true,
    val mcpServers: List<McpServerConfig> = emptyList(),
    /**
     * #36: named sub-agent profiles the model can dispatch to by name via
     * `subagent_dispatch`'s `agent` parameter. MUST default to an empty list so an install
     * that predates this field decodes cleanly - see [SettingsStore.settingsFlowRaw].
     */
    val subAgents: List<SubAgentProfile> = emptyList(),
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    val ttsProviders: List<TTSProviderSetting> = DEFAULT_TTS_PROVIDERS,
    val selectedTTSProviderId: Uuid = DEFAULT_SYSTEM_TTS_ID,
    val defaultTTSPlaybackSpeed: Float = 1.0f,
    val asrProviders: List<ASRProviderSetting> = emptyList(),
    val selectedASRProviderId: Uuid? = null,
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val webServerEnabled: Boolean = false,
    val webServerPort: Int = 8080,
    val webServerJwtEnabled: Boolean = false,
    val webServerAccessPassword: String = "",
    val webServerLocalhostOnly: Boolean = false,
    val aiLogLevel: AiLogLevel = if (BuildConfig.DEBUG) AiLogLevel.INFO else AiLogLevel.OFF,
    /**
     * User opt-in for [me.rerere.rikkahub.service.AgentKeepaliveService] — a low-importance
     * ongoing FGS + partial WakeLock that keeps the process foreground-priority so
     * scheduled jobs survive OEM-aggressive killers. Off by default.
     */
    val keepaliveEnabled: Boolean = false,
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
    /**
     * Opt-in (default off): post a full-screen-intent alert when a scheduled job fires so
     * it can surface over the lock screen — the alarm-app pattern. Requires the
     * USE_FULL_SCREEN_INTENT permission (declared; install-time grant).
     */
    val scheduledJobWakeOnLockScreen: Boolean = false,
    val initialExposedTools: Set<String>? = null,
    // Bot architecture (single persistent Main Bot + isolated Task Sessions)
    val botModeMigrated: Boolean = false,
    /**
     * Version of the Bot-mode settings migration completed. `0` means pre-versioning or
     * legacy settings/backups; see [me.rerere.rikkahub.data.bot.BotLegacyMigrator].
     */
    val botMigrationVersion: Int = 0,
    val botName: String = "Rikka Bot",
    val botSoulPrompt: String = "",
    val enabledCapabilityPacks: Set<me.rerere.rikkahub.data.bot.CapabilityPack> = setOf(
        me.rerere.rikkahub.data.bot.CapabilityPack.WORKSPACE,
    ),
    val prootSetupCompleted: Boolean = false,
    val telegramUnifiedMainThread: Boolean = true,
    val cronProactiveBriefingOnly: Boolean = true,
    val launchCount: Int = 0,
    val sponsorAlertDismissedAt: Int = 0,
) {
    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
enum class AiLogLevel(val preferenceName: String) {
    @SerialName("off")
    OFF("off"),
    @SerialName("info")
    INFO("info"),
    @SerialName("debug")
    DEBUG("debug");

    companion object {
        fun fromPreference(value: String?): AiLogLevel = entries.firstOrNull { it.preferenceName == value } ?: INFO
    }
}

@Serializable
data class NetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val enableAutoRetry: Boolean = true,
)

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,
    @SerialName("serif")
    SERIF,
    @SerialName("monospace")
    MONOSPACE,

    @SerialName("custom")
    CUSTOM,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val useAppIconStyleLoadingIndicator: Boolean = true,
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showDateTimeInMessage: Boolean = false,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val updateCheckDisabledUntilEpochMillis: Long = 0L,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    val enableNotificationOnMessageGeneration: Boolean = false,
    val enableLiveUpdateNotification: Boolean = false,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsOnlyReadOutsideBrackets: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val enableLatexRendering: Boolean = true,
    val enableBlurEffect: Boolean = false,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
)

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "rikkahub_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
        SETTINGS,
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
)

fun Settings.isNotConfigured() = providers.all { it.models.isEmpty() }

fun Settings.findModelById(uuid: Uuid?, fallback: Uuid? = null): Model? {
    if (uuid == null && fallback == null) return null
    return uuid?.let { this.providers.findModelById(it) }
        ?: fallback?.let { this.providers.findModelById(it) }
}

fun List<ProviderSetting>.findModelById(uuid: Uuid): Model? {
    this.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == uuid) {
                return model
            }
        }
    }
    return null
}

fun Settings.getCurrentChatModel(): Model? {
    return findModelById(this.getCurrentAssistant().chatModelId ?: this.chatModelId)
}

private const val FALLBACK_CONTEXT_COMPACTION_TARGET_TOKENS = 2_000

/** Returns the configured summary target, defaulting to 1% of the active context. */
fun Settings.getContextCompactionTargetTokens(contextLength: Int?): Int {
    val configured = contextCompactionTargetTokensK
        ?.toLong()
        ?.coerceAtLeast(1L)
        ?.times(1_000L)
    if (configured != null) {
        return configured.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    return contextLength
        ?.takeIf { it > 0 }
        ?.let { length ->
            (length.toLong() * DEFAULT_CONTEXT_COMPACTION_TARGET_PERCENT / 100L)
                .coerceAtLeast(1L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        }
        ?: FALLBACK_CONTEXT_COMPACTION_TARGET_TOKENS
}

/** Uses the token-threshold setting as the model context ceiling when that mode is active. */
fun Settings.getCompactionContextLength(model: Model?): Int? =
    autoCompactionThresholdTokensK
        .takeIf { autoCompactionThresholdMode == AutoCompactionThresholdMode.TOKENS }
        ?.toLong()
        ?.coerceAtLeast(1L)
        ?.times(1_000L)
        ?.coerceAtMost(Int.MAX_VALUE.toLong())
        ?.toInt()
        ?: model?.contextLength

fun Settings.getCurrentAssistant(): Assistant {
    return this.assistants.find { it.id == assistantId } ?: this.assistants.first()
}

fun Settings.getAssistantById(id: Uuid): Assistant? {
    return this.assistants.find { it.id == id }
}

fun Settings.findAssistantById(id: Uuid): Assistant? {
    return this.assistants.firstOrNull { it.id == id }
}

fun Settings.getQuickMessagesOfAssistant(assistant: Assistant) =
    quickMessages.filter { it.id in assistant.quickMessageIds }

fun Settings.getSelectedTTSProvider(): TTSProviderSetting? {
    return ttsProviders.find { it.id == selectedTTSProviderId } ?: ttsProviders.firstOrNull()
}

fun Settings.getSelectedASRProvider(): ASRProviderSetting? {
    return selectedASRProviderId?.let { id ->
        asrProviders.find { it.id == id }
    } ?: asrProviders.firstOrNull()
}

fun Model.findProvider(providers: List<ProviderSetting>, checkOverwrite: Boolean = true): ProviderSetting? {
    val provider = findModelProviderFromList(providers) ?: return null
    val providerOverwrite = this.providerOverwrite
    if (checkOverwrite && providerOverwrite != null) {
        return providerOverwrite.copyProvider(models = emptyList())
    }
    return provider
}

private fun Model.findModelProviderFromList(providers: List<ProviderSetting>): ProviderSetting? {
    providers.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == this.id) {
                return setting
            }
        }
    }
    return null
}

internal val DEFAULT_ASSISTANT_ID = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")

/**
 * Bundled skills shipped enabled-by-default on top of agent-core. `openclaw-converter` is
 * lazy (loaded on demand). Seeded to disk by [SkillManager.seedDefaultSkillsIfNeeded] and
 * added to the default assistants' enabledSkills once via [Settings.autoEnabledDefaultSkills].
 */
internal val DEFAULT_AUTO_ENABLED_SKILLS = emptySet<String>()

private val DEFAULT_INFO_ASSISTANT_ID = Uuid.parse("3d47790c-c415-4b90-9388-751128adb0a0")
private const val DEFAULT_INFO_PROMPT = "You are {{char}}, powered by {{model_name}}, on {{user}}'s Android device. Locale: {{locale}}; time zone: {{timezone}}."

// Upgrade only the exact factory text. User-authored personas are not migrations.
private val LEGACY_INFO_PROMPT = """
    You are a helpful assistant, called {{char}}, based on model {{model_name}}.

    ## Info
    - Date: {{cur_date}}
    - Locale: {{locale}}
    - Timezone: {{timezone}}
    - Device Info: {{device_info}}
    - System Version: {{system_version}}
    - User Nickname: {{user}}

    ## Hint
    - If the user does not specify a language, reply in the user's primary language.
    - Remember to use Markdown syntax for formatting, and use latex for mathematical expressions.
""".trimIndent()

internal val DEFAULT_ASSISTANTS = listOf(
    Assistant(
        id = DEFAULT_ASSISTANT_ID,
        name = "",
        systemPrompt = "",
        enableMemory = true,
        useGlobalMemory = true,
        enabledSkills = emptySet(),
    ),
    Assistant(
        id = DEFAULT_INFO_ASSISTANT_ID,
        name = "",
        systemPrompt = DEFAULT_INFO_PROMPT,
        enableMemory = true,
        useGlobalMemory = true,
        enabledSkills = emptySet(),
    ),
)

val DEFAULT_SYSTEM_TTS_ID = Uuid.parse("026a01a2-c3a0-4fd5-8075-80e03bdef200")
private val DEFAULT_TTS_PROVIDERS = listOf(
    TTSProviderSetting.SystemTTS(
        id = DEFAULT_SYSTEM_TTS_ID,
        name = "",
    ),
    TTSProviderSetting.OpenAI(
        id = Uuid.parse("e36b22ef-ca82-40ab-9e70-60cad861911c"),
        name = "AiHubMix",
        baseUrl = "https://aihubmix.com/v1",
        model = "gpt-4o-mini-tts",
        voice = "alloy",
    )
)

internal val DEFAULT_ASSISTANTS_IDS = DEFAULT_ASSISTANTS.map { it.id }

val DEFAULT_MODE_INJECTIONS = listOf(
    PromptInjection.ModeInjection(
        id = Uuid.parse("b87eaf16-f5cd-4ac1-9e4f-b11ae3a61d74"),
        content = LEARNING_MODE_PROMPT,
        position = InjectionPosition.AFTER_SYSTEM_PROMPT,
        name = "Learning Mode"
    )
)
