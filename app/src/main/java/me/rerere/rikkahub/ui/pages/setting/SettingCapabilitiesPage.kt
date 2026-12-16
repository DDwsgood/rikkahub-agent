package me.rerere.rikkahub.ui.pages.setting

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.annotation.StringRes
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
import androidx.compose.ui.res.stringResource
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
import me.rerere.rikkahub.R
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
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
    val icon: ImageVector,
)

private fun CapabilityPack.displayMeta(): CapabilityPackMeta = when (this) {
    CapabilityPack.WORKSPACE -> CapabilityPackMeta(
        titleRes = R.string.setting_cap_pack_workspace_title,
        descriptionRes = R.string.setting_cap_pack_workspace_desc,
        icon = HugeIcons.Console,
    )
    CapabilityPack.BROWSER_INTERACT -> CapabilityPackMeta(
        titleRes = R.string.setting_cap_pack_browser_title,
        descriptionRes = R.string.setting_cap_pack_browser_desc,
        icon = HugeIcons.Earth,
    )
    CapabilityPack.PHONE_DAILY -> CapabilityPackMeta(
        titleRes = R.string.setting_cap_pack_phone_title,
        descriptionRes = R.string.setting_cap_pack_phone_desc,
        icon = HugeIcons.SmartPhone01,
    )
    CapabilityPack.SCREEN_AUTO -> CapabilityPackMeta(
        titleRes = R.string.setting_cap_pack_screen_title,
        descriptionRes = R.string.setting_cap_pack_screen_desc,
        icon = HugeIcons.Wrench01,
    )
    CapabilityPack.PRIVACY_EXTERNAL -> CapabilityPackMeta(
        titleRes = R.string.setting_cap_pack_privacy_title,
        descriptionRes = R.string.setting_cap_pack_privacy_desc,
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
    val taskSessionEngine: me.rerere.rikkahub.data.bot.TaskSessionEngine = koinInject()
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
        ChatPermissionMode.AUTO_REVIEW -> stringResource(R.string.bot_trust_mode_auto_review_default)
        ChatPermissionMode.MANUAL -> stringResource(R.string.bot_trust_mode_manual)
        ChatPermissionMode.FULL_ACCESS -> stringResource(R.string.bot_trust_mode_full_access)
    }

    // Reflect actual PRoot sandbox readiness instead of onboarding-dismissed flag.
    val hasReadyWorkspace = workspaces.any { it.shellStatus == WorkspaceShellStatus.READY.name }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_capabilities_title)) },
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
                                text = stringResource(R.string.setting_cap_baseline_title),
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                        Text(
                            text = stringResource(R.string.setting_cap_baseline_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.88f),
                        )
                    }
                }
            }

            item(key = "capabilityPacks") {
                CardGroup(
                    title = {
                        Text(
                            stringResource(
                                R.string.setting_cap_packs_section_title,
                                settings.enabledCapabilityPacks.size,
                                CapabilityPack.entries.size,
                            )
                        )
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
                                    Text(stringResource(meta.titleRes))
                                    if (isHighRisk) {
                                        Tag(type = TagType.WARNING) {
                                            Text(stringResource(R.string.setting_cap_high_risk_tag))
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
                                        text = stringResource(meta.descriptionRes),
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
                                                    hasReadyWorkspace -> stringResource(R.string.setting_cap_ws_ready) to TagType.SUCCESS
                                                    workspaces.isNotEmpty() -> stringResource(R.string.setting_cap_ws_count, workspaces.size) to TagType.INFO
                                                    else -> stringResource(R.string.setting_cap_ws_uninit) to TagType.WARNING
                                                }
                                                Tag(type = statusType) { Text(statusText) }
                                            }
                                            CapabilityPack.BROWSER_INTERACT -> {
                                                Tag(type = if (enabled) TagType.SUCCESS else TagType.INFO) {
                                                    Text(
                                                        stringResource(
                                                            if (enabled) R.string.setting_cap_browser_interactive
                                                            else R.string.setting_cap_browser_readonly
                                                        )
                                                    )
                                                }
                                            }
                                            CapabilityPack.PHONE_DAILY -> {
                                                val (statusText, statusType) = when {
                                                    readiness.hasAllFilesAccess && readiness.hasNotificationListener ->
                                                        stringResource(R.string.setting_cap_phone_ready) to TagType.SUCCESS
                                                    readiness.hasAllFilesAccess || readiness.hasNotificationListener ->
                                                        stringResource(R.string.setting_cap_phone_partial) to TagType.WARNING
                                                    else ->
                                                        stringResource(R.string.setting_cap_phone_pending) to TagType.ERROR
                                                }
                                                Tag(type = statusType) { Text(statusText) }
                                            }
                                            CapabilityPack.SCREEN_AUTO -> {
                                                val (statusText, statusType) = if (readiness.hasAccessibilityService) {
                                                    stringResource(R.string.setting_cap_screen_on) to TagType.SUCCESS
                                                } else {
                                                    stringResource(R.string.setting_cap_screen_off) to TagType.ERROR
                                                }
                                                Tag(type = statusType) { Text(statusText) }
                                                if (!readiness.hasOverlayPermission) {
                                                    Tag(type = TagType.WARNING) {
                                                        Text(stringResource(R.string.setting_cap_overlay_off))
                                                    }
                                                }
                                            }
                                            CapabilityPack.PRIVACY_EXTERNAL -> {
                                                val statusType = if (readiness.privacyGrantedCount > 0) {
                                                    TagType.INFO
                                                } else {
                                                    TagType.WARNING
                                                }
                                                Tag(type = statusType) {
                                                    Text(
                                                        stringResource(
                                                            R.string.setting_cap_privacy_count,
                                                            readiness.privacyGrantedCount,
                                                            readiness.privacyTotalCount,
                                                        )
                                                    )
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
                                                    label = { Text(stringResource(R.string.setting_cap_action_manage_workspace)) },
                                                )
                                            }
                                            CapabilityPack.BROWSER_INTERACT -> {
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingBrowser) },
                                                    label = { Text(stringResource(R.string.setting_cap_action_browser_settings)) },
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
                                                        label = { Text(stringResource(R.string.setting_cap_action_grant_files)) },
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
                                                        label = { Text(stringResource(R.string.setting_cap_action_grant_notif)) },
                                                    )
                                                }
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingNotifications) },
                                                    label = { Text(stringResource(R.string.setting_cap_action_manage_notif)) },
                                                )
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingPermissions) },
                                                    label = { Text(stringResource(R.string.setting_cap_action_permissions_list)) },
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
                                                    label = { Text(stringResource(R.string.setting_cap_action_system_accessibility)) },
                                                )
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingAccessibility) },
                                                    label = { Text(stringResource(R.string.setting_cap_action_accessibility_diag)) },
                                                )
                                            }
                                            CapabilityPack.PRIVACY_EXTERNAL -> {
                                                AssistChip(
                                                    onClick = { navController.navigate(Screen.SettingPermissions) },
                                                    label = { Text(stringResource(R.string.setting_cap_action_open_permissions_list)) },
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
                                        if (!checked) {
                                            // P0-05: Immediately revoke pack across all running tasks (including one-time exceptions).
                                            taskSessionEngine.revokePackForAllActiveTasks(pack)
                                        }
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
                    title = { Text(stringResource(R.string.setting_cap_section_approvals)) },
                ) {
                    item(
                        onClick = { navController.navigate(Screen.SettingToolApprovals) },
                        leadingContent = { Icon(HugeIcons.Tick01, null) },
                        headlineContent = { Text(stringResource(R.string.setting_trust_approvals_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_cap_trust_row_desc, trustModeLabel))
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
                        headlineContent = { Text(stringResource(R.string.setting_cap_termux_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_cap_termux_desc))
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
                        headlineContent = { Text(stringResource(R.string.setting_cap_browser_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_cap_browser_desc))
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
                        headlineContent = { Text(stringResource(R.string.setting_cap_initial_tools_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_cap_initial_tools_desc))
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
                        headlineContent = { Text(stringResource(R.string.setting_cap_doctor_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_cap_doctor_desc))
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
