package me.rerere.rikkahub.ui.pages.history;

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Delete01
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxDefaults
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.toLocalDateTime
import org.koin.androidx.compose.koinViewModel

@Composable
fun HistoryPage(
    initialFilter: String = "all",
    vm: HistoryVM = koinViewModel(),
) {
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var showDeleteAllDialog by remember { mutableStateOf(false) }
    var showFolderDialog by remember { mutableStateOf(false) }

    LaunchedEffect(initialFilter) {
        vm.setFilter(HistoryFilter.fromWire(initialFilter))
    }

    val conversations by vm.conversations.collectAsStateWithLifecycle()
    val activeFilter by vm.filter.collectAsStateWithLifecycle()
    val folders by vm.folders.collectAsStateWithLifecycle()
    val selectedFolderId by vm.selectedFolderId.collectAsStateWithLifecycle()
    val sessionKindByConvId by vm.sessionKindByConvId.collectAsStateWithLifecycle()
    val deletableCount = remember(conversations) {
        conversations.count { it.id != MAIN_BOT_CONVERSATION_ID }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.history_page_title))
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    IconButton(
                        onClick = { showFolderDialog = true }
                    ) {
                        Icon(
                            HugeIcons.Folder01,
                            contentDescription = stringResource(R.string.history_folder_manage),
                        )
                    }
                    IconButton(
                        onClick = {
                            navController.navigate(Screen.MessageSearch)
                        }
                    ) {
                        Icon(
                            HugeIcons.GlobalSearch,
                            contentDescription = stringResource(R.string.history_page_search_messages)
                        )
                    }
                    IconButton(
                        enabled = deletableCount > 0,
                        onClick = {
                            showDeleteAllDialog = true
                        }
                    ) {
                        Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.history_page_delete_all))
                    }
                }
            )
        },
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState)
        }
    ) { contentPadding ->
        val snackMessageDeleted = stringResource(R.string.history_page_conversation_deleted)
        val snackMessageUndo = stringResource(R.string.history_page_undo)
        LazyColumn(
            contentPadding = contentPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "history_scope_filter") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = activeFilter == HistoryFilter.ALL && selectedFolderId == null,
                            onClick = {
                                vm.selectFolder(null)
                                vm.setFilter(HistoryFilter.ALL)
                            },
                            label = { Text(stringResource(R.string.history_filter_all)) },
                        )
                        FilterChip(
                            selected = activeFilter == HistoryFilter.SCRATCHPADS,
                            onClick = { vm.setFilter(HistoryFilter.SCRATCHPADS) },
                            label = { Text(stringResource(R.string.bot_scratchpad_title)) },
                        )
                        FilterChip(
                            selected = activeFilter == HistoryFilter.TASKS,
                            onClick = { vm.setFilter(HistoryFilter.TASKS) },
                            label = { Text(stringResource(R.string.history_filter_tasks)) },
                        )
                        FilterChip(
                            selected = activeFilter == HistoryFilter.CURRENT_ASSISTANT && selectedFolderId == null,
                            onClick = {
                                vm.selectFolder(null)
                                vm.setFilter(HistoryFilter.CURRENT_ASSISTANT)
                            },
                            label = { Text(stringResource(R.string.history_filter_current_assistant)) },
                        )
                    }
                    if (folders.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            folders.forEach { folder ->
                                FilterChip(
                                    selected = selectedFolderId == folder.id,
                                    onClick = {
                                        vm.selectFolder(if (selectedFolderId == folder.id) null else folder.id)
                                    },
                                    label = { Text(folder.name) },
                                )
                            }
                        }
                    }
                }
            }
            items(conversations, key = { it.id }) { conversation ->
                val kind = sessionKindByConvId[conversation.id]
                SwipeableConversationItem(
                    conversation = conversation,
                    sessionKind = kind,
                    onClick = {
                        if (kind == SessionKind.TASK) {
                            navController.navigate(Screen.TaskDetail(conversation.id.toString()))
                        } else {
                            navigateToChatPage(navController, conversation.id)
                        }
                    },
                    onDelete = {
                        scope.launch {
                            // P0-02: Soft-delete during the Undo window so DB rows, SCRATCHPAD
                            // privacy tags, TaskArtifacts, and staged files remain intact on Undo.
                            vm.stageDeleteConversation(conversation)
                            val result = snackbarHostState.showSnackbar(
                                message = snackMessageDeleted,
                                actionLabel = snackMessageUndo,
                                withDismissAction = true,
                            )
                            if (result == SnackbarResult.ActionPerformed) {
                                vm.undoStagedDelete(conversation.id)
                            } else {
                                vm.commitStagedDelete(conversation.id)
                            }
                        }
                    },
                    onTogglePin = { vm.togglePinStatus(conversation.id) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem()
                )
            }
        }
    }

    if (showDeleteAllDialog) {
        val scopeLabel = when {
            selectedFolderId != null -> {
                val folderName = folders.firstOrNull { it.id == selectedFolderId }?.name
                    ?: stringResource(R.string.history_delete_scope_current_folder)
                stringResource(R.string.history_delete_scope_folder, folderName)
            }
            activeFilter == HistoryFilter.SCRATCHPADS -> stringResource(R.string.history_delete_scope_scratchpads)
            activeFilter == HistoryFilter.TASKS -> stringResource(R.string.history_delete_scope_tasks)
            activeFilter == HistoryFilter.CURRENT_ASSISTANT -> stringResource(R.string.history_delete_scope_current_assistant)
            else -> stringResource(R.string.history_delete_scope_all)
        }
        AlertDialog(
            onDismissRequest = { showDeleteAllDialog = false },
            title = { Text(stringResource(R.string.history_page_delete_all_conversations)) },
            text = {
                Text(stringResource(R.string.history_delete_all_confirm_body, scopeLabel, deletableCount))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteVisibleConversations()
                        showDeleteAllDialog = false
                    }
                ) {
                    Text(stringResource(R.string.history_page_delete))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteAllDialog = false }
                ) {
                    Text(stringResource(R.string.history_page_cancel))
                }
            }
        )
    }

    if (showFolderDialog) {
        HistoryFolderManageDialog(
            folders = folders,
            onCreate = { vm.createFolder(it) },
            onRename = { id, name -> vm.renameFolder(id, name) },
            onDelete = { vm.deleteFolder(it) },
            onDismiss = { showFolderDialog = false },
        )
    }
}

