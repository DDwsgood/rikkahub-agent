package me.rerere.rikkahub.ui.pages.setting.bot

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.DragDropVertical
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.components.ui.moveItemById
import me.rerere.rikkahub.ui.pages.extensions.isValidRegexPattern
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.onError
import me.rerere.rikkahub.utils.onLoading
import me.rerere.rikkahub.utils.onSuccess
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableColumn
import kotlin.uuid.Uuid

private const val DEFAULT_MESSAGE_TEMPLATE = "{{ message }}"
internal const val MESSAGE_TEMPLATE_PREVIEW_DEBOUNCE_MS = 200L

/**
 * Debounces template preview edits and runs the blocking Pebble evaluation off the caller's
 * (Compose main) dispatcher. Cancellation is always rethrown so a superseded preview cannot
 * overwrite the newer one or get reported as an error.
 */
internal suspend fun renderMessageTemplatePreview(
    debounceMs: Long = MESSAGE_TEMPLATE_PREVIEW_DEBOUNCE_MS,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    compute: suspend () -> List<UIMessage>,
): UiState<List<UIMessage>> {
    if (debounceMs > 0) delay(debounceMs)
    return try {
        UiState.Success(withContext(dispatcher) { compute() })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        UiState.Error(e)
    }
}

@Composable
internal fun MessageTemplateCard(
    bot: Assistant,
    settings: Settings,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
) {
    val context = LocalContext.current
    val templateTransformer = koinInject<TemplateTransformer>()
    Card(colors = CustomColors.cardColorsOnSurfaceContainer) {
        FormItem(
            modifier = Modifier.padding(8.dp),
            label = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.assistant_page_message_template))
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = { onUpdate { it.copy(messageTemplate = DEFAULT_MESSAGE_TEMPLATE) } },
                        enabled = bot.messageTemplate != DEFAULT_MESSAGE_TEMPLATE,
                    ) {
                        Icon(HugeIcons.Refresh03, contentDescription = null)
                    }
                }
            },
            content = {
                val missingMessage = DEFAULT_MESSAGE_TEMPLATE !in bot.messageTemplate
                OutlinedTextField(
                    value = bot.messageTemplate,
                    onValueChange = { text -> onUpdate { it.copy(messageTemplate = text) } },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 5,
                    maxLines = 15,
                    isError = missingMessage,
                    supportingText = if (missingMessage) {
                        { Text(stringResource(R.string.assistant_page_message_template_missing_message)) }
                    } else null,
                    textStyle = LocalTextStyle.current.copy(
                        fontSize = 12.sp,
                        fontFamily = JetbrainsMono,
                        lineHeight = 16.sp,
                    ),
                )
            },
            description = {
                Text(stringResource(R.string.assistant_page_message_template_desc))
                Text(buildAnnotatedString {
                    append(stringResource(R.string.assistant_page_template_variables_label))
                    append(" ")
                    listOf(
                        R.string.assistant_page_template_variable_role to "{{ role }}",
                        R.string.assistant_page_template_variable_message to "{{ message }}",
                        R.string.assistant_page_template_variable_time to "{{ time }}",
                        R.string.assistant_page_template_variable_date to "{{ date }}",
                    ).forEachIndexed { index, (labelRes, token) ->
                        if (index > 0) append(", ")
                        append(stringResource(labelRes))
                        append(": ")
                        withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) { append(token) }
                    }
                })
            },
        )
        Column(
            modifier = Modifier
                .padding(8.dp)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.background)
                .padding(8.dp)
                .fillMaxWidth()
        ) {
            Text(
                text = stringResource(R.string.assistant_page_template_preview),
                style = MaterialTheme.typography.titleSmall,
            )
            val sampleUser = stringResource(R.string.setting_bot_advanced_template_sample_user)
            val sampleBot = stringResource(R.string.setting_bot_advanced_template_sample_bot)
            val rawMessages = remember(sampleUser, sampleBot) {
                listOf(UIMessage.user(sampleUser), UIMessage.assistant(sampleBot))
            }
            val preview by produceState<UiState<List<UIMessage>>>(
                initialValue = UiState.Success(rawMessages),
                bot.id,
                bot.messageTemplate,
                rawMessages,
            ) {
                value = UiState.Loading
                value = renderMessageTemplatePreview {
                    templateTransformer.transform(
                        ctx = TransformerContext(
                            context = context,
                            model = Model(modelId = "preview", displayName = "Preview"),
                            assistant = bot,
                            settings = settings,
                        ),
                        messages = rawMessages,
                    )
                }
            }
            preview.onLoading {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            preview.onError {
                Text(text = it.message ?: it.javaClass.name, color = MaterialTheme.colorScheme.error)
            }
            preview.onSuccess {
                ChatFontProvider(displaySetting = settings.displaySetting) {
                    it.fastForEach { message ->
                        ChatMessage(
                            node = message.toMessageNode(),
                            onFork = {},
                            onRegenerate = {},
                            onEdit = {},
                            onShare = {},
                            onDelete = {},
                            onUpdate = {},
                            lastMessage = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun RegexListCard(
    bot: Assistant,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
) {
    fun updateRegex(id: Uuid, transform: (AssistantRegex) -> AssistantRegex) {
        onUpdate { latest -> latest.copy(regexes = latest.regexes.map { if (it.id == id) transform(it) else it }) }
    }

    Card(colors = CustomColors.cardColorsOnSurfaceContainer) {
        FormItem(
            modifier = Modifier.padding(8.dp),
            label = { Text(stringResource(R.string.assistant_page_regex_title)) },
            description = { Text(stringResource(R.string.assistant_page_regex_desc)) },
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(horizontal = 8.dp).padding(bottom = 8.dp),
        ) {
            val haptic = LocalHapticFeedback.current
            ReorderableColumn(
                list = bot.regexes,
                onSettle = { fromIndex, toIndex ->
                    val movedId = bot.regexes.getOrNull(fromIndex)?.id ?: return@ReorderableColumn
                    onUpdate { latest ->
                        val reordered = moveItemById(latest.regexes, movedId, toIndex) { it.id }
                        if (reordered === latest.regexes) latest else latest.copy(regexes = reordered)
                    }
                },
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) { _, regex, isDragging ->
                key(regex.id) {
                    ReorderableItem(modifier = Modifier.fillMaxWidth()) {
                        RegexCard(
                            regex = regex,
                            onChange = { transform -> updateRegex(regex.id, transform) },
                            onDelete = {
                                onUpdate { latest -> latest.copy(regexes = latest.regexes.filterNot { it.id == regex.id }) }
                            },
                            modifier = Modifier.scale(if (isDragging) 0.95f else 1f),
                            dragHandleModifier = Modifier
                                .size(48.dp)
                                .longPressDraggableHandle(
                                    enabled = bot.regexes.size > 1,
                                    onDragStarted = {
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                    },
                                    onDragStopped = {
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    },
                                ),
                        )
                    }
                }
            }
            Button(
                onClick = { onUpdate { it.copy(regexes = it.regexes + AssistantRegex(id = Uuid.random())) } },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(HugeIcons.Add01, null)
            }
        }
    }
}

@Composable
private fun RegexCard(
    regex: AssistantRegex,
    onChange: ((AssistantRegex) -> AssistantRegex) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    dragHandleModifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    if (showDeleteConfirm) {
        RikkaConfirmDialog(
            show = true,
            title = stringResource(R.string.assistant_page_regex_delete_title),
            confirmText = stringResource(R.string.delete),
            dismissText = stringResource(R.string.cancel),
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
            onDismiss = { showDeleteConfirm = false },
        ) {
            Text(
                stringResource(
                    R.string.assistant_page_regex_delete_body,
                    regex.name.ifBlank { stringResource(R.string.prompt_page_unnamed) },
                )
            )
        }
    }
    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .padding(12.dp)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = dragHandleModifier, contentAlignment = Alignment.Center) {
                    Icon(imageVector = HugeIcons.DragDropVertical, contentDescription = null)
                }
                Text(
                    text = regex.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .widthIn(max = 200.dp),
                )
                Switch(
                    checked = regex.enabled,
                    onCheckedChange = { enabled -> onChange { it.copy(enabled = enabled) } },
                    modifier = Modifier.padding(start = 8.dp),
                )
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(
                        imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = stringResource(
                            if (expanded) R.string.accessibility_tts_collapse else R.string.accessibility_tts_expand
                        ),
                    )
                }
            }

            if (expanded) {
                OutlinedTextField(
                    value = regex.name,
                    onValueChange = { name -> onChange { it.copy(name = name) } },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.assistant_page_regex_name)) },
                    isError = regex.name.isBlank(),
                    supportingText = if (regex.name.isBlank()) {
                        { Text(stringResource(R.string.prompt_page_field_required)) }
                    } else null,
                )
                val regexInvalid = regex.findRegex.isNotBlank() && !isValidRegexPattern(regex.findRegex, caseSensitive = true)
                OutlinedTextField(
                    value = regex.findRegex,
                    onValueChange = { findRegex -> onChange { it.copy(findRegex = findRegex) } },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.assistant_page_regex_find_regex)) },
                    isError = regex.findRegex.isBlank() || regexInvalid,
                    supportingText = {
                        when {
                            regex.findRegex.isBlank() -> Text(stringResource(R.string.prompt_page_field_required))
                            regexInvalid -> Text(stringResource(R.string.prompt_page_regex_invalid))
                        }
                    },
                    placeholder = { Text("e.g., \\b\\w+@\\w+\\.\\w+\\b") },
                )
                OutlinedTextField(
                    value = regex.replaceString,
                    onValueChange = { replace -> onChange { it.copy(replaceString = replace) } },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.assistant_page_regex_replace_string)) },
                    placeholder = { Text("e.g., [EMAIL]") },
                )
                Column {
                    Text(
                        text = stringResource(R.string.assistant_page_regex_affecting_scopes),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        AssistantAffectScope.entries.forEach { scope ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Checkbox(
                                    checked = scope in regex.affectingScope,
                                    onCheckedChange = { checked ->
                                        onChange {
                                            it.copy(
                                                affectingScope = if (checked) {
                                                    it.affectingScope + scope
                                                } else {
                                                    it.affectingScope - scope
                                                }
                                            )
                                        }
                                    },
                                )
                                Text(
                                    text = scope.name.lowercase().replaceFirstChar { it.uppercase() },
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = regex.visualOnly,
                        onCheckedChange = { visualOnly -> onChange { it.copy(visualOnly = visualOnly) } },
                    )
                    Text(
                        text = stringResource(R.string.assistant_page_regex_visual_only),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                TextButton(onClick = { showDeleteConfirm = true }) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(HugeIcons.Delete01, null)
                        Text(stringResource(R.string.delete))
                    }
                }
            }
        }
    }
}
