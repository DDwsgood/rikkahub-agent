@file:Suppress("DEPRECATION")  // FlowRowOverflow deprecated; no replacement in current Compose

package me.rerere.rikkahub.ui.pages.setting

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.McpServer
import me.rerere.hugeicons.stroke.MessageBlocked
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.RequestLogRedaction
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.withOAuthClearedIfEndpointChanged
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.ui.Switch
import me.rerere.rikkahub.ui.components.ui.SwitchSize
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.EditState
import me.rerere.rikkahub.ui.hooks.EditStateContent
import me.rerere.rikkahub.ui.hooks.useEditState
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotAssistant
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.utils.writeClipboardText
import com.dokar.sonner.ToastType
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun SettingMcpPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val mcpConfigs = settings.mcpServers
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val mcpManager = koinInject<McpManager>()
    val scope = rememberCoroutineScope()
    val workspaceRepository: WorkspaceRepository = koinInject()
    val workspaces by workspaceRepository.listFlow()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val defaultWorkspaceId = settings.mainBotAssistant().workspaceId?.toString()
    val validWorkspaceIds = remember(workspaces) { workspaces.map { it.id }.toSet() }
    val creationState = useEditState<McpServerConfig> { created ->
        // Servers created from Settings are interactive (loopback allowed if configured).
        mcpManager.markNextConnectionHeadless(created.id, false)
        vm.updateSettings { latest ->
            latest.copy(mcpServers = latest.mcpServers + created)
        }
    }
    val editState = useEditState<McpServerConfig> { newConfig ->
        // Saving from Settings is an interactive edit: switch a headless-created connection
        // back to the interactive egress context, and never carry OAuth credentials over to
        // a new transport/URL endpoint.
        mcpManager.markNextConnectionHeadless(newConfig.id, false)
        vm.updateSettings { latest ->
            latest.copy(
                mcpServers = latest.mcpServers.map { existing ->
                    if (existing.id == newConfig.id) {
                        newConfig.withOAuthClearedIfEndpointChanged(existing)
                    } else existing
                }
            )
        }
    }
    var showImportDialog by remember { mutableStateOf(false) }
    var pendingExportJson by remember { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val payload = pendingExportJson.also { pendingExportJson = null }
        if (uri == null || payload == null) return@rememberLauncherForActivityResult
        runCatching {
            val output = context.contentResolver.openOutputStream(uri)
                ?: error(context.getString(R.string.setting_mcp_page_export_failed))
            output.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        }.onSuccess {
            toaster.show(
                context.getString(R.string.setting_mcp_page_export_done),
                type = ToastType.Success,
            )
        }.onFailure { err ->
            toaster.show(
                context.getString(R.string.setting_mcp_page_export_failed_detail, err.message.orEmpty()),
                type = ToastType.Error,
            )
        }
    }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.setting_mcp_page_title))
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    IconButton(
                        onClick = {
                            if (mcpConfigs.isEmpty()) {
                                toaster.show(
                                    context.getString(R.string.setting_mcp_page_no_mcp_servers_found),
                                    type = ToastType.Normal,
                                )
                            } else {
                                pendingExportJson = McpJsonImporter().export(mcpConfigs)
                                exportLauncher.launch("mcp-servers.json")
                            }
                        }
                    ) {
                        Icon(HugeIcons.Download01, stringResource(R.string.setting_mcp_page_export_title))
                    }
                    IconButton(
                        onClick = {
                            showImportDialog = true
                        }
                    ) {
                        Icon(HugeIcons.FileImport, stringResource(R.string.setting_mcp_page_import_title))
                    }
                    IconButton(
                        onClick = {
                            creationState.open(McpServerConfig.StreamableHTTPServer())
                        }
                    ) {
                        Icon(HugeIcons.Add01, stringResource(R.string.add))
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor
    ) { innerPadding ->
        val status by mcpManager.syncingStatus.collectAsStateWithLifecycle()
        val state = rememberPullToRefreshState()
        val loading = status.values.any { it == McpStatus.Connecting || it is McpStatus.Reconnecting }
        val layoutDirection = LocalLayoutDirection.current
        PullToRefreshBox(
            isRefreshing = loading,
            onRefresh = {
                scope.launch {
                    mcpManager.syncAll()
                }
            },
            state = state,
            modifier = Modifier.fillMaxSize()
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(
                    start = innerPadding.calculateStartPadding(layoutDirection) + 16.dp,
                    top = innerPadding.calculateTopPadding() + 16.dp,
                    end = innerPadding.calculateEndPadding(layoutDirection) + 16.dp,
                    bottom = innerPadding.calculateBottomPadding() + 16.dp,
                )
            ) {
                items(mcpConfigs, key = { it.id }) { mcpConfig ->
                    McpServerItem(
                        item = mcpConfig,
                        onEdit = {
                            editState.open(mcpConfig)
                        },
                        onDelete = {
                            val targetId = mcpConfig.id
                            vm.updateSettings { latest ->
                                latest.copy(
                                    mcpServers = latest.mcpServers.filter { it.id != targetId }
                                )
                            }
                            scope.launch {
                                runCatching { mcpManager.removeClient(mcpConfig) }
                            }
                        },
                        modifier = Modifier.animateItem()
                    )
                }
            }

            if (mcpConfigs.isEmpty()) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(text = stringResource(R.string.setting_mcp_page_no_mcp_servers_found))
                    Text(
                        text = stringResource(R.string.setting_mcp_page_add_one_to_get_started),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
    McpServerConfigModal(
        state = creationState,
        existingConfigs = mcpConfigs,
        workspaces = workspaces,
        defaultWorkspaceId = defaultWorkspaceId,
    )
    McpServerConfigModal(
        state = editState,
        existingConfigs = mcpConfigs,
        workspaces = workspaces,
        defaultWorkspaceId = defaultWorkspaceId,
        onDelete = { configToDelete ->
            val targetId = configToDelete.id
            vm.updateSettings { latest ->
                latest.copy(
                    mcpServers = latest.mcpServers.filter { it.id != targetId }
                )
            }
            scope.launch {
                runCatching { mcpManager.removeClient(configToDelete) }
            }
        },
    )
    if (showImportDialog) {
        McpImportModal(
            defaultWorkspaceId = defaultWorkspaceId,
            validWorkspaceIds = validWorkspaceIds,
            existingNames = mcpConfigs.map { it.commonOptions.name }.toSet(),
            onDismiss = { showImportDialog = false },
            onImport = { result ->
                val existingNow = mcpConfigs.map { it.commonOptions.name.trim().lowercase() }.toSet()
                val seenNow = existingNow.toMutableSet()
                val addedNow = result.configs.count { seenNow.add(it.commonOptions.name.trim().lowercase()) }
                if (addedNow > 0) {
                    vm.updateSettings { latest ->
                        val existingNames = latest.mcpServers.map { it.commonOptions.name.trim().lowercase() }.toSet()
                        val seen = existingNames.toMutableSet()
                        val toAdd = result.configs.filter { seen.add(it.commonOptions.name.trim().lowercase()) }
                        latest.copy(mcpServers = latest.mcpServers + toAdd)
                    }
                }
                val added = addedNow
                val skipped = result.issues.size + (result.configs.size - added)
                if (added > 0 && skipped > 0) {
                    toaster.show(
                        context.getString(R.string.setting_mcp_import_partial, added, skipped),
                        type = ToastType.Warning,
                    )
                } else if (added > 0) {
                    toaster.show(
                        context.getString(R.string.setting_mcp_import_success, added),
                        type = ToastType.Success,
                    )
                } else {
                    toaster.show(
                        context.getString(R.string.setting_mcp_page_import_no_valid_config),
                        type = ToastType.Error,
                    )
                }
                if (added > 0) showImportDialog = false
            }
        )
    }
}

@Composable
private fun McpServerItem(
    item: McpServerConfig,
    modifier: Modifier = Modifier,
    onDelete: () -> Unit,
    onEdit: (McpServerConfig) -> Unit,
) {
    val mcpManager = koinInject<McpManager>()
    val status by mcpManager.getStatus(item).collectAsStateWithLifecycle(McpStatus.Idle)
    var errorDetail by remember { mutableStateOf<McpStatus.Error?>(null) }
    val dismissBoxState = rememberSwipeToDismissBoxState()
    val scope = rememberCoroutineScope()
    var menuExpanded by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(dismissBoxState.currentValue) {
        if (dismissBoxState.currentValue == androidx.compose.material3.SwipeToDismissBoxValue.EndToStart) {
            showDeleteConfirm = true
            dismissBoxState.reset()
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.setting_mcp_delete_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.setting_mcp_delete_body,
                        item.commonOptions.name.ifBlank { "MCP" },
                    )
                )
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDelete()
                    }
                ) {
                    Text(
                        text = stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
        )
    }

    errorDetail?.let { error ->
        val context = LocalContext.current
        val fullText = remember(error) {
            RequestLogRedaction.redactText(error.detail ?: error.message)
        }
        AlertDialog(
            onDismissRequest = { errorDetail = null },
            title = { Text(item.commonOptions.name.ifBlank { "MCP" }) },
            text = {
                SelectionContainer {
                    Text(
                        text = fullText,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        context.writeClipboardText(fullText)
                        errorDetail = null
                    }
                ) {
                    Text(stringResource(R.string.copy))
                }
            },
            dismissButton = {
                TextButton(onClick = { errorDetail = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
    SwipeToDismissBox(
        state = dismissBoxState,
        backgroundContent = {
            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                FilledTonalIconButton(
                    onClick = {
                        scope.launch { dismissBoxState.reset() }
                    }
                ) {
                    Icon(HugeIcons.Cancel01, null)
                }
                FilledTonalIconButton(
                    onClick = {
                        showDeleteConfirm = true
                        scope.launch { dismissBoxState.reset() }
                    }
                ) {
                    Icon(HugeIcons.Delete01, stringResource(R.string.delete))
                }
            }
        },
        enableDismissFromStartToEnd = false,
        enableDismissFromEndToStart = true,
        modifier = modifier
    ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (status) {
                    McpStatus.Idle -> Icon(HugeIcons.MessageBlocked, null)
                    McpStatus.Connecting -> CircularProgressIndicator(
                        modifier = Modifier.size(
                            24.dp
                        )
                    )

                    McpStatus.Connected -> Icon(HugeIcons.McpServer, null)
                    is McpStatus.Reconnecting -> CircularProgressIndicator(
                        modifier = Modifier.size(24.dp)
                    )
                    is McpStatus.Error -> Icon(HugeIcons.AlertCircle, null)
                    McpStatus.NeedsAuthorization -> Icon(HugeIcons.AlertCircle, null)
                    McpStatus.Authorizing -> CircularProgressIndicator(
                        modifier = Modifier.size(24.dp)
                    )
                    McpStatus.WaitingForWorkspace -> Icon(HugeIcons.MessageBlocked, null)
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = item.commonOptions.name,
                            style = MaterialTheme.typography.titleLarge,
                        )
                        val dotColor =
                            if (item.commonOptions.enable) MaterialTheme.extendColors.green6 else MaterialTheme.extendColors.red6
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .drawWithContent {
                                    drawCircle(
                                        color = dotColor
                                    )
                                }
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Tag(type = TagType.SUCCESS) {
                            when (item) {
                                is McpServerConfig.SseTransportServer -> Text("SSE")
                                is McpServerConfig.StreamableHTTPServer -> Text("Streamable HTTP")
                                is McpServerConfig.StdioTransportServer -> Text("Stdio")
                            }
                        }
                    }
                    if (status is McpStatus.Error) {
                        val error = status as McpStatus.Error
                        Text(
                            text = error.message,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable { errorDetail = error },
                        )
                    }
                    if (status == McpStatus.NeedsAuthorization) {
                        val context = LocalContext.current
                        Text(
                            text = stringResource(R.string.setting_mcp_oauth_required),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Button(
                            onClick = { mcpManager.startAuthorization(item, context) },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.setting_mcp_oauth_authorize))
                        }
                    }
                    if (status == McpStatus.Authorizing) {
                        Text(
                            text = stringResource(R.string.setting_mcp_oauth_authorizing),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        TextButton(
                            onClick = { mcpManager.cancelAuthorization(item) },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.setting_mcp_oauth_cancel))
                        }
                    }
                    if (status == McpStatus.WaitingForWorkspace) {
                        Text(
                            text = stringResource(R.string.setting_mcp_page_waiting_workspace),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(
                            imageVector = HugeIcons.MoreVertical,
                            contentDescription = stringResource(R.string.more_options),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.setting_provider_action_configure)) },
                            leadingIcon = { Icon(HugeIcons.Settings03, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onEdit(item)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.setting_mcp_page_reconnect)) },
                            leadingIcon = { Icon(HugeIcons.Refresh01, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                scope.launch {
                                    runCatching { mcpManager.forceResync(item.id) }
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.delete),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = HugeIcons.Delete01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                showDeleteConfirm = true
                            },
                        )
                    }
                }
            }
        }
    }

