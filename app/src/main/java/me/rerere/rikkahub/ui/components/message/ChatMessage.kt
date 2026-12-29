package me.rerere.rikkahub.ui.components.message

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import dev.chrisbanes.haze.HazeState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.LocalStreamingReveal
import me.rerere.rikkahub.ui.components.richtext.RichContentParser
import me.rerere.rikkahub.ui.components.richtext.RichMarkdownContent
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.richtext.mediaReferences
import me.rerere.rikkahub.ui.components.rikkaui.LocalMediaReferences
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.components.ui.acrylicSurface
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.urlDecode
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

internal data class ExpandedProcessEntry(
    val messageId: Uuid,
    val nodeIndex: Int,
    val summaryLabel: String,
    val containerTopY: Float,
    val containerBottomY: Float,
    val pillHeightPx: Float,
    val onCollapse: () -> Unit,
)

internal class StickyProcessCapsuleHost {
    val entries = mutableStateMapOf<Uuid, ExpandedProcessEntry>()

    fun update(entry: ExpandedProcessEntry) {
        val prev = entries[entry.messageId]
        if (prev != null &&
            prev.nodeIndex == entry.nodeIndex &&
            prev.summaryLabel == entry.summaryLabel &&
            prev.containerTopY == entry.containerTopY &&
            prev.containerBottomY == entry.containerBottomY &&
            prev.pillHeightPx == entry.pillHeightPx
        ) {
            return
        }
        entries[entry.messageId] = entry
    }

    fun remove(messageId: Uuid) {
        entries.remove(messageId)
    }
}

internal val LocalStickyProcessCapsuleHost = compositionLocalOf<StickyProcessCapsuleHost?> { null }

