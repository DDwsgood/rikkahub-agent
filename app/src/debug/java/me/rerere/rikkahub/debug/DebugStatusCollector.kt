package me.rerere.rikkahub.debug

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings as AndroidSettings
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle
import me.rerere.rikkahub.data.ai.tools.local.NotificationListenerHandle
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.ai.tools.local.putAccessibilityServiceStatus
import me.rerere.rikkahub.data.ai.tools.local.ScreenSafetyGuard
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.preferences.ScreenSafetyPreferences
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.service.TelegramBotService
import org.koin.core.context.GlobalContext
import java.io.File

internal object DebugStatusCollector {
    private inline fun <reified T : Any> koinGet(): T? =
        runCatching { GlobalContext.get().get<T>() }.getOrNull()

    suspend fun collect(context: Context, intent: Intent): JsonObject {
        val startedAt = System.currentTimeMillis()
        val requestId = intent.getStringExtra("requestId")
        val settingsStore = koinGet<SettingsStore>()
            ?: throw DebugBridgeException("invalid_state", "settings store unavailable")
        val settings = settingsStore.awaitLoadedSettings()

        val providers = settings.providers.map { DebugBridgeSupport.summarizeProvider(it) }
        val chatModel = settings.findModelById(settings.chatModelId)
        val fastModel = settings.findModelById(settings.fastModelId)
        val deepModel = settings.deepModelId?.let { settings.findModelById(it) }
        val mainAssistant = settings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }

        val workspaceRepo = koinGet<WorkspaceRepository>()
        val workspaces = runCatching { workspaceRepo?.getAll() ?: emptyList() }.getOrElse { emptyList() }
        val workspaceSummaries = workspaces.map { workspace ->
            val rootfsUsable = runCatching {
                workspaceRepo?.scratchWorkspaceRootfsDir(workspace.id) != null
            }.getOrDefault(false)
            val boundCount = runCatching {
                val uuid = Uuid.parse(workspace.id)
                settings.assistants.count { it.workspaceId == uuid }
            }.getOrDefault(0)
            buildJsonObject {
                put("id", workspace.id)
                put("name", workspace.name)
                put("root", workspace.root)
                put("shellStatus", workspace.shellStatus)
                put("sdcardMode", workspace.sdcardMode)
                put("shellCompatibilityMode", workspace.shellCompatibilityMode)
                put("rootfsUsable", rootfsUsable)
                put("boundAssistantCount", boundCount)
            }
        }

        val telegramPrefs = koinGet<TelegramBotPreferences>() ?: TelegramBotPreferences(context)
        val telegram = runCatching { telegramPrefs.current() }.getOrNull()
        val telegramSummary = buildJsonObject {
            put("readable", telegram != null)
            if (telegram != null) {
                put("enabled", telegram.enabled)
                put("tokenSet", telegram.token.isNotBlank())
                put("isUsable", telegram.isUsable)
                put("whitelistCount", telegram.whitelist.size)
                put("streamScreenshots", telegram.streamScreenshots)
                put("proxyEnabled", telegram.proxyEnabled)
            }
            put("serviceRunning", TelegramBotService.isRunning)
        }

        val screenPrefs = koinGet<ScreenSafetyPreferences>() ?: ScreenSafetyPreferences(context)
        val safetyConfig = runCatching { screenPrefs.current() }.getOrNull()
        val recentHits = ScreenSafetyGuard.recentHits.value.takeLast(5)
        val screenSafety = buildJsonObject {
            put("configReadable", safetyConfig != null)
            safetyConfig?.let {
                put("enabled", it.enabled)
                put("customProtectedPackageCount", it.customProtectedPackages.size)
            }
            putJsonArray("recentHits") {
                recentHits.forEach { hit ->
                    addJsonObject {
                        put("timestampMs", hit.timestampMs)
                        put("toolName", hit.toolName)
                        put("reason", hit.reason)
                        hit.category?.let { category -> put("category", category) }
                        hit.packageName?.let { pkg -> put("packageName", pkg) }
                    }
                }
            }
        }

        val toolPrefs = koinGet<ToolApprovalPreferences>() ?: ToolApprovalPreferences(context)
        val permissionMode = runCatching { toolPrefs.currentPermissionMode() }.getOrNull()
        val alwaysAllow = runCatching { toolPrefs.current() }.getOrNull()
        val allowBuiltIn = runCatching { toolPrefs.currentAllowBuiltInServerToolsInManual() }.getOrNull()
        val toolApproval = buildJsonObject {
            permissionMode?.let { put("permissionMode", it.name) }
            alwaysAllow?.let { put("alwaysAllowCount", it.size) }
            allowBuiltIn?.let { put("allowBuiltInServerToolsInManual", it) }
        }

