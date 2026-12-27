package me.rerere.rikkahub.ui.components.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn

/**
 * Single shared 1 Hz wall-clock stream for all live task elapsed-time counters across
 * TopBar, BotCompactTaskStrip, TaskLiveTrackingCard, Drawer, and TaskSessionDetailPage.
 *
 * Automatically starts only when at least one UI surface is actively subscribed and stops
 * immediately when all subscribers leave composition (`stopTimeoutMillis = 0`).
 */
object SharedUiClock {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val nowMillisFlow: SharedFlow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(1_000L)
        }
    }.shareIn(
        scope = scope,
        started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 0L),
        replay = 1,
    )
}

@Composable
fun rememberLiveNowMillis(active: Boolean): Long {
    if (!active) {
        return remember { System.currentTimeMillis() }
    }
    val now by SharedUiClock.nowMillisFlow.collectAsStateWithLifecycle(
        initialValue = remember { System.currentTimeMillis() },
    )
    return now
}
