package me.rerere.rikkahub.data.agentrun

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import kotlin.uuid.Uuid

private const val TAG = "AgentRunBootRecovery"

/**
 * Phase 24 — cross-pillar boot-recovery sweep for the unified `agent_runs` ledger.
 *
 * Run once per process start from [me.rerere.rikkahub.RikkaHubApp.onCreate], after Koin
 * init. The ledger is the source of truth for "which autonomous runs were mid-flight when
 * the process died": any row still in `running` / `awaiting_approval` / `queued` whose last
 * heartbeat/update predates the current process boot epoch is stranded. Both this sweep and
 * `task_sessions` recovery use the same bootEpochMs cutoff, so a row can never be considered
 * live by one ledger and dead by the other.
 *
 * Stranded rows are flipped to [AgentRunStatus.process_lost] and a SINGLE aggregate
 * notification is posted (no per-row storm) — mirrors the Phase 9.5 cron stranded-row
 * sweep, generalised across all five autonomous paths.
 *
 * Best-effort throughout: a stuck or slow app start is worse than a skipped recovery
 * sweep, so failures are logged and never thrown.
 */
class AgentRunBootRecovery(
    private val repository: AgentRunRepository,
    /**
     * Aggregate-notification sink. Defaults to a real Android notification; injectable so
     * the sweep logic can be unit-tested on the JVM without a [Context]. Called at most
     * once per [runRecovery] invocation, only when at least one row was flipped.
     */
    private val notifyStranded: (List<AgentRun>) -> Unit = {},
) {

    /** Convenience constructor for production wiring — posts a real Android notification. */
    constructor(context: Context, repository: AgentRunRepository) : this(
        repository = repository,
        notifyStranded = { stranded -> postAggregateNotification(context, stranded) },
    )

    /**
     * Walk the ledger, flip stranded rows to `process_lost`, fire one aggregate
     * notification if anything was flipped. Returns the count flipped (useful for tests).
     *
     * [bootEpochMs] is the process boot timestamp captured synchronously before startup
     * work creates any new run. Rows last alive at/after it belong to this process and are
     * left alone; rows older than it were owned by the dead previous process.
     */
    suspend fun runRecovery(bootEpochMs: Long = System.currentTimeMillis()): Int {
        return runCatching {
            val stranded = repository.getStranded(bootEpochMs)
            if (stranded.isEmpty()) {
                logSafe { Log.i(TAG, "runRecovery: no stranded runs") }
                return@runCatching 0
            }
            val flipped = repository.markAllProcessLost(stranded.map { it.id })
            logSafe { Log.w(TAG, "runRecovery: flipped $flipped stranded run(s) to process_lost") }
            if (flipped > 0) {
                runCatching { notifyStranded(stranded) }
                    .onFailure { logSafe { Log.w(TAG, "notifyStranded failed", it) } }
            }
            flipped
        }.onFailure { logSafe { Log.w(TAG, "runRecovery failed", it) } }
            .getOrDefault(0)
    }

    suspend fun recoverStaleTaskSessions(
        taskSessionRepo: me.rerere.rikkahub.data.repository.TaskSessionRepository,
        reason: String = "Interrupted by app restart",
        bootEpochMs: Long = System.currentTimeMillis(),
    ): Int = runCatching {
        // Same bootEpochMs cutoff as runRecovery: only rows both created AND last alive
        // before this process booted are stale. A task created/updated during startup is safe.
        val count = taskSessionRepo.markStaleActiveTasksInterrupted(
            reason = reason,
            createdBeforeMs = bootEpochMs,
        )
        if (count > 0) {
            logSafe { Log.w(TAG, "recoverStaleTaskSessions: reconciled $count ghost task_sessions row(s)") }
        }
        count
    }.onFailure { logSafe { Log.w(TAG, "recoverStaleTaskSessions failed", it) } }
        .getOrDefault(0)

    companion object {
        // Channel importance is immutable once created — the recovery alert moved to a
        // new IMPORTANCE_HIGH channel id so an interrupted-run warning is a heads-up
        // (aligned with the scheduled-jobs channel upgrade).
        const val CHANNEL_ID = "rikkahub_agent_run_recovery_high"

        /** Fixed id so subsequent boots replace, not stack, the aggregate notification. */
        private const val AGGREGATE_NOTIF_ID = Int.MAX_VALUE - 101

        /**
         * One notification for the whole sweep, summarised by kind — never one per row.
         * Fixed notification id so a subsequent boot replaces the prior aggregate rather
         * than stacking them.
         */
        private fun postAggregateNotification(context: Context, stranded: List<AgentRun>) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            context.getString(R.string.agent_run_recovery_channel_name),
                            NotificationManager.IMPORTANCE_HIGH,
                        )
                    )
                }
                val byKind = stranded.groupingBy { AgentRunKind.fromWire(it.kind)?.wire ?: it.kind }
                    .eachCount()
                val breakdown = byKind.entries.joinToString(", ") { "${it.value} ${it.key}" }
                val title = if (stranded.size == 1) {
                    context.getString(R.string.agent_run_recovery_title_single)
                } else {
                    context.getString(R.string.agent_run_recovery_title_multiple, stranded.size)
                }
                val text = context.getString(R.string.agent_run_recovery_text, breakdown)
                val launchIntent = Intent(context, RouteActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    if (stranded.size == 1) {
                        val only = stranded.single()
                        val kind = AgentRunKind.fromWire(only.kind)
                        if (kind == AgentRunKind.Telegram ||
                            kind == AgentRunKind.SubAgent ||
                            kind == AgentRunKind.ExternalAutomation
                        ) {
                            runCatching { Uuid.parse(only.domainId) }.getOrNull()?.let { convId ->
                                putExtra("conversationId", convId.toString())
                            }
                        }
                    }
                }
                val contentIntent = PendingIntent.getActivity(
                    context,
                    AGGREGATE_NOTIF_ID,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setContentIntent(contentIntent)
                    .setAutoCancel(true)
                NotificationManagerCompat.from(context).notify(AGGREGATE_NOTIF_ID, builder.build())
            }.onFailure {
                // POST_NOTIFICATIONS not granted, or notifications restricted — non-fatal.
                logSafe { Log.w(TAG, "postAggregateNotification failed", it) }
            }
        }
    }
}

/**
 * Run a [android.util.Log] call inside a guard so JVM unit tests — where `android.util.Log`
 * is an unmocked stub that throws — don't crash before the code under test can return.
 * Mirrors `WorkflowActionRunner.logSafe`.
 */
private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
