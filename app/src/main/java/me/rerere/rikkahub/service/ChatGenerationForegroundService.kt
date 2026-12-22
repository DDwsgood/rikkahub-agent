package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import me.rerere.rikkahub.CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "ChatGenerationFgs"

/**
 * Keeps an interactive generation alive after the UI is backgrounded. It owns no generation
 * state; [ChatService] starts it before a request begins and stops it after the final task ends.
 */
class ChatGenerationForegroundService : Service() {
    private val promotionOwner = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false

    private val renewWakeLock = object : Runnable {
        override fun run() {
            if (!shouldRun.get()) return
            acquireWakeLock()
            mainHandler.postDelayed(this, WAKELOCK_RENEW_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A stop request can race a subsequent Send. The shared desired-state flag makes a
        // delayed stale stop a no-op instead of tearing down the foreground service for the
        // newer generation.
        if (!shouldRun.get()) {
            // On Android 8-11 (minSdk 26) and some OEM ROMs, an intent started via
            // startForegroundService() must call startForeground() before stopSelf() or the
            // platform throws ForegroundServiceDidNotStartInTimeException.
            if (intent?.getBooleanExtra(EXTRA_STARTED_AS_FOREGROUND, false) == true && !foregroundStarted) {
                startForegroundCompat()
            }
            mainHandler.removeCallbacks(renewWakeLock)
            stopForeground(STOP_FOREGROUND_REMOVE)
            releaseWakeLock()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        if (!startForegroundCompat()) {
            readiness.markUnavailable()
            mainHandler.removeCallbacks(renewWakeLock)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        foregroundStarted = true
        acquireWakeLock()
        mainHandler.removeCallbacks(renewWakeLock)
        mainHandler.postDelayed(renewWakeLock, WAKELOCK_RENEW_INTERVAL_MS)
        // Do not let ChatService open the streaming socket until both startForeground() and the
        // partial wake lock are active. Merely calling startForegroundService() does not provide
        // that ordering guarantee when the user presses Home immediately after Send.
        readiness.markReady(promotionOwner)
        // An OEM may reclaim the service while the process remains alive. Sticky restart lets it
        // reacquire the foreground notification and wake lock while work is still requested.
        return START_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(renewWakeLock)
        readiness.markUnavailable(promotionOwner)
        stopForeground(STOP_FOREGROUND_REMOVE)
        releaseWakeLock()
        foregroundStarted = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun buildNotification(): android.app.Notification {
        val notificationBuilder = NotificationCompat.Builder(this, CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(getString(R.string.notification_live_update_title))
            .setContentText(getString(R.string.app_name))
            .setContentIntent(buildLaunchPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            notificationBuilder.setRequestPromotedOngoing(true)
        }
        if (Build.VERSION.SDK_INT >= 36) {
            notificationBuilder.setShortCriticalText(
                getString(R.string.notification_live_update_chip_thinking)
            )
        }
        return notificationBuilder.build()
    }

    private fun startForegroundCompat(): Boolean = try {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (error: Exception) {
        // Generation keeps running on the app scope when an OEM rejects the FGS request. The
        // failure is logged because the device's battery policy can then still interrupt it.
        Log.w(TAG, "Unable to start chat-generation foreground service", error)
        false
    }

    /** Refresh the foreground notification when the active conversation changes. */
    internal fun refreshNotification() {
        mainHandler.post {
            if (!foregroundStarted || !shouldRun.get() || instance !== this) return@post
            runCatching { startForegroundCompat() }
                .onFailure { Log.w(TAG, "Unable to refresh chat-generation notification", it) }
        }
    }

    private fun buildLaunchPendingIntent(): PendingIntent {
        val conversationId = latestActiveConversation()
        val intent = if (!conversationId.isNullOrBlank()) {
            Intent(this, RouteActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("conversationId", conversationId)
            }
        } else {
            packageManager.getLaunchIntentForPackage(packageName)
                ?: Intent(this, RouteActivity::class.java)
        }
        return PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rikkahub:chat_generation")
            ?.also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
        if (lock == null) {
            Log.w(TAG, "PowerManager unavailable; chat-generation wake lock not acquired")
            return
        }
        runCatching {
            // Bounded acquire; non-reference-counted acquire(timeout) also resets the
            // expiration timer, so the renewal runnable keeps a long generation covered.
            lock.acquire(WAKELOCK_TIMEOUT_MS)
        }.onFailure { Log.w(TAG, "Unable to acquire chat-generation wake lock", it) }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.takeIf { it.isHeld }?.release()
        }.onFailure { Log.w(TAG, "Unable to release chat-generation wake lock", it) }
        wakeLock = null
    }

    companion object {
        private const val ACTION_RECONCILE = "me.rerere.rikkahub.action.RECONCILE_CHAT_GENERATION_FGS"
        private const val EXTRA_STARTED_AS_FOREGROUND = "me.rerere.rikkahub.extra.STARTED_AS_FOREGROUND"
        private const val NOTIFICATION_ID = 2002
        private const val STARTUP_TIMEOUT_MS = 5_000L
        private const val WAKELOCK_TIMEOUT_MS = 10L * 60_000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 5L * 60_000L
        private val shouldRun = AtomicBoolean(false)
        private val readiness = ForegroundServiceReadiness()
        private val conversationLock = Any()
        private val activeConversations = linkedMapOf<String, Int>()
        @Volatile private var latestConversationId: String? = null
        @Volatile private var instance: ChatGenerationForegroundService? = null

        /** Record that a generation flow started for [conversationId]; updates the deep link. */
        fun attachConversation(conversationId: String) {
            if (conversationId.isBlank()) return
            synchronized(conversationLock) {
                activeConversations[conversationId] = (activeConversations[conversationId] ?: 0) + 1
                latestConversationId = conversationId
            }
            instance?.refreshNotification()
        }

        /** Release [conversationId]'s reference and refresh the deep link to the newest active. */
        fun detachConversation(conversationId: String) {
            synchronized(conversationLock) {
                val count = activeConversations[conversationId] ?: return
                if (count <= 1) activeConversations.remove(conversationId)
                else activeConversations[conversationId] = count - 1
                latestConversationId = activeConversations.keys.lastOrNull()
            }
            instance?.refreshNotification()
        }

        internal fun latestActiveConversation(): String? = synchronized(conversationLock) { latestConversationId }

        @Synchronized
        fun start(context: Context) {
            shouldRun.set(true)
            ensureStarted(context)
        }

        @Synchronized
        fun ensureStarted(context: Context) {
            if (!shouldRun.get() || !readiness.requestStart()) return
            runCatching {
                ContextCompat.startForegroundService(
                    context.applicationContext,
                    Intent(context, ChatGenerationForegroundService::class.java).apply {
                        action = ACTION_RECONCILE
                        putExtra(EXTRA_STARTED_AS_FOREGROUND, true)
                    },
                )
            }.onFailure {
                readiness.markUnavailable()
                Log.w(TAG, "Unable to request chat-generation foreground service", it)
            }
        }

        suspend fun awaitReady(): Boolean = readiness.awaitReady(STARTUP_TIMEOUT_MS)

        @Synchronized
        fun stop(context: Context) {
            shouldRun.set(false)
            readiness.requestStop()
            val serviceIntent = Intent(context, ChatGenerationForegroundService::class.java).apply {
                action = ACTION_RECONCILE
            }
            runCatching {
                // This delivers an ordered state reconciliation to an already-running FGS.
                // It avoids stopService() racing a new start and killing its service instance.
                context.applicationContext.startService(serviceIntent)
            }.recoverCatching {
                // If the platform refuses a normal background start, there is no active work
                // left according to the tracker, so a direct stop is safe as a last resort.
                context.applicationContext.stopService(serviceIntent)
            }.onFailure { Log.w(TAG, "Unable to stop chat-generation foreground service", it) }
        }
    }
}
