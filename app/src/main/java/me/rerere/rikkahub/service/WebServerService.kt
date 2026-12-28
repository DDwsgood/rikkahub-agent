package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.WEB_SERVER_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.rikkahub.web.WebServerState
import org.koin.android.ext.android.inject

private const val TAG = "WebServerService"

internal enum class WebServerEnabledPersistenceAction {
    None,
    PersistEnabled,
    PersistDisabled,
}

internal data class WebServerObservationEffects(
    val persistenceAction: WebServerEnabledPersistenceAction = WebServerEnabledPersistenceAction.None,
    val runningNotificationUrl: String? = null,
    val stopService: Boolean = false,
)

/**
 * Pure per-start observation state machine. A new instance is created for every
 * ACTION_START/ACTION_STOP on the same service instance, so local `wasRunning` and
 * `baselineStartId` always belong to the current lifecycle attempt. Stale emissions from an
 * older generation are ignored entirely.
 */
internal class WebServerStateObserverSession(
    val generation: Long,
    private val baselineStartId: Long,
) {
    private var wasRunning = false

    fun evaluate(
        state: WebServerState,
        stopRequested: Boolean,
        activeGeneration: Long,
    ): WebServerObservationEffects {
        if (generation != activeGeneration) return WebServerObservationEffects()
        val persistence = WebServerService.enabledPersistenceAction(
            state = state,
            baselineStartId = baselineStartId,
            wasRunning = wasRunning,
            stopRequested = stopRequested,
        )
        if (state.isRunning) {
            wasRunning = true
            val host = if (state.localhostOnly) "localhost" else (state.address ?: "localhost")
            return WebServerObservationEffects(
                persistenceAction = persistence,
                runningNotificationUrl = "http://$host:${state.port}",
                stopService = false,
            )
        }
        val shouldStop = WebServerService.shouldStopOnError(
            error = state.error,
            isLoading = state.isLoading,
            startId = state.startId,
            baselineStartId = baselineStartId,
        ) || (!state.isRunning && !state.isLoading && (wasRunning || stopRequested))
        return WebServerObservationEffects(
            persistenceAction = persistence,
            stopService = shouldStop,
        )
    }
}

class WebServerService : Service() {

    companion object {
        const val ACTION_START = "me.rerere.rikkahub.action.WEB_SERVER_START"
        const val ACTION_STOP = "me.rerere.rikkahub.action.WEB_SERVER_STOP"
        const val EXTRA_PORT = "port"
        const val EXTRA_LOCALHOST_ONLY = "localhost_only"
        const val NOTIFICATION_ID = 2001

        /**
         * Whether the state observer should stop the service for a terminal error.
         *
         * [startId] is the id carried on the emitted state; [baselineStartId] is the id
         * that was already current when this observer subscribed. WebServerManager is a
         * Koin single, so its StateFlow keeps a failed attempt's terminal state (error set,
         * isLoading false) around after the service instance that saw it is gone, and a
         * fresh ACTION_START's collector replays that stale value as its first emission.
         * Comparing ids - not "did this collector observe an isLoading=true emission
         * first" - is required because WebServerManager.start()'s isLoading=true write and
         * its terminal error/success write happen back to back with no suspension point
         * between them, so on a shared Main-dispatcher StateFlow the collector can be
         * scheduled only after both writes have happened and never see the intermediate
         * isLoading=true state at all (StateFlow conflates); the id still changes on the
         * final emission regardless.
         */
        fun shouldStopOnError(error: String?, isLoading: Boolean, startId: Long, baselineStartId: Long): Boolean =
            error != null && !isLoading && startId != baselineStartId

        /**
         * Decides when a state emission should persist `webServerEnabled`.
         *
         * - Only a successful bind (transition into running) persists enabled=true.
         * - A terminal start failure of the current attempt persists enabled=false so the health
         *   worker stops restarting a broken configuration.
         * - A user-requested stop persists enabled=false once the manager settles; a running
         *   emission racing with that stop must not turn persistence back on.
         */
        internal fun enabledPersistenceAction(
            state: WebServerState,
            baselineStartId: Long,
            wasRunning: Boolean,
            stopRequested: Boolean,
        ): WebServerEnabledPersistenceAction = when {
            state.isRunning -> if (!wasRunning && !stopRequested) {
                WebServerEnabledPersistenceAction.PersistEnabled
            } else {
                WebServerEnabledPersistenceAction.None
            }

            shouldStopOnError(state.error, state.isLoading, state.startId, baselineStartId) ->
                WebServerEnabledPersistenceAction.PersistDisabled

            stopRequested && !state.isRunning && !state.isLoading ->
                WebServerEnabledPersistenceAction.PersistDisabled

            else -> WebServerEnabledPersistenceAction.None
        }
    }

    private val webServerManager: WebServerManager by inject()
    private val settingsStore: SettingsStore by inject()
    private val appScope: AppScope by inject()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateObserverJob: Job? = null
    private var stateObserverGeneration = 0L

