package me.rerere.rikkahub

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.refreshAdvertisedModels
import me.rerere.common.android.Logging
import me.rerere.common.android.appTempFolder
import com.whl.quickjs.android.QuickJSLoader
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.di.viewModelModule
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.local.AgentWorkspace
import me.rerere.rikkahub.data.ai.tools.local.HostTempCleaner
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.deleteHostEntryNoFollow
import me.rerere.rikkahub.data.files.deleteManagedFolderContentsNoFollow
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.RecoveryErrors
import me.rerere.rikkahub.data.sync.RestoreFailedException
import me.rerere.rikkahub.service.WebServerService
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.DatabaseUtil
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceManager
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.androidx.workmanager.koin.workManagerFactory
import org.koin.core.context.startKoin
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.CountDownLatch
import kotlin.uuid.Uuid

private const val TAG = "RikkaHubApp"

/** `~/task-reports` 保留窗口: 30 天后由启动清理删除。 */
private const val TASK_REPORT_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

private const val NATIVE_CRASH_PREFS = "local_llm_native_crash_sweep"
private const val NATIVE_CRASH_LAST_HANDLED_TS = "last_handled_exit_timestamp_ms"

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update"
const val WEB_SERVER_NOTIFICATION_CHANNEL_ID = "web_server"

/**
 * Non-blocking startup gate for a pending backup restore.
 *
 * The restore replaces the live database/settings/files and therefore must complete before
 * Room opens the database or SettingsStore reads preferences. Instead of `runBlocking` on the
 * main thread, Application.onCreate arms the gate synchronously (cheap `isDirectory` check),
 * runs the restore on a background coroutine, and marks the gate ready when done. Room's open
 * helper waits on [awaitReadyBlocking] only on the thread that tries to open the DB (Room's
 * IO executor), while settings flows suspend via [awaitReady] and keep their dummy initial
 * value until the restored settings arrive.
 */
object AppStartupGate {
    @Volatile private var armed = false
    @Volatile private var ready = CompletableDeferred<Unit>()
    @Volatile private var criticalReady = CompletableDeferred<Unit>()
    @Volatile private var blockingLatch: CountDownLatch? = null
    @Volatile private var startupFailure: Throwable? = null

    /** Called once from RikkaHubApp.onCreate before any Koin/DataStore/Room consumer exists. */
    @Synchronized
    fun armStartup() {
        armed = true
        ready = CompletableDeferred()
        criticalReady = CompletableDeferred()
        blockingLatch = null
        startupFailure = null
    }

    @Synchronized
    fun preparePendingRestore() {
        if (blockingLatch == null) {
            blockingLatch = CountDownLatch(1)
        }
    }

    fun markReady() {
        synchronized(this) {
            if (startupFailure != null) return
            blockingLatch?.countDown()
            if (!ready.isCompleted) ready.complete(Unit)
        }
    }

    /**
     * Fail-closed startup: the pending restore could not be completed or rolled back safely, so
     * neither SettingsStore nor Room may open the live files. Both suspend and blocking waiters
     * observe the failure instead of waking as "ready".
     */
    @Synchronized
    fun failStartup(cause: Throwable) {
        if (startupFailure == null) startupFailure = cause
        val failure = startupFailure ?: cause
        blockingLatch?.countDown()
        if (!ready.isCompleted) ready.completeExceptionally(failure)
        // Fail-closed startup never reaches markCriticalReady(); wake scheduler waiters with the
        // failure instead of leaving them suspended forever.
        if (!criticalReady.isCompleted) criticalReady.completeExceptionally(failure)
    }

    /** Complete after recovery / BotLegacyMigrator / orphan sweep / cleanup / workflow registry. */
    fun markCriticalReady() {
        synchronized(this) {
            if (startupFailure != null) return
            if (!criticalReady.isCompleted) criticalReady.complete(Unit)
        }
    }

    suspend fun awaitReady() {
        if (!armed) return
        startupFailure?.let { throw it }
        ready.await()
        startupFailure?.let { throw it }
    }

    /**
     * Suspends scheduler reconciliation triggered from Activity/WorkManager until the serial
     * startup sequence has finished migrations/orphan cleanup and registered workflows.
     */
    suspend fun awaitCriticalReady() {
        if (!armed) return
        startupFailure?.let { throw it }
        criticalReady.await()
        startupFailure?.let { throw it }
    }