@Composable
private fun McpServerConfigModal(
    state: EditState<McpServerConfig>,
    existingConfigs: List<McpServerConfig>,
    workspaces: List<WorkspaceEntity>,
    defaultWorkspaceId: String?,
    onDelete: ((McpServerConfig) -> Unit)? = null,
) {
    state.EditStateContent { config, updateValue ->
        val pagerState = rememberPagerState { 2 }
        val scope = rememberCoroutineScope()
        var showDeleteConfirm by remember { mutableStateOf(false) }
        // Raw stdio env rows are kept outside the persisted Map so duplicates and
        // trim-only collisions stay visible to validation until save succeeds.
        var envDraft by remember(config.id) {
            mutableStateOf(
                (config as? McpServerConfig.StdioTransportServer)
                    ?.env
                    ?.entries
                    ?.map { it.key to it.value }
                    .orEmpty()
            )
        }

        LaunchedEffect(config.id) {
            if (config is McpServerConfig.StdioTransportServer &&
                config.workspaceId.isBlank() &&
                !defaultWorkspaceId.isNullOrBlank()
            ) {
                updateValue(config.copy(workspaceId = defaultWorkspaceId))
            }
        }

        if (showDeleteConfirm && onDelete != null) {
            AlertDialog(
                onDismissRequest = { showDeleteConfirm = false },
                title = { Text(stringResource(R.string.setting_mcp_delete_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.setting_mcp_delete_body,
                            config.commonOptions.name.ifBlank { "MCP" },
                        )
                    )
                },
                dismissButton = {
                    TextButton(onClick = { showDeleteConfirm = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showDeleteConfirm = false
                            state.dismiss()
                            onDelete(config)
                        }
                    ) {
                        Text(
                            text = stringResource(R.string.delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
            )
        }
        ModalBottomSheet(
            onDismissRequest = {
                state.dismiss()
            },
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.9f)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SecondaryTabRow(
                    selectedTabIndex = pagerState.currentPage,
                    containerColor = Color.Transparent
                ) {
                    Tab(
                        selected = pagerState.currentPage == 0,
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(0)
                            }
                        },
                        text = {
                            Text(stringResource(R.string.setting_mcp_page_basic_settings))
                        }
                    )
                    Tab(
                        selected = pagerState.currentPage == 1,
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(1)
                            }
                        },
                        text = {
                            Text(stringResource(R.string.setting_mcp_page_tools))
                        }
                    )
                }
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) { page ->
                    when (page) {
                        0 -> {
                            McpCommonOptionsConfigure(
                                config = config,
                                update = updateValue,
                                workspaces = workspaces,
                                defaultWorkspaceId = defaultWorkspaceId,
                                envDraft = envDraft,
                                onEnvDraftChange = { envDraft = it },
                            )
                        }

                        1 -> {
                            McpToolsConfigure(
                                config = config,
                                update = updateValue,
                            )
                        }
                    }
                }
                val trimmedName = config.commonOptions.name.trim()
                val duplicateName = existingConfigs.any {
                    it.id != config.id &&
                        it.commonOptions.name.trim().equals(trimmedName, ignoreCase = true)
                }
                val headerError = validateMcpHeaderEntries(config.commonOptions.headers)
                val stdioEnvError = (config as? McpServerConfig.StdioTransportServer)
                    ?.let { validateMcpEnvDraft(envDraft) }
                val workspaceValid = when (val c = config) {
                    is McpServerConfig.StdioTransportServer ->
                        c.workspaceId.isNotBlank() && workspaces.any { it.id == c.workspaceId }
                    else -> true
                }
                // stdio 配置除名称外还要求 workspace + command 非空, 与 mcp_add/mcp_update
                // 的 validateStdioFields 保持一致, 不允许保存无法启动的配置
                val canSave = trimmedName.isNotBlank() &&
                    isValidMcpName(trimmedName) &&
                    !duplicateName &&
                    headerError == null &&
                    stdioEnvError == null &&
                    when (config) {
                        is McpServerConfig.StdioTransportServer ->
                            workspaceValid &&
                                config.command.isNotBlank() &&
                                !containsMcpControlChar(config.command, allowTab = false) &&
                                config.args.none { containsMcpControlChar(it, allowTab = false) } &&
                                !containsMcpControlChar(config.cwd, allowTab = false)
                        is McpServerConfig.SseTransportServer -> isValidMcpHttpUrl(config.url)
                        is McpServerConfig.StreamableHTTPServer -> isValidMcpHttpUrl(config.url)
                    }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onDelete != null) {
                        TextButton(
                            onClick = { showDeleteConfirm = true },
                        ) {
                            Text(
                                text = stringResource(R.string.delete),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = { state.dismiss() },
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                    TextButton(
                        onClick = {
                            if (!canSave) return@TextButton
                            val normalizedName = trimmedName
                            val normalizedHeaders = config.commonOptions.headers.map { (k, v) ->
                                k.trim() to v
                            }
                            val normalizedEnv = if (config is McpServerConfig.StdioTransportServer) {
                                buildMcpEnvMap(envDraft) ?: return@TextButton
                            } else null
                            val normalizedConfig = config
                                .withCommonOptions(config.commonOptions.copy(name = normalizedName, headers = normalizedHeaders))
                                .let { c ->
                                    if (c is McpServerConfig.StdioTransportServer) {
                                        c.copy(env = normalizedEnv ?: c.env)
                                    } else c
                                }
                            updateValue(normalizedConfig)
                            state.confirm()
                        },
                        enabled = canSave,
                    ) {
                        Text(stringResource(R.string.setting_mcp_page_save))
                    }
                }
            }
        }
    }
}

