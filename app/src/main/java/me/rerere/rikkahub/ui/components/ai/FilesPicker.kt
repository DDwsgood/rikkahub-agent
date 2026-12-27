package me.rerere.rikkahub.ui.components.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Deferred
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.McpServer
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.Voice
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCompactionContextLength
import me.rerere.rikkahub.data.datastore.getContextCompactionTargetTokens
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.components.ui.ExtensionSelector
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotChatModel
import me.rerere.workspace.WorkspaceShellStatus

/**
 * Anchored floating popover menu triggered by tapping the composer's `+` button.
 *
 * Secondary sheets and dialogs opened from non-Bot rows must be hoisted by the caller
 * so dismissing this popup does not unmount them.
 */
@Composable
internal fun ChatAttachmentsDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    conversation: Conversation,
    isMainBot: Boolean,
    assistant: Assistant,
    allowAudioVideoAttachments: Boolean,
    workspaces: List<WorkspaceEntity>,
    mcpServers: List<McpServerConfig>,
    mcpManager: McpManager,
    onTakePic: () -> Unit,
    onPickImage: () -> Unit,
    onPickVideo: () -> Unit,
    onPickAudio: () -> Unit,
    onPickFile: () -> Unit,
    onStartVoiceMode: (() -> Unit)? = null,
    onOpenWorkspaceSelect: () -> Unit,
    onOpenMcpSheet: () -> Unit,
    onOpenExtensionsSheet: () -> Unit,
    onOpenCompressDialog: () -> Unit,
    onOpenWorkspaceCwdSheet: () -> Unit,
    onNavigateToWorkspaceDetail: (String) -> Unit,
    onNavigateToWorkspaceTerminal: (String) -> Unit,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(expanded) {
        if (expanded) {
            scrollState.scrollTo(0)
        }
    }

    val boundWorkspace = remember(workspaces, assistant.workspaceId) {
        workspaces.find { it.id == assistant.workspaceId?.toString() }
    }
    val showWorkspaceItem = !isMainBot && workspaces.isNotEmpty()
    val showMcpItem = !isMainBot && mcpServers.isNotEmpty()
    val showExtensionsItem = !isMainBot
    val showCompressItem = !isMainBot
    val showWorkspaceCwdItem = !isMainBot &&
        boundWorkspace != null &&
        boundWorkspace.shellStatus == WorkspaceShellStatus.READY.name
    val hasNonBotItems =
        showWorkspaceItem || showMcpItem || showExtensionsItem || showCompressItem || showWorkspaceCwdItem

    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = Modifier.widthIn(min = 216.dp, max = 280.dp),
        offset = DpOffset(0.dp, 8.dp),
        scrollState = scrollState,
        shape = RoundedCornerShape(18.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 0.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        AttachmentMenuItem(
            label = stringResource(R.string.take_picture),
            icon = HugeIcons.Camera01,
            onClick = {
                onDismissRequest()
                onTakePic()
            },
        )
        AttachmentMenuItem(
            label = stringResource(R.string.photo),
            icon = HugeIcons.Image02,
            onClick = {
                onDismissRequest()
                onPickImage()
            },
        )
        if (allowAudioVideoAttachments) {
            AttachmentMenuItem(
                label = stringResource(R.string.video),
                icon = HugeIcons.Video01,
                onClick = {
                    onDismissRequest()
                    onPickVideo()
                },
            )
            AttachmentMenuItem(
                label = stringResource(R.string.audio),
                icon = HugeIcons.MusicNote03,
                onClick = {
                    onDismissRequest()
                    onPickAudio()
                },
            )
        }
        AttachmentMenuItem(
            label = stringResource(R.string.upload_file),
            icon = HugeIcons.Files02,
            onClick = {
                onDismissRequest()
                onPickFile()
            },
        )
        if (onStartVoiceMode != null) {
            AttachmentMenuItem(
                label = stringResource(R.string.chat_page_voice_title),
                icon = HugeIcons.Voice,
                onClick = {
                    onDismissRequest()
                    onStartVoiceMode()
                },
            )
        }

        if (hasNonBotItems) {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            )
        }

        if (showWorkspaceItem) {
            AttachmentMenuItem(
                label = stringResource(R.string.assistant_page_workspace),
                subtitle = boundWorkspace?.name ?: stringResource(R.string.assistant_page_workspace_unbound),
                icon = HugeIcons.Codesandbox,
                trailingContent = if (boundWorkspace != null) {
                    {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = {
                                    onDismissRequest()
                                    onNavigateToWorkspaceDetail(boundWorkspace.id)
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Settings02,
                                    contentDescription = stringResource(R.string.workspace_detail),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            if (boundWorkspace.shellStatus != WorkspaceShellStatus.DISABLED.name) {
                                IconButton(
                                    onClick = {
                                        onDismissRequest()
                                        onNavigateToWorkspaceTerminal(boundWorkspace.id)
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.ComputerTerminal01,
                                        contentDescription = stringResource(R.string.workspace_terminal),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                } else null,
                onClick = {
                    onDismissRequest()
                    onOpenWorkspaceSelect()
                },
            )
        }

        if (showMcpItem) {
            val mcpStatus by mcpManager.syncingStatus.collectAsStateWithLifecycle()
            val mcpLoading = mcpStatus.values.any { it == McpStatus.Connecting }
            val enabledMcpCount = remember(mcpServers, assistant.mcpServers) {
                mcpServers.count { it.commonOptions.enable && assistant.mcpServers.contains(it.id) }
            }
            DropdownMenuItem(
                modifier = Modifier.heightIn(min = 48.dp),
                leadingIcon = {
                    if (mcpLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = HugeIcons.McpServer,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                },
                text = {
                    Text(
                        text = stringResource(R.string.mcp_picker_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                trailingIcon = if (enabledMcpCount > 0) {
                    {
                        Text(
                            text = enabledMcpCount.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else null,
                onClick = {
                    onDismissRequest()
                    onOpenMcpSheet()
                },
            )
        }

        if (showExtensionsItem) {
            val modeAndLorebookCount =
                if (assistant.allowConversationPromptInjection) {
                    conversation.modeInjectionIds.size + conversation.lorebookIds.size
                } else {
                    assistant.modeInjectionIds.size + assistant.lorebookIds.size
                }
            val activeCount =
                assistant.quickMessageIds.size +
                    modeAndLorebookCount +
                    assistant.enabledSkills.size
            AttachmentMenuItem(
                label = stringResource(R.string.assistant_page_tab_extensions),
                icon = HugeIcons.Package,
                trailingContent = if (activeCount > 0) {
                    {
                        Text(
                            text = activeCount.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else null,
                onClick = {
                    onDismissRequest()
                    onOpenExtensionsSheet()
                },
            )
        }

        if (showCompressItem) {
            AttachmentMenuItem(
                label = stringResource(R.string.chat_page_compress_context),
                icon = HugeIcons.Package01,
                trailingContent = if (conversation.messageNodes.isNotEmpty()) {
                    {
                        Text(
                            text = stringResource(R.string.chat_page_message_count, conversation.messageNodes.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else null,
                onClick = {
                    onDismissRequest()
                    onOpenCompressDialog()
                },
            )
        }

        if (showWorkspaceCwdItem) {
            AttachmentMenuItem(
                label = conversation.workspaceCwd ?: "/workspace",
                icon = HugeIcons.Folder01,
                onClick = {
                    onDismissRequest()
                    onOpenWorkspaceCwdSheet()
                },
            )
        }
    }
}

@Composable
private fun AttachmentMenuItem(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    DropdownMenuItem(
        modifier = modifier.heightIn(min = 48.dp),
        leadingIcon = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        },
        text = {
            Column {
                Text(
                    text = label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        trailingIcon = trailingContent,
        onClick = onClick,
    )
}

@Composable
internal fun ConversationCompressionDialog(
    conversation: Conversation,
    onDismiss: () -> Unit,
    onConfirm: (String, Int, Int) -> Deferred<Result<Unit>>,
) {
    val settings = LocalSettings.current
    val model = conversation.chatModelId?.let { settings.findModelById(it) } ?: settings.mainBotChatModel()
    CompressContextDialog(
        defaultTargetTokens = settings.getContextCompactionTargetTokens(settings.getCompactionContextLength(model)),
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
internal fun McpPickerModalSheet(
    assistant: Assistant,
    servers: List<McpServerConfig>,
    mcpManager: McpManager,
    onUpdateAssistant: (Assistant) -> Unit,
    onDismiss: () -> Unit,
) {
    val status by mcpManager.syncingStatus.collectAsStateWithLifecycle()
    val loading = status.values.any { it == McpStatus.Connecting }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.7f)
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(id = R.string.mcp_picker_title),
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.Bold,
                ),
            )
            AnimatedVisibility(loading) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    LinearWavyProgressIndicator()
                    Text(
                        text = stringResource(id = R.string.mcp_picker_syncing),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
            McpPicker(
                assistant = assistant,
                servers = servers,
                onUpdateAssistant = onUpdateAssistant,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
    }
}

@Composable
internal fun InjectionQuickConfigSheet(
    conversation: Conversation,
    assistant: Assistant,
    settings: Settings,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onDismiss: () -> Unit,
    onDismissAll: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val navController = LocalNavController.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.75f)
                .padding(horizontal = 16.dp),
        ) {
            ExtensionSelector(
                assistant = assistant,
                settings = settings,
                onUpdate = onUpdateAssistant,
                conversation = conversation,
                onUpdateConversation = onUpdateConversation,
                modifier = Modifier.weight(1f),
                onNavigateToQuickMessages = {
                    onDismissAll()
                    navController.navigate(Screen.QuickMessages)
                },
                onNavigateToPrompts = {
                    onDismissAll()
                    navController.navigate(Screen.Prompts)
                },
                onNavigateToSkills = {
                    onDismissAll()
                    navController.navigate(Screen.Skills)
                },
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
