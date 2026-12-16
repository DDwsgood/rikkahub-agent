package me.rerere.rikkahub.ui.pages.bot

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Bash
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Globe
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private val PROOT_CORE_TOOLS = listOf(
    "bash",
    "rg",
    "git",
    "ssh",
    "curl",
    "node",
    "python3",
    "uv",
)

/**
 * First-run Bot onboarding sheet guiding the user through:
 * - Step 1: 1-tap PRoot core sandbox initialization
 * - Step 2: 5 coarse-grained Capability Pack toggles + Always-On Public Web Baseline & AUTO_REVIEW trust note
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProotOnboardingSheet(
    settings: Settings,
    onUpdateSettings: ((Settings) -> Settings) -> Unit,
    onDismiss: () -> Unit,
) {
    val workspaceRepo = koinInject<WorkspaceRepository>()
    val toolApprovalPrefs = koinInject<ToolApprovalPreferences>()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()

    val workspaces by workspaceRepo.listFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val permissionMode by toolApprovalPrefs.permissionModeFlow
        .collectAsStateWithLifecycle(initialValue = ChatPermissionMode.AUTO_REVIEW)

    val defaultBoundId = remember(settings) {
        settings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }?.workspaceId?.toString()
    }
    val targetWorkspace = remember(defaultBoundId, workspaces) {
        if (defaultBoundId == null) null else workspaces.firstOrNull { it.id == defaultBoundId }
    }
    val shellStatus = remember(targetWorkspace?.shellStatus) {
        targetWorkspace?.shellStatus?.let {
            runCatching { WorkspaceShellStatus.valueOf(it) }.getOrNull()
        } ?: WorkspaceShellStatus.DISABLED
    }
    val isReady = shellStatus == WorkspaceShellStatus.READY

    var isInstalling by remember { mutableStateOf(false) }
    var installProgress by remember { mutableStateOf<RootfsInstallProgress?>(null) }
    var installError by remember { mutableStateOf<String?>(null) }

    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val readyColor = if (isDark) Color(0xFF4ADE80) else Color(0xFF15803D)

    ModalBottomSheet(
        onDismissRequest = {
            if (!isInstalling) onDismiss()
        },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Expanded,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Hero Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Icon(
                        imageVector = HugeIcons.Sparkles,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier
                            .padding(8.dp)
                            .size(22.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(
                            R.string.proot_onboarding_title,
                            settings.botName.ifBlank { "Rikka Bot" },
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(R.string.proot_onboarding_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Step 1: PRoot Core Environment
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CustomColors.cardColorsOnSurfaceContainer,
                    border = if (isReady) {
                        BorderStroke(1.dp, readyColor.copy(alpha = 0.55f))
                    } else {
                        null
                    },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.proot_onboarding_step1_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (isReady) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.CheckmarkCircle02,
                                        contentDescription = null,
                                        tint = readyColor,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.proot_onboarding_ready),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = readyColor,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }

                        Text(
                            text = stringResource(R.string.proot_onboarding_step1_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PROOT_CORE_TOOLS.forEach { toolName ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                ) {
                                    Text(
                                        text = toolName,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }

                        val currentProgress = installProgress
                        if (isInstalling && currentProgress != null) {
                            CoreRootfsProgressBar(progress = currentProgress)
                        } else if (isInstalling) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }

                        installError?.takeIf { it.isNotBlank() }?.let { errText ->
                            Text(
                                text = errText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }

                        var showConfirmRebuild by remember { mutableStateOf(false) }

                        fun launchCoreRootfsInstall() {
                            if (isInstalling) return
                            scope.launch {
                                isInstalling = true
                                installError = null
                                installProgress = null
                                try {
                                    val ws = targetWorkspace ?: workspaceRepo.create("Bot Workspace")
                                    val wsUuid = runCatching { Uuid.parse(ws.id) }.getOrNull()
                                    if (wsUuid != null) {
                                        onUpdateSettings { cur ->
                                            cur.copy(
                                                assistants = cur.assistants.map { assistant ->
                                                    if (assistant.id == DEFAULT_ASSISTANT_ID &&
                                                        assistant.workspaceId == null
                                                    ) {
                                                        assistant.copy(workspaceId = wsUuid)
                                                    } else {
                                                        assistant
                                                    }
                                                },
                                            )
                                        }
                                    }
                                    val ok = workspaceRepo.installCoreRootfs(
                                        id = ws.id,
                                        context = context,
                                        onProgress = { installProgress = it },
                                    )
                                    if (ok) {
                                        toaster.show(
                                            context.getString(R.string.proot_onboarding_toast_done),
                                            type = ToastType.Success,
                                        )
                                    } else {
                                        installError = context.getString(R.string.proot_onboarding_error_no_ws)
                                    }
                                } catch (e: Throwable) {
                                    installError = e.message
                                        ?: context.getString(R.string.proot_onboarding_error_download)
                                    toaster.show(
                                        context.getString(R.string.proot_onboarding_toast_failed),
                                        type = ToastType.Error,
                                    )
                                } finally {
                                    isInstalling = false
                                }
                            }
                        }

                        FilledTonalButton(
                            onClick = {
                                if (!isInstalling) {
                                    if (isReady) {
                                        showConfirmRebuild = true
                                    } else {
                                        launchCoreRootfsInstall()
                                    }
                                }
                            },
                            enabled = !isInstalling,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Bash,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    when {
                                        isInstalling -> R.string.proot_onboarding_btn_installing
                                        isReady -> R.string.proot_onboarding_btn_rebuild
                                        else -> R.string.proot_onboarding_btn_init
                                    },
                                ),
                            )
                        }

                        if (showConfirmRebuild) {
                            androidx.compose.material3.AlertDialog(
                                onDismissRequest = { showConfirmRebuild = false },
                                title = { Text(stringResource(R.string.proot_rebuild_confirm_title)) },
                                text = {
                                    Text(stringResource(R.string.proot_rebuild_confirm_body_onboarding))
                                },
                                confirmButton = {
                                    Button(
                                        onClick = {
                                            showConfirmRebuild = false
                                            launchCoreRootfsInstall()
                                        },
                                    ) {
                                        Text(stringResource(R.string.proot_rebuild_confirm_button))
                                    }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showConfirmRebuild = false }) {
                                        Text(stringResource(R.string.cancel))
                                    }
                                },
                            )
                        }
                    }
                }

                // Step 2: 5 Capability Packs & Trust Policy
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CustomColors.cardColorsOnSurfaceContainer,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.proot_onboarding_step2_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )

                        // Always-On Public Web Baseline Pill
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Globe,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = stringResource(R.string.proot_onboarding_baseline_pill),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }

                        CapabilityPack.entries.forEachIndexed { index, pack ->
                            val enabled = pack in settings.enabledCapabilityPacks
                            val isHighRisk = pack in CapabilityPack.HIGH_RISK
                            if (index > 0) {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = pack.icon(),
                                    contentDescription = null,
                                    tint = if (enabled) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = pack.displayLabel(),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        if (isHighRisk) {
                                            Surface(
                                                shape = RoundedCornerShape(999.dp),
                                                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.proot_onboarding_high_priv_badge),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = pack.descriptionText(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = enabled,
                                    onCheckedChange = { checked ->
                                        onUpdateSettings { current ->
                                            val updated = if (checked) {
                                                current.enabledCapabilityPacks + pack
                                            } else {
                                                current.enabledCapabilityPacks - pack
                                            }
                                            current.copy(enabledCapabilityPacks = updated)
                                        }
                                    },
                                )
                            }
                        }

                        // AUTO_REVIEW Trust Mode Note
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Tools,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                val modeName = stringResource(
                                    when (permissionMode) {
                                        ChatPermissionMode.AUTO_REVIEW -> R.string.bot_trust_mode_auto_review
                                        ChatPermissionMode.MANUAL -> R.string.bot_trust_mode_manual
                                        ChatPermissionMode.FULL_ACCESS -> R.string.bot_trust_mode_full_access
                                    },
                                )
                                Text(
                                    text = stringResource(R.string.proot_onboarding_policy_note, modeName),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
            }

            // Bottom CTA
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Button(
                    onClick = {
                        onUpdateSettings { it.copy(prootSetupCompleted = true) }
                        onDismiss()
                    },
                    enabled = !isInstalling,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (isReady) R.string.proot_onboarding_cta_done else R.string.proot_onboarding_cta_later,
                        ),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (!isReady) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !isInstalling,
                    ) {
                        Text(stringResource(R.string.proot_onboarding_skip))
                    }
                }
            }
        }
    }
}