private fun McpServerConfig.withCommonOptions(options: McpCommonOptions): McpServerConfig = when (this) {
    is McpServerConfig.SseTransportServer -> copy(commonOptions = options)
    is McpServerConfig.StreamableHTTPServer -> copy(commonOptions = options)
    is McpServerConfig.StdioTransportServer -> copy(commonOptions = options)
}

@Composable
private fun McpCommonOptionsConfigure(
    config: McpServerConfig,
    update: (McpServerConfig) -> Unit,
    workspaces: List<WorkspaceEntity>,
    defaultWorkspaceId: String?,
    envDraft: List<Pair<String, String>>,
    onEnvDraftChange: (List<Pair<String, String>>) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 启用/禁用开关
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_enable))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_enable_desc))
            }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.setting_mcp_page_enable))
                Spacer(Modifier.weight(1f))
                Switch(
                    checked = config.commonOptions.enable,
                    onCheckedChange = { enabled ->
                        update(config.withCommonOptions(config.commonOptions.copy(enable = enabled)))
                    }
                )
            }
        }

        HorizontalDivider()

        // 名称输入框
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_name))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_name_desc))
            }
        ) {
            val nameInvalid = config.commonOptions.name.isNotEmpty() && !isValidMcpName(config.commonOptions.name.trim())
            OutlinedTextField(
                value = config.commonOptions.name,
                onValueChange = { name ->
                    update(config.withCommonOptions(config.commonOptions.copy(name = name)))
                },
                label = { Text(stringResource(R.string.setting_mcp_page_name)) },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.setting_mcp_page_name_placeholder)) },
                isError = nameInvalid,
                supportingText = if (nameInvalid) {
                    { Text(stringResource(R.string.setting_mcp_page_name_invalid)) }
                } else null
            )
        }

        HorizontalDivider()

        // 传输类型选择
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_transport_type))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_transport_type_desc))
            }
        ) {
            val transportTypes = listOf(
                "Streamable HTTP",
                "SSE",
                "Stdio"
            )
            val currentTypeIndex = when (config) {
                is McpServerConfig.StreamableHTTPServer -> 0
                is McpServerConfig.SseTransportServer -> 1
                is McpServerConfig.StdioTransportServer -> 2
            }

            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.fillMaxWidth()
            ) {
                transportTypes.forEachIndexed { index, type ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index, transportTypes.size),
                        onClick = {
                            if (index != currentTypeIndex) {
                                // Changing transport invalidates any OAuth credentials tied to the old endpoint.
                                val commonOptions = config.commonOptions.copy(oauth = null)
                                val newConfig = when (index) {
                                    0 -> McpServerConfig.StreamableHTTPServer(
                                        id = config.id,
                                        commonOptions = commonOptions,
                                        url = when (config) {
                                            is McpServerConfig.SseTransportServer -> config.url
                                            is McpServerConfig.StreamableHTTPServer -> config.url
                                            is McpServerConfig.StdioTransportServer -> ""
                                        }
                                    )

                                    1 -> McpServerConfig.SseTransportServer(
                                        id = config.id,
                                        commonOptions = commonOptions,
                                        url = when (config) {
                                            is McpServerConfig.SseTransportServer -> config.url
                                            is McpServerConfig.StreamableHTTPServer -> config.url
                                            is McpServerConfig.StdioTransportServer -> ""
                                        }
                                    )

                                    2 -> McpServerConfig.StdioTransportServer(
                                        id = config.id,
                                        commonOptions = commonOptions,
                                        workspaceId = defaultWorkspaceId.orEmpty(),
                                    )

                                    else -> config
                                }
                                update(newConfig)
                            }
                        },
                        selected = index == currentTypeIndex
                    ) {
                        Text(type)
                    }
                }
            }
        }

        HorizontalDivider()

        // 服务器地址配置 (sse/http) / stdio 进程配置
        if (config is McpServerConfig.StdioTransportServer) {
            StdioConfigure(
                config = config,
                update = update,
                workspaces = workspaces,
                defaultWorkspaceId = defaultWorkspaceId,
                envDraft = envDraft,
                onEnvDraftChange = onEnvDraftChange,
            )
        } else {
            FormItem(
                label = {
                    Text(stringResource(R.string.setting_mcp_page_server_url))
                },
                description = {
                    Text(
                        when (config) {
                            is McpServerConfig.SseTransportServer -> stringResource(R.string.setting_mcp_page_sse_url_desc)
                            is McpServerConfig.StreamableHTTPServer -> stringResource(R.string.setting_mcp_page_streamable_http_url_desc)
                            is McpServerConfig.StdioTransportServer -> ""
                        }
                    )
                }
            ) {
                OutlinedTextField(
                    value = when (config) {
                        is McpServerConfig.SseTransportServer -> config.url
                        is McpServerConfig.StreamableHTTPServer -> config.url
                        is McpServerConfig.StdioTransportServer -> ""
                    },
                    onValueChange = { url ->
                        update(
                            when (config) {
                                is McpServerConfig.SseTransportServer -> config.copy(url = url)
                                is McpServerConfig.StreamableHTTPServer -> config.copy(url = url)
                                is McpServerConfig.StdioTransportServer -> config
                            }
                        )
                    },
                    label = { Text(stringResource(R.string.setting_mcp_page_url_label)) },
                    modifier = Modifier.fillMaxWidth(),
                    isError = (when (config) {
                        is McpServerConfig.SseTransportServer -> config.url
                        is McpServerConfig.StreamableHTTPServer -> config.url
                        is McpServerConfig.StdioTransportServer -> ""
                    }).isNotBlank() && !isValidMcpHttpUrl(
                        when (config) {
                            is McpServerConfig.SseTransportServer -> config.url
                            is McpServerConfig.StreamableHTTPServer -> config.url
                            is McpServerConfig.StdioTransportServer -> ""
                        }
                    ),
                    supportingText = {
                        val url = when (config) {
                            is McpServerConfig.SseTransportServer -> config.url
                            is McpServerConfig.StreamableHTTPServer -> config.url
                            is McpServerConfig.StdioTransportServer -> ""
                        }
                        if (url.isNotBlank() && !isValidMcpHttpUrl(url)) {
                            Text(
                                stringResource(R.string.setting_mcp_page_url_invalid),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    },
                    placeholder = {
                        Text(
                            when (config) {
                                is McpServerConfig.SseTransportServer -> stringResource(R.string.setting_mcp_page_sse_url_placeholder)
                                is McpServerConfig.StreamableHTTPServer -> stringResource(R.string.setting_mcp_page_streamable_http_url_placeholder)
                                is McpServerConfig.StdioTransportServer -> ""
                            }
                        )
                    }
                )
            }
        }

        HorizontalDivider()

        // 请求头配置
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_custom_headers))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_custom_headers_desc))
            }
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                var headersDraft by remember(config.id) {
                    mutableStateOf(config.commonOptions.headers)
                }
                val headerError = validateMcpHeaderEntries(headersDraft)
                fun setHeaders(next: List<Pair<String, String>>) {
                    headersDraft = next
                    update(config.withCommonOptions(config.commonOptions.copy(headers = next)))
                }
                headersDraft.forEachIndexed { index, header ->
                    key(index) {
                        var headerValueVisible by rememberSaveable(config.id, index) { mutableStateOf(false) }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                OutlinedTextField(
                                    value = header.first,
                                    onValueChange = { newName ->
                                        val updated = headersDraft.toMutableList()
                                        updated[index] = newName to updated[index].second
                                        setHeaders(updated)
                                    },
                                    label = { Text(stringResource(R.string.setting_mcp_page_header_name)) },
                                    modifier = Modifier.fillMaxWidth(),
                                    isError = headerError != null,
                                    placeholder = { Text(stringResource(R.string.setting_mcp_page_header_name_placeholder)) }
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = header.second,
                                    onValueChange = { newValue ->
                                        val updated = headersDraft.toMutableList()
                                        updated[index] = updated[index].first to newValue
                                        setHeaders(updated)
                                    },
                                    label = { Text(stringResource(R.string.setting_mcp_page_header_value)) },
                                    modifier = Modifier.fillMaxWidth(),
                                    visualTransformation = if (headerValueVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { headerValueVisible = !headerValueVisible }) {
                                            Icon(
                                                if (headerValueVisible) HugeIcons.ViewOff else HugeIcons.View,
                                                contentDescription = stringResource(if (headerValueVisible) R.string.accessibility_hide_password else R.string.accessibility_show_password)
                                            )
                                        }
                                    },
                                    placeholder = { Text(stringResource(R.string.setting_mcp_page_header_value_placeholder)) }
                                )
                            }
                            IconButton(onClick = {
                                val updated = headersDraft.toMutableList()
                                updated.removeAt(index)
                                setHeaders(updated)
                            }) {
                                Icon(
                                    HugeIcons.Delete01,
                                    contentDescription = stringResource(R.string.setting_mcp_page_delete_header)
                                )
                            }
                        }
                    }
                }
                if (headerError != null) {
                    Text(
                        text = stringResource(
                            when (headerError) {
                                McpValueError.BlankKey -> R.string.setting_mcp_editor_key_blank
                                McpValueError.DuplicateKey -> R.string.setting_mcp_editor_key_duplicate
                                McpValueError.InvalidHeaderName -> R.string.setting_mcp_editor_header_invalid
                                McpValueError.ControlCharacter -> R.string.setting_mcp_editor_control_char
                                McpValueError.TooManyEntries -> R.string.setting_mcp_editor_too_many
                            }
                        ),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Button(
                    onClick = { setHeaders(headersDraft + ("" to "")) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        HugeIcons.Add01,
                        contentDescription = stringResource(R.string.setting_mcp_page_add_header)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.setting_mcp_page_add_header))
                }
            }
        }
    }
}

