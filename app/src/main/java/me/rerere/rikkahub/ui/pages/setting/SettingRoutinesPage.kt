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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Telegram
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.context.LocalNavController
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
                title = { Text("例行与工作流") },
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
                    title = { Text("统一自动化策略") },
                ) {
                    item(
                        leadingContent = { Icon(HugeIcons.Clock02, null) },
                        headlineContent = { Text("例行任务静默归档，仅重要结果主动简报") },
                        supportingContent = {
                            Text("开启后，定时任务默认静默记录到后台任务流，仅在出现异常或重要变化时向主会话发送简报")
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
                    item(
                        leadingContent = { Icon(HugeIcons.Telegram, null) },
                        headlineContent = { Text("Telegram 直连主会话统一线程") },
                        supportingContent = {
                            Text("开启后，白名单内的 Telegram 消息汇入主会话共享上下文；手机端本地对话不会自动推送到 Telegram，关闭后立即解绑")
                        },
                        trailingContent = {
                            Switch(
                                checked = settings.telegramUnifiedMainThread,
                                onCheckedChange = { checked ->
                                    vm.updateSettings { latest ->
                                        latest.copy(telegramUnifiedMainThread = checked)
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
                            text = "定时任务 (${jobs.size})",
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TextButton(
                            onClick = { navController.navigate(Screen.SettingScheduledJobs) },
                        ) {
                            Text("管理全部")
                        }
                    }

                    CardGroup {
                        if (jobs.isEmpty()) {
                            item(
                                onClick = { navController.navigate(Screen.SettingScheduledJobs) },
                                leadingContent = { Icon(HugeIcons.Clock02, null) },
                                headlineContent = { Text("暂无定时任务") },
                                supportingContent = {
                                    Text("可以直接在主对话中告诉 Bot 创建每日简报、定时检查或一次性提醒，或点此查看调度与保活设置")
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
                                                Text(if (isDirect) "直连" else "LLM")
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
                            text = "事件工作流 (${workflows.size})",
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TextButton(
                            onClick = { navController.navigate(Screen.SettingWorkflows) },
                        ) {
                            Text("管理全部")
                        }
                    }

                    CardGroup {
                        if (workflows.isEmpty()) {
                            item(
                                onClick = { navController.navigate(Screen.SettingWorkflows) },
                                leadingContent = { Icon(HugeIcons.Connect, null) },
                                headlineContent = { Text("暂无事件工作流") },
                                supportingContent = {
                                    Text("事件工作流可响应通知、充电、网络或应用状态自动触发，点此进入工作流管理页")
                                },
                            )
                        } else {
                            workflows.forEach { loaded ->
                                val wf = loaded.entity
                                val desc = wf.description?.takeIf { it.isNotBlank() }
                                    ?: "事件触发自动化工作流"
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
