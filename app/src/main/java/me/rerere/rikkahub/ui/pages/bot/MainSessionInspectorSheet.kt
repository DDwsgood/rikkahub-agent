package me.rerere.rikkahub.ui.pages.bot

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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Book01
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.ContextBudgetPlanner
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCompactionContextLength
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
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
    onCompressNow: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val chatService = koinInject<ChatService>()
    val conversationRepo = koinInject<ConversationRepository>()
    val memoryRepository = koinInject<MemoryRepository>()
    val taskSessionRepo = koinInject<TaskSessionRepository>()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()

    val microMetricsMap by chatService.microCompactMetrics.collectAsStateWithLifecycle()
    val microMetric = microMetricsMap[conversation.id]
    val memories by memoryRepository.getGlobalMemoriesFlow()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val activeTasks by taskSessionRepo.observeActiveTasks()
        .collectAsStateWithLifecycle(initialValue = emptyList())

    var compaction by remember(conversation.id) { mutableStateOf<ConversationCompaction?>(null) }
    var compactionRefreshTick by remember { mutableIntStateOf(0) }
    var summaryExpanded by remember(conversation.id) { mutableStateOf(false) }

    LaunchedEffect(conversation.id, conversation.messageNodes.size, compactionRefreshTick) {
        compaction = runCatching { conversationRepo.getCompaction(conversation.id) }.getOrNull()
    }

    val currentModel = remember(settings, conversation.chatModelId) {
        settings.findModelById(conversation.chatModelId) ?: settings.getCurrentChatModel()
    }
    val effectiveContextLength = remember(settings, currentModel) {
        (settings.getCompactionContextLength(currentModel) ?: 128_000).coerceAtLeast(1_024)
    }

    val estimatedActiveTokens = remember(conversation.messageNodes, compaction) {
        val activeCompaction = compaction
        val allMessages = conversation.currentMessages
        if (activeCompaction == null || !activeCompaction.hasActiveSummary) {
            ContextBudgetPlanner.estimateInputTokens(allMessages)
        } else {
            val tailIndex = activeCompaction.tailStartNodeId?.let { tailId ->
                conversation.messageNodes.indexOfFirst { it.id == tailId }.takeIf { it >= 0 }
            } ?: 0
            val tailMessages = allMessages.drop(tailIndex)
            val summaryEstimate = (activeCompaction.summary.length / 3).coerceAtLeast(1)
            ContextBudgetPlanner.estimateContextTokens(tailMessages) + summaryEstimate
        }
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
                .fillMaxHeight(0.86f)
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
                        Text(
                            text = if (isMainBot) "对话上下文与长期笔记" else "本次临时对话上下文",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (isMainBot) {
                                "${conversation.messageNodes.size} 条消息 · ${activeTasks.size} 个运行中的任务"
                            } else {
                                "${conversation.messageNodes.size} 条消息 · 独立会话，不读写全局长期笔记"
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
                                    text = "上下文容量与自动整理",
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
                                text = "已自动精简节省 ${formatTokenCount((microMetric?.savedTokensEstimate ?: 0).toLong())} tok",
                                highlighted = (microMetric?.savedTokensEstimate ?: 0) > 0,
                            )
                            InspectorMetricPill(
                                text = "已精简 ${microMetric?.prunedToolCount ?: 0} 条工具结果（原件可回查）",
                                highlighted = (microMetric?.prunedToolCount ?: 0) > 0,
                            )
                            val shadowReady = compaction?.hasPendingSummary == true
                            InspectorMetricPill(
                                text = if (shadowReady) "后台摘要：已就绪" else "后台摘要：待机",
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
                                            text = "查看当前会话整理摘要",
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

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    onCompressNow()
                                    toaster.show("已触发上下文整理", type = ToastType.Success)
                                    scope.launch {
                                        delay(1_500L)
                                        compactionRefreshTick++
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Clean,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("立即整理上下文")
                            }
                        }
                    }
                }
            }

            // Section 2: Unified Long-Term Notes (only for Main Bot; hidden for isolated Scratchpads)
            if (isMainBot) {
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
                                        text = "长期记忆笔记 (${memories.size})",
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
                                    Text("新增笔记", style = MaterialTheme.typography.labelMedium)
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
                                    label = { Text("全部 (${memories.size})") },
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
                                            "还没有长期记忆笔记，点击右上角即可添加个人偏好或项目背景"
                                        } else {
                                            "「${currentCategory.displayLabel()}」分类下暂无笔记"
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
                                    )
                                }
                            }
                        },
                        onDelete = {
                            scope.launch {
                                runCatching { memoryRepository.deleteMemory(note.id) }
                                    .onSuccess { toaster.show("已删除记忆笔记", type = ToastType.Success) }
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
                                text = "模型分工与能力范围",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        val activeMainModelId = settings.getCurrentAssistant().chatModelId ?: settings.chatModelId
                        val mainModelName = settings.findModelById(activeMainModelId)
                            ?.let { it.displayName.ifBlank { it.modelId } } ?: "未配置"
                        val fastModelName = settings.findModelById(settings.fastModelId)
                            ?.let { it.displayName.ifBlank { it.modelId } } ?: "跟随主力模型"
                        val deepModelName = settings.findModelById(settings.deepModelId)
                            ?.let { it.displayName.ifBlank { it.modelId } } ?: "跟随主力模型"

                        ModelRosterRow(tierLabel = "主力模型", modelName = mainModelName)
                        ModelRosterRow(tierLabel = "轻量模型", modelName = fastModelName)
                        ModelRosterRow(tierLabel = "深度模型", modelName = deepModelName)

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "已开启能力包：${settings.enabledCapabilityPacks.size} / ${CapabilityPack.entries.size}",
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
                                Text("模型与压缩", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = {
                                    onDismissRequest()
                                    navController.navigate(Screen.SettingCapabilities)
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("能力与权限", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddMemoryDialog) {
        AddBotMemoryDialog(
            dialogTitle = "新增长期记忆笔记",
            initialCategory = selectedCategory ?: MemoryCategory.PREFERENCES,
            initialContent = "",
            initialPinned = false,
            onDismiss = { showAddMemoryDialog = false },
            onSave = { category, content, pinned ->
                showAddMemoryDialog = false
                scope.launch {
                    runCatching {
                        memoryRepository.addMemory(
                            assistantId = MemoryRepository.GLOBAL_MEMORY_ID,
                            content = content,
                            category = category.wire,
                            pinned = pinned,
                        )
                    }.onSuccess {
                        toaster.show("已保存记忆笔记", type = ToastType.Success)
                    }.onFailure { err ->
                        toaster.show(err.message ?: "保存失败", type = ToastType.Error)
                    }
                }
            },
        )
    }

    editingMemory?.let { target ->
        AddBotMemoryDialog(
            dialogTitle = "编辑长期记忆笔记",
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
                        )
                    }.onSuccess {
                        toaster.show("已更新记忆笔记", type = ToastType.Success)
                    }.onFailure { err ->
                        toaster.show(err.message ?: "更新失败", type = ToastType.Error)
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
private fun BotMemoryNoteRow(
    memory: AssistantMemory,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    val category = MemoryCategory.fromWire(memory.category)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (memory.pinned) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
        } else {
            null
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
                            text = "已置顶",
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
                    contentDescription = "编辑",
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
                    contentDescription = if (memory.pinned) "取消置顶" else "置顶",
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
                    contentDescription = "删除",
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
private fun AddBotMemoryDialog(
    dialogTitle: String = "新增长期记忆笔记",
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
                    placeholder = { Text("记录你的偏好、在研项目、固定习惯或重要决策...") },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "置顶到每次对话核心上下文",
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
                Text("保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}
