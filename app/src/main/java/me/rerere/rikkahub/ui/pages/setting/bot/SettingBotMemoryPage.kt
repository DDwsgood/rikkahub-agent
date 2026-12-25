package me.rerere.rikkahub.ui.pages.setting.bot

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.CORE_MEMORY_MAX_TOKENS
import me.rerere.rikkahub.data.bot.CoreMemorySnapshot
import me.rerere.rikkahub.data.bot.CoreMemoryStore
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.bot.SYSTEM_MEMORY_CURATION_JOB_ID
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.mainMemoryOwner
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.bot.AddBotMemoryDialog
import me.rerere.rikkahub.ui.pages.bot.BotMemoryNoteRow
import me.rerere.rikkahub.ui.pages.bot.displayLabel
import me.rerere.rikkahub.ui.pages.setting.SettingVM
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import com.dokar.sonner.ToastType
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun SettingBotMemoryPage(
    vm: SettingVM = koinViewModel(),
    highlightMemoryId: Int? = null,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val editor = rememberBotAssistantEditor()
    val bot = settings.mainBotAssistant()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val memoryRepository = koinInject<MemoryRepository>()
    val coreMemory by koinInject<CoreMemoryStore>().flow
        .collectAsStateWithLifecycle(initialValue = CoreMemorySnapshot())
    val owner = settings.mainMemoryOwner()
    val memories by remember(owner) { memoryRepository.getMemoriesOfAssistantFlow(owner) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var selectedCategory by remember { mutableStateOf<MemoryCategory?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var editingMemory by remember { mutableStateOf<AssistantMemory?>(null) }
    var pendingDelete by remember { mutableStateOf<AssistantMemory?>(null) }
    var showIntervalDialog by remember { mutableStateOf(false) }

    val sortedMemories = remember(memories, selectedCategory) {
        memories
            .filter { selectedCategory == null || MemoryCategory.fromWire(it.category) == selectedCategory }
            .sortedWith(
                compareByDescending<AssistantMemory> { it.pinned }
                    .thenByDescending { it.updatedAtMs }
                    .thenByDescending { it.id }
            )
    }

    val listState = rememberLazyListState()
    var hasScrolledHighlight by remember(highlightMemoryId) { mutableStateOf(false) }
    LaunchedEffect(highlightMemoryId, sortedMemories) {
        if (highlightMemoryId != null && !hasScrolledHighlight && sortedMemories.isNotEmpty()) {
            val matchIdx = sortedMemories.indexOfFirst { it.id == highlightMemoryId }
            if (matchIdx >= 0) {
                // Account for static header items above the memory notes list.
                val firstNoteIdx = listState.layoutInfo.totalItemsCount - sortedMemories.size
                val targetIndex = (if (firstNoteIdx > 0) firstNoteIdx + matchIdx else matchIdx + 3)
                    .coerceAtLeast(0)
                listState.animateScrollToItem(targetIndex)
                hasScrolledHighlight = true
            }
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_bot_memory_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "switches") {
                CardGroup(title = { Text(stringResource(R.string.setting_bot_memory_section_behavior)) }) {
                    item(
                        headlineContent = { Text(stringResource(R.string.assistant_page_memory)) },
                        supportingContent = { Text(stringResource(R.string.setting_bot_memory_enable_desc)) },
                        trailingContent = {
                            Switch(
                                checked = bot.enableMemory,
                                onCheckedChange = { checked -> editor.update { it.copy(enableMemory = checked) } },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_bot_memory_shared_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_bot_memory_shared_desc)) },
                        trailingContent = {
                            Switch(
                                checked = bot.useGlobalMemory,
                                enabled = bot.enableMemory,
                                onCheckedChange = { checked ->
                                    editor.update { it.copy(useGlobalMemory = checked) }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.assistant_page_recent_chats)) },
                        supportingContent = { Text(stringResource(R.string.setting_bot_memory_recent_chats_desc)) },
                        trailingContent = {
                            Switch(
                                checked = bot.enableRecentChatsReference,
                                onCheckedChange = { checked ->
                                    editor.update { it.copy(enableRecentChatsReference = checked) }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.assistant_page_time_reminder)) },
                        supportingContent = { Text(stringResource(R.string.assistant_page_time_reminder_desc)) },
                        trailingContent = {
                            Switch(
                                checked = bot.enableTimeReminder,
                                onCheckedChange = { checked ->
                                    editor.update { it.copy(enableTimeReminder = checked) }
                                },
                            )
                        },
                    )
                    if (bot.enableTimeReminder) {
                        item(
                            headlineContent = { Text(stringResource(R.string.assistant_page_time_reminder_interval)) },
                            supportingContent = {
                                Text(stringResource(R.string.assistant_page_time_reminder_interval_desc))
                            },
                            trailingContent = {
                                Text(
                                    stringResource(
                                        R.string.assistant_page_time_reminder_interval_value,
                                        bot.timeReminderIntervalMinutes,
                                    )
                                )
                            },
                            onClick = { showIntervalDialog = true },
                        )
                    }
                }
            }

            item(key = "core") {
                CardGroup(title = { Text(stringResource(R.string.core_memory_section_title)) }) {
                    item(
                        headlineContent = {
                            Text(
                                stringResource(
                                    R.string.core_memory_token_usage,
                                    coreMemory.estimatedTokens,
                                    CORE_MEMORY_MAX_TOKENS,
                                )
                            )
                        },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = stringResource(R.string.core_memory_section_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = coreMemory.content.ifBlank {
                                        stringResource(R.string.core_memory_empty_placeholder)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 12,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(
                                    onClick = {
                                        navController.navigate(Screen.ScheduledJobDetail(SYSTEM_MEMORY_CURATION_JOB_ID))
                                    },
                                    contentPadding = PaddingValues(0.dp),
                                ) {
                                    Text(stringResource(R.string.core_memory_configure_curation_job))
                                }
                            }
                        },
                    )
                }
            }

            item(key = "notes_header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.inspector_notes_header, memories.size),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        FilledTonalButton(onClick = { showAddDialog = true }) {
                            Icon(HugeIcons.Add01, null, modifier = Modifier.size(16.dp))
                            Text(
                                text = stringResource(R.string.inspector_add_note),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(
                            selected = selectedCategory == null,
                            onClick = { selectedCategory = null },
                            label = { Text(stringResource(R.string.inspector_filter_all_notes, memories.size)) },
                        )
                        MemoryCategory.entries.forEach { cat ->
                            val count = memories.count { MemoryCategory.fromWire(it.category) == cat }
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = if (selectedCategory == cat) null else cat },
                                label = { Text("${cat.displayLabel()} ($count)") },
                            )
                        }
                    }
                    if (sortedMemories.isEmpty()) {
                        val currentCategory = selectedCategory
                        Text(
                            text = if (currentCategory == null) {
                                stringResource(R.string.inspector_notes_empty_all)
                            } else {
                                stringResource(R.string.inspector_notes_empty_category, currentCategory.displayLabel())
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                }
            }

            items(sortedMemories, key = { "mem_${it.id}" }) { note ->
                BotMemoryNoteRow(
                    memory = note,
                    highlighted = highlightMemoryId != null && note.id == highlightMemoryId,
                    onEdit = { editingMemory = note },
                    onTogglePin = {
                        scope.launch {
                            runCatching {
                                memoryRepository.updateContent(
                                    id = note.id,
                                    content = note.content,
                                    pinned = !note.pinned,
                                    expectedOwnerId = owner,
                                )
                            }
                        }
                    },
                    onDelete = { pendingDelete = note },
                )
            }
        }
    }

    if (showIntervalDialog) {
        TimeReminderIntervalDialog(
            initialMinutes = bot.timeReminderIntervalMinutes,
            onDismiss = { showIntervalDialog = false },
            onConfirm = { minutes ->
                showIntervalDialog = false
                editor.update { it.copy(timeReminderIntervalMinutes = minutes) }
            },
        )
    }

    if (showAddDialog) {
        AddBotMemoryDialog(
            dialogTitle = stringResource(R.string.inspector_dialog_add_note_title),
            initialCategory = selectedCategory ?: MemoryCategory.PREFERENCES,
            onDismiss = { showAddDialog = false },
            onSave = { category, content, pinned ->
                showAddDialog = false
                scope.launch {
                    runCatching {
                        memoryRepository.addMemory(
                            assistantId = owner,
                            content = content,
                            category = category.wire,
                            pinned = pinned,
                        )
                    }.onSuccess {
                        toaster.show(context.getString(R.string.inspector_toast_note_saved), type = ToastType.Success)
                    }.onFailure { err ->
                        toaster.show(
                            err.message ?: context.getString(R.string.inspector_toast_save_failed),
                            type = ToastType.Error,
                        )
                    }
                }
            },
        )
    }

    editingMemory?.let { target ->
        AddBotMemoryDialog(
            dialogTitle = stringResource(R.string.inspector_dialog_edit_note_title),
            initialCategory = MemoryCategory.fromWire(target.category),
            initialContent = target.content,
            initialPinned = target.pinned,
            onDismiss = { editingMemory = null },
            onSave = { category, content, pinned ->
                editingMemory = null
                scope.launch {
                    runCatching {
                        memoryRepository.updateContent(
                            id = target.id,
                            content = content,
                            category = category.wire,
                            pinned = pinned,
                            expectedOwnerId = owner,
                        )
                    }.onSuccess {
                        toaster.show(context.getString(R.string.inspector_toast_note_updated), type = ToastType.Success)
                    }.onFailure { err ->
                        toaster.show(
                            err.message ?: context.getString(R.string.inspector_toast_update_failed),
                            type = ToastType.Error,
                        )
                    }
                }
            },
        )
    }

    RikkaConfirmDialog(
        show = pendingDelete != null,
        title = stringResource(R.string.confirm_delete),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            val target = pendingDelete
            pendingDelete = null
            if (target != null) {
                scope.launch {
                    runCatching { memoryRepository.deleteMemory(target.id, expectedOwnerId = owner) }
                        .onSuccess {
                            toaster.show(
                                context.getString(R.string.inspector_toast_note_deleted),
                                type = ToastType.Success,
                            )
                        }
                        .onFailure { err ->
                            toaster.show(
                                err.message ?: context.getString(R.string.inspector_toast_delete_failed),
                                type = ToastType.Error,
                            )
                        }
                }
            }
        },
        onDismiss = { pendingDelete = null },
        text = {
            Text(
                text = pendingDelete?.content.orEmpty(),
                maxLines = 8,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

@Composable
private fun TimeReminderIntervalDialog(
    initialMinutes: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var input by remember { mutableStateOf(initialMinutes.toString()) }
    val interval = input.toIntOrNull()?.takeIf { it > 0 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.assistant_page_time_reminder_interval)) },
        text = {
            TextField(
                value = input,
                onValueChange = { input = it },
                label = { Text(stringResource(R.string.assistant_page_time_reminder_interval_label)) },
                supportingText = { Text(stringResource(R.string.assistant_page_time_reminder_interval_hint)) },
                isError = interval == null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        },
        confirmButton = {
            TextButton(enabled = interval != null, onClick = { interval?.let(onConfirm) }) {
                Text(stringResource(R.string.assistant_page_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.assistant_page_cancel)) }
        },
    )
}