    fun awaitReadyBlocking() {
        val latch = blockingLatch ?: return
        if (!armed) return
        var interrupted = false
        while (true) {
            try {
                latch.await()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        startupFailure?.let {
            throw IllegalStateException(
                "App startup blocked: backup restore data may be partially installed",
                it,
            )
        }
    }

    internal fun resetForTest() {
        synchronized(this) {
            armed = false
            ready = CompletableDeferred()
            criticalReady = CompletableDeferred()
            blockingLatch = null
            startupFailure = null
        }
    }
}

/**
 * Suspends background worker / scheduler entry points until the serialized startup sequence
 * (restore -> ledger recovery -> migration -> orphan sweep -> workflow registry) completes.
 *
 * Returns `true` when business data may be touched, `false` when startup failed closed (callers
 * should fail/retry without reading half-restored data). An unarmed gate (JVM tests / non-app
 * components) returns `true` immediately. Cancellation propagates normally.
 */
internal suspend fun awaitBackgroundStartupReady(): Boolean =
    try {
        AppStartupGate.awaitCriticalReady()
        true
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        false
    }

/**
 * Sweeps ONLY prior-process orphan headless occurrences captured in [snapshot]. For each
 * candidate that is still unchanged since the snapshot, deletes the conversation when its title
 * starts with `[Scheduled]` and removes that snapshot occurrence from [HeadlessConversations].
 *
 * Current-process marks/tokens (new conversation ids OR re-marks/re-acquisitions of an old id,
 * including ones created during this sweep) are neither deleted nor stripped: they are excluded
 * from [snapshot] by [HeadlessConversations.priorProcessSnapshot] and re-checked via
 * [HeadlessConversations.isUnchangedSince] immediately before deletion/removal.
 */
internal suspend fun sweepOrphanHeadlessEntries(
    snapshot: HeadlessConversations.Snapshot,
    getConversationTitle: suspend (Uuid) -> String?,
    deleteConversation: suspend (Uuid) -> Unit,
    isStillUnchanged: (HeadlessConversations.Snapshot, Uuid) -> Boolean = { s, id ->
        HeadlessConversations.isUnchangedSince(s, id)
    },
    removeMarkers: (HeadlessConversations.Snapshot, Set<Uuid>) -> Unit = { s, ids ->
        HeadlessConversations.remove(s, ids)
    },
    onLog: (String) -> Unit = {},
): Set<Uuid> {
    val orphanIds = snapshot.activeIds
    if (orphanIds.isEmpty()) return emptySet()
    val handled = mutableSetOf<Uuid>()
    for (id in orphanIds) {
        try {
            if (!isStillUnchanged(snapshot, id)) continue
            val title = getConversationTitle(id)
            if (title != null && title.startsWith("[Scheduled]")) {
                // Re-check right before delete: a worker/turn may have re-marked this id while
                // the title lookup was suspended.
                if (!isStillUnchanged(snapshot, id)) continue
                onLog("deleting orphan conv $id")
                deleteConversation(id)
            }
            handled.add(id)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            onLog("error for $id: ${t::class.simpleName}: ${t.message.orEmpty()}")
        }
    }
    removeMarkers(snapshot, handled)
    onLog("removed ${handled.size}/${orphanIds.size} marker(s)")
    return handled
}

class RikkaHubApp : Application() {
    private val startupScope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.IO +
            CoroutineName("AppStartup") +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "AppStartup exception", e) }
    )

    override fun onCreate() {
        super.onCreate()
        // Capture the boot epoch synchronously BEFORE any async startup work or scheduler can
        // create fresh TaskSessions / AgentRuns (P1-10). Both recovery sweeps use this exact
        // cutoff so the two ledgers can never disagree about what was alive before boot.
        val processBootEpochMs = System.currentTimeMillis()

        // :ai (and other sub-:app modules) have no BuildConfig of their own, so this is
        // how their provider code learns whether it's running a debug build — needed to
        // gate full request/response body logging the same way HttpLoggingInterceptor
        // is already gated behind BuildConfig.DEBUG in DataSourceModule.
        Logging.setDebugLoggingEnabled(BuildConfig.DEBUG)

        // set cursor window size to 32MB
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // install crash handler
        CrashHandler.install(this)

        // Init QuickJS native library
        QuickJSLoader.init()

        createNotificationChannel()

        // Arm the non-blocking restore gate BEFORE Koin/DataStore/Room consumers can be built.
        AppStartupGate.armStartup()
        val pendingRestore = BackupManager.hasPendingRestore(this)
        if (pendingRestore) {
            AppStartupGate.preparePendingRestore()
        } else {
            AppStartupGate.markReady()
        }

        startKoin {
            androidLogger()
            androidContext(this@RikkaHubApp)
            workManagerFactory()
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }

        // Restore any headless conversation IDs that survived a process kill; must run
        // before any cron worker fires so mark/unmark are consistent.
        HeadlessConversations.init(this)

        // Global shared-storage revocation monitor: whenever any activity resumes after the user
        // returns from OS Settings, immediately tear down PRoot sessions if storage access was revoked.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            @Volatile private var lastKnownAllFilesAccess: Boolean =
                me.rerere.rikkahub.data.ai.tools.local.PermissionHelper.hasAllFilesAccess(this@RikkaHubApp)

            override fun onActivityResumed(activity: android.app.Activity) {
                val hasNow = me.rerere.rikkahub.data.ai.tools.local.PermissionHelper.hasAllFilesAccess(this@RikkaHubApp)
                val wasGranted = lastKnownAllFilesAccess
                lastKnownAllFilesAccess = hasNow
                if (wasGranted && !hasNow) {
                    get<AppScope>().launch(Dispatchers.IO) {
                        runCatching { get<WorkspaceRepository>().reconcileAllSharedAccessRevocations() }
                    }
                }
            }

            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityStarted(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivityStopped(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })

        // Everything else is a serialized background startup sequence. This keeps the main
        // thread non-blocking while guaranteeing restore -> recovery -> migration -> orphan
        // sweep -> cleanup -> registries/schedulers/services order.
        startupScope.launch {
            var startupAllowed = false
            try {
                startupAllowed = runStartupSequence(processBootEpochMs, pendingRestore)
            } finally {
                if (startupAllowed) AppStartupGate.markCriticalReady()
            }
        }
    }

    /**
     * @return true when startup may continue; false when a pending restore failed in a way that
     * leaves live data possibly half-restored, in which case [AppStartupGate] stays failed and
     * no Room/SettingsStore/service initialisation is allowed to run.
     */
    private suspend fun runStartupSequence(bootEpochMs: Long, pendingRestore: Boolean): Boolean {
        runCatching { BackupManager.cleanupAbandonedRestoreArtifacts(this@RikkaHubApp) }
            .onFailure { Log.w(TAG, "cleanupAbandonedRestoreArtifacts failed", it) }
        if (pendingRestore) {
            var restored = false
            var failure: Throwable? = null
            try {
                restored = BackupManager.applyPendingRestore(this@RikkaHubApp, JsonInstant)
                AppStartupGate.markReady()
            } catch (e: RestoreFailedException) {
                failure = e
                RecoveryErrors.logFailure(TAG, "apply_pending_restore_rolled_back", e)
                AppStartupGate.markReady()
            } catch (e: CancellationException) {
                AppStartupGate.failStartup(e)
                throw e
            } catch (t: Throwable) {
                RecoveryErrors.logFailure(TAG, "apply_pending_restore_failed", t)
                AppStartupGate.failStartup(t)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@RikkaHubApp,
                        R.string.backup_page_restore_blocked,
                        Toast.LENGTH_LONG,
                    ).show()
                }
                return false
            }
            withContext(Dispatchers.Main) {
                when {
                    restored -> Toast.makeText(
                        this@RikkaHubApp,
                        R.string.backup_page_restore_success,
                        Toast.LENGTH_LONG,
                    ).show()
                    failure != null -> Toast.makeText(
                        this@RikkaHubApp,
                        R.string.backup_page_restore_failed_generic,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }

        AppStartupGate.awaitReady()
        runCatching { SettingsStore.pruneRecoveryBackupsOnStartup(this@RikkaHubApp) }
            .onFailure { Log.w(TAG, "pruneRecoveryBackups failed type=${it::class.java.simpleName}") }

        // Model catalog refresh is independent; launch only after the restore gate opens.
        startupScope.launch {
            runCatching {
                val settingsStore = get<SettingsStore>()
                val loadedSettings = settingsStore.awaitLoadedSettings()
                val catalog = me.rerere.ai.provider.ModelsDevCatalog
                catalog.load(cacheDir, refresh = false)
                val configured = loadedSettings.providers.any {
                    it.enabled && it.models.isNotEmpty() && (
                        it is me.rerere.ai.provider.ProviderSetting.OpenAI ||
                            it is me.rerere.ai.provider.ProviderSetting.Google ||
                            it is me.rerere.ai.provider.ProviderSetting.Claude ||
                            it is me.rerere.ai.provider.ProviderSetting.Grok ||
                            it is me.rerere.ai.provider.ProviderSetting.GeminiOAuth
                        )
                }
                if (configured) catalog.load(cacheDir, refresh = true)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "ModelsDevCatalog startup refresh failed", error)
            }
        }

        // Independently backfill persisted Codex models that are missing context/capability metadata.
        startupScope.launch {
            runCatching {
                val settingsStore = get<SettingsStore>()
                val rawSettings = settingsStore.awaitLoadedSettings()
                val codexRepo = get<me.rerere.rikkahub.data.codex.CodexAccountRepository>()
                codexRepo.ensureLoaded()
                val hasAvailableCodexAccount = codexRepo.accounts.value.any {
                    it.enabled && it.tokenStatus != me.rerere.rikkahub.data.codex.CodexTokenStatus.INVALID
                }
                if (!hasAvailableCodexAccount) return@runCatching
                val providerManager = get<me.rerere.ai.provider.ProviderManager>()
                val staleCodexProviders = rawSettings.providers
                    .filterIsInstance<me.rerere.ai.provider.ProviderSetting.Codex>()
                    .filter { provider ->
                        provider.enabled && provider.models.any {
                            it.providerOverwrite == null && (
                                it.contextLength == null ||
                                    it.advertised == null ||
                                    it.capabilityScope == null
                                )
                        }
                    }
                for (codex in staleCodexProviders) {
                    val remote = runCatching {
                        providerManager.getProviderByType(codex).listModels(codex)
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        Log.w(TAG, "Codex startup model capability refresh failed", error)
                    }.getOrNull() ?: continue
                    if (codex.refreshAdvertisedModels(remote) != codex) {
                        settingsStore.update { latest ->
                            latest.copy(
                                providers = latest.providers.map { existing ->
                                    if (existing.id == codex.id && existing is me.rerere.ai.provider.ProviderSetting.Codex) {
                                        existing.refreshAdvertisedModels(remote)
                                    } else {
                                        existing
                                    }
                                }
                            )
                        }
                    }
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Codex startup model capability backfill failed", error)
            }
        }

        try {
            // Critical ledger reconciliation + one-time Bot migration (serialized).
            runCatching {
                get<me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery>().recoverStaleTaskSessions(
                    taskSessionRepo = get(),
                    reason = getString(R.string.agent_run_recovery_task_interrupted_reason),
                    bootEpochMs = bootEpochMs,
                )
            }.onFailure { Log.w(TAG, "recoverStaleTaskSessions failed", it) }
            runCatching {
                get<me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery>().runRecovery(bootEpochMs)
            }.onFailure { Log.w(TAG, "runAgentRunBootRecovery failed", it) }
            runCatching {
                get<me.rerere.rikkahub.data.bot.BotLegacyMigrator>().migrateIfNeeded()
            }.onFailure { Log.w(TAG, "BotLegacyMigrator failed", it) }

            // Precise orphan headless sweep after migration; never clearAll() (would race new marks).
            runCatching { sweepOrphanHeadlessConversations() }
                .onFailure { Log.e(TAG, "sweepOrphanHeadlessConversations failed", it) }

            // Resume an FTS rebuild interrupted by process death after an index-only reset.
            try {
                get<SearchIndexMaintenance>().resumePendingRebuildIfNeeded()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "resumePendingFtsRebuild failed", t)
            }

            // Host workspace init/cleanup stays after restore so it never deletes restored files.
            runCatching { AgentWorkspace.init(this@RikkaHubApp) }
                .onFailure { Log.e(TAG, "AgentWorkspace.init failed", it) }
            runCatching { deleteTempFilesNow() }
            runCatching { cleanupToolOutputsNow() }
            runCatching { cleanupWorkspaceTempDirsNow() }
                .onFailure { Log.e(TAG, "cleanupWorkspaceTempDirs failed", it) }
            runCatching { get<WorkspaceRepository>().checkIntegrity() }
                .onFailure { Log.e(TAG, "checkWorkspaceIntegrity failed", it) }
            runCatching { syncManagedFilesNow() }
                .onFailure { Log.e(TAG, "syncManagedFiles failed", it) }
            runCatching { cleanupHostScratchDirsNow() }
                .onFailure { Log.w(TAG, "cleanupHostScratchDirs failed", it) }
            runCatching { get<me.rerere.rikkahub.data.files.SkillManager>().seedDefaultSkillsIfNeeded() }
                .onFailure { Log.e(TAG, "seedDefaultSkillsIfNeeded failed", it) }

            // Eagerly construct ChatService on the main thread. Its constructor calls
            // LifecycleRegistry.addObserver which throws if it runs off-main, and the Telegram
            // bot service runs on Dispatchers.IO — without this priming, the first inbound bot
            // message after a fresh app start crashes with "addObserver must be called on main".
            withContext(Dispatchers.Main.immediate) {
                eagerlyInitChatService()
                eagerlyInitTermuxPreferences()
            }

            // Phase 12: start workflow trigger registry only after migration + orphan cleanup.
            runCatching { startWorkflowRegistryDirect() }
                .onFailure { Log.e(TAG, "startWorkflowRegistry failed", it) }
        } finally {
            // Release Activity/Worker-triggered scheduler reconciliation (CronJobScheduler).
            AppStartupGate.markCriticalReady()
        }

        // Long-running embedded Termux bootstrap is independent; never delay ChatService or
        // services above on a network install/repair.
        startupScope.launch {
            runCatching { startEmbeddedTermuxNow() }
                .onFailure { Log.e(TAG, "initEmbeddedTermux failed", it) }
        }

        // Reconcile write-ahead Webhook outbox FIRST, then coordinate global periodic
        // infrastructure so an idle device with zero enabled jobs and zero active outbox
        // records tears down promptly.
        runCatching {
            me.rerere.rikkahub.service.ScheduleWebhookWorker.reconcilePendingOutbox(
                context = this@RikkaHubApp,
                deliveryPrefs = get(),
                runRepo = get(),
                diagnosticsStore = get(),
            )
        }.onFailure { Log.w(TAG, "reconcilePendingOutbox failed", it) }
        runCatching {
            get<me.rerere.rikkahub.service.CronJobScheduler>().syncGlobalBackgroundInfrastructure()
        }.onFailure { Log.w(TAG, "syncGlobalBackgroundInfrastructure failed", it) }

        // Launch count + optional services (settings reads are safe now that restore finished).
        runCatching { incrementLaunchCountNow() }
            .onFailure { Log.w(TAG, "incrementLaunchCount failed", it) }
        runCatching {
            withContext(Dispatchers.Main.immediate) { startNetworkChangeMonitor() }
        }.onFailure { Log.w(TAG, "startNetworkChangeMonitor failed", it) }
        runCatching { startTelegramBotIfEnabledNow() }
            .onFailure { Log.e(TAG, "startTelegramBotIfEnabled failed", it) }
        runCatching { startKeepaliveIfEnabledNow() }
            .onFailure { Log.e(TAG, "startKeepaliveIfEnabled failed", it) }
        runCatching { startWebServerIfEnabledNow() }
            .onFailure { Log.e(TAG, "startWebServerIfEnabled failed", it) }

        // Local LLM crash/upgrade sweeps are best-effort and must not delay services above.
        runCatching { sweepLocalLlmNativeCrashesNow() }
            .onFailure { Log.w(TAG, "sweepLocalLlmNativeCrashes failed", it) }
        runCatching { invalidateLocalLlmDecisionsOnSdkUpgradeNow() }
            .onFailure { Log.w(TAG, "invalidateLocalLlmDecisionsOnSdkUpgrade failed", it) }
        return true
    }

    /**
     * Inspect recent ApplicationExitInfo records for a native crash in a local-runtime JNI
     * library. Only an exit record NEWER than the last handled timestamp triggers the CPU
     * fallback/banner; the same historical crash is never re-applied on every launch.
     */
    private suspend fun sweepLocalLlmNativeCrashesNow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return  // ApplicationExitInfo is API 30+
        val am = getSystemService(android.app.ActivityManager::class.java) ?: return
        val crashPrefs = getSharedPreferences(NATIVE_CRASH_PREFS, MODE_PRIVATE)
        val lastHandledTs = crashPrefs.getLong(NATIVE_CRASH_LAST_HANDLED_TS, Long.MIN_VALUE)
        val recentExits = am.getHistoricalProcessExitReasons(packageName, 0, 5)
        val nativeCrash = recentExits
            .filter { exit ->
                exit.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE &&
                    exit.timestamp > lastHandledTs &&
                    // ApplicationExitInfo.description includes the offending shared library
                    // for native crashes. Match the JNI sidekick of the runtime.
                    (exit.description?.contains("liblitertlm", ignoreCase = true) == true)
            }
            .maxByOrNull { it.timestamp }
            ?: return
        // Mark handled before mutating prefs so a process death mid-handler cannot loop forever.
        crashPrefs.edit().putLong(NATIVE_CRASH_LAST_HANDLED_TS, nativeCrash.timestamp).apply()
        val prefs = get<me.rerere.locallm.LocalRuntimePreferences>()
        val runtime = me.rerere.locallm.LocalRuntime.LiteRT
        val crashedAccel = prefs.acceleratorFlow(runtime).first() ?: "GPU/NPU"
        if (!prefs.forceCpu(runtime)) {
            prefs.setForceCpu(runtime, true)
            prefs.clearAccelerator(runtime)
        }
        prefs.setCrashRecovery(runtime, crashedAccel)
        Log.w(
            TAG,
            "sweepLocalLlmNativeCrashes: detected native crash in liblitertlm at " +
                "${nativeCrash.timestamp} (accel=$crashedAccel) — forcing CPU + stamping recovery banner"
        )
    }

    /**
     * Clear stale SDK-coupled decisions (accelerator, vision-unavailable set, crash-recovery
     * banner) only when the compiled-in LiteRT-LM version differs from the last-persisted one.
     * Never wipe visionUnavailable on every launch — transient single-model failures must not
     * be forgotten, and a new SDK bump already clears them via maybeInvalidateOnSdkUpgrade.
     */
    private suspend fun invalidateLocalLlmDecisionsOnSdkUpgradeNow() {
        val prefs = get<me.rerere.locallm.LocalRuntimePreferences>()
        val invalidated = prefs.maybeInvalidateOnSdkUpgrade(me.rerere.locallm.LocalRuntime.LiteRT)
        if (invalidated) {
            Log.i(
                TAG,
                "invalidateLocalLlmDecisionsOnSdkUpgrade: SDK version changed — cleared " +
                    "accelerator + vision-unavailable + crash-recovery for LiteRT (new=${prefs.currentSdkVersion})",
            )
        }
    }

    private suspend fun startWorkflowRegistryDirect() {
        val registry = get<me.rerere.rikkahub.workflow.trigger.TriggerRegistry>()
        val engine = get<me.rerere.rikkahub.workflow.execution.WorkflowEngine>()
        registry.setEngineCallback(engine.triggerCallback)
        registry.start()
    }

    private fun startNetworkChangeMonitor() {
        runCatching {
            val client = get<okhttp3.OkHttpClient>()
            me.rerere.rikkahub.utils.NetworkChangeMonitor.start(this, client)
        }.onFailure {
            Log.w(TAG, "startNetworkChangeMonitor failed", it)
        }
    }

    /**
     * Cleans up prior-process orphan conversations left by workers that were killed mid-execute,
     * and removes only the swept snapshot occurrences from HeadlessConversations. The snapshot is
     * restricted to entries restored from prefs at process init ([HeadlessConversations.priorProcessSnapshot]),
     * so `[Scheduled]` conversations created/marked by THIS process before or during the sweep are
     * never deleted and their marks/tokens survive.
     */
    private suspend fun sweepOrphanHeadlessConversations() {
        val snapshot = HeadlessConversations.priorProcessSnapshot()
        val orphanIds = snapshot.activeIds
        if (orphanIds.isEmpty()) return
        Log.i(TAG, "sweepOrphanHeadlessConversations: found ${orphanIds.size} candidate(s)")
        val convRepo = get<ConversationRepository>()
        sweepOrphanHeadlessEntries(
            snapshot = snapshot,
            getConversationTitle = { id -> convRepo.getConversationById(id)?.title },
            deleteConversation = { id ->
                convRepo.getConversationById(id)?.let { conv -> convRepo.deleteConversation(conv) }
            },
            onLog = { message -> Log.i(TAG, "sweepOrphanHeadlessConversations: $message") },
        )
    }

    private suspend fun incrementLaunchCountNow() {
        val store = get<SettingsStore>()
        store.update { latest -> latest.copy(launchCount = latest.launchCount + 1) }
        Log.i(TAG, "incrementLaunchCount: ${store.awaitLoadedSettings().launchCount}")
    }

    private fun eagerlyInitChatService() {
        try {
            // Just resolving the singleton triggers Koin's factory; the side effect we care
            // about is the LifecycleRegistry.addObserver call inside ChatService.<init>,
            // which Android requires to happen on the main thread.
            get<me.rerere.rikkahub.service.ChatService>()
        } catch (t: Throwable) {
            Log.e(TAG, "eagerlyInitChatService failed", t)
        }
    }

    // Decoupled safety net: normally a no-op since eagerlyInitChatService() already
    // constructed TermuxPreferences transitively; kept independent in case that chain changes.
    private fun eagerlyInitTermuxPreferences() {
        try {
            get<me.rerere.rikkahub.data.preferences.TermuxPreferences>()
        } catch (t: Throwable) {
            Log.e(TAG, "eagerlyInitTermuxPreferences failed", t)
        }
    }

    private suspend fun startTelegramBotIfEnabledNow() {
        val cfg = get<me.rerere.rikkahub.data.telegram.TelegramBotPreferences>().current()
        if (cfg.isUsable) {
            Log.i(TAG, "startTelegramBotIfEnabled: re-starting bot service")
            me.rerere.rikkahub.service.TelegramBotService.start(this@RikkaHubApp)
            // Defense-in-depth against OEM aggressive task-killing: a 30-min
            // periodic health probe re-starts the service if anything killed it
            // outside our control. Idempotent — uses ExistingPeriodicWorkPolicy.KEEP.
            me.rerere.rikkahub.service.TelegramBotHealthWorker.schedule(this@RikkaHubApp)
        } else {
            me.rerere.rikkahub.service.TelegramBotHealthWorker.cancel(this@RikkaHubApp)
        }
    }

    private suspend fun startKeepaliveIfEnabledNow() {
        val settings = me.rerere.rikkahub.utils.runSuspendCatching {
            get<SettingsStore>().awaitLoadedSettings()
        }.getOrNull()
            ?.takeIf { !it.init }
            ?: return
        if (settings.keepaliveEnabled) {
            me.rerere.rikkahub.service.AgentKeepaliveService.start(this@RikkaHubApp)
        }
    }

    private fun cleanupWorkspaceTempDirsNow() {
        get<WorkspaceManager>().cleanupAllTempDirs()
    }

    /**
     * 清理宿主侧临时目录 (进程被杀后仍会残留的部分):
     * - agent `~/tmp` 内容;
     * - 内嵌 Termux `$PREFIX/tmp` 内容 (只清内容, 目录本身是 bootstrap 安装的一部分);
     * - `~/task-reports` 下超过 [TASK_REPORT_RETENTION_MS] 的普通文件。
     *
     * 全部只清内容和普通文件, 不跟随符号链接。
     */
    private fun cleanupHostScratchDirsNow() {
        val agentRoot = runCatching { File(AgentWorkspace.rootPath()) }.getOrNull()
        if (agentRoot != null) {
            HostTempCleaner.clearContents(File(agentRoot, AgentWorkspace.TMP_DIR_NAME))
            HostTempCleaner.pruneFilesOlderThan(
                dir = File(agentRoot, AgentWorkspace.TASK_REPORTS_DIR_NAME),
                maxAgeMs = TASK_REPORT_RETENTION_MS,
            )
        }
        HostTempCleaner.clearContents(File(filesDir, "termux/usr/tmp"))
    }

    private suspend fun startEmbeddedTermuxNow() {
        val installer = get<me.rerere.rikkahub.data.termux.TermuxInstaller>()
        installer.ensureInstalled().onSuccess {
            Log.i(TAG, "initEmbeddedTermux: bootstrap ready")
        }.onFailure { e ->
            Log.e(TAG, "initEmbeddedTermux: bootstrap install or repair failed", e)
        }
    }

    private fun deleteTempFilesNow() {
        if (!cleanupTempFilesDir(appTempFolder)) {
            Log.w(TAG, "deleteTempFilesNow: failed to remove some temp entries")
        }
    }

    private fun cleanupToolOutputsNow() {
        if (!cleanupToolOutputsDir(filesDir)) {
            Log.w(TAG, "cleanupToolOutputsNow: failed to remove some tool output entries")
        }
    }

    private suspend fun syncManagedFilesNow() {
        runCatching {
            get<FilesManager>().syncFolder()
        }.onFailure { Log.e(TAG, "syncManagedFiles failed", it) }
        runCatching {
            val convRepo = get<ConversationRepository>()
            get<ChatDraftStore>().pruneUnsaved { id -> convRepo.getConversationById(id) != null }
        }.onFailure { Log.e(TAG, "pruneUnsaved drafts failed", it) }
    }

    private suspend fun startWebServerIfEnabledNow() {
        me.rerere.rikkahub.utils.runSuspendCatching {
            delay(500)
            val settings = get<SettingsStore>().awaitLoadedSettings().takeIf { !it.init } ?: return@runSuspendCatching
            if (settings.webServerEnabled) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this@RikkaHubApp,
                        android.Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w(TAG, "startWebServerIfEnabled: notification permission not granted, skipping")
                    return@runSuspendCatching
                }
                // Android 17 (API 37) requires ACCESS_LOCAL_NETWORK to bind to LAN
                // interfaces. localhost-only mode does not need it because traffic stays
                // within the app's UID. Cherry-picked from upstream 80186f5d.
                if (Build.VERSION.SDK_INT >= 37 &&
                    !settings.webServerLocalhostOnly &&
                    ContextCompat.checkSelfPermission(
                        this@RikkaHubApp,
                        android.Manifest.permission.ACCESS_LOCAL_NETWORK
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w(TAG, "startWebServerIfEnabled: local network permission not granted, skipping")
                    return@runSuspendCatching
                }
                val intent = Intent(this@RikkaHubApp, WebServerService::class.java).apply {
                    action = WebServerService.ACTION_START
                    putExtra(WebServerService.EXTRA_PORT, settings.webServerPort)
                    putExtra(WebServerService.EXTRA_LOCALHOST_ONLY, settings.webServerLocalhostOnly)
                }
                startForegroundService(intent)
                // Defense-in-depth: periodic health probe re-starts the service if
                // OEM aggressive task-killing or OOM kills it. Mirrors TelegramBotHealthWorker.
                me.rerere.rikkahub.service.WebServerHealthWorker.schedule(this@RikkaHubApp)
            }
        }.onFailure {
            Log.e(TAG, "startWebServerIfEnabled failed", it)
        }
    }

    private fun createNotificationChannel() {
        val notificationManager = NotificationManagerCompat.from(this)
        val chatCompletedChannel = NotificationChannelCompat
            .Builder(
                CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            )
            .setName(getString(R.string.notification_channel_chat_completed))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(chatCompletedChannel)

        val chatLiveUpdateChannel = NotificationChannelCompat
            .Builder(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
            .setName(getString(R.string.notification_channel_chat_live_update))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(chatLiveUpdateChannel)

        val webServerChannel = NotificationChannelCompat
            .Builder(WEB_SERVER_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_web_server))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(webServerChannel)
    }

    override fun onTerminate() {
        super.onTerminate()
        startupScope.cancel()
        get<AppScope>().cancel()
        stopService(Intent(this, WebServerService::class.java))
    }
}

/** Removes the app temp directory tree without following symlinks (sandbox can plant them). */
internal fun cleanupTempFilesDir(tempDir: File): Boolean =
    deleteHostEntryNoFollow(tempDir)

/**
 * Empties filesDir/tool_outputs (writable proot bind mount) without following symlinks. The
 * directory itself stays: a terminal binds it only if it exists at launch, and an open terminal
 * keeps seeing the directory it was bound to. Anything else in its place is replaced.
 */
internal fun cleanupToolOutputsDir(filesDir: File): Boolean {
    val dir = File(filesDir, FileFolders.TOOL_OUTPUTS)
    if (Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return deleteManagedFolderContentsNoFollow(dir)
    return deleteHostEntryNoFollow(dir) && dir.mkdir()
}

class AppScope : CoroutineScope by CoroutineScope(
    SupervisorJob()
        + Dispatchers.Main
        + CoroutineName("AppScope")
        + CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "AppScope exception", e)
    }
)