@Composable
internal fun ProcessedSummaryPill(
    summaryLabel: String,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hazeStateOverride: HazeState? = null,
) {
    val pillShape = RoundedCornerShape(14.dp)
    Surface(
        modifier = modifier
            .acrylicSurface(shape = pillShape, highOpacity = true, hazeStateOverride = hazeStateOverride)
            .clip(pillShape)
            .clickable(onClick = onClick),
        color = Color.Transparent,
        shape = pillShape,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = HugeIcons.CheckmarkCircle02,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = summaryLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = if (expanded) HugeIcons.ArrowDown01 else HugeIcons.ArrowRight01,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun ChatMessage(
    node: MessageNode,
    // Tolerant default: node.currentMessage throws when selectIndex is stale, and a default
    // argument is evaluated before the body runs, so the guard below could never catch it.
    displayMessage: UIMessage = node.messages.getOrNull(node.selectIndex)
        ?: node.messages.lastOrNull()
        ?: UIMessage.assistant(""),
    modifier: Modifier = Modifier,
    nodeIndex: Int = -1,
    loading: Boolean = false,
    // Whether a generation is running anywhere in this conversation, independent of
    // `loading` (which the caller narrows to this node being the last message) - see the
    // rerun-button gate in ChatMessageToolStep, which must not show while any generation
    // is in flight, not just one on this exact message.
    generationActive: Boolean = loading,
    model: Model? = null,
    assistant: Assistant? = null,
    lastMessage: Boolean = false,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onUpdate: (MessageNode) -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.rikkahub.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)? = null,
    collapseAssistantProcess: Boolean = true,
    collapseChainOfThoughtSteps: Boolean = true,
    showActionButtons: Boolean = true,
) {
    // node.selectIndex can be stale (e.g. after a branch/message was removed) or the
    // node can be empty; degrade to the last message, or render nothing, instead of
    // crashing with an IndexOutOfBoundsException.
    if (node.messages.isEmpty()) return
    val message = displayMessage
    val actionMessage = node.messages.getOrNull(node.selectIndex) ?: node.messages.last()
    val settings = LocalSettings.current.displaySetting
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle = LocalTextStyle.current.copy(
        fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
        lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
        fontFamily = chatFontFamily
    )
    var showActionsSheet by remember { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val isTaskEventMessage = remember(message.role, message.parts) {
        isBackgroundTaskEventMessage(message)
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER && !isTaskEventMessage) {
            Alignment.End
        } else {
            Alignment.Start
        },
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (!message.parts.isEmptyUIMessage() && !isTaskEventMessage) {
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f)
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        val mediaTools = message.parts.filterIsInstance<UIMessagePart.Tool>().filter { it.toolName == "search_media" }
        val mediaRefs = remember(mediaTools) { mediaReferences(mediaTools) }
        CompositionLocalProvider(
            LocalMediaReferences provides mediaRefs
        ) {
            ProvideTextStyle(textStyle) {
                MessagePartsBlock(
                    messageId = message.id,
                    nodeIndex = nodeIndex,
                    processedDurationMs = computeProcessedDurationMillis(message),
                    assistant = assistant,
                    role = message.role,
                    parts = message.parts,
                    annotations = message.annotations,
                    loading = loading,
                    generationActive = generationActive,
                    model = model,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onRerunTool = onRerunTool,
                    onUserMessageClick = if (message.role == MessageRole.USER && showActionButtons) onEdit else null,
                    collapseAssistantProcess = collapseAssistantProcess,
                    collapseChainOfThoughtSteps = collapseChainOfThoughtSteps,
                )

                message.translation?.let { translation ->
                    CollapsibleTranslationText(
                        content = translation,
                        onClickCitation = {}
                    )
                }
            }
        }
        val showActions = showActionButtons && !isTaskEventMessage && if (lastMessage) {
            !loading
        } else {
            message.parts.isEmptyUIMessage().not()
        }

        if (showActions) {
            ChatMessageActionButtons(
                message = actionMessage,
                onRegenerate = onRegenerate,
                node = node,
                onUpdate = onUpdate,
                onOpenActionSheet = {
                    showActionsSheet = true
                },
                onSelectAndCopy = {
                    showSelectCopySheet = true
                },
                isFavorite = isFavorite,
                onToggleFavorite = onToggleFavorite,
            )
        }

        EditedFilesList(
            parts = message.parts,
            assistant = assistant,
        )

        ProvideTextStyle(textStyle) {
            ChatMessageNerdLine(message = message)
        }

    }
    if (showActionsSheet) {
        ChatMessageActionsSheet(
            message = actionMessage,
            onEdit = onEdit,
            onDelete = onDelete,
            onShare = onShare,
            onFork = onFork,
            model = model,
            onTranslate = onTranslate,
            onClearTranslation = onClearTranslation,
            onWebViewPreview = {
                val textContent = message.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()
                if (textContent.isNotBlank()) {
                    val htmlContent = buildMarkdownPreviewHtml(
                        context = context,
                        markdown = textContent,
                        colorScheme = colorScheme
                    )
                    val contentId = WebViewContentCache.store(context.cacheDir, htmlContent)
                    navController.navigate(Screen.WebView(contentId = contentId))
                }
            },
            onDismissRequest = {
                showActionsSheet = false
            }
        )
    }

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun MessagePartsBlock(
    messageId: Uuid,
    nodeIndex: Int = -1,
    processedDurationMs: Long?,
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
    generationActive: Boolean = loading,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.rikkahub.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)? = null,
    onUserMessageClick: (() -> Unit)? = null,
    collapseAssistantProcess: Boolean = true,
    collapseChainOfThoughtSteps: Boolean = true,
) {
    val context = LocalContext.current
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(parts)

    val handleClickCitation: (String) -> Unit = remember {
        handler@{ citationId ->
            partsState.forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val root = runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject }.getOrNull()
                        ?: return@forEach
                    val allItems = buildList {
                        root["items"]?.jsonArray?.let { addAll(it) }
                        root["searches"]?.jsonArray?.forEach { searchEl ->
                            runCatching { searchEl.jsonObject["items"]?.jsonArray }.getOrNull()?.let { addAll(it) }
                        }
                    }
                    allItems.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(settings.displaySetting) {
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                if (parts.isNotEmpty() && loading && settings.displaySetting.enableMessageGenerationHapticEffect) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    // Deltas may target an earlier part (parallel tools, interleaved reasoning and text).
    val partsKey = parts
    val hasPendingApproval = parts.any {
        it is UIMessagePart.Tool && it.approvalState is ToolApprovalState.Pending
    }
    val collapseProcess = collapseAssistantProcess &&
        role == MessageRole.ASSISTANT && !hasPendingApproval
    val split = remember(partsKey) { parts.splitAssistantProcess() }

    var processExpanded by remember(messageId) { mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (!loading) {
            processExpanded = false
        }
    }

    if (collapseProcess && split.processParts.isNotEmpty()) {
        val processTools = split.processParts.filterIsInstance<UIMessagePart.Tool>()
        val expandedProcessTools = remember(processTools) { processTools.map { it.expandBatchToolForDisplay() } }
        val processBlocks = remember(partsKey) {
            var index = 0
            split.processParts.groupMessageParts { expandedProcessTools[index++] }
        }
        val finalBlocks = remember(partsKey) {
            // Keep the same widget namespace before and after collapsing the tool transcript.
            split.finalParts.groupMessageParts(indexOffset = split.processParts.size)
        }
        val summaryLabel = if (processedDurationMs != null) {
            stringResource(R.string.chat_message_processed_duration, formatProcessedDuration(processedDurationMs))
        } else {
            stringResource(R.string.chat_message_processed)
        }
        val stickyHost = LocalStickyProcessCapsuleHost.current
        var pillHeightPx by remember(messageId) { mutableFloatStateOf(0f) }

        DisposableEffect(stickyHost, messageId, processExpanded) {
            if (!processExpanded) {
                stickyHost?.remove(messageId)
            }
            onDispose {
                stickyHost?.remove(messageId)
            }
        }

        if (loading) {
            // While streaming, keep the process transcript expanded in place. The final answer
            // below stays in the same keyed slot when loading flips to false, so completion only
            // folds the process section instead of remounting the final Markdown subtree.
            key("process_live_$messageId") {
                RenderMessagePartBlocks(
                    messageId = messageId,
                    blocks = processBlocks,
                    assistant = assistant,
                    role = role,
                    model = model,
                    loading = true,
                    forceExpandThinking = !collapseChainOfThoughtSteps,
                    collapseChainOfThoughtSteps = collapseChainOfThoughtSteps,
                    handleClickCitation = handleClickCitation,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onUserMessageClick = onUserMessageClick,
                    generationActive = generationActive,
                    onRerunTool = onRerunTool,
                )
            }
        } else {
            key("process_summary_$messageId") {
                Column(
                    modifier = Modifier
                        .then(
                            if (processExpanded && stickyHost != null) {
                                Modifier.onGloballyPositioned { coords ->
                                    if (!coords.isAttached) return@onGloballyPositioned
                                    val topY = coords.positionInRoot().y
                                    val bottomY = topY + coords.size.height
                                    stickyHost.update(
                                        ExpandedProcessEntry(
                                            messageId = messageId,
                                            nodeIndex = nodeIndex,
                                            summaryLabel = summaryLabel,
                                            containerTopY = topY,
                                            containerBottomY = bottomY,
                                            pillHeightPx = pillHeightPx,
                                            onCollapse = { processExpanded = false },
                                        )
                                    )
                                }
                            } else {
                                Modifier
                            }
                        ),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ProcessedSummaryPill(
                        summaryLabel = summaryLabel,
                        expanded = processExpanded,
                        onClick = { processExpanded = !processExpanded },
                        modifier = Modifier.onSizeChanged { size ->
                            pillHeightPx = size.height.toFloat()
                        },
                    )

                    if (processExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            RenderMessagePartBlocks(
                                messageId = messageId,
                                blocks = processBlocks,
                                assistant = assistant,
                                role = role,
                                model = model,
                                loading = false,
                                forceExpandThinking = true,
                                collapseChainOfThoughtSteps = collapseChainOfThoughtSteps,
                                handleClickCitation = handleClickCitation,
                                onToolApproval = onToolApproval,
                                onToolAnswer = onToolAnswer,
                                onUserMessageClick = onUserMessageClick,
                                generationActive = generationActive,
                                onRerunTool = onRerunTool,
                            )
                        }
                    }
                }
            }
        }

        if (finalBlocks.isNotEmpty()) {
            key("final_$messageId") {
                RenderMessagePartBlocks(
                    messageId = messageId,
                    blocks = finalBlocks,
                    assistant = assistant,
                    role = role,
                    model = model,
                    loading = loading,
                    forceExpandThinking = !collapseChainOfThoughtSteps,
                    collapseChainOfThoughtSteps = collapseChainOfThoughtSteps,
                    handleClickCitation = handleClickCitation,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onUserMessageClick = onUserMessageClick,
                    generationActive = generationActive,
                    onRerunTool = onRerunTool,
                )
            }
        }
    } else {
        val tools = parts.filterIsInstance<UIMessagePart.Tool>()
        val expandedTools = remember(tools) { tools.map { it.expandBatchToolForDisplay() } }
        val groupedParts = remember(partsKey) {
            var index = 0
            parts.groupMessageParts { expandedTools[index++] }
        }
        RenderMessagePartBlocks(
            messageId = messageId,
            blocks = groupedParts,
            assistant = assistant,
            role = role,
            model = model,
            loading = loading,
            forceExpandThinking = !collapseChainOfThoughtSteps,
            collapseChainOfThoughtSteps = collapseChainOfThoughtSteps,
            handleClickCitation = handleClickCitation,
            onToolApproval = onToolApproval,
            onToolAnswer = onToolAnswer,
            onUserMessageClick = onUserMessageClick,
            generationActive = generationActive,
            onRerunTool = onRerunTool,
        )
    }

    // Annotations (always rendered at the end)
    if (annotations.isNotEmpty()) {
        Column(
            modifier = Modifier.animateContentSize(),
        ) {
            var expand by remember { mutableStateOf(false) }
            if (expand) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.extendColors.gray8.copy(alpha = 0.65f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .drawWithContent {
                                drawContent()
                                drawRoundRect(
                                    color = contentColor.copy(alpha = 0.2f),
                                    size = Size(width = 10f, height = size.height),
                                )
                            }
                            .padding(start = 16.dp)
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        annotations.fastForEachIndexed { index, annotation ->
                            when (annotation) {
                                is UIMessageAnnotation.UrlCitation -> {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                        Text(
                                            text = buildAnnotatedString {
                                                append("${index + 1}. ")
                                                withLink(LinkAnnotation.Url(annotation.url)) {
                                                    append(annotation.title.urlDecode())
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = {
                    expand = !expand
                }
            ) {
                Text(stringResource(R.string.citations_count, annotations.size))
            }
        }
    }
}

@Composable
private fun RenderMessagePartBlocks(
    messageId: Uuid,
    blocks: List<MessagePartBlock>,
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    loading: Boolean,
    forceExpandThinking: Boolean,
    collapseChainOfThoughtSteps: Boolean = true,
    handleClickCitation: (String) -> Unit,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.rikkahub.service.ChatService.ApprovalScope, toolName: String) -> Unit)?,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)?,
    onUserMessageClick: (() -> Unit)?,
    generationActive: Boolean = loading,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)? = null,
) {
    val context = LocalContext.current
    val settings = LocalSettings.current

    blocks.fastForEach { block ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                if (block.steps.isNotEmpty()) {
                    val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
                    // Force-expand whenever any tool step is awaiting approval. Without
                    // this, on 3+ pending tool calls only the last 2 rows are visible
                    // and the first sits hidden behind the "show more" arrow — easy to
                    // miss when the agent is asking for the user's go-ahead.
                    val hasPendingApproval = block.steps.any {
                        it is ThinkingStep.ToolStep &&
                            it.tool.approvalState is ToolApprovalState.Pending
                    }
                    ChainOfThought(
                        steps = block.steps,
                        collapsedVisibleCount = if (collapseChainOfThoughtSteps) 2 else Int.MAX_VALUE,
                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                        forceExpanded = !collapseChainOfThoughtSteps || forceExpandThinking || hasPendingApproval,
                        useAcrylic = true,
                    ) { step ->
                        when (step) {
                            is ThinkingStep.ReasoningStep -> {
                                key(step.reasoning.createdAt) {
                                    ChatMessageReasoningStep(
                                        reasoning = step.reasoning,
                                        model = model,
                                        assistant = assistant,
                                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                    )
                                }
                            }

                            is ThinkingStep.ToolStep -> {
                                key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                    ChatMessageToolStep(
                                        tool = step.tool,
                                        loading = loading && !step.tool.isExecuted,
                                        generationActive = generationActive,
                                        onToolApproval = onToolApproval,
                                        onToolAnswer = onToolAnswer,
                                        onRerunTool = onRerunTool,
                                    )
                                }
                            }

                            is ThinkingStep.ServerToolStep -> {
                                key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                    ChatMessageServerToolStep(tool = step.tool)
                                }
                            }
                        }
                    }
                }
            }

            is MessagePartBlock.ContentBlock -> key(block.index) {
                when (val part = block.part) {
                    is UIMessagePart.Text -> {
                        val renderedAsWebviewCard =
                            role != MessageRole.USER && SkillWebviewCardOrNull(part)
                        val textContent = @Composable {
                            if (role == MessageRole.USER) {
                                val trimmedText = part.text.trimStart()
                                if (isBackgroundTaskEventText(trimmedText)) {
                                    CollapsibleTaskEventCard(rawText = trimmedText)
                                } else {
                                    Surface(
                                        modifier = Modifier.animateContentSize(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = settings.displaySetting.bubbleOpacity),
                                        onClick = { onUserMessageClick?.invoke() },
                                    ) {
                                        Column(modifier = Modifier.padding(8.dp)) {
                                            MarkdownBlock(
                                                content = part.text.replaceRegexes(
                                                    assistant = assistant,
                                                    scope = AssistantAffectScope.USER,
                                                    visual = true,
                                                ),
                                                onClickCitation = handleClickCitation
                                            )
                                        }
                                    }
                                }
                            } else {
                                val processedText = part.text.replaceRegexes(
                                    assistant = assistant,
                                    scope = AssistantAffectScope.ASSISTANT,
                                    visual = true,
                                )
                                val allowMediaNet = assistant?.enableWebSearch == true
                                val renderMd: @Composable (String) -> Unit = { md ->
                                    if (loading) {
                                        androidx.compose.runtime.CompositionLocalProvider(
                                            LocalStreamingReveal provides (role == MessageRole.ASSISTANT),
                                        ) {
                                            MarkdownBlock(
                                                content = md,
                                                onClickCitation = handleClickCitation,
                                            )
                                        }
                                    } else {
                                        SelectionContainer {
                                            MarkdownBlock(
                                                content = md,
                                                onClickCitation = handleClickCitation,
                                            )
                                        }
                                    }
                                }
                                if (settings.displaySetting.showAssistantBubble) {
                                    Surface(
                                        modifier = Modifier.animateContentSize(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = settings.displaySetting.bubbleOpacity),
                                    ) {
                                        Column(modifier = Modifier.padding(8.dp)) {
                                            RichMarkdownContent(
                                                content = processedText,
                                                loading = loading,
                                                allowMediaQueryNetwork = allowMediaNet,
                                                onClickCitation = handleClickCitation,
                                                surfaceKey = "${messageId}_${block.index}",
                                                renderMarkdown = renderMd,
                                            )
                                        }
                                    }
                                } else {
                                    RichMarkdownContent(
                                        content = processedText,
                                        loading = loading,
                                        allowMediaQueryNetwork = allowMediaNet,
                                        onClickCitation = handleClickCitation,
                                        surfaceKey = "${messageId}_${block.index}",
                                        renderMarkdown = renderMd,
                                    )
                                }
                            }
                        }

                        if (!renderedAsWebviewCard) {
                            if (role == MessageRole.USER) {
                                if (loading) {
                                    textContent()
                                } else {
                                    SelectionContainer {
                                        textContent()
                                    }
                                }
                            } else {
                                textContent()
                            }
                        }
                    }

                    is UIMessagePart.Video -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                                Icon(HugeIcons.Video01, null)
                            }
                        }
                    }

                    is UIMessagePart.Audio -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.MusicNote03,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    is UIMessagePart.Image -> {
                        val isImageLoading =
                            part.url.isBlank() || part.url.matches(Regex("^data:image/[^;]*;base64,\\s*$"))
                        if (isImageLoading) {
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .shimmer(isLoading = true)
                            )
                        } else {
                            ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.medium)
                                    .height(72.dp)
                            )
                        }
                    }

                    is UIMessagePart.Document -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    when (part.mime) {
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.docx),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        "application/pdf" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.pdf),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        else -> {
                                            Icon(
                                                imageVector = HugeIcons.File02,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }

                                    Text(
                                        text = part.fileName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 200.dp)
                                    )
                                }
                            }
                        }
                    }

                    else -> {
                        // Skip unknown part types (e.g., deprecated ToolCall, ToolResult, Search)
                    }
                }
            }
        }
    }
}