        val accessibilityStatus = AccessibilityServiceHandle.status(context)
        val permissions = buildJsonObject {
            put("postNotifications", hasPermission(context, "android.permission.POST_NOTIFICATIONS"))
            put("camera", hasPermission(context, "android.permission.CAMERA"))
            put("recordAudio", hasPermission(context, "android.permission.RECORD_AUDIO"))
            put("fineLocation", hasPermission(context, "android.permission.ACCESS_FINE_LOCATION"))
            put("accessLocalNetwork", hasPermission(context, "android.permission.ACCESS_LOCAL_NETWORK"))
            put("allFilesAccess", PermissionHelper.hasAllFilesAccess(context))
            put("writeSettings", PermissionHelper.hasWriteSettings(context))
            put("overlay", AndroidSettings.canDrawOverlays(context))
            putAccessibilityServiceStatus(accessibilityStatus)
            put("notificationListenerEnabled", PermissionHelper.hasNotificationListener(context))
            put("notificationListenerBound", NotificationListenerHandle.isBound())
            put("batteryOptimizationIgnored", PermissionHelper.ignoresBatteryOptimizations(context))
            put("canScheduleExactAlarms", PermissionHelper.canScheduleExactAlarms(context))
            put("isExternalStorageManager", isExternalStorageManager())
        }

        val databaseFile = context.getDatabasePath(SQLiteConfiguration.DATABASE_NAME)
        val settingsFile = runCatching { context.preferencesDataStoreFile("settings") }.getOrNull()
        val db = koinGet<AppDatabase>()
        val userVersion = runCatching {
            db?.openHelper?.readableDatabase?.query("PRAGMA user_version")?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else null
            }
        }.getOrNull()
        val database = buildJsonObject {
            put("name", SQLiteConfiguration.DATABASE_NAME)
            put("fileBytes", databaseFile.length())
            put("walBytes", File(databaseFile.path + "-wal").length())
            put("shmBytes", File(databaseFile.path + "-shm").length())
            userVersion?.let { put("userVersion", it) }
            put("pendingRestore", runCatching { BackupManager.hasPendingRestore(context) }.getOrDefault(false))
            settingsFile?.let {
                put("settingsFileBytes", it.length())
                put("settingsFileExists", it.isFile)
            }
        }

        val device = buildJsonObject {
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("device", Build.DEVICE)
            put("hardware", Build.HARDWARE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("release", Build.VERSION.RELEASE)
            putJsonArray("supportedAbis") { Build.SUPPORTED_ABIS.forEach { add(it) } }
            put(
                "emulatorLikely",
                Build.FINGERPRINT.startsWith("generic") ||
                    Build.FINGERPRINT.contains("emulator", ignoreCase = true) ||
                    Build.MODEL.contains("Android SDK built for") ||
                    Build.HARDWARE.contains("goldfish") ||
                    Build.HARDWARE.contains("ranchu"),
            )
        }

        return DebugBridgeSupport.report(
            action = DebugBridgeReceiver.ACTION_STATUS,
            requestId = requestId,
            startedAtMs = startedAt,
        ) {
            putJsonObject("build") {
                put("packageName", context.packageName)
                put("versionName", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("debug", BuildConfig.DEBUG)
            }
            put("device", device)
            putJsonObject("settings") {
                put("botModeMigrated", settings.botModeMigrated)
                put("botMigrationVersion", settings.botMigrationVersion)
                put("prootSetupCompleted", settings.prootSetupCompleted)
                put("botName", settings.botName)
                putJsonArray("enabledCapabilityPacks") {
                    settings.enabledCapabilityPacks.map { it.wire }.sorted().forEach { add(it) }
                }
                put("developerMode", settings.developerMode)
                put("aiLogLevel", settings.aiLogLevel.preferenceName)
                putJsonObject("selectedModels") {
                    put("chatModelId", settings.chatModelId.toString())
                    chatModel?.let {
                        put("chatModel", it.modelId)
                        put("chatModelDisplayName", it.displayName)
                    }
                    put("fastModelId", settings.fastModelId.toString())
                    fastModel?.let { put("fastModel", it.modelId) }
                    settings.deepModelId?.let { put("deepModelId", it.toString()) }
                    deepModel?.let { put("deepModel", it.modelId) }
                }
                putJsonObject("mainAssistant") {
                    put("id", DEFAULT_ASSISTANT_ID.toString())
                    mainAssistant?.workspaceId?.let { put("workspaceId", it.toString()) }
                    mainAssistant?.let {
                        put("enableWebSearch", it.enableWebSearch)
                        put("streamOutput", it.streamOutput)
                        put("enableMemory", it.enableMemory)
                        put("useGlobalMemory", it.useGlobalMemory)
                        put("enabledSkillCount", it.enabledSkills.size)
                    }
                }
                put("providerCount", settings.providers.size)
                put("enabledProviderCount", settings.providers.count { it.enabled })
                putJsonArray("providers") { providers.forEach { add(it) } }
                put("assistantCount", settings.assistants.size)
            }
            put(
                "search",
                DebugBridgeSupport.summarizeSearch(
                    settings.searchServices,
                    settings.searchServiceSelected,
                    settings.enableWebFetchTools,
                ),
            )
            putJsonArray("workspaces") { workspaceSummaries.forEach { add(it) } }
            put("telegram", telegramSummary)
            put("screenSafety", screenSafety)
            put("toolApproval", toolApproval)
            put("permissions", permissions)
            put("database", database)
        }
    }

    private fun hasPermission(context: Context, permission: String): Boolean {
        if (permission == "android.permission.POST_NOTIFICATIONS" && Build.VERSION.SDK_INT < 33) {
            return true
        }
        if (permission == "android.permission.ACCESS_LOCAL_NETWORK" && Build.VERSION.SDK_INT < 37) {
            return true
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun isExternalStorageManager(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return Environment.isExternalStorageManager()
    }
}
