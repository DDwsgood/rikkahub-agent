package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.approval.SystemOneConfiguration
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.ui.components.message.tools.toolDisplayName
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject

/**
 * Lists every tool the user has granted "Always Allow" to (across the whole app, persistent
 * to disk) and lets them revoke individual entries or all of them at once.
 *
 * Also surfaces the "I AM STUPID" YOLO toggle: when enabled, every tool call auto-approves
 * across every conversation and every surface. HARDLINE patterns (rm -rf /, mkfs, …) still
 * block; nothing else does. Behind a confirm dialog because flipping it on is a live
 * foot-gun and the user should own the choice deliberately.
 *
 * "Allow for this chat" grants are NOT shown here — they live in process memory only and
 * vanish on /new or app restart. There's no useful surface for them in Settings.
 */
@Composable
fun SettingToolApprovalsPage() {
    val prefs: ToolApprovalPreferences = koinInject()
    val decisionModel by prefs.decisionModelFlow.collectAsStateWithLifecycle(initialValue = null)
    val granted by prefs.alwaysAllowFlow.collectAsStateWithLifecycle(initialValue = emptySet())
    val permissionMode by prefs.permissionModeFlow.collectAsStateWithLifecycle(
        initialValue = ChatPermissionMode.AUTO_REVIEW
    )
    val allowBuiltInServerToolsInManual by prefs.allowBuiltInServerToolsInManualFlow
        .collectAsStateWithLifecycle(initialValue = false)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val scope = rememberCoroutineScope()

    var editingDecisionModel by remember { mutableStateOf(false) }
    if (editingDecisionModel) {
        SystemOneDialog(
            current = decisionModel,
            onDismiss = { editingDecisionModel = false },
            onSave = { config ->
                editingDecisionModel = false
                scope.launch { prefs.setDecisionModel(config) }
            },
        )
    }

    var pendingYoloEnable by remember { mutableStateOf(false) }
    if (pendingYoloEnable) {
        AlertDialog(
            onDismissRequest = { pendingYoloEnable = false },
            title = {
                Text(
                    text = stringResource(R.string.setting_page_tool_approvals_yolo_dialog_title),
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Text(stringResource(R.string.setting_page_tool_approvals_yolo_dialog_body))
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingYoloEnable = false
                    scope.launch { prefs.setYolo(true) }
                }) {
                    Text(
                        text = stringResource(R.string.setting_page_tool_approvals_yolo_dialog_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingYoloEnable = false }) {
                    Text(stringResource(R.string.setting_page_tool_approvals_yolo_dialog_cancel))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_page_tool_approvals)) },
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
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Three-tier permission mode selector (Manual / Auto review / Full access).
            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    ChatPermissionMode.entries.forEach { mode ->
                        val titleRes = when (mode) {
                            ChatPermissionMode.MANUAL -> R.string.permission_mode_manual
                            ChatPermissionMode.AUTO_REVIEW -> R.string.permission_mode_auto_review
                            ChatPermissionMode.FULL_ACCESS -> R.string.permission_mode_full_access
                        }
                        val descRes = when (mode) {
                            ChatPermissionMode.MANUAL -> R.string.permission_mode_manual_desc
                            ChatPermissionMode.AUTO_REVIEW -> R.string.permission_mode_auto_review_desc
                            ChatPermissionMode.FULL_ACCESS -> R.string.permission_mode_full_access_desc
                        }
                        item(
                            onClick = {
                                if (mode == ChatPermissionMode.FULL_ACCESS &&
                                    permissionMode != ChatPermissionMode.FULL_ACCESS
                                ) {
                                    pendingYoloEnable = true
                                } else if (mode != permissionMode) {
                                    scope.launch { prefs.setPermissionMode(mode) }
                                }
                            },
                            headlineContent = { Text(stringResource(titleRes)) },
                            supportingContent = { Text(stringResource(descRes)) },
                            trailingContent = {
                                RadioButton(
                                    selected = permissionMode == mode,
                                    onClick = null,
                                )
                            },
                        )
                    }
                }
            }

            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.permission_mode_manual_builtin_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.permission_mode_manual_builtin_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = allowBuiltInServerToolsInManual,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        prefs.setAllowBuiltInServerToolsInManual(enabled)
                                    }
                                },
                            )
                        },
                    )
                }
            }

            item {
                CardGroup(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                ) {
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_tool_approvals_decision_model))
                        },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(R.string.setting_page_tool_approvals_decision_model_desc))
                                val config = decisionModel
                                if (config == null) {
                                    Text(stringResource(R.string.permission_mode_model_missing))
                                    Text(stringResource(R.string.setting_page_tool_approvals_systemone_reconfigure))
                                } else {
                                    Text(config.model, style = MaterialTheme.typography.bodyMedium)
                                    Text(config.endpoint.toString(), style = MaterialTheme.typography.bodySmall)
                                }
                                Row {
                                    TextButton(onClick = { editingDecisionModel = true }) {
                                        Text(stringResource(R.string.setting_page_tool_approvals_decision_model))
                                    }
                                    if (config != null) {
                                        TextButton(onClick = {
                                            scope.launch { prefs.setDecisionModel(null) }
                                        }) { Text(stringResource(R.string.common_clear)) }
                                    }
                                }
                            }
                        },
                    )
                }
            }

            item {
                Text(
                    text = stringResource(R.string.setting_page_tool_approvals_header),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (granted.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.setting_page_tool_approvals_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            } else {
                item {
                    CardGroup(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                    ) {
                        granted.sorted().forEach { toolName ->
                            item(
                                headlineContent = { Text(toolDisplayName(toolName)) },
                                trailingContent = {
                                    IconButton(onClick = {
                                        scope.launch { prefs.revoke(toolName) }
                                    }) {
                                        Icon(
                                            imageVector = HugeIcons.Cancel01,
                                            contentDescription = stringResource(
                                                R.string.setting_page_tool_approvals_revoke
                                            ),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                item {
                    TextButton(
                        onClick = { scope.launch { prefs.revokeAll() } },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) {
                        Text(stringResource(R.string.setting_page_tool_approvals_revoke_all))
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemOneDialog(
    current: SystemOneConfiguration?,
    onDismiss: () -> Unit,
    onSave: (SystemOneConfiguration) -> Unit,
) {
    var endpoint by remember { mutableStateOf(current?.endpoint?.toString() ?: SystemOneConfiguration.DEFAULT_ENDPOINT) }
    var model by remember { mutableStateOf(current?.model ?: SystemOneConfiguration.DEFAULT_MODEL) }
    var apiKey by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_page_tool_approvals_decision_model)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = {
                        endpoint = it
                        invalid = false
                    },
                    label = { Text(stringResource(R.string.setting_page_tool_approvals_systemone_endpoint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = {
                        model = it
                        invalid = false
                    },
                    label = { Text(stringResource(R.string.setting_provider_page_model_id)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = {
                        apiKey = it
                        invalid = false
                    },
                    label = { Text(stringResource(R.string.setting_provider_page_api_key)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                if (invalid) {
                    Text(
                        text = stringResource(R.string.setting_page_tool_approvals_systemone_invalid),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                // A saved key may only be reused for the same endpoint.
                val key = if (apiKey.isEmpty() && current != null && endpoint.trim() == current.endpoint.toString()) {
                    current.apiKey
                } else {
                    apiKey
                }
                val config = SystemOneConfiguration.create(endpoint, model, key)
                if (config == null) invalid = true else onSave(config)
            }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}
