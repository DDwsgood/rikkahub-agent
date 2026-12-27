package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.FavouriteCircle
import me.rerere.hugeicons.stroke.GitFork
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.TextSelection
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.utils.copyMessageToClipboard
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.rikkahub.utils.toMessageTimeString
import java.util.Locale

@Composable
fun ColumnScope.ChatMessageActionButtons(
    message: UIMessage,
    node: MessageNode,
    onUpdate: (MessageNode) -> Unit,
    onRegenerate: () -> Unit,
    onOpenActionSheet: () -> Unit,
    onSelectAndCopy: () -> Unit = {},
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val settings = LocalSettings.current
    var showRegenerateConfirm by remember { mutableStateOf(false) }
    var copiedFeedback by remember(message.id) { mutableStateOf(false) }
    LaunchedEffect(copiedFeedback) {
        if (copiedFeedback) {
            delay(1_200L)
            copiedFeedback = false
        }
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        val actionIconColor = MaterialTheme.colorScheme.onSurfaceVariant

        // Copy button with 48dp hit target and 180ms in-place checkmark morph for 1.2s
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .semantics { role = Role.Button }
                .clickable {
                    context.copyMessageToClipboard(message)
                    copiedFeedback = true
                },
        ) {
            AnimatedContent(
                targetState = copiedFeedback,
                transitionSpec = {
                    (fadeIn(tween(180, easing = FastOutSlowInEasing)) + scaleIn(tween(180), initialScale = 0.8f))
                        .togetherWith(fadeOut(tween(140)) + scaleOut(tween(140), targetScale = 0.8f))
                },
                label = "CopyMorphIcon",
            ) { isCopied ->
                Icon(
                    imageVector = if (isCopied) HugeIcons.Tick02 else HugeIcons.Copy01,
                    contentDescription = stringResource(if (isCopied) R.string.chat_message_copied else R.string.copy),
                    modifier = Modifier.size(18.dp),
                    tint = if (isCopied) MaterialTheme.colorScheme.primary else actionIconColor,
                )
            }
        }

        // Promoted from secondary sheet: Select & Copy (>=48dp hit target)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .semantics { role = Role.Button }
                .clickable { onSelectAndCopy() },
        ) {
            Icon(
                imageVector = HugeIcons.TextSelection,
                contentDescription = stringResource(R.string.select_and_copy),
                modifier = Modifier.size(18.dp),
                tint = actionIconColor,
            )
        }

        // Promoted from secondary sheet: Toggle Favorite (>=48dp hit target)
        if (onToggleFavorite != null) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .semantics { role = Role.Button }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = LocalIndication.current,
                        onClick = onToggleFavorite,
                    ),
            ) {
                Icon(
                    imageVector = HugeIcons.FavouriteCircle,
                    contentDescription = stringResource(
                        if (isFavorite) R.string.chat_message_remove_favorite
                        else R.string.chat_message_add_favorite
                    ),
                    modifier = Modifier.size(18.dp),
                    tint = if (isFavorite) MaterialTheme.colorScheme.primary else actionIconColor,
                )
            }
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .semantics { role = Role.Button }
                .clickable {
                    if (message.role == MessageRole.USER) {
                        showRegenerateConfirm = true
                    } else {
                        onRegenerate()
                    }
                },
        ) {
            Icon(
                imageVector = HugeIcons.Refresh03,
                contentDescription = stringResource(R.string.regenerate),
                modifier = Modifier.size(18.dp),
                tint = actionIconColor,
            )
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .semantics { role = Role.Button }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = LocalIndication.current,
                    onClick = { onOpenActionSheet() },
                ),
        ) {
            Icon(
                imageVector = HugeIcons.MoreVertical,
                contentDescription = stringResource(R.string.more_options),
                modifier = Modifier.size(18.dp),
                tint = actionIconColor,
            )
        }

        ChatMessageBranchSelector(
            node = node,
            onUpdate = onUpdate,
        )

        if (settings.displaySetting.showDateTimeInMessage) {
            Text(
                text = message.createdAt.toJavaLocalDateTime().toMessageTimeString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                maxLines = 1,
            )
        }
    }

    // Regenerate confirmation dialog
    RikkaConfirmDialog(
        show = showRegenerateConfirm,
        title = stringResource(R.string.regenerate),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            showRegenerateConfirm = false
            onRegenerate()
        },
        onDismiss = { showRegenerateConfirm = false },
        text = { Text(stringResource(R.string.regenerate_confirm_message)) }
    )
}

