package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Telegram
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.setting.scheduledjobs.summariseSchedule
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun SettingRoutinesPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val scheduledJobRepo: ScheduledJobRepository = koinInject()
    val cronJobScheduler: CronJobScheduler = koinInject()
    val workflowRepo: WorkflowRepository = koinInject()

    val jobs by scheduledJobRepo.observeAll()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val workflows by workflowRepo.observeAll()
        .collectAsStateWithLifecycle(initialValue = emptyList())

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_routines_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "automationPolicy") {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_routines_section_policy)) },
                ) {
                    item(
                        leadingContent = { Icon(HugeIcons.Clock02, null) },
                        headlineContent = { Text(stringResource(R.string.setting_routines_briefing_only_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_routines_briefing_only_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = settings.cronProactiveBriefingOnly,
                                onCheckedChange = { checked ->
                                    vm.updateSettings { latest ->
                                        latest.copy(cronProactiveBriefingOnly = checked)
                                    }
                                },
                            )
                        },
                    )
                }
            }

            item(key = "scheduledJobsSection") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.setting_routines_scheduled_jobs_header, jobs.size),
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TextButton(
                            onClick = { navController.navigate(Screen.SettingScheduledJobs) },
                        ) {
                            Text(stringResource(R.string.setting_routines_manage_all))
                        }
                    }

                    CardGroup {
                        if (jobs.isEmpty()) {
                            item(
                                onClick = { navController.navigate(Screen.SettingScheduledJobs) },
                                leadingContent = { Icon(HugeIcons.Clock02, null) },
                                headlineContent = { Text(stringResource(R.string.setting_routines_jobs_empty_title)) },
                                supportingContent = {
                                    Text(stringResource(R.string.setting_routines_jobs_empty_desc))
                                },
                            )
                        } else {
                            jobs.forEach { job ->
                                val scheduleText = summariseSchedule(context, job)
                                val isDirect = job.mode == "direct"
                                item(
                                    onClick = { navController.navigate(Screen.ScheduledJobDetail(job.id)) },
                                    leadingContent = { Icon(HugeIcons.Clock02, null) },
                                    headlineContent = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = job.name.ifBlank { job.id },
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            Tag(type = if (isDirect) TagType.INFO else TagType.DEFAULT) {
                                                Text(
                                                    if (isDirect) stringResource(R.string.setting_routines_mode_direct)
                                                    else "LLM"
                                                )
                                            }
                                        }
                                    },
                                    supportingContent = {
                                        Text(
                                            text = scheduleText,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    trailingContent = {
                                        Switch(
                                            checked = job.enabled,
                                            onCheckedChange = { enabled ->
                                                scope.launch(Dispatchers.IO) {
                                                    runCatching {
                                                        cronJobScheduler.setEnabled(job.id, enabled)
                                                    }.onFailure { err ->
                                                        withContext(Dispatchers.Main) {
                                                            toaster.show(
                                                                context.getString(
                                                                    R.string.setting_routines_toggle_failed,
                                                                    err.message.orEmpty(),
                                                                ),
                                                                type = ToastType.Error,
                                                            )
                                                        }
                                                    }
                                                }
                                            },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }

            item(key = "workflowsSection") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.setting_routines_workflows_header, workflows.size),
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TextButton(
                            onClick = { navController.navigate(Screen.SettingWorkflows) },
                        ) {
                            Text(stringResource(R.string.setting_routines_manage_all))
                        }
                    }

                    val defaultWorkflowDesc = stringResource(R.string.setting_routines_workflow_default_desc)
                    CardGroup {
                        if (workflows.isEmpty()) {
                            item(
                                onClick = { navController.navigate(Screen.SettingWorkflows) },
                                leadingContent = { Icon(HugeIcons.Connect, null) },
                                headlineContent = { Text(stringResource(R.string.setting_routines_workflows_empty_title)) },
                                supportingContent = {
                                    Text(stringResource(R.string.setting_routines_workflows_empty_desc))
                                },
                            )
                        } else {
                            workflows.forEach { loaded ->
                                val wf = loaded.entity
                                val desc = wf.description?.takeIf { it.isNotBlank() }
                                    ?: defaultWorkflowDesc
                                item(
                                    onClick = { navController.navigate(Screen.WorkflowDetail(wf.id)) },
                                    leadingContent = { Icon(HugeIcons.Connect, null) },
                                    headlineContent = {
                                        Text(
                                            text = wf.name.ifBlank { wf.id },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = desc,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    trailingContent = {
                                        Switch(
                                            checked = wf.enabled,
                                            onCheckedChange = { enabled ->
                                                scope.launch(Dispatchers.IO) {
                                                    runCatching {
                                                        workflowRepo.setEnabled(wf.id, enabled)
                                                    }.onFailure { err ->
                                                        withContext(Dispatchers.Main) {
                                                            toaster.show(
                                                                context.getString(
                                                                    R.string.setting_routines_toggle_failed,
                                                                    err.message.orEmpty(),
                                                                ),
                                                                type = ToastType.Error,
                                                            )
                                                        }
                                                    }
                                                }
                                            },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