@Composable
private fun StdioConfigure(
    config: McpServerConfig.StdioTransportServer,
    update: (McpServerConfig) -> Unit,
    workspaces: List<WorkspaceEntity>,
    defaultWorkspaceId: String?,
    envDraft: List<Pair<String, String>>,
    onEnvDraftChange: (List<Pair<String, String>>) -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // workspace 选择器
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_stdio_workspace))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_stdio_workspace_desc))
            }
        ) {
            var workspaceMenuExpanded by remember { mutableStateOf(false) }
            val selectedWorkspace = workspaces.firstOrNull { it.id == config.workspaceId }
            val workspaceError = config.workspaceId.isNotBlank() && selectedWorkspace == null
            Box {
                OutlinedButton(
                    onClick = { workspaceMenuExpanded = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = selectedWorkspace?.let { "${it.name} (${it.id.take(8)})" }
                            ?: config.workspaceId.ifBlank {
                                stringResource(R.string.setting_mcp_page_stdio_workspace_placeholder)
                            },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(HugeIcons.ArrowDown01, contentDescription = null)
                }
                DropdownMenu(
                    expanded = workspaceMenuExpanded,
                    onDismissRequest = { workspaceMenuExpanded = false },
                ) {
                    workspaces.forEach { ws ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(ws.name)
                                    Text(
                                        text = ws.id,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            onClick = {
                                workspaceMenuExpanded = false
                                update(config.copy(workspaceId = ws.id))
                            },
                        )
                    }
                }
            }
            if (workspaces.isEmpty()) {
                Text(
                    text = stringResource(R.string.setting_mcp_page_stdio_workspace_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (workspaceError) {
                Text(
                    text = stringResource(R.string.setting_mcp_page_stdio_workspace_invalid),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!defaultWorkspaceId.isNullOrBlank() && config.workspaceId != defaultWorkspaceId) {
                TextButton(
                    onClick = { update(config.copy(workspaceId = defaultWorkspaceId)) },
                ) {
                    Text(stringResource(R.string.setting_mcp_page_stdio_workspace_use_bot))
                }
            }
        }

        HorizontalDivider()

        // command 输入
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_stdio_command))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_stdio_command_desc))
            }
        ) {
            OutlinedTextField(
                value = config.command,
                onValueChange = { command ->
                    update(config.copy(command = command))
                },
                label = { Text(stringResource(R.string.setting_mcp_page_stdio_command)) },
                modifier = Modifier.fillMaxWidth(),
                isError = containsMcpControlChar(config.command, allowTab = false),
                // command 是单个可执行文件, 脚本路径应放 args
                placeholder = { Text(stringResource(R.string.setting_mcp_page_stdio_command_placeholder)) }
            )
        }

        HorizontalDivider()

        // args 输入 (每行一个)
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_stdio_args))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_stdio_args_desc))
            }
        ) {
            var argsText by remember(config.id) { mutableStateOf(config.args.joinToString("\n")) }
            OutlinedTextField(
                value = argsText,
                onValueChange = { text ->
                    argsText = text
                    val parsed = text.split('\n')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    update(config.copy(args = parsed))
                },
                label = { Text(stringResource(R.string.setting_mcp_page_stdio_args)) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2
            )
        }

        HorizontalDivider()

        // cwd 输入
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_stdio_cwd))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_stdio_cwd_desc))
            }
        ) {
            OutlinedTextField(
                value = config.cwd,
                onValueChange = { cwd ->
                    update(config.copy(cwd = cwd))
                },
                label = { Text(stringResource(R.string.setting_mcp_page_stdio_cwd)) },
                modifier = Modifier.fillMaxWidth(),
                isError = containsMcpControlChar(config.cwd, allowTab = false),
                // cwd 是相对 workspace 文件目录的路径 (契约), 不是 rootfs 绝对路径
                placeholder = { Text(stringResource(R.string.setting_mcp_page_stdio_cwd_placeholder)) }
            )
        }

        HorizontalDivider()

        // env 编辑器 (key/value, 值掩码显示)
        FormItem(
            label = {
                Text(stringResource(R.string.setting_mcp_page_stdio_env))
            },
            description = {
                Text(stringResource(R.string.setting_mcp_page_stdio_env_desc))
            }
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val envError = validateMcpEnvDraft(envDraft)
                envDraft.forEachIndexed { index, (key, value) ->
                    key(index) {
                        var envValueVisible by rememberSaveable(config.id, index) { mutableStateOf(false) }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                OutlinedTextField(
                                    value = key,
                                    onValueChange = { newKey ->
                                        val updated = envDraft.toMutableList()
                                        updated[index] = newKey to updated[index].second
                                        onEnvDraftChange(updated)
                                    },
                                    label = { Text(stringResource(R.string.setting_mcp_page_stdio_env_key)) },
                                    modifier = Modifier.fillMaxWidth(),
                                    isError = envError != null,
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = value,
                                    onValueChange = { newValue ->
                                        val updated = envDraft.toMutableList()
                                        updated[index] = updated[index].first to newValue
                                        onEnvDraftChange(updated)
                                    },
                                    label = { Text(stringResource(R.string.setting_mcp_page_stdio_env_value)) },
                                    modifier = Modifier.fillMaxWidth(),
                                    visualTransformation = if (envValueVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { envValueVisible = !envValueVisible }) {
                                            Icon(
                                                if (envValueVisible) HugeIcons.ViewOff else HugeIcons.View,
                                                contentDescription = null
                                            )
                                        }
                                    }
                                )
                            }
                            IconButton(onClick = {
                                val updated = envDraft.toMutableList()
                                updated.removeAt(index)
                                onEnvDraftChange(updated)
                            }) {
                                Icon(
                                    HugeIcons.Delete01,
                                    contentDescription = stringResource(R.string.setting_mcp_page_stdio_delete_env)
                                )
                            }
                        }
                    }
                }
                if (envError != null) {
                    Text(
                        text = stringResource(
                            when (envError) {
                                McpValueError.BlankKey -> R.string.setting_mcp_editor_key_blank
                                McpValueError.DuplicateKey -> R.string.setting_mcp_editor_key_duplicate
                                McpValueError.InvalidHeaderName -> R.string.setting_mcp_editor_header_invalid
                                McpValueError.ControlCharacter -> R.string.setting_mcp_editor_control_char
                                McpValueError.TooManyEntries -> R.string.setting_mcp_editor_too_many
                            }
                        ),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Button(
                    onClick = { onEnvDraftChange(envDraft + ("" to "")) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        HugeIcons.Add01,
                        contentDescription = stringResource(R.string.setting_mcp_page_stdio_add_env)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.setting_mcp_page_stdio_add_env))
                }
            }
        }
    }
}

