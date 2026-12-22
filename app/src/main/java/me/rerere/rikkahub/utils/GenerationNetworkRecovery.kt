package me.rerere.rikkahub.utils

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * Pure readiness probe used by [GenerationNetworkRecovery]. The Android implementation lives in
 * [AndroidNetworkReadinessProbe]; unit tests can inject a deterministic fake.
 */
internal interface NetworkReadinessProbe {
    fun isReady(): Boolean
    fun describe(): String = "unknown"
}

/**
 * Checks the two background network hazards that FGS + partial WakeLock cannot bypass:
 *  - device idle / Doze (network is suspended and wake locks are ignored by the OS), and
 *  - missing or suspended default network (Wi-Fi/cellular handoff or OEM background cut-off).
 */
internal class AndroidNetworkReadinessProbe(context: Context) : NetworkReadinessProbe {
    private val appContext = context.applicationContext ?: context
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val connectivityManager = appContext.getSystemService(ConnectivityManager::class.java)

    fun isDeviceIdle(): Boolean = runCatching {
        powerManager?.isDeviceIdleMode == true
    }.getOrDefault(false)

    fun hasUsableDefaultNetwork(): Boolean {
        val cm = connectivityManager ?: return true // cannot determine; do not block generation
        val network = runCatching { cm.activeNetwork }.getOrNull() ?: return false
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        ) {
            return false
        }
        return true
    }

    override fun isReady(): Boolean = !isDeviceIdle() && hasUsableDefaultNetwork()

    override fun describe(): String =
        "deviceIdle=${isDeviceIdle()} usableNetwork=${hasUsableDefaultNetwork()}"
}

/**
 * Bounded wait for network/Doze recovery before retrying a model request. The caller keeps its
 * generation job alive, which in turn keeps [me.rerere.rikkahub.service.ChatGenerationForegroundService]
 * and its partial WakeLock held while this suspends.
 *
 * The wait is cancellable (user Stop cancels the generation job immediately). Probe failures fail
 * open so an OEM ROM quirk in ConnectivityManager/PowerManager cannot permanently block chat.
 */
internal class GenerationNetworkRecovery(
    private val probe: NetworkReadinessProbe,
    private val pollIntervalMs: Long = 750L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
) {
    fun isReady(): Boolean = runCatching { probe.isReady() }.getOrDefault(true)

    fun describeUnavailable(): String = runCatching { probe.describe() }.getOrDefault("unknown")

    suspend fun awaitReady(
        maxWaitMs: Long,
        onWaiting: () -> Unit = {},
        onReady: () -> Unit = {},
    ): Boolean {
        if (isReady()) return true
        if (maxWaitMs <= 0L) return false

        val deadline = nowMs() + maxWaitMs
        var waitingNotified = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (isReady()) {
                if (waitingNotified) runCatching { onReady() }
                return true
            }
            if (!waitingNotified) {
                runCatching { onWaiting() }
                waitingNotified = true
            }
            val remaining = deadline - nowMs()
            if (remaining <= 0L) return false
            sleepMs(minOf(pollIntervalMs.coerceAtLeast(1L), remaining))
        }
    }
}
