package me.rerere.rikkahub.ui.pages.setting

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiMagic
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.Book01
import me.rerere.hugeicons.stroke.Bookshelf01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.Clapping01
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Console
import me.rerere.hugeicons.stroke.Database02
import me.rerere.hugeicons.stroke.Developer
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.ImageUpload
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.Megaphone01
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.ServerStack01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.hugeicons.stroke.ShieldEnergy
import me.rerere.hugeicons.stroke.Sun01
import me.rerere.hugeicons.stroke.Telegram
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.WavingHand01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.datastore.isNotConfigured
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.Select
import me.rerere.rikkahub.ui.components.ui.icons.DiscordIcon
import me.rerere.rikkahub.ui.components.ui.icons.TencentQQIcon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.rememberColorMode
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.joinQQGroup
import me.rerere.rikkahub.utils.navigateToMainBot
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun SettingPage(vm: SettingVM = koinViewModel()) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val navController = LocalNavController.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val filesManager: FilesManager = koinInject()
    val toolApprovalPrefs: ToolApprovalPreferences = koinInject()
    val permissionMode by toolApprovalPrefs.permissionModeFlow
        .collectAsStateWithLifecycle(initialValue = ChatPermissionMode.AUTO_REVIEW)

    val trustModeLabel = when (permissionMode) {
        ChatPermissionMode.AUTO_REVIEW -> "智能托管"
        ChatPermissionMode.MANUAL -> "逐步确认"
        ChatPermissionMode.FULL_ACCESS -> "完全放行"
    }

    if (settings.launchCount > 100 && (settings.launchCount - settings.sponsorAlertDismissedAt) >= 50) {
        AlertDialog(
            onDismissRequest = {
                vm.updateSettings { it.copy(sponsorAlertDismissedAt = it.launchCount) }
            },
            icon = { Icon(HugeIcons.WavingHand01, null) },
            title = { Text(stringResource(R.string.setting_page_sponsor_alert_title)) },
            text = { Text(stringResource(R.string.setting_page_sponsor_alert_desc)) },
            confirmButton = {
                Button(onClick = {
                    vm.updateSettings { it.copy(sponsorAlertDismissedAt = it.launchCount) }
                    navController.navigate(Screen.SettingDonate)
                }) {
                    Text(stringResource(R.string.setting_page_sponsor_alert_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    vm.updateSettings { it.copy(sponsorAlertDismissedAt = it.launchCount) }
                }) {
                    Text(stringResource(R.string.setting_page_sponsor_alert_dismiss))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(text = stringResource(R.string.settings))
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    IconButton(
                        onClick = {
                            navController.navigate(Screen.SettingsSearch)
                        }
                    ) {
                        Icon(HugeIcons.GlobalSearch, stringResource(R.string.accessibility_search))
                    }
                    if (settings.developerMode) {
                        IconButton(
                            onClick = {
                                navController.navigate(Screen.Developer)
                            }
                        ) {
                            Icon(HugeIcons.Developer, stringResource(R.string.accessibility_developer_options))
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor
    ) { innerPadding ->
        // NOTE: SettingsSearchIndex.kt keeps a hand-written mirror of the rows below for the
        // settings search page. Add/remove/rename a row here -> update that file too.
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (settings.isNotConfigured()) {
                item(key = "providerWarning") {
                    ProviderConfigWarningCard(navController)
                }
            }

            item(key = "aiAppSetup") {
                AiAppSetupCard(
                    botName = settings.botName.trim().ifEmpty { "Rikka" },
                    onOpen = { navigateToMainBot(navController) },
                )
            }

            // Group 1 — 我的 Bot
            item(key = "groupMyBot") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text("我的 Bot") },
                ) {
                    item(
                        onClick = { navController.navigate(Screen.SettingBotProfile) },
                        leadingContent = { Icon(HugeIcons.LookTop, null) },
                        headlineContent = { Text("Bot 档案与人设") },
                        supportingContent = {
                            val displayName = settings.botName.trim().ifEmpty { "Rikka" }
                            Text("$displayName · SOUL.md 人设、头像与统一记忆入口")
                        },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingModels) },
                        leadingContent = { Icon(HugeIcons.AiMagic, null) },
                        headlineContent = { Text("模型与推理") },
                        supportingContent = { Text("三档模型池（主脑 / 快速 / 深度）、4 层无感压缩与提示词") },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingProvider) },
                        leadingContent = { Icon(HugeIcons.Brain02, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_providers)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_providers_desc)) },
                    )
                    item(
                        onClick = {
                            navController.navigate(Screen.AssistantMemory(settings.assistantId.toString()))
                        },
                        leadingContent = { Icon(HugeIcons.Book01, null) },
                        headlineContent = { Text("记忆与知识") },
                        supportingContent = { Text("统一 L1 四分类长期笔记（偏好 / 项目 / 例行 / 决策）") },
                    )
                }
            }

            // Group 2 — 能力与安全
            item(key = "groupCapabilitiesSecurity") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text("能力与安全") },
                ) {
                    item(
                        onClick = { navController.navigate(Screen.SettingCapabilities) },
                        leadingContent = { Icon(HugeIcons.Shield01, null) },
                        headlineContent = { Text("能力包与系统权限") },
                        supportingContent = {
                            Text(
                                "5 大能力包开关（已开启 ${settings.enabledCapabilityPacks.size}/${CapabilityPack.entries.size}）与系统权限引导"
                            )
                        },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingToolApprovals) },
                        leadingContent = { Icon(HugeIcons.Tick01, null) },
                        headlineContent = { Text("信任模式与审批") },
                        supportingContent = { Text("当前：$trustModeLabel · 智能托管 / 逐步确认 / 完全放行") },
                    )
                    item(
                        onClick = { navController.navigate(Screen.Workspaces) },
                        leadingContent = { Icon(HugeIcons.Console, null) },
                        headlineContent = { Text("Workspace 与环境") },
                        supportingContent = { Text("PRoot 底座、沙箱文件与 SDCard 挂载") },
                    )
                    item(
                        onClick = { navController.navigate(Screen.Extensions) },
                        leadingContent = { Icon(HugeIcons.Package, null) },
                        headlineContent = { Text("扩展与连接") },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Skills、快捷消息、世界书、MCP 服务与联网搜索")
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    AssistChip(
                                        onClick = { navController.navigate(Screen.SettingMcp) },
                                        label = { Text("MCP 服务") },
                                    )
                                    AssistChip(
                                        onClick = { navController.navigate(Screen.SettingSearch) },
                                        label = { Text("联网搜索") },
                                    )
                                }
                            }
                        },
                    )
                }
            }

            // Group 3 — 自动化与通道
            item(key = "groupAutomationChannels") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text("自动化与通道") },
                ) {
                    item(
                        onClick = { navController.navigate(Screen.SettingSubAgents) },
                        leadingContent = { Icon(HugeIcons.Robot01, null) },
                        headlineContent = { Text("任务模板与限额") },
                        supportingContent = { Text("模板能力包、模型档位、交付模式与并发步数限额") },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingRoutines) },
                        leadingContent = { Icon(HugeIcons.Clock02, null) },
                        headlineContent = { Text("例行与工作流") },
                        supportingContent = { Text("定时任务与事件驱动工作流统一面板") },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingTelegram) },
                        leadingContent = { Icon(HugeIcons.Telegram, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_telegram)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_telegram_desc)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingWeb) },
                        leadingContent = { Icon(HugeIcons.ServerStack01, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_web_server)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_web_server_desc)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingSpeech) },
                        leadingContent = { Icon(HugeIcons.Megaphone01, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_tts_service)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_tts_service_desc)) },
                    )
                }
            }

            // Group 4 — 外观与系统
            item(key = "groupAppearanceSystem") {
                var colorMode by rememberColorMode()
                val selectedColorModeText = when (colorMode) {
                    ColorMode.SYSTEM -> stringResource(R.string.setting_page_color_mode_system)
                    ColorMode.LIGHT -> stringResource(R.string.setting_page_color_mode_light)
                    ColorMode.DARK -> stringResource(R.string.setting_page_color_mode_dark)
                }
                val storageState by produceState(-1 to 0L) {
                    value = filesManager.countChatFiles()
                }
                val context = LocalContext.current
                val shareText = stringResource(R.string.setting_page_share_text)
                val share = stringResource(R.string.setting_page_share)
                val noShareApp = stringResource(R.string.setting_page_no_share_app)

                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text("外观与系统") },
                ) {
                    item(
                        leadingContent = { Icon(HugeIcons.Sun01, null) },
                        trailingContent = {
                            Select(
                                options = ColorMode.entries,
                                selectedOption = colorMode,
                                onOptionSelected = {
                                    colorMode = it
                                    navController.navigate(Screen.Setting) {
                                        popUpTo(Screen.Setting) {
                                            inclusive = true
                                        }
                                    }
                                },
                                optionToString = {
                                    when (it) {
                                        ColorMode.SYSTEM -> stringResource(R.string.setting_page_color_mode_system)
                                        ColorMode.LIGHT -> stringResource(R.string.setting_page_color_mode_light)
                                        ColorMode.DARK -> stringResource(R.string.setting_page_color_mode_dark)
                                    }
                                },
                                modifier = Modifier.width(150.dp)
                            )
                        },
                        headlineContent = { Text(stringResource(R.string.setting_page_color_mode)) },
                        supportingContent = { Text(selectedColorModeText) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingPreferences) },
                        leadingContent = { Icon(HugeIcons.Settings03, null) },
                        headlineContent = { Text("外观与交互") },
                        supportingContent = { Text(stringResource(R.string.setting_page_preferences_desc)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.Backup) },
                        leadingContent = { Icon(HugeIcons.Database02, null) },
                        headlineContent = { Text("备份与恢复") },
                        supportingContent = { Text(stringResource(R.string.setting_page_data_backup_desc)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingFiles) },
                        leadingContent = { Icon(HugeIcons.ImageUpload, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_chat_storage)) },
                        supportingContent = {
                            if (storageState.first == -1) {
                                Text(stringResource(R.string.calculating))
                            } else {
                                Text(
                                    stringResource(
                                        R.string.setting_page_chat_storage_desc,
                                        storageState.first,
                                        storageState.second / 1024 / 1024.0
                                    )
                                )
                            }
                        },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingDoctor) },
                        leadingContent = { Icon(HugeIcons.ShieldEnergy, null) },
                        headlineContent = { Text("体检与保活") },
                        supportingContent = { Text("运行诊断 · 后台保活 · 权限清单 · 无障碍 · 通知监听") },
                    )
                    item(
                        onClick = { navController.navigate(Screen.Log) },
                        leadingContent = { Icon(HugeIcons.Bookshelf01, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_request_logs)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_request_logs_desc)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingAbout) },
                        leadingContent = { Icon(HugeIcons.Clapping01, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_about)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_about_desc)) },
                        trailingContent = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                var showQQGroupSheet by remember { mutableStateOf(false) }
                                IconButton(
                                    onClick = { showQQGroupSheet = true }
                                ) {
                                    Icon(
                                        imageVector = TencentQQIcon,
                                        contentDescription = stringResource(R.string.accessibility_qq),
                                        tint = MaterialTheme.colorScheme.secondary
                                    )
                                }
                                if (showQQGroupSheet) {
                                    QQGroupBottomSheet(
                                        onDismiss = { showQQGroupSheet = false }
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        context.openUrl("https://discord.gg/9weBqxe5c4")
                                    }
                                ) {
                                    Icon(
                                        imageVector = DiscordIcon,
                                        contentDescription = stringResource(R.string.accessibility_discord),
                                        tint = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                        },
                    )
                    item(
                        onClick = {
                            val docUrl = if (java.util.Locale.getDefault().language == "zh") {
                                "https://docs.rikka-ai.com/zh/introduction"
                            } else {
                                "https://docs.rikka-ai.com/introduction"
                            }
                            context.openUrl(docUrl)
                        },
                        leadingContent = { Icon(HugeIcons.Book01, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_documentation)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_documentation_desc)) },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingDonate) },
                        leadingContent = { Icon(HugeIcons.InLove, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_donate)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_donate_desc)) },
                    )
                    item(
                        onClick = {
                            val intent = Intent(Intent.ACTION_SEND)
                            intent.type = "text/plain"
                            intent.putExtra(Intent.EXTRA_TEXT, shareText)
                            try {
                                context.startActivity(Intent.createChooser(intent, share))
                            } catch (e: ActivityNotFoundException) {
                                Toast.makeText(context, noShareApp, Toast.LENGTH_SHORT).show()
                            }
                        },
                        leadingContent = { Icon(HugeIcons.Share04, null) },
                        headlineContent = { Text(stringResource(R.string.setting_page_share)) },
                        supportingContent = { Text(stringResource(R.string.setting_page_share_desc)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AiAppSetupCard(
    botName: String,
    onOpen: () -> Unit,
) {
    Card(
        onClick = onOpen,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.AiMagic,
                    contentDescription = null,
                )
                Text(
                    text = "用对话直接配置 $botName",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Text(
                text = "直接回到主 Bot 线程，用自然语言配置人设、模型档位、能力包、例行任务、工作流和外观偏好",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(onClick = onOpen) {
                    Text("对话配置")
                }
            }
        }
    }
}

@Composable
private fun ProviderConfigWarningCard(navController: Navigator) {
    Card(
        modifier = Modifier.padding(8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            horizontalAlignment = Alignment.End
        ) {
            ListItem(
                supportingContent = {
                    Text(stringResource(R.string.setting_page_config_api_desc))
                },
                leadingContent = {
                    Icon(HugeIcons.Alert01, null)
                },
                colors = ListItemDefaults.colors(
                    containerColor = Color.Transparent
                )
            ) {
                Text(stringResource(R.string.setting_page_config_api_title))
            }

            TextButton(
                onClick = {
                    navController.navigate(Screen.SettingProvider)
                }
            ) {
                Text(stringResource(R.string.setting_page_config))
            }
        }
    }
}

private data class QQGroup(
    @StringRes val nameRes: Int,
    val key: String,
)

private val QQ_GROUPS = listOf(
    QQGroup(R.string.setting_page_qq_group_1, "4POE46u9e_zoy1TkNfWdCvueR9CKFJdk"),
    QQGroup(R.string.setting_page_qq_group_2, "Qsm0whzbPsm1UyNpR683ulLyMZ2Pqrw0"),
    QQGroup(R.string.setting_page_qq_group_3, "Qc9oP-9tXioZeQEvEvI2_owWtBAIx3lS"),
)

@Composable
private fun QQGroupBottomSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            QQ_GROUPS.forEach { group ->
                ListItem(
                    headlineContent = { Text(stringResource(group.nameRes)) },
                    leadingContent = {
                        Icon(
                            imageVector = TencentQQIcon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary
                        )
                    },
                    modifier = Modifier.clickable {
                        context.joinQQGroup(group.key)
                        onDismiss()
                    },
                )
            }
        }
    }
}
