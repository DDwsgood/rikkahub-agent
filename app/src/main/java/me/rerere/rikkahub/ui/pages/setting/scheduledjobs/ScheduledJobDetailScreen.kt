package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.service.ScheduleRunDiagnosticsStore
import me.rerere.rikkahub.service.ScheduleRunTrace
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.base64Encode
import me.rerere.rikkahub.utils.formatRelativeAgo
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun ScheduledJobDetailScreen(
    jobId: String,
    vm: ScheduledJobsViewModel = koinViewModel(),
) {
    val nav = LocalNavController.current
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val diagnosticsStore: ScheduleRunDiagnosticsStore = koinInject()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val snackbarHostState = remember { SnackbarHostState() }

    // Live Room-backed subscriptions so active runs, retries, and stats update immediately
    // without requiring the user to leave and re-enter the detail screen.
    val observedJob by remember(jobId) { vm.observeJob(jobId) }
        .collectAsStateWithLifecycle(initialValue = null)
    var fallbackJob by remember(jobId) { mutableStateOf<ScheduledJobEntity?>(null) }
    val history by remember(jobId) { vm.observeHistory(jobId, limit = 20) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }
    var exactAlarmGranted by remember {
        mutableStateOf(PermissionHelper.canScheduleExactAlarms(ctx))
    }

    LaunchedEffect(jobId) {
        fallbackJob = vm.get(jobId)
    }

    DisposableEffect(lifecycleOwner, jobId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val nowGranted = PermissionHelper.canScheduleExactAlarms(ctx)
                if (nowGranted && !exactAlarmGranted) {
                    vm.reconcileSchedules()
                }
                exactAlarmGranted = nowGranted
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val traces by diagnosticsStore.tracesForJobFlow(jobId, limit = 12)
        .collectAsStateWithLifecycle(initialValue = emptyList())

    val current = observedJob ?: fallbackJob
    if (current == null) {
        Scaffold(
            topBar = {
                LargeFlexibleTopAppBar(
                    title = { Text(stringResource(R.string.setting_page_scheduled_jobs)) },
                    navigationIcon = { BackButton() },
                    colors = CustomColors.topBarColors,
                )
            },
            containerColor = CustomColors.topBarColors.containerColor,
        ) { padding ->
            Column(modifier = Modifier.padding(padding).fillMaxSize()) {
                Text(
                    text = stringResource(R.string.setting_page_scheduled_jobs_empty),
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    val isProtectedSystemJob = me.rerere.rikkahub.data.bot.isSystemProtectedScheduledJob(current.id)

    if (showEditDialog) {
        var editCron by remember(current.id, current.cronExpression) {
            mutableStateOf(current.cronExpression.orEmpty())
        }
        var editPrompt by remember(current.id, current.prompt) {
            mutableStateOf(current.prompt.orEmpty())
        }
        var editEnabled by remember(current.id, current.enabled) {
            mutableStateOf(current.enabled)
        }
        var editError by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { showEditDialog = false },
            title = { Text(stringResource(R.string.setting_page_scheduled_jobs_edit)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.setting_page_scheduled_jobs_enabled_label),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Switch(
                            checked = editEnabled,
                            onCheckedChange = { editEnabled = it },
                        )
                    }
                    if (current.scheduleType == "cron") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(3, 5, 7).forEach { days ->
                                val expr = "@every ${days}d"
                                FilterChip(
                                    selected = editCron.trim() == expr,
                                    onClick = {
                                        editCron = expr
                                        editError = null
                                    },
                                    label = {
                                        Text(stringResource(R.string.memory_curation_interval_days, days))
                                    },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = editCron,
                            onValueChange = {
                                editCron = it
                                editError = null
                            },
                            label = { Text(stringResource(R.string.setting_page_scheduled_jobs_section_schedule)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (current.mode == "llm") {
                        OutlinedTextField(
                            value = editPrompt,
                            onValueChange = { editPrompt = it },
                            label = { Text(stringResource(R.string.setting_page_scheduled_jobs_section_what_runs)) },
                            minLines = 4,
                            maxLines = 10,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    editError?.let { err ->
                        Text(
                            text = err,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val res = vm.updateJobConfig(
                            id = current.id,
                            cronExpression = editCron,
                            prompt = editPrompt,
                            enabled = editEnabled,
                        )
                        res.onSuccess {
                            showEditDialog = false
                            fallbackJob = vm.get(current.id)
                            snackbarHostState.showSnackbar(ctx.getString(R.string.common_save))
                        }.onFailure { err ->
                            editError = err.message ?: "Invalid configuration"
                        }
                    }
                }) {
                    Text(stringResource(R.string.common_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showEditDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (showDeleteConfirm && !isProtectedSystemJob) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.setting_page_scheduled_jobs_delete_confirm_title)) },
            text = { Text(stringResource(R.string.setting_page_scheduled_jobs_delete_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    vm.delete(current.id) { nav.popBackStack() }
                }) {
                    Text(
                        stringResource(R.string.setting_page_scheduled_jobs_delete_confirm_yes),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.setting_page_scheduled_jobs_delete_confirm_no))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(current.name) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        // Sticky bottom bar so Run-now / Edit / Delete stay reachable as history grows.
        bottomBar = {
            androidx.compose.material3.Surface(
                tonalElevation = 3.dp,
                color = CustomColors.topBarColors.containerColor,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    androidx.compose.material3.Button(onClick = {
                        scope.launch {
                            val outcome = vm.runNow(current.id)
                            val msgRes = when (outcome) {
                                ScheduledJobsViewModel.RunNowOutcome.Fired ->
                                    R.string.setting_page_scheduled_jobs_run_now_fired
                                ScheduledJobsViewModel.RunNowOutcome.Disabled ->
                                    R.string.setting_page_scheduled_jobs_run_now_disabled
                                ScheduledJobsViewModel.RunNowOutcome.NotFound ->
                                    R.string.setting_page_scheduled_jobs_run_now_not_found
                            }
                            snackbarHostState.showSnackbar(ctx.getString(msgRes))
                        }
                    }) {
                        Text(stringResource(R.string.setting_page_scheduled_jobs_run_now))
                    }
                    TextButton(onClick = { showEditDialog = true }) {
                        Text(stringResource(R.string.setting_page_scheduled_jobs_edit))
                    }
                    if (!isProtectedSystemJob) {
                        TextButton(onClick = { showDeleteConfirm = true }) {
                            Text(
                                stringResource(R.string.setting_page_scheduled_jobs_delete),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            current.description?.takeIf { it.isNotBlank() }?.let { desc ->
                item {
                    SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_description))
                    Text(desc, style = MaterialTheme.typography.bodyMedium)
                }
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_schedule))
                Text(summariseSchedule(ctx, current))
                Text(
                    backendStrategyText(current.mode, exactAlarmGranted),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!exactAlarmGranted) {
                    TextButton(
                        onClick = {
                            ctx.startActivity(PermissionHelper.exactAlarmAccessIntent(ctx))
                        },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                    ) {
                        Text(
                            stringResource(R.string.setting_page_scheduled_jobs_exact_permission_grant),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                current.timezone?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        stringResource(R.string.setting_page_scheduled_jobs_schedule_tz, it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                current.startAtUnixMs?.let {
                    Text(
                        stringResource(R.string.setting_page_scheduled_jobs_schedule_starts, formatAbsoluteForDetail(it)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                current.endAtUnixMs?.let {
                    Text(
                        stringResource(R.string.setting_page_scheduled_jobs_schedule_ends, formatAbsoluteForDetail(it)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_what_runs))
                Text(modeLabel(ctx, current))
                if (current.mode == "llm") {
                    current.prompt?.takeIf { it.isNotBlank() }?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    RoundedCornerShape(8.dp),
                                )
                                .padding(8.dp),
                        )
                    }
                } else {
                    val actions = remember(current.actionsJson) { parseActions(current.actionsJson) }
                    if (actions.isEmpty()) {
                        Text(
                            stringResource(R.string.setting_page_scheduled_jobs_no_actions),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 6.dp),
                        ) {
                            actions.forEachIndexed { idx, a -> ActionRow(idx + 1, a) }
                        }
                    }
                }
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_stats))
                StatsBlock(current)
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_diagnostics))
                if (traces.isEmpty()) {
                    Text(
                        stringResource(R.string.setting_page_scheduled_jobs_diag_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (trace in traces) {
                            DiagnosticTraceCard(trace)
                        }
                    }
                }
            }
            item {
                SectionHeader(stringResource(R.string.setting_page_scheduled_jobs_section_history))
                if (history.isEmpty()) {
                    Text(stringResource(R.string.setting_page_scheduled_jobs_history_empty))
                } else {
                    val rel = relativeStrings()
                    val nowMs by rememberTickingNowMs()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (r in history) {
                            val ago = formatRelativeAgo(r.startedAtMs, nowMs, rel)
                            val line = "$ago — ${r.outcome}" +
                                (r.errorMessage?.let { " — ${it.take(60)}" } ?: "")
                            Text(line, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            item {
                // Honest-degradation hint — OEM power saving can still delay or drop fires.
                Text(
                    text = stringResource(R.string.setting_page_scheduled_jobs_reliability_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { nav.navigate(Screen.SettingReliability) },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                ) {
                    Text(
                        stringResource(R.string.setting_page_reliability_open),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            // Run now / Edit / Delete moved to the Scaffold's bottomBar so they stay
            // pinned and visible regardless of how long the history grows.
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

private data class ParsedAction(val tool: String, val argsBlock: String)

/**
 * Parse the actions JSON the LLM stored. We don't ship the LLM's WorkflowAction model
 * here — the cron-jobs side stores raw JSON — so we render it best-effort: tool name on
 * the header line, args dump in a "show args" expand.
 */
private fun parseActions(actionsJson: String?): List<ParsedAction> {
    if (actionsJson.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = Json.parseToJsonElement(actionsJson) as? JsonArray ?: return emptyList()
        arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val tool = obj["tool"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val args = obj["args"]?.toString().orEmpty()
            ParsedAction(tool, args)
        }
    }.getOrDefault(emptyList())
}

@Composable
private fun ActionRow(index: Int, action: ParsedAction) {
    var expanded by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant,
                RoundedCornerShape(8.dp),
            )
            .padding(8.dp),
    ) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("$index. ", style = MaterialTheme.typography.bodyMedium)
            Text(
                action.tool,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            )
        }
        if (action.argsBlock.isNotBlank() && action.argsBlock != "{}") {
            val expandActionLabel = if (expanded) stringResource(R.string.code_block_collapse) else stringResource(R.string.code_block_expand)
            TextButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                modifier = Modifier.semantics {
                    contentDescription = "$index. ${action.tool} ($expandActionLabel)"
                }
            ) {
                Text(
                    if (expanded) stringResource(R.string.setting_page_scheduled_jobs_hide_args)
                    else stringResource(R.string.setting_page_scheduled_jobs_show_args),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (expanded) {
                Text(
                    action.argsBlock,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun StatsBlock(job: ScheduledJobEntity) {
    val rel = relativeStrings()
    val nowMs by rememberTickingNowMs()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val lastRun = job.lastRunAtMs?.let {
            stringResource(
                R.string.setting_page_scheduled_jobs_stat_last_run,
                formatRelativeAgo(it, nowMs, rel),
            )
        } ?: stringResource(R.string.setting_page_scheduled_jobs_stat_last_run_never)
        Text(lastRun, style = MaterialTheme.typography.bodySmall)

        val nextRun = job.nextRunAtMs?.let {
            stringResource(
                R.string.setting_page_scheduled_jobs_stat_next_run,
                formatAbsoluteForDetail(it),
            )
        } ?: stringResource(R.string.setting_page_scheduled_jobs_stat_next_run_unscheduled)
        Text(nextRun, style = MaterialTheme.typography.bodySmall)

        val runs = job.maxRuns?.let {
            stringResource(R.string.setting_page_scheduled_jobs_stat_runs_capped, job.runsSoFar, it)
        } ?: stringResource(R.string.setting_page_scheduled_jobs_stat_runs, job.runsSoFar)
        Text(runs, style = MaterialTheme.typography.bodySmall)

        if (job.scheduleType == "cron") {
            Text(
                stringResource(R.string.setting_page_scheduled_jobs_stat_catchup, job.catchup),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun DiagnosticTraceCard(trace: ScheduleRunTrace) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant,
                RoundedCornerShape(8.dp),
            )
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = stringResource(
                R.string.setting_page_scheduled_jobs_diag_source_line,
                trace.triggerSource,
                trace.outcome,
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = stringResource(
                R.string.setting_page_scheduled_jobs_diag_stage_planned,
                formatAbsoluteForDetail(trace.scheduledAtMs),
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        val alarmMs = trace.alarmReceivedAtMs
        if (alarmMs != null) {
            Text(
                text = stringResource(
                    R.string.setting_page_scheduled_jobs_diag_stage_alarm,
                    formatAbsoluteForDetail(alarmMs),
                    formatLatencyMs(trace.alarmDeliveryDelayMs ?: 0L),
                ),
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            Text(
                text = stringResource(R.string.setting_page_scheduled_jobs_diag_stage_alarm_none),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(
                R.string.setting_page_scheduled_jobs_diag_stage_worker,
                formatAbsoluteForDetail(trace.workerStartedAtMs),
                formatLatencyMs(trace.workerStartDelayMs),
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        val fgsLabel = trace.foregroundAtMs?.let { ts ->
            "${trace.foregroundResult} (${formatAbsoluteForDetail(ts)})"
        } ?: trace.foregroundResult
        Text(
            text = stringResource(
                R.string.setting_page_scheduled_jobs_diag_stage_fgs,
                fgsLabel,
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        val durationLabel = trace.effectiveExecutionDurationMs?.let { formatDurationMs(it) } ?: "—"
        val deliveryLabel = buildString {
            append(trace.deliveryResult ?: "local")
            trace.deliveryDurationMs?.let { d -> append(" (${formatDurationMs(d)})") }
        }
        Text(
            text = stringResource(
                R.string.setting_page_scheduled_jobs_diag_stage_finish,
                durationLabel,
                deliveryLabel,
            ),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

private fun formatLatencyMs(deltaMs: Long): String {
    val sign = if (deltaMs >= 0L) "+" else "-"
    val abs = kotlin.math.abs(deltaMs)
    return when {
        abs < 1_000L -> "$sign${abs}ms"
        abs < 60_000L -> "$sign${"%.1f".format(abs / 1000.0)}s"
        else -> "$sign${abs / 60_000L}m ${(abs % 60_000L) / 1000L}s"
    }
}

private fun formatDurationMs(ms: Long): String = when {
    ms < 1_000L -> "${ms}ms"
    ms < 60_000L -> "${"%.1f".format(ms / 1000.0)}s"
    else -> "${ms / 60_000L}m ${(ms % 60_000L) / 1000L}s"
}
