package me.rerere.rikkahub.ui.pages.bot

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.ArchiveRestore
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Book01
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FolderArchive
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.ContextArchiver
import me.rerere.rikkahub.data.ai.ContextBudgetPlanner
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCompactionContextLength
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.mainMemoryOwner
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotAssistant
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotChatModel
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject

/**
 * Main Bot session inspector sheet exposing:
 * 1) Context budget & 4-tier compaction telemetry (MicroCompact, Shadow Compaction, Summary)
 * 2) Unified L1 Bot long-term memory notes across the 4 semantic categories
 * 3) Model tier roster (Main / Fast / Deep) and active Capability Packs summary
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MainSessionInspectorSheet(
    conversation: Conversation,
    settings: Settings,
    isMainBot: Boolean = true,
    sessionKind: SessionKind? = if (isMainBot) SessionKind.MAIN_BOT else null,
    onCompressNow: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val effectiveIsMainBot = me.rerere.rikkahub.ui.pages.chat.isMainBotChatSession(isMainBot, sessionKind)
    val chatService = koinInject<ChatService>()
    val conversationRepo = koinInject<ConversationRepository>()
    val memoryRepository = koinInject<MemoryRepository>()
    val taskSessionRepo = koinInject<TaskSessionRepository>()
    val toolApprovalPrefs = koinInject<ToolApprovalPreferences>()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val permissionMode by toolApprovalPrefs.permissionModeFlow
        .collectAsStateWithLifecycle(initialValue = ChatPermissionMode.AUTO_REVIEW)
    var confirmFullAccess by remember { mutableStateOf(false) }

    val microMetricsMap by chatService.microCompactMetrics.collectAsStateWithLifecycle()
    val microMetric = microMetricsMap[conversation.id]
    val owner = settings.mainMemoryOwner()
    val memories by remember(owner) { memoryRepository.getMemoriesOfAssistantFlow(owner) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val activeTasks by taskSessionRepo.observeActiveTasks()
        .collectAsStateWithLifecycle(initialValue = emptyList())

    var compaction by remember(conversation.id) { mutableStateOf<ConversationCompaction?>(null) }
    var summaryExpanded by remember(conversation.id) { mutableStateOf(false) }
    var canRestoreArchive by remember(conversation.id) { mutableStateOf(false) }
    var archiveActionRunning by remember(conversation.id) { mutableStateOf(false) }
    val showArchiveActions = ContextArchiver.ownsArchive(conversation.id)

    LaunchedEffect(conversation.id, conversation.messageNodes.size, conversation.updateAt) {
        compaction = runCatching { conversationRepo.getCompaction(conversation.id) }.getOrNull()
        canRestoreArchive = showArchiveActions && runCatching { chatService.canRestoreArchivedContext() }.getOrDefault(false)
    }

    val currentModel = remember(settings, conversation.chatModelId) {
        settings.findModelById(conversation.chatModelId) ?: settings.mainBotChatModel()
    }
    val effectiveContextLength = remember(settings, currentModel) {
        (currentModel?.contextLength ?: settings.getCompactionContextLength(currentModel) ?: 128_000).coerceAtLeast(1)
    }

    val estimatedActiveTokens = remember(conversation.messageNodes, compaction) {
        // UI-P2: Share the exact ContextCompactionView used by model requests so capacity matches
        // what is actually sent (never falling back to index 0 when summary covers all messages).
        val view = me.rerere.rikkahub.data.ai.ContextCompactionView.build(conversation, compaction)
        ContextBudgetPlanner.estimateContextTokens(view.messages)
    }
    val utilization = (estimatedActiveTokens.toFloat() / effectiveContextLength.toFloat()).coerceIn(0f, 1f)
    val utilizationPercent = (utilization * 100f).toInt().coerceIn(0, 100)

    var selectedCategory by remember { mutableStateOf<MemoryCategory?>(null) }
    var showAddMemoryDialog by remember { mutableStateOf(false) }
    var editingMemory by remember { mutableStateOf<AssistantMemory?>(null) }

    val sortedMemories = remember(memories, selectedCategory) {
        memories
            .filter { selectedCategory == null || MemoryCategory.fromWire(it.category) == selectedCategory }
            .sortedWith(
                compareByDescending<AssistantMemory> { it.pinned }
                    .thenByDescending { it.updatedAtMs }
                    .thenByDescending { it.id }
            )
    }

    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val progressColor = when {
        utilization >= 0.85f -> MaterialTheme.colorScheme.error
        utilization >= 0.65f -> if (isDark) Color(0xFFF59E0B) else Color(0xFFD97706)
        else -> MaterialTheme.colorScheme.primary
    }

    fun runArchiveAction(action: suspend () -> Result<Unit>, @StringRes successRes: Int) {
        scope.launch {
            archiveActionRunning = true
            try {
                action()
                    .onSuccess {
                        toaster.show(context.getString(successRes), type = ToastType.Success)
                    }
                    .onFailure { err ->
                        toaster.show(
                            err.message ?: context.getString(R.string.context_archive_action_failed),
                            type = ToastType.Error,
                        )
                    }
            } finally {
                // Refresh both so the token count and the restore button follow the new state at once.
                compaction = runCatching { conversationRepo.getCompaction(conversation.id) }.getOrNull()
                canRestoreArchive = runCatching { chatService.canRestoreArchivedContext() }.getOrDefault(false)
                archiveActionRunning = false
            }
        }
    }

    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val adaptiveSheetFraction = when {
        screenHeightDp < 640 -> 0.92f
        screenHeightDp > 900 -> 0.78f
        else -> 0.85f
    }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Expanded,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(adaptiveSheetFraction)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Sheet Header
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.AiBrain01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        val isScratchpad = sessionKind == SessionKind.SCRATCHPAD
                        val isTask = sessionKind == SessionKind.TASK
                        Text(
                            text = stringResource(
                                when {
                                    effectiveIsMainBot -> R.string.inspector_header_main
                                    isScratchpad -> R.string.inspector_header_scratchpad
                                    isTask -> R.string.inspector_header_task
                                    else -> R.string.inspector_header_session
                                },
                            ),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = when {
                                effectiveIsMainBot -> stringResource(
                                    R.string.inspector_subtitle_main,
                                    conversation.messageNodes.size,
                                    activeTasks.size,
                                )
                                isScratchpad -> stringResource(
                                    R.string.inspector_subtitle_scratchpad,
                                    conversation.messageNodes.size,
                                )
                                isTask -> stringResource(
                                    R.string.inspector_subtitle_task,
                                    conversation.messageNodes.size,
                                )
                                else -> stringResource(
                                    R.string.inspector_subtitle_session,
                                    conversation.messageNodes.size,
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Section 1: Context & Auto Compaction
            item(key = "compaction_card") {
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Sparkles,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = stringResource(R.string.inspector_compaction_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Text(
                                text = "${formatTokenCount(estimatedActiveTokens.toLong())} / ${formatTokenCount(effectiveContextLength.toLong())} ($utilizationPercent%)",
                                style = MaterialTheme.typography.labelMedium,
                                color = progressColor,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        LinearProgressIndicator(
                            progress = { utilization },
                            modifier = Modifier.fillMaxWidth(),
                            color = progressColor,
                        )

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            InspectorMetricPill(
                                text = stringResource(
                                    R.string.inspector_pill_saved_tokens,
                                    formatTokenCount((microMetric?.savedTokensEstimate ?: 0).toLong()),
                                ),
                                highlighted = (microMetric?.savedTokensEstimate ?: 0) > 0,
                            )
                            InspectorMetricPill(
                                text = stringResource(
                                    R.string.inspector_pill_pruned_tools,
                                    microMetric?.prunedToolCount ?: 0,
                                ),
                                highlighted = (microMetric?.prunedToolCount ?: 0) > 0,
                            )
                            val shadowReady = compaction?.hasPendingSummary == true
                            InspectorMetricPill(
                                text = stringResource(
                                    if (shadowReady) {
                                        R.string.inspector_pill_shadow_ready
                                    } else {
                                        R.string.inspector_pill_shadow_idle
                                    },
                                ),
                                highlighted = shadowReady,
                            )
                        }

                        val activeSummary = compaction?.summary?.takeIf { it.isNotBlank() }
                        if (activeSummary != null) {
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { summaryExpanded = !summaryExpanded },
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                ),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.inspector_view_summary),
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                        Icon(
                                            imageVector = if (summaryExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                    AnimatedVisibility(visible = summaryExpanded) {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            HorizontalDivider()
                                            Text(
                                                text = activeSummary,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            FilledTonalButton(
                                onClick = onCompressNow,
                                enabled = !archiveActionRunning,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Clean,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.inspector_compact_now))
                            }
                            if (showArchiveActions) {
                                FilledTonalButton(
                                    onClick = {
                                        runArchiveAction(
                                            action = { chatService.archiveMainContext() },
                                            successRes = R.string.context_archive_archive_success,
                                        )
                                    },
                                    enabled = !archiveActionRunning,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.FolderArchive,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.context_archive_archive_now))
                                }
                                if (canRestoreArchive) {
                                    OutlinedButton(
                                        onClick = {
                                            runArchiveAction(
                                                action = { chatService.restoreArchivedContext() },
                                                successRes = R.string.context_archive_restore_success,
                                            )
                                        },
                                        enabled = !archiveActionRunning,
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.ArchiveRestore,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.context_archive_restore))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Unified Long-Term Notes (main session only; hidden for isolated/task sessions)
            if (effectiveIsMainBot && sessionKind != SessionKind.TASK && sessionKind != SessionKind.SCRATCHPAD) {
                item(key = "notes_header") {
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
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Book01,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.inspector_notes_header, memories.size),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                FilledTonalButton(
                                    onClick = { showAddMemoryDialog = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Add01,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        stringResource(R.string.inspector_add_note),
                                        style = MaterialTheme.typography.labelMedium,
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
                                    label = {
                                        Text(stringResource(R.string.inspector_filter_all_notes, memories.size))
                                    },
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
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = if (currentCategory == null) {
                                            stringResource(R.string.inspector_notes_empty_all)
                                        } else {
                                            stringResource(
                                                R.string.inspector_notes_empty_category,
                                                currentCategory.displayLabel(),
                                            )
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                items(sortedMemories, key = { "mem_${it.id}" }) { note ->
                    BotMemoryNoteRow(
                        memory = note,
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
                                }.onFailure { err ->
                                    toaster.show(
                                        err.message ?: context.getString(R.string.inspector_toast_update_failed),
                                        type = ToastType.Error,
                                    )
                                }
                            }
                        },
                        onDelete = {
                            scope.launch {
                                runCatching { memoryRepository.deleteMemory(note.id, expectedOwnerId = owner) }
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
                        },
                    )
                }
            }

            // Section 3: Model Roster & Capability Summary
            item(key = "roster_card") {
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Settings03,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.inspector_roster_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        val activeMainModelId = settings.mainBotChatModel()?.id
                            ?: settings.mainBotAssistant().chatModelId
                            ?: settings.chatModelId
                        val mainModelName = settings.findModelById(activeMainModelId)
                            ?.let { it.displayName.ifBlank { it.modelId } }
                            ?: stringResource(R.string.inspector_model_not_configured)
                        val fastModelName = settings.findModelById(settings.fastModelId)
                            ?.let { it.displayName.ifBlank { it.modelId } }
                            ?: stringResource(R.string.setting_model_follow_main)
                        val deepModelName = settings.findModelById(settings.deepModelId)
                            ?.let { it.displayName.ifBlank { it.modelId } }
                            ?: stringResource(R.string.setting_model_follow_main)

                        ModelRosterRow(
                            tierLabel = stringResource(R.string.inspector_tier_main),
                            modelName = mainModelName,
                        )
                        ModelRosterRow(
                            tierLabel = stringResource(R.string.inspector_tier_fast),
                            modelName = fastModelName,
                        )
                        ModelRosterRow(
                            tierLabel = stringResource(R.string.inspector_tier_deep),
                            modelName = deepModelName,
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        // Tool permission mode (moved out of composer Level 1 into Inspector)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.inspector_permission_mode_title),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ChatPermissionMode.entries.forEach { option ->
                                    val selected = option == permissionMode
                                    FilterChip(
                                        selected = selected,
                                        onClick = {
                                            if (option == permissionMode) return@FilterChip
                                            if (option == ChatPermissionMode.FULL_ACCESS) {
                                                confirmFullAccess = true
                                            } else {
                                                scope.launch { toolApprovalPrefs.setPermissionMode(option) }
                                            }
                                        },
                                        label = {
                                            Text(
                                                text = stringResource(
                                                    when (option) {
                                                        ChatPermissionMode.MANUAL -> R.string.permission_mode_manual
                                                        ChatPermissionMode.AUTO_REVIEW -> R.string.permission_mode_auto_review
                                                        ChatPermissionMode.FULL_ACCESS -> R.string.permission_mode_full_access
                                                    }
                                                ),
                                                color = if (selected && option == ChatPermissionMode.FULL_ACCESS) {
                                                    MaterialTheme.colorScheme.error
                                                } else {
                                                    Color.Unspecified
                                                },
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(
                                    R.string.inspector_enabled_packs_count,
                                    settings.enabledCapabilityPacks.size,
                                    CapabilityPack.entries.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (settings.enabledCapabilityPacks.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    settings.enabledCapabilityPacks.forEach { pack ->
                                        CapabilityPackPill(pack = pack)
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    onDismissRequest()
                                    navController.navigate(Screen.SettingModels)
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    stringResource(R.string.inspector_btn_models_compaction),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    onDismissRequest()
                                    navController.navigate(Screen.SettingCapabilities)
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    stringResource(R.string.inspector_btn_capabilities),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmFullAccess) {
        AlertDialog(
            onDismissRequest = { confirmFullAccess = false },
            title = { Text(stringResource(R.string.setting_page_tool_approvals_yolo_dialog_title)) },
            text = { Text(stringResource(R.string.setting_page_tool_approvals_yolo_dialog_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmFullAccess = false
                    scope.launch { toolApprovalPrefs.setPermissionMode(ChatPermissionMode.FULL_ACCESS) }
                }) {
                    Text(
                        stringResource(R.string.setting_page_tool_approvals_yolo_dialog_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmFullAccess = false }) {
                    Text(stringResource(R.string.setting_page_tool_approvals_yolo_dialog_cancel))
                }
            },
        )
    }

    if (showAddMemoryDialog) {
        AddBotMemoryDialog(
            dialogTitle = stringResource(R.string.inspector_dialog_add_note_title),
            initialCategory = selectedCategory ?: MemoryCategory.PREFERENCES,
            initialContent = "",
            initialPinned = false,
            onDismiss = { showAddMemoryDialog = false },
            onSave = { category, content, pinned ->
                showAddMemoryDialog = false
                scope.launch {
                    runCatching {
                        memoryRepository.addMemory(
                            assistantId = owner,
                            content = content,
                            category = category.wire,
                            pinned = pinned,
                        )
                    }.onSuccess {
                        toaster.show(
                            context.getString(R.string.inspector_toast_note_saved),
                            type = ToastType.Success,
                        )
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
                        toaster.show(
                            context.getString(R.string.inspector_toast_note_updated),
                            type = ToastType.Success,
                        )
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
}

@Composable
private fun InspectorMetricPill(
    text: String,
    highlighted: Boolean,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlighted) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
internal fun BotMemoryNoteRow(
    memory: AssistantMemory,
    highlighted: Boolean = false,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    val category = MemoryCategory.fromWire(memory.category)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = when {
            highlighted -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            memory.pinned -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            else -> null
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = category.displayLabel(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                    if (memory.pinned) {
                        Text(
                            text = stringResource(R.string.inspector_note_pinned),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                Text(
                    text = memory.content,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onEdit,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.PencilEdit01,
                    contentDescription = stringResource(R.string.edit),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
            }
            IconButton(
                onClick = onTogglePin,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = if (memory.pinned) HugeIcons.Pin else HugeIcons.PinOff,
                    contentDescription = stringResource(
                        if (memory.pinned) R.string.history_page_unpin else R.string.history_page_pin,
                    ),
                    tint = if (memory.pinned) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(18.dp),
                )
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Delete01,
                    contentDescription = stringResource(R.string.delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ModelRosterRow(
    tierLabel: String,
    modelName: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = tierLabel,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = modelName,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AddBotMemoryDialog(
    dialogTitle: String = stringResource(R.string.inspector_dialog_add_note_title),
    initialCategory: MemoryCategory,
    initialContent: String = "",
    initialPinned: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (MemoryCategory, String, Boolean) -> Unit,
) {
    var category by remember(initialCategory, initialContent) { mutableStateOf(initialCategory) }
    var content by remember(initialContent) { mutableStateOf(initialContent) }
    var pinned by remember(initialPinned) { mutableStateOf(initialPinned) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(dialogTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MemoryCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(cat.displayLabel()) },
                        )
                    }
                }
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 6,
                    placeholder = { Text(stringResource(R.string.inspector_note_placeholder)) },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.inspector_note_pin_core),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Switch(
                        checked = pinned,
                        onCheckedChange = { pinned = it },
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = content.trim()
                    if (trimmed.isNotEmpty()) onSave(category, trimmed, pinned)
                },
                enabled = content.isNotBlank(),
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