@Composable
fun ChatMessageActionsSheet(
    message: UIMessage,
    model: Model?,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onFork: () -> Unit,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onWebViewPreview: () -> Unit,
    onDismissRequest: () -> Unit
) {
    val settings = LocalSettings.current
    var showTranslateDialog by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        val tts = LocalTTSState.current
        val isSpeaking by tts.isSpeaking.collectAsStateWithLifecycle()
        val isAvailable by tts.isAvailable.collectAsStateWithLifecycle()
        val hasTextContent = message.parts.filterIsInstance<UIMessagePart.Text>()
            .any { it.text.isNotBlank() }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Grouped primary message actions via CardGroup (replaces stacked standalone Cards)
            CardGroup(modifier = Modifier.fillMaxWidth()) {
                if (message.role == MessageRole.ASSISTANT && isAvailable) {
                    item(
                        onClick = {
                            if (!isSpeaking) {
                                val text = message.toText()
                                var textToSpeak = text
                                if (settings.displaySetting.ttsOnlyReadQuoted) {
                                    textToSpeak = textToSpeak.extractQuotedContentAsText() ?: textToSpeak
                                }
                                if (settings.displaySetting.ttsOnlyReadOutsideBrackets) {
                                    textToSpeak = textToSpeak.removeBracketedContent() ?: textToSpeak
                                }
                                tts.speak(textToSpeak)
                            } else {
                                tts.stop()
                            }
                            onDismissRequest()
                        },
                        leadingContent = {
                            Icon(
                                imageVector = if (isSpeaking) HugeIcons.StopCircle else HugeIcons.VolumeHigh,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                    ) {
                        Text(
                            text = stringResource(if (isSpeaking) R.string.stop else R.string.tts),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                if (message.role == MessageRole.ASSISTANT && onTranslate != null) {
                    item(
                        onClick = { showTranslateDialog = true },
                        leadingContent = {
                            Icon(
                                imageVector = HugeIcons.Translate,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                    ) {
                        Text(
                            text = stringResource(R.string.translate),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                if (hasTextContent) {
                    item(
                        onClick = {
                            onDismissRequest()
                            onWebViewPreview()
                        },
                        leadingContent = {
                            Icon(
                                imageVector = HugeIcons.WebDesign01,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                    ) {
                        Text(
                            text = stringResource(R.string.render_with_webview),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
                item(
                    onClick = {
                        onDismissRequest()
                        onEdit()
                    },
                    leadingContent = {
                        Icon(
                            imageVector = HugeIcons.Edit01,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                ) {
                    Text(
                        text = stringResource(R.string.edit),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                item(
                    onClick = {
                        onDismissRequest()
                        onShare()
                    },
                    leadingContent = {
                        Icon(
                            imageVector = HugeIcons.Share04,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                ) {
                    Text(
                        text = stringResource(R.string.share),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                item(
                    onClick = {
                        onDismissRequest()
                        onFork()
                    },
                    leadingContent = {
                        Icon(
                            imageVector = HugeIcons.GitFork,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                ) {
                    Text(
                        text = stringResource(R.string.create_fork),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }

            // Isolated destructive Delete section
            val errorColors = ListItemDefaults.colors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                headlineColor = MaterialTheme.colorScheme.onErrorContainer,
                leadingIconColor = MaterialTheme.colorScheme.onErrorContainer,
            )
            CardGroup(modifier = Modifier.fillMaxWidth()) {
                item(
                    onClick = {
                        onDismissRequest()
                        onDelete()
                    },
                    colors = errorColors,
                    leadingContent = {
                        Icon(
                            imageVector = HugeIcons.Delete01,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                ) {
                    Text(
                        text = stringResource(R.string.delete),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }

            // Message Info
            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                Text(
                    text = listOfNotNull(
                        message.createdAt.toJavaLocalDateTime().toLocalString(),
                        model?.displayName?.takeIf { it.isNotBlank() },
                    ).joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showTranslateDialog && onTranslate != null) {
        LanguageSelectionDialog(
            onLanguageSelected = { language ->
                showTranslateDialog = false
                onDismissRequest()
                onTranslate(message, language)
            },
            onClearTranslation = {
                showTranslateDialog = false
                onDismissRequest()
                onClearTranslation(message)
            },
            onDismissRequest = {
                showTranslateDialog = false
            },
        )
    }
}