@Composable
private fun McpToolsConfigure(
    config: McpServerConfig,
    update: (McpServerConfig) -> Unit,
) {
    val mcpManager = koinInject<McpManager>()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (mcpManager.getClient(config) == null) {
            item {
                Text(stringResource(R.string.setting_mcp_page_tools_unavailable_message))
            }
        }
        items(config.commonOptions.tools, key = { it.name }) { tool ->
            McpToolCard(
                tool = tool,
                onEnableChange = { newVal ->
                    update(
                        config.clone(
                            commonOptions = config.commonOptions.copy(
                                tools = config.commonOptions.tools.map {
                                    if (tool.name == it.name) {
                                        it.copy(enable = newVal)
                                    } else {
                                        it
                                    }
                                }
                            )
                        )
                    )
                },
                onNeedsApprovalChange = { newVal ->
                    update(
                        config.clone(
                            commonOptions = config.commonOptions.copy(
                                tools = config.commonOptions.tools.map {
                                    if (tool.name == it.name) {
                                        it.copy(needsApproval = newVal)
                                    } else {
                                        it
                                    }
                                }
                            )
                        )
                    )
                }
            )
        }
    }
}

@Composable
private fun McpToolCard(
    tool: McpTool,
    onEnableChange: (Boolean) -> Unit,
    onNeedsApprovalChange: (Boolean) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = CustomColors.listItemColors.containerColor
        )
    ) {
        Column(
            modifier = Modifier
                .animateContentSize()
                .fillMaxWidth()
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // 第一行：工具名字和3个按钮
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tool.name,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // 需要审批开关
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.setting_mcp_page_needs_approval),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Switch(
                        checked = tool.needsApproval,
                        onCheckedChange = onNeedsApprovalChange,
                        size = SwitchSize.Small
                    )
                }
                // 启用开关
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.setting_mcp_page_enable),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Switch(
                        checked = tool.enable,
                        onCheckedChange = onEnableChange,
                        size = SwitchSize.Small
                    )
                }
                // 展开/收起按钮
                IconButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = stringResource(if (expanded) R.string.code_block_collapse else R.string.code_block_expand),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            // 展开后显示描述和参数
            if (expanded) {
                // 描述
                if (!tool.description.isNullOrBlank()) {
                    Text(
                        text = tool.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    )
                }
                // 参数标签
                tool.inputSchema?.let { it as? InputSchema.Obj }?.let { schema ->
                    if (schema.properties.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            schema.properties.forEach { (key, _) ->
                                Tag(
                                    type = if (schema.required?.contains(key) == true) TagType.INFO else TagType.DEFAULT
                                ) {
                                    Text(
                                        text = key,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun mcprIssueText(issue: McpImportIssue): String = when (issue) {
    is McpImportIssue.Parse -> stringResource(R.string.setting_mcp_page_import_parse_error, issue.message)
    McpImportIssue.MissingServers -> stringResource(R.string.setting_mcp_import_missing_servers)
    McpImportIssue.NoValidConfig -> stringResource(R.string.setting_mcp_page_import_no_valid_config)
    is McpImportIssue.EntryNotObject -> stringResource(R.string.setting_mcp_import_entry_not_object, issue.name)
    is McpImportIssue.InvalidName -> stringResource(R.string.setting_mcp_import_invalid_name, issue.name)
    is McpImportIssue.DuplicateName -> stringResource(R.string.setting_mcp_import_duplicate_name, issue.name)
    is McpImportIssue.UnsupportedTransport ->
        stringResource(R.string.setting_mcp_import_unsupported_transport, issue.name, issue.type)
    is McpImportIssue.UrlRequired -> stringResource(R.string.setting_mcp_import_url_required, issue.name, issue.type)
    is McpImportIssue.InvalidUrl -> stringResource(R.string.setting_mcp_import_url_invalid, issue.name, issue.url)
    is McpImportIssue.WorkspaceRequired -> stringResource(R.string.setting_mcp_import_stdio_workspace_required, issue.name)
    is McpImportIssue.WorkspaceNotFound ->
        stringResource(R.string.setting_mcp_import_workspace_not_found, issue.name, issue.workspaceId)
    is McpImportIssue.CommandRequired -> stringResource(R.string.setting_mcp_import_stdio_command_required, issue.name)
    is McpImportIssue.InvalidFields -> stringResource(R.string.setting_mcp_import_invalid_fields, issue.name, issue.message)
}

@Composable
private fun McpImportModal(
    defaultWorkspaceId: String?,
    validWorkspaceIds: Set<String>,
    existingNames: Set<String>,
    onDismiss: () -> Unit,
    onImport: (McpImportParseResult) -> Unit,
) {
    var jsonText by remember { mutableStateOf("") }
    var issues by remember { mutableStateOf<List<McpImportIssue>?>(null) }
    var importable by remember { mutableStateOf<McpImportParseResult?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.7f)
                .padding(16.dp)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(stringResource(R.string.setting_mcp_page_import_title), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.setting_mcp_page_import_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = jsonText,
                onValueChange = {
                    jsonText = it
                    issues = null
                    importable = null
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                placeholder = { Text("{ \"mcpServers\": { ... } }") },
                isError = issues?.isNotEmpty() == true,
                supportingText = issues?.takeIf { it.isNotEmpty() }?.let { list ->
                    {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            list.take(8).forEach { issue ->
                                Text(mcprIssueText(issue), color = MaterialTheme.colorScheme.error)
                            }
                            if (list.size > 8) {
                                Text(
                                    stringResource(R.string.setting_mcp_import_more_issues, list.size - 8),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    enabled = jsonText.isNotBlank(),
                    onClick = {
                        val pending = importable
                        if (pending != null) {
                            onImport(pending)
                            return@Button
                        }
                        val result = McpJsonImporter(
                            defaultWorkspaceId = defaultWorkspaceId,
                            validWorkspaceIds = validWorkspaceIds,
                            existingNames = existingNames,
                        ).parse(jsonText.trim())
                        issues = result.issues
                        when {
                            result.configs.isEmpty() -> {
                                importable = null
                                if (result.issues.isEmpty()) {
                                    issues = listOf(McpImportIssue.NoValidConfig)
                                }
                            }
                            result.issues.isNotEmpty() -> {
                                // Keep valid entries importable; user confirms the partial batch.
                                importable = result
                            }
                            else -> onImport(result)
                        }
                    }
                ) {
                    Text(
                        if (importable != null) {
                            stringResource(R.string.setting_mcp_import_partial_confirm, importable!!.configs.size)
                        } else {
                            stringResource(R.string.setting_mcp_page_import_confirm)
                        }
                    )
                }
            }
        }
    }
}