internal fun isBackgroundTaskEventText(text: String): Boolean {
    val trimmed = text.trimStart()
    return trimmed.startsWith("[Task Completed]") ||
        trimmed.startsWith("[系统事件 ·") ||
        trimmed.startsWith("[系统事件]") ||
        trimmed.startsWith("[定时任务简报]") ||
        trimmed.startsWith("[定时任务失败]")
}

private fun isBackgroundTaskEventMessage(message: UIMessage): Boolean {
    if (message.role != MessageRole.USER) return false
    val firstText = message.parts.filterIsInstance<UIMessagePart.Text>()
        .firstOrNull { it.text.isNotBlank() }
        ?.text
        ?: return false
    return isBackgroundTaskEventText(firstText)
}

internal fun extractTaskEventId(rawText: String): Uuid? {
    val lines = rawText.lines()
    lines.firstOrNull { it.startsWith("task_id:") }
        ?.removePrefix("task_id:")
        ?.trim()
        ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        ?.let { return it }
    val regex = Regex("""[（(]ID:\s*([0-9a-fA-F-]{36})[）)]""")
    val match = regex.find(rawText)?.groupValues?.getOrNull(1)
    return match?.let { runCatching { Uuid.parse(it) }.getOrNull() }
}

@Composable
private fun CollapsibleTaskEventCard(rawText: String) {
    val navController = LocalNavController.current
    var expanded by remember(rawText) { mutableStateOf(false) }
    var showRaw by remember(rawText) { mutableStateOf(false) }
    val lines = remember(rawText) { rawText.lines() }
    val isClarification = rawText.startsWith("[系统事件 · 子任务请求澄清]")
    val isCapability = rawText.startsWith("[系统事件 · 子任务申请能力授权]")
    val isCronBrief = rawText.startsWith("[定时任务简报]")
    val isCronFail = rawText.startsWith("[定时任务失败]")
    val taskId = remember(rawText) { extractTaskEventId(rawText) }

    val clarificationFallback = stringResource(R.string.task_event_clarification_fallback)
    val reportFallback = stringResource(R.string.task_event_report_fallback)
    val title = remember(lines, isClarification, isCapability, isCronBrief, isCronFail, clarificationFallback, reportFallback) {
        when {
            isClarification || isCapability ->
                lines.firstOrNull { it.startsWith("任务：") }
                    ?.removePrefix("任务：")
                    ?.substringBefore("（ID:")
                    ?.trim()
                    .orEmpty()
                    .ifBlank { clarificationFallback }
            isCronBrief ->
                lines.firstOrNull().orEmpty().removePrefix("[定时任务简报]").trim().ifBlank { reportFallback }
            isCronFail ->
                lines.firstOrNull().orEmpty().removePrefix("[定时任务失败]").trim().ifBlank { reportFallback }
            else ->
                lines.firstOrNull { it.startsWith("title:") }?.removePrefix("title:")?.trim()
                    ?.ifBlank { null }
                    ?: reportFallback
        }
    }
    val statusWire = remember(lines, isCronFail) {
        if (isCronFail) "failed"
        else lines.firstOrNull { it.startsWith("status:") }?.removePrefix("status:")?.trim().orEmpty()
    }
    val summaryPreview = remember(rawText, lines, isClarification, isCapability, isCronBrief, isCronFail) {
        when {
            isClarification ->
                lines.firstOrNull { it.startsWith("问题：") }?.removePrefix("问题：")?.trim().orEmpty()
            isCapability -> {
                val pack = lines.firstOrNull { it.startsWith("申请能力包：") }?.removePrefix("申请能力包：")?.trim().orEmpty()
                val reason = lines.firstOrNull { it.startsWith("原因：") }?.removePrefix("原因：")?.trim().orEmpty()
                listOf(pack, reason).filter { it.isNotBlank() }.joinToString(" · ")
            }
            isCronBrief || isCronFail ->
                lines.drop(1).joinToString("\n").trim()
            else -> {
                val summaryIdx = lines.indexOfFirst { it.trim() == "summary:" }
                if (summaryIdx >= 0) {
                    lines.drop(summaryIdx + 1)
                        .takeWhile {
                            !it.startsWith("artifacts (") && !it.startsWith("suggested_memories (")
                        }
                        .joinToString("\n")
                        .trim()
                } else {
                    ""
                }
            }
        }
    }
    val isFailed = statusWire.equals("failed", ignoreCase = true) || isCronFail
    val isCancelled = statusWire.equals("cancelled", ignoreCase = true)
    val isPending = isClarification || isCapability
    val statusBadge = when {
        isPending -> stringResource(R.string.bot_task_status_pending)
        isFailed -> stringResource(R.string.bot_task_status_failed_short)
        isCancelled -> stringResource(R.string.bot_task_status_cancelled_alt)
        else -> stringResource(R.string.bot_task_status_succeeded)
    }
    val headerLabel = when {
        isClarification -> stringResource(R.string.task_event_title_question, title)
        isCapability -> stringResource(R.string.task_event_title_capability, title)
        isCronBrief -> stringResource(R.string.task_event_title_cron_brief, title)
        isCronFail -> stringResource(R.string.task_event_title_cron_fail, title)
        else -> stringResource(R.string.task_event_title_report, title)
    }
    val leadingIcon = when {
        isFailed || isPending -> HugeIcons.Alert01
        isCronBrief -> HugeIcons.Clock02
        else -> HugeIcons.CheckmarkCircle02
    }
    val leadingTint = when {
        isFailed -> MaterialTheme.colorScheme.error
        isPending -> MaterialTheme.colorScheme.tertiary
        isCancelled -> MaterialTheme.colorScheme.outline
        else -> MaterialTheme.colorScheme.primary
    }

    // Compact single-line system event strip by default to avoid duplicating Main Bot's reply.
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (isFailed) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            },
        ),
        onClick = { expanded = !expanded },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = leadingTint,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = headerLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = when {
                        isFailed -> MaterialTheme.colorScheme.errorContainer
                        isPending -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.secondaryContainer
                    },
                ) {
                    Text(
                        text = statusBadge,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            isFailed -> MaterialTheme.colorScheme.onErrorContainer
                            isPending -> MaterialTheme.colorScheme.onTertiaryContainer
                            else -> MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                if (taskId != null) {
                    Surface(
                        onClick = { navController.navigate(Screen.TaskDetail(taskId.toString())) },
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.task_event_view_detail),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                }
            }

            if (expanded) {
                if (summaryPreview.isNotBlank()) {
                    Text(
                        text = summaryPreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(
                        if (showRaw) R.string.task_event_collapse_raw else R.string.task_event_expand_raw
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { showRaw = !showRaw },
                )
                if (showRaw) {
                    Text(
                        text = rawText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
