package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.preferences.TermuxDefaults
import me.rerere.rikkahub.data.preferences.TermuxPreferences
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun WorkspacePage(vm: WorkspaceVM = koinViewModel()) {
    val navController = LocalNavController.current
    val workspaces by vm.workspaces.collectAsStateWithLifecycle()
    val boundMainBotWorkspaceId by vm.boundMainBotWorkspaceId.collectAsStateWithLifecycle()
    val mutationError by vm.error.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val shellPrefs: TermuxPreferences = koinInject()
    val scope = rememberCoroutineScope()
    LaunchedEffect(mutationError) {
        val err = mutationError ?: return@LaunchedEffect
        val fallbackRes = when (err.action) {
            WorkspaceMutationAction.Create -> R.string.workspace_page_create_failed
            WorkspaceMutationAction.Rename -> R.string.workspace_page_rename_failed
            WorkspaceMutationAction.Delete -> R.string.workspace_page_delete_failed
        }
        toaster.show(
            err.message?.takeIf { it.isNotBlank() } ?: context.getString(fallbackRes),
            type = ToastType.Error,
        )
        vm.dismissError()
    }
    val commandTimeoutMs by shellPrefs.commandTimeoutFlow()
        .collectAsStateWithLifecycle(initialValue = TermuxDefaults.DEFAULT_COMMAND_TIMEOUT_MS)
    val maxStdoutBytes by shellPrefs.maxStdoutFlow()
        .collectAsStateWithLifecycle(initialValue = TermuxDefaults.DEFAULT_MAX_STDOUT)
    val maxStderrBytes by shellPrefs.maxStderrFlow()
        .collectAsStateWithLifecycle(initialValue = TermuxDefaults.DEFAULT_MAX_STDERR)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<WorkspaceEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<WorkspaceEntity?>(null) }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_workspace_env_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAddDialog = true }) {
                Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.accessibility_add_workspace))
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (workspaces.isEmpty()) {
                item {
                    EmptyWorkspaceState()
                }
            }

            items(workspaces, key = { it.id }) { workspace ->
                WorkspaceCard(
                    workspace = workspace,
                    onRename = { editTarget = workspace },
                    onDelete = { deleteTarget = workspace },
                    onOpen = { navController.navigate(Screen.WorkspaceDetail(workspace.id)) },
                )
            }

            item(key = "shell_env_settings") {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_termux_section_timeouts)) },
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_termux_command_timeout)) },
                        supportingContent = { Text(stringResource(R.string.setting_termux_command_timeout_desc)) },
                        trailingContent = {
                            EnvNumericInput(
                                currentValue = commandTimeoutMs / 1_000L,
                                unitLabel = stringResource(R.string.setting_termux_unit_seconds),
                                normalize = ::normalizeWorkspaceCommandTimeoutSeconds,
                                onCommit = { seconds ->
                                    scope.launch { shellPrefs.setCommandTimeoutMs(seconds * 1_000L) }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_termux_max_stdout)) },
                        supportingContent = { Text(stringResource(R.string.setting_termux_max_stdout_desc)) },
                        trailingContent = {
                            EnvNumericInput(
                                currentValue = maxStdoutBytes.toLong(),
                                unitLabel = stringResource(R.string.setting_termux_unit_bytes),
                                normalize = ::normalizeWorkspaceMaxStdoutBytes,
                                onCommit = { bytes ->
                                    scope.launch { shellPrefs.setMaxStdoutBytes(bytes.toInt()) }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_termux_max_stderr)) },
                        supportingContent = { Text(stringResource(R.string.setting_termux_max_stderr_desc)) },
                        trailingContent = {
                            EnvNumericInput(
                                currentValue = maxStderrBytes.toLong(),
                                unitLabel = stringResource(R.string.setting_termux_unit_bytes),
                                normalize = ::normalizeWorkspaceMaxStderrBytes,
                                onCommit = { bytes ->
                                    scope.launch { shellPrefs.setMaxStderrBytes(bytes.toInt()) }
                                },
                            )
                        },
                    )
                }
            }
        }
    }

    if (showAddDialog) {
        EditWorkspaceDialog(
            title = stringResource(R.string.workspace_page_create),
            initialName = "",
            existingNames = workspaces.map { it.name.trim() }.toSet(),
            onDismiss = { showAddDialog = false },
            onConfirm = { name ->
                vm.create(name)
                showAddDialog = false
            },
        )
    }

    editTarget?.let { workspace ->
        EditWorkspaceDialog(
            title = stringResource(R.string.workspace_page_rename),
            initialName = workspace.name,
            existingNames = workspaces.filter { it.id != workspace.id }.map { it.name.trim() }.toSet(),
            onDismiss = { editTarget = null },
            onConfirm = { name ->
                vm.rename(workspace, name)
                editTarget = null
            },
        )
    }

    RikkaConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.workspace_page_delete),
        confirmText = stringResource(R.string.common_delete),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            deleteTarget?.let { vm.delete(it) }
            deleteTarget = null
        },
        onDismiss = { deleteTarget = null },
    ) {
        val target = deleteTarget
        val boundToBot = target != null && target.id == boundMainBotWorkspaceId
        val hasTerminals = target != null && vm.hasActiveTerminals(target)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.workspace_page_delete_confirm))
            if (boundToBot) {
                Text(
                    text = stringResource(R.string.workspace_page_delete_warning_bound),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (hasTerminals) {
                Text(
                    text = stringResource(R.string.workspace_page_delete_warning_terminals),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

internal data class EnvNumericCommit(
    val displayText: String,
    val valueToCommit: Long?,
)

/**
 * Normalises the environment numeric input on focus loss. The preference writer clamps values
 * into TermuxDefaults bounds, so an out-of-range input may clamp back onto the current boundary
 * value; the field must still restore the canonical text itself because no flow emission will
 * arrive to reset `remember(currentValue)` in that case.
 */
internal fun resolveEnvNumericInputOnFocusLost(
    text: String,
    currentValue: Long,
    normalize: (Long) -> Long,
): EnvNumericCommit {
    val parsed = text.trim().toLongOrNull()
        ?: return EnvNumericCommit(displayText = currentValue.toString(), valueToCommit = null)
    val canonical = normalize(parsed)
    if (canonical == currentValue) {
        return EnvNumericCommit(displayText = currentValue.toString(), valueToCommit = null)
    }
    return EnvNumericCommit(displayText = canonical.toString(), valueToCommit = canonical)
}

internal fun normalizeWorkspaceCommandTimeoutSeconds(seconds: Long): Long {
    val millis = if (seconds > Long.MAX_VALUE / 1_000L) Long.MAX_VALUE else seconds * 1_000L
    return TermuxDefaults.clampCommandTimeoutMs(millis) / 1_000L
}

internal fun normalizeWorkspaceMaxStdoutBytes(bytes: Long): Long =
    TermuxDefaults.clampMaxStdout(
        bytes.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    ).toLong()

internal fun normalizeWorkspaceMaxStderrBytes(bytes: Long): Long =
    TermuxDefaults.clampMaxStderr(
        bytes.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    ).toLong()

@Composable
private fun EnvNumericInput(
    currentValue: Long,
    unitLabel: String,
    maxDigits: Int = 6,
    normalize: (Long) -> Long,
    onCommit: (Long) -> Unit,
) {
    var text by remember(currentValue) { mutableStateOf(currentValue.toString()) }
    val focusManager = LocalFocusManager.current

    OutlinedTextField(
        value = text,
        onValueChange = { new -> text = new.filter { it.isDigit() }.take(maxDigits) },
        singleLine = true,
        suffix = { Text(unitLabel, style = MaterialTheme.typography.bodySmall) },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        modifier = Modifier
            .width(148.dp)
            .onFocusChanged { focus ->
                if (!focus.isFocused) {
                    val resolved = resolveEnvNumericInputOnFocusLost(
                        text = text,
                        currentValue = currentValue,
                        normalize = normalize,
                    )
                    text = resolved.displayText
                    resolved.valueToCommit?.let(onCommit)
                }
            },
    )
}

@Composable
private fun EmptyWorkspaceState() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = HugeIcons.File02,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.workspace_page_empty),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.workspace_page_empty_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun WorkspaceCard(
    workspace: WorkspaceEntity,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onOpen: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = HugeIcons.File02,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = workspace.name,
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = workspace.shellStatus.toShellStatusLabel(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.accessibility_more_options))
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.common_rename)) },
                            leadingIcon = { Icon(HugeIcons.Edit01, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(
                                    imageVector = HugeIcons.Delete01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EditWorkspaceDialog(
    title: String,
    initialName: String,
    existingNames: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    val trimmedName = name.trim()
    val isDuplicate = trimmedName.isNotEmpty() && trimmedName in existingNames

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.workspace_page_name)) },
                singleLine = true,
                isError = isDuplicate,
                supportingText = if (isDuplicate) {
                    { Text(stringResource(R.string.workspace_page_name_duplicate)) }
                } else null,
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(trimmedName) },
                enabled = name.isNotBlank() && !isDuplicate,
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}
