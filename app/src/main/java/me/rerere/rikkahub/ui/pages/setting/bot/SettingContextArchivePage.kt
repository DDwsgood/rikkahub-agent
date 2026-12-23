package me.rerere.rikkahub.ui.pages.setting.bot

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.SYSTEM_MEMORY_CURATION_JOB_ID
import me.rerere.rikkahub.data.model.ContextArchiveSettings
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.setting.SettingVM
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/**
 * Main Bot context housekeeping: when finished turns stop being sent verbatim, plus the periodic
 * job that summarizes recent tasks. Archived turns are never deleted from the database.
 */
@Composable
fun SettingContextArchivePage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val archive = settings.contextArchive
    val navController = LocalNavController.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var numberField by remember { mutableStateOf<ArchiveNumberField?>(null) }
    var showCutoffDialog by remember { mutableStateOf(false) }

    // Edits apply to the latest settings value so two quick changes cannot drop one of them.
    fun update(transform: (ContextArchiveSettings) -> ContextArchiveSettings) {
        vm.updateSettings { latest ->
            latest.copy(contextArchive = transform(latest.contextArchive).normalized())
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.context_archive_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "intro") {
                Text(
                    text = stringResource(R.string.context_archive_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            item(key = "idle") {
                CardGroup(title = { Text(stringResource(R.string.context_archive_section_idle)) }) {
                    item(
                        headlineContent = { Text(stringResource(R.string.context_archive_idle_enabled)) },
                        supportingContent = {
                            Text(stringResource(R.string.context_archive_idle_enabled_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = archive.idleEnabled,
                                onCheckedChange = { checked -> update { it.copy(idleEnabled = checked) } },
                            )
                        },
                    )
                    numberFieldItem(ArchiveNumberField.IdleMinutes, archive) { numberField = it }
                    numberFieldItem(ArchiveNumberField.IdleMinTokensK, archive) { numberField = it }
                    numberFieldItem(ArchiveNumberField.IdleKeepTurns, archive) { numberField = it }
                }
            }

            item(key = "overnight") {
                CardGroup(title = { Text(stringResource(R.string.context_archive_section_overnight)) }) {
                    item(
                        headlineContent = { Text(stringResource(R.string.context_archive_overnight_enabled)) },
                        supportingContent = {
                            Text(stringResource(R.string.context_archive_overnight_enabled_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = archive.overnightEnabled,
                                onCheckedChange = { checked -> update { it.copy(overnightEnabled = checked) } },
                            )
                        },
                    )
                    item(
                        headlineContent = {
                            Text(
                                text = stringResource(R.string.context_archive_day_cutoff),
                                color = archiveValueColor(archive.overnightEnabled),
                            )
                        },
                        supportingContent = {
                            Text(
                                text = stringResource(R.string.context_archive_day_cutoff_desc),
                                color = archiveValueColor(archive.overnightEnabled),
                            )
                        },
                        trailingContent = {
                            Text(
                                text = formatDayCutoff(archive.dayCutoffMinutes),
                                color = archiveValueColor(archive.overnightEnabled),
                            )
                        },
                        onClick = if (archive.overnightEnabled) {
                            { showCutoffDialog = true }
                        } else {
                            null
                        },
                    )
                    numberFieldItem(ArchiveNumberField.LogDays, archive) { numberField = it }
                }
            }

            item(key = "summary") {
                CardGroup(title = { Text(stringResource(R.string.context_archive_section_summary)) }) {
                    numberFieldItem(ArchiveNumberField.TaskSummaryDays, archive) { numberField = it }
                    item(
                        headlineContent = { Text(stringResource(R.string.context_archive_open_curation_job)) },
                        supportingContent = {
                            Text(stringResource(R.string.context_archive_summary_job_explain))
                        },
                        onClick = {
                            navController.navigate(Screen.ScheduledJobDetail(SYSTEM_MEMORY_CURATION_JOB_ID))
                        },
                    )
                }
            }
        }
    }

    numberField?.let { field ->
        ArchiveNumberDialog(
            title = stringResource(field.titleRes),
            initialValue = field.valueOf(archive),
            range = field.range,
            onDismiss = { numberField = null },
            onConfirm = { value ->
                numberField = null
                update { field.write(it, value) }
            },
        )
    }

    if (showCutoffDialog) {
        DayCutoffDialog(
            initialMinutes = archive.dayCutoffMinutes,
            onDismiss = { showCutoffDialog = false },
            onConfirm = { minutes ->
                showCutoffDialog = false
                update { it.copy(dayCutoffMinutes = minutes) }
            },
        )
    }
}

/** Numeric archive values edited in a dialog and validated against the settings range. */
private enum class ArchiveNumberField(
    @param:StringRes val titleRes: Int,
    @param:StringRes val valueRes: Int,
    val range: IntRange,
    val valueOf: (ContextArchiveSettings) -> Int,
    val isEnabled: (ContextArchiveSettings) -> Boolean,
    val write: (ContextArchiveSettings, Int) -> ContextArchiveSettings,
) {
    IdleMinutes(
        titleRes = R.string.context_archive_idle_minutes,
        valueRes = R.string.context_archive_value_minutes,
        range = ContextArchiveSettings.IDLE_MINUTES_RANGE,
        valueOf = { it.idleMinutes },
        isEnabled = { it.idleEnabled },
        write = { settings, value -> settings.copy(idleMinutes = value) },
    ),
    IdleMinTokensK(
        titleRes = R.string.context_archive_idle_min_tokens,
        valueRes = R.string.context_archive_value_tokens_k,
        range = ContextArchiveSettings.IDLE_MIN_TOKENS_K_RANGE,
        valueOf = { it.idleMinTokensK },
        isEnabled = { it.idleEnabled },
        write = { settings, value -> settings.copy(idleMinTokensK = value) },
    ),
    IdleKeepTurns(
        titleRes = R.string.context_archive_idle_keep_turns,
        valueRes = R.string.context_archive_value_turns,
        range = ContextArchiveSettings.IDLE_KEEP_TURNS_RANGE,
        valueOf = { it.idleKeepTurns },
        isEnabled = { it.idleEnabled },
        write = { settings, value -> settings.copy(idleKeepTurns = value) },
    ),
    LogDays(
        titleRes = R.string.context_archive_log_days,
        valueRes = R.string.context_archive_value_days,
        range = ContextArchiveSettings.LOG_DAYS_RANGE,
        valueOf = { it.logDays },
        // Idle and manual archives use the same log window.
        isEnabled = { true },
        write = { settings, value -> settings.copy(logDays = value) },
    ),
    TaskSummaryDays(
        titleRes = R.string.context_archive_summary_days,
        valueRes = R.string.context_archive_value_days,
        range = ContextArchiveSettings.TASK_SUMMARY_DAYS_RANGE,
        valueOf = { it.taskSummaryDays },
        isEnabled = { true },
        write = { settings, value -> settings.copy(taskSummaryDays = value) },
    ),
}

private fun CardGroupScope.numberFieldItem(
    field: ArchiveNumberField,
    archive: ContextArchiveSettings,
    onClick: (ArchiveNumberField) -> Unit,
) {
    val enabled = field.isEnabled(archive)
    item(
        headlineContent = {
            Text(
                text = stringResource(field.titleRes),
                color = archiveValueColor(enabled),
            )
        },
        supportingContent = {
            Text(
                text = stringResource(R.string.context_archive_dialog_range, field.range.first, field.range.last),
                color = archiveValueColor(enabled),
            )
        },
        trailingContent = {
            Text(
                text = stringResource(field.valueRes, field.valueOf(archive)),
                color = archiveValueColor(enabled),
            )
        },
        onClick = if (enabled) {
            { onClick(field) }
        } else {
            null
        },
    )
}

/** Material disabled content alpha, so switched-off sections still show their values. */
@Composable
private fun archiveValueColor(enabled: Boolean): Color =
    if (enabled) Color.Unspecified else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)

private fun formatDayCutoff(minutes: Int): String =
    "%02d:%02d".format(minutes / 60, minutes % 60)

@Composable
private fun ArchiveNumberDialog(
    title: String,
    initialValue: Int,
    range: IntRange,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var input by remember { mutableStateOf(initialValue.toString()) }
    val parsed = input.toIntOrNull()?.takeIf { it in range }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            TextField(
                value = input,
                onValueChange = { input = it },
                label = { Text(stringResource(R.string.context_archive_dialog_value)) },
                supportingText = {
                    Text(stringResource(R.string.context_archive_dialog_range, range.first, range.last))
                },
                isError = input.isNotEmpty() && parsed == null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        },
        confirmButton = {
            TextButton(enabled = parsed != null, onClick = { parsed?.let(onConfirm) }) {
                Text(stringResource(R.string.assistant_page_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.assistant_page_cancel)) }
        },
    )
}

@Composable
private fun DayCutoffDialog(
    initialMinutes: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var hour by remember { mutableStateOf((initialMinutes / 60).toString()) }
    var minute by remember { mutableStateOf((initialMinutes % 60).toString()) }
    val hourValue = hour.toIntOrNull()?.takeIf { it in 0..23 }
    val minuteValue = minute.toIntOrNull()?.takeIf { it in 0..59 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.context_archive_day_cutoff)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.context_archive_day_cutoff_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextField(
                    value = hour,
                    onValueChange = { hour = it },
                    label = { Text(stringResource(R.string.context_archive_hour)) },
                    isError = hour.isNotEmpty() && hourValue == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                TextField(
                    value = minute,
                    onValueChange = { minute = it },
                    label = { Text(stringResource(R.string.context_archive_minute)) },
                    isError = minute.isNotEmpty() && minuteValue == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        },
        confirmButton = {
            val total = hourValue?.let { h -> minuteValue?.let { m -> h * 60 + m } }
            TextButton(enabled = total != null, onClick = { total?.let(onConfirm) }) {
                Text(stringResource(R.string.assistant_page_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.assistant_page_cancel)) }
        },
    )
}