@Composable
private fun HistoryFolderManageDialog(
    folders: List<Folder>,
    onCreate: (String) -> Unit,
    onRename: (kotlin.uuid.Uuid, String) -> Unit,
    onDelete: (kotlin.uuid.Uuid) -> Unit,
    onDismiss: () -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    var renamingFolder by remember { mutableStateOf<Folder?>(null) }
    var renameText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.history_folder_manage)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.history_folder_name_placeholder)) },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        enabled = newName.isNotBlank(),
                        onClick = {
                            onCreate(newName)
                            newName = ""
                        },
                    ) {
                        Text(stringResource(R.string.history_folder_create))
                    }
                }
                if (folders.isEmpty()) {
                    Text(
                        text = stringResource(R.string.history_folder_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    folders.forEach { folder ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = folder.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    renamingFolder = folder
                                    renameText = folder.name
                                }
                            ) {
                                Text(stringResource(R.string.history_folder_rename))
                            }
                            TextButton(onClick = { onDelete(folder.id) }) {
                                Text(stringResource(R.string.history_page_delete), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.history_folder_done)) }
        },
    )

    renamingFolder?.let { folder ->
        AlertDialog(
            onDismissRequest = { renamingFolder = null },
            title = { Text(stringResource(R.string.history_folder_rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameText.isNotBlank(),
                    onClick = {
                        onRename(folder.id, renameText)
                        renamingFolder = null
                    },
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { renamingFolder = null }) {
                    Text(stringResource(R.string.history_page_cancel))
                }
            },
        )
    }
}

@Composable
private fun SwipeableConversationItem(
    conversation: Conversation,
    sessionKind: SessionKind? = null,
    modifier: Modifier = Modifier,
    onDelete: () -> Unit = {},
    onTogglePin: () -> Unit = {},
    onClick: () -> Unit = {},
) {
    val positionThreshold = SwipeToDismissBoxDefaults.positionalThreshold
    val dismissState = remember {
        SwipeToDismissBoxState(
            initialValue = SwipeToDismissBoxValue.Settled,
            positionalThreshold = positionThreshold,
        )
    }

    LaunchedEffect(dismissState.currentValue) {
        when (dismissState.currentValue) {
            SwipeToDismissBoxValue.EndToStart -> {
                onDelete()
            }

            else -> {}
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        backgroundContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        MaterialTheme.colorScheme.errorContainer,
                        RoundedCornerShape(25)
                    )
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Icon(
                    imageVector = HugeIcons.Delete01,
                    contentDescription = stringResource(R.string.history_page_delete),
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        },
        enableDismissFromStartToEnd = false,
        enableDismissFromEndToStart = conversation.id != MAIN_BOT_CONVERSATION_ID,
        modifier = modifier
    ) {
        ConversationItem(
            conversation = conversation,
            sessionKind = sessionKind,
            onTogglePin = onTogglePin,
            onClick = onClick
        )
    }
}

@Composable
private fun ConversationItem(
    conversation: Conversation,
    sessionKind: SessionKind? = null,
    modifier: Modifier = Modifier,
    onTogglePin: () -> Unit = {},
    onClick: () -> Unit = {},
) {
    Surface(
        onClick = onClick,
        tonalElevation = 2.dp,
        shape = RoundedCornerShape(25),
        modifier = modifier
    ) {
        ListItem(
            headlineContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (conversation.isPinned) {
                        Icon(
                            imageVector = HugeIcons.Pin,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = conversation.title.ifBlank { stringResource(R.string.history_page_new_conversation) }
                            .trim(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            },
            supportingContent = {
                val timeText = conversation.createAt.toLocalDateTime()
                val text = when (sessionKind) {
                    SessionKind.TASK -> stringResource(R.string.history_badge_task_detail, timeText)
                    SessionKind.SCRATCHPAD -> stringResource(R.string.history_badge_scratchpad, timeText)
                    SessionKind.MAIN_BOT -> stringResource(R.string.history_badge_main_bot, timeText)
                    null -> timeText
                }
                Text(text)
            },
            trailingContent = {
                IconButton(
                    onClick = onTogglePin
                ) {
                    Icon(
                        if (conversation.isPinned) HugeIcons.PinOff else HugeIcons.Pin,
                        contentDescription = if (conversation.isPinned) stringResource(R.string.history_page_unpin) else stringResource(
                            R.string.history_page_pin
                        )
                    )
                }
            }
        )
    }
}
