package me.rerere.rikkahub.ui.pages.setting

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Console
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.hugeicons.stroke.ShieldEnergy
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

private data class CapabilityReadinessSnapshot(
    val hasAllFilesAccess: Boolean,
    val hasNotificationListener: Boolean,
    val hasAccessibilityService: Boolean,
    val hasOverlayPermission: Boolean,
    val privacyGrantedCount: Int,
    val privacyTotalCount: Int,
)

private val PRIVACY_CHECK_PERMISSIONS = listOf(
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.READ_CONTACTS,
    Manifest.permission.CAMERA,
    Manifest.permission.RECORD_AUDIO,
    Manifest.permission.READ_SMS,
)

private fun readCapabilityReadiness(context: Context): CapabilityReadinessSnapshot {
    val grantedPrivacy = PRIVACY_CHECK_PERMISSIONS.count { perm ->
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }
    return CapabilityReadinessSnapshot(
        hasAllFilesAccess = PermissionHelper.hasAllFilesAccess(context),
        hasNotificationListener = PermissionHelper.hasNotificationListener(context),
        hasAccessibilityService = PermissionHelper.hasAccessibilityService(context),
        hasOverlayPermission = AndroidSettings.canDrawOverlays(context),
        privacyGrantedCount = grantedPrivacy,
        privacyTotalCount = PRIVACY_CHECK_PERMISSIONS.size,
    )
}