    @Volatile
    private var stopRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                stopRequested = false
                val port = intent.getIntExtra(EXTRA_PORT, 8080)
                val localhostOnly = intent.getBooleanExtra(EXTRA_LOCALHOST_ONLY, false)
                if (!startForegroundCompat()) {
                    stopSelfAfterDisablingWebServer()
                    return START_NOT_STICKY
                }
                startObservingState()
                webServerManager.start(port = port, localhostOnly = localhostOnly)
            }

            ACTION_STOP -> {
                stopRequested = true
                webServerManager.stop()
                // Persist immediately on the app scope (cannot be cancelled by stopSelf); the
                // observer still waits for the settled state to end the service and re-assert false.
                appScope.launch { persistWebServerEnabled(false) }
                startObservingState()
            }

            null -> {
                // 兜底：intent 为 null 时根据设置决定是否启动
                stopRequested = false
                if (!startForegroundCompat()) {
                    stopSelfAfterDisablingWebServer()
                    return START_NOT_STICKY
                }
                serviceScope.launch {
                    val settings = me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.awaitLoadedSettings() }
                        .getOrNull()
                        ?.takeIf { !it.init }
                    if (settings?.webServerEnabled == true) {
                        startObservingState()
                        webServerManager.start(
                            port = settings.webServerPort,
                            localhostOnly = settings.webServerLocalhostOnly
                        )
                    } else {
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stateObserverGeneration += 1
        stateObserverJob?.cancel()
        stateObserverJob = null
        serviceScope.cancel()
    }

    private suspend fun persistWebServerEnabled(enabled: Boolean) {
        try {
            settingsStore.update { current ->
                if (current.webServerEnabled == enabled) current
                else current.copy(webServerEnabled = enabled)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Failed to persist webServerEnabled=$enabled", e) }
        }
    }

    private fun stopSelfAfterDisablingWebServer() {
        // Persist on the app scope so stopSelf()/onDestroy cannot cancel the rollback.
        appScope.launch { persistWebServerEnabled(false) }
        stopSelf()
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildStartingNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, buildStartingNotification())
            }
            true
        } catch (e: Exception) {
            // 部分 OEM ROM (如 realme UI/ColorOS) 会在系统侧拒绝 FGS 类型权限，
            // 即使 Manifest 已声明 FOREGROUND_SERVICE_SPECIAL_USE 也会抛 SecurityException
            Log.e(TAG, "Failed to start foreground service", e)
            webServerManager.reportError("Failed to start foreground service: ${e.message}")
            false
        }
    }

    private fun startObservingState() {
        // Every ACTION_START/ACTION_STOP is a new observation generation. Cancel the old
        // collector and reset wasRunning/baseline so a same-instance stop→start cannot let a
        // previous stop's settle emission stopSelf() the fresh run or skip PersistEnabled.
        val generation = ++stateObserverGeneration
        stateObserverJob?.cancel()
        stateObserverJob = null
        // Read synchronously, before the collector subscribes or webServerManager.start() is
        // called: this is the id left over from whatever attempt (if any) last wrote to the
        // shared state, and every state this attempt's start() writes will carry a new id.
        val baselineStartId = webServerManager.state.value.startId
        stateObserverJob = serviceScope.launch {
            val observer = WebServerStateObserverSession(
                generation = generation,
                baselineStartId = baselineStartId,
            )
            webServerManager.state.collect { state ->
                val effects = observer.evaluate(
                    state = state,
                    stopRequested = stopRequested,
                    activeGeneration = stateObserverGeneration,
                )
                when (effects.persistenceAction) {
                    WebServerEnabledPersistenceAction.PersistEnabled -> persistWebServerEnabled(true)
                    WebServerEnabledPersistenceAction.PersistDisabled -> persistWebServerEnabled(false)
                    WebServerEnabledPersistenceAction.None -> Unit
                }
                // persistence may suspend; a newer ACTION_START/STOP/onDestroy can supersede
                // this generation while awaiting it, so re-check before side effects.
                if (generation != stateObserverGeneration) return@collect
                effects.runningNotificationUrl?.let { url ->
                    updateNotification(buildRunningNotification(url))
                }
                if (effects.stopService) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun updateNotification(notification: android.app.Notification) {
        val notificationManager =
            getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildLaunchPendingIntent() = PendingIntent.getActivity(
        this,
        0,
        packageManager.getLaunchIntentForPackage(packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildStartingNotification() = NotificationCompat.Builder(this, WEB_SERVER_NOTIFICATION_CHANNEL_ID)
        .setSmallIcon(R.drawable.small_icon)
        .setContentTitle(getString(R.string.notification_channel_web_server))
        .setContentText(getString(R.string.notification_web_server_starting))
        .setContentIntent(buildLaunchPendingIntent())
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()

    private fun buildRunningNotification(url: String): android.app.Notification {
        val stopIntent = Intent(this, WebServerService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, WEB_SERVER_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(getString(R.string.notification_web_server_running))
            .setContentText(url)
            .setContentIntent(buildLaunchPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, getString(R.string.notification_web_server_stop), stopPendingIntent)
            .build()
    }
}