private fun launchSystemIntentSafely(context: Context, intent: Intent) {
    runCatching {
        context.startActivity(intent)
    }.onFailure {
        runCatching {
            context.startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

private data class CapabilityPackMeta(
    val title: String,
    val description: String,
    val icon: ImageVector,
)

private fun CapabilityPack.displayMeta(): CapabilityPackMeta = when (this) {
    CapabilityPack.WORKSPACE -> CapabilityPackMeta(
        title = "Workspace 沙箱工作区",
        description = "隔离 PRoot Linux 沙箱（/workspace）、文件读写、Python / Node / Shell 研发与数据处理工具",
        icon = HugeIcons.Console,
    )
    CapabilityPack.BROWSER_INTERACT -> CapabilityPackMeta(
        title = "浏览器深度交互",
        description = "共享登录态 WebView 点击、输入、表单提交、页面 JS 执行与视口控制（只读浏览已在基线常驻）",
        icon = HugeIcons.Earth,
    )
    CapabilityPack.PHONE_DAILY -> CapabilityPackMeta(
        title = "手机日常与本地工具",
        description = "SDCard / SAF 文件、内置 Termux + Whisper 语音转写、NFC、剪贴板、日程、通知读取、应用启动与媒体控制",
        icon = HugeIcons.SmartPhone01,
    )
    CapabilityPack.SCREEN_AUTO -> CapabilityPackMeta(
        title = "屏幕自动化与输入控制",
        description = "Android 无障碍屏幕节点读取、点击、滑动、截屏与 IME 键盘输入自动化",
        icon = HugeIcons.Wrench01,
    )
    CapabilityPack.PRIVACY_EXTERNAL -> CapabilityPackMeta(
        title = "隐私数据与外部通道",
        description = "通讯录、短信、通话记录、位置、相机、麦克风，以及 Telegram 机器人与 MCP 外部工具服务",
        icon = HugeIcons.Shield01,
    )
}

@Composable
fun SettingCapabilitiesPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val workspaceRepository: WorkspaceRepository = koinInject()
    val toolApprovalPrefs: ToolApprovalPreferences = koinInject()
    val workspaces by workspaceRepository.listFlow()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val permissionMode by toolApprovalPrefs.permissionModeFlow
        .collectAsStateWithLifecycle(initialValue = ChatPermissionMode.AUTO_REVIEW)

    var readiness by remember { mutableStateOf(readCapabilityReadiness(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                readiness = readCapabilityReadiness(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val trustModeLabel = when (permissionMode) {
        ChatPermissionMode.AUTO_REVIEW -> "智能托管（默认）"
        ChatPermissionMode.MANUAL -> "逐步确认"
        ChatPermissionMode.FULL_ACCESS -> "完全放行"
    }

    // Reflect actual PRoot sandbox readiness instead of onboarding-dismissed flag.
    val hasReadyWorkspace = workspaces.any { it.shellStatus == WorkspaceShellStatus.READY.name }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("能力包与系统权限") },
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
            item(key = "baselineInfo") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(HugeIcons.GlobalSearch, contentDescription = null)
                            Text(
                                text = "公开网页只读基线（默认可用）",
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                        Text(
                            text = "公开网页搜索、GET 页面抓取、只读浏览（不携带已登录 Cookie）以及纯计算脚本默认放行，无需反复授权；涉及登录态交互或提交请求需要开启下方「浏览器深度交互」或单次确认。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.88f),
                        )
                    }
                }
            }

            item(key = "capabilityPacks") {
                CardGroup(
                    title = {
                        Text("5 大能力包开关（已开启 ${settings.enabledCapabilityPacks.size}/${CapabilityPack.entries.size}）")
                    },
                ) {
                    CapabilityPack.entries.forEach { pack ->
                        val meta = pack.displayMeta()
                        val enabled = pack in settings.enabledCapabilityPacks
                        val isHighRisk = pack in CapabilityPack.HIGH_RISK

                        item(
                            leadingContent = { Icon(meta.icon, contentDescription = null) },
                            headlineContent = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(meta.title)
                                    if (isHighRisk) {
                                        Tag(type = TagType.WARNING) {
                                            Text("高敏")
                                        }
                                    }
                                }
                            },
                            supportingContent = {
                                Column(
                                    modifier = Modifier.padding(top = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = meta.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )

                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        when (pack) {
                                            CapabilityPack.WORKSPACE -> {
                                                val (statusText, statusType) = when {
                                                    hasReadyWorkspace -> "PRoot 沙箱已就绪" to TagType.SUCCESS
                                                    workspaces.isNotEmpty() -> "已建 ${workspaces.size} 个工作区" to TagType.INFO
                                                    else -> "未初始化工作区" to TagType.WARNING
                                                }
                                                Tag(type = statusType) { Text(statusText) }
                                            }
                                            CapabilityPack.BROWSER_INTERACT -> {
                                                Tag(type = if (enabled) TagType.SUCCESS else TagType.INFO) {
                                                    Text(if (enabled) "允许登录态点击与填表" else "仅允许只读浏览")
                                                }
                                            }
                                            CapabilityPack.PHONE_DAILY -> {
                                                val (statusText, statusType) = when {
                                                    readiness.hasAllFilesAccess && readiness.hasNotificationListener ->
                                                        "存储与通知权限已就绪" to TagType.SUCCESS
                                                    readiness.hasAllFilesAccess || readiness.hasNotificationListener ->
                                                        "部分系统权限待授权" to TagType.WARNING
                                                    else ->
                                                        "待授权文件 / 通知监听" to TagType.ERROR
                                                }
                                                Tag(type = statusType) { Text(statusText) }
                                            }
                                            CapabilityPack.SCREEN_AUTO -> {
                                                val (statusText, statusType) = if (readiness.hasAccessibilityService) {
                                                    "无障碍服务已开启" to TagType.SUCCESS
                                                } else {
                                                    "无障碍服务未开启" to TagType.ERROR
                                                }
                                                Tag(type = statusType) { Text(statusText) }
                                                if (!readiness.hasOverlayPermission) {
                                                    Tag(type = TagType.WARNING) { Text("悬浮窗未开启") }
                                                }
                                            }
                                            CapabilityPack.PRIVACY_EXTERNAL -> {
                                                val statusType = if (readiness.privacyGrantedCount > 0) {
                                                    TagType.INFO
                                                } else {
                                                    TagType.WARNING
                                                }
                                                Tag(type = statusType) {
                                                    Text("已授 ${readiness.privacyGrantedCount}/${readiness.privacyTotalCount} 项隐私权限")
                                                }
                                            }
                                        }
                                    }

                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        when (pack) {
                                            CapabilityPack.WORKSPACE -> {
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.Workspaces) },
                                                    label = { Text("管理 Workspace") },
                                                )
                                            }
                                            CapabilityPack.BROWSER_INTERACT -> {
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingBrowser) },
                                                    label = { Text("浏览器设置") },
                                                )
                                            }
                                            CapabilityPack.PHONE_DAILY -> {
                                                if (!readiness.hasAllFilesAccess) {
                                                    AssistChip(
                                                        onClick = {
                                                            launchSystemIntentSafely(
                                                                context,
                                                                PermissionHelper.allFilesAccessIntent(context),
                                                            )
                                                        },
                                                        label = { Text("授权文件访问") },
                                                    )
                                                }
                                                if (!readiness.hasNotificationListener) {
                                                    AssistChip(
                                                        onClick = {
                                                            launchSystemIntentSafely(
                                                                context,
                                                                PermissionHelper.notificationListenerSettingsIntent(),
                                                            )
                                                        },
                                                        label = { Text("授权通知监听") },
                                                    )
                                                }
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingNotifications) },
                                                    label = { Text("通知管理") },
                                                )
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingPermissions) },
                                                    label = { Text("权限清单") },
                                                )
                                            }
                                            CapabilityPack.SCREEN_AUTO -> {
                                                AssistChip(
                                                    onClick = {
                                                        launchSystemIntentSafely(
                                                            context,
                                                            PermissionHelper.accessibilitySettingsIntent(),
                                                        )
                                                    },
                                                    label = { Text("系统无障碍设置") },
                                                )
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingAccessibility) },
                                                    label = { Text("无障碍诊断") },
                                                )
                                            }
                                            CapabilityPack.PRIVACY_EXTERNAL -> {
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingPermissions) },
                                                    label = { Text("去系统权限清单") },
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                            trailingContent = {
                                Switch(
                                    checked = enabled,
                                    onCheckedChange = { checked ->
                                        vm.updateSettings { latest ->
                                            val updated = if (checked) {
                                                latest.enabledCapabilityPacks + pack
                                            } else {
                                                latest.enabledCapabilityPacks - pack
                                            }
                                            latest.copy(enabledCapabilityPacks = updated)
                                        }
                                    },
                                )
                            },
                        )
                    }
                }
            }

            item(key = "fineGrainedAndApprovals") {
                CardGroup(
                    title = { Text("审批与细粒度配置") },
                ) {
                    item(
                        onClick = { navController.navigate(Screen.SettingToolApprovals) },
                        leadingContent = { Icon(HugeIcons.Tick01, null) },
                        headlineContent = { Text("信任模式与审批") },
                        supportingContent = {
                            Text("当前信任模式：$trustModeLabel · 管理始终允许工具与高风险操作审查")
                        },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingTermux) },
                        leadingContent = { Icon(HugeIcons.Console, null) },
                        headlineContent = { Text("Termux 与命令环境") },
                        supportingContent = {
                            Text("配置内置 Termux 桥接、Whisper 本地转写与终端运行状态")
                        },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingBrowser) },
                        leadingContent = { Icon(HugeIcons.Earth, null) },
                        headlineContent = { Text("内置浏览器配置") },
                        supportingContent = {
                            Text("管理浏览器标签页、UA 标识、页面截图与交互策略")
                        },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingInitialTools) },
                        leadingContent = { Icon(HugeIcons.Tools, null) },
                        headlineContent = { Text("初始暴露工具集") },
                        supportingContent = {
                            Text("自定义代码模式下默认暴露的底层工具清单")
                        },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                    item(
                        onClick = { navController.navigate(Screen.SettingDoctor) },
                        leadingContent = { Icon(HugeIcons.ShieldEnergy, null) },
                        headlineContent = { Text("运行诊断与系统体检") },
                        supportingContent = {
                            Text("一键体检 · 后台保活 · 全部系统权限 · 无障碍 · 通知监听")
                        },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                }
            }
        }
    }
}
