package me.rerere.rikkahub.ui.pages.chat

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiSecurity01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.LockOpen
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.SecurityLock
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.browser.liveSessionFor
import me.rerere.rikkahub.browser.ChatBrowserCornerFab
import me.rerere.rikkahub.browser.ChatBrowserViewerDialog
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findAssistantById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.rikkaui.LocalRikkaUiHost
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiHostCallbacks
import me.rerere.rikkahub.ui.pages.bot.BotCompactTaskStrip
import me.rerere.rikkahub.ui.pages.bot.MainSessionInspectorSheet
import me.rerere.rikkahub.ui.pages.bot.ProotOnboardingSheet
import me.rerere.rikkahub.ui.pages.bot.WorkspaceHubSheet
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotAssistant
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotChatModel
import me.rerere.rikkahub.ui.pages.setting.bot.withMainBotReasoningLevel
import me.rerere.rikkahub.utils.navigateToMainBot
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.ai.ChatAttachmentPickerActions
import me.rerere.rikkahub.ui.components.ai.ChatAttachmentsDropdownMenu
import me.rerere.rikkahub.ui.components.ai.ChatInput
import me.rerere.rikkahub.ui.components.ai.ConversationCompressionDialog
import me.rerere.rikkahub.ui.components.ai.InjectionQuickConfigSheet
import me.rerere.rikkahub.ui.components.ai.McpPickerModalSheet
import me.rerere.rikkahub.ui.components.ai.SearchMode
import me.rerere.rikkahub.ui.components.ai.WorkspaceCwdPickerSheet
import me.rerere.rikkahub.ui.components.ai.WorkspaceSelectSheet
import me.rerere.rikkahub.ui.components.ai.completion.WorkspaceCompletionProvider
import me.rerere.rikkahub.ui.components.ai.useCropLauncher
import me.rerere.rikkahub.ui.components.ui.LocalBackgroundHazeState
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.components.ai.rememberChatAttachmentPickerActions
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.base64Decode
import me.rerere.rikkahub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

@Composable
fun ChatPage(id: Uuid, text: String?, files: List<Uri>, nodeId: Uuid? = null) {
    val vm: ChatVM = koinViewModel(
        parameters = {
            parametersOf(id.toString())
        }
    )
    val filesManager: FilesManager = koinInject()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val setting by vm.settings.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val loadingJob by vm.conversationJob.collectAsStateWithLifecycle()
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val waitingForTasks by vm.waitingForTasks.collectAsStateWithLifecycle()
    val currentChatModel by vm.currentChatModel.collectAsStateWithLifecycle()
    val enableWebSearch by vm.enableWebSearch.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()
    val taskSessionRepo: TaskSessionRepository = koinInject()
    val taskSession by taskSessionRepo.observeById(id).collectAsStateWithLifecycle(initialValue = null)
    val sessionKind = resolveChatSessionKind(
        isMainBot = id == MAIN_BOT_CONVERSATION_ID,
        taskRowKind = taskSession?.sessionKind,
    )

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    // Handle back press when drawer is open
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch {
            drawerState.close()
        }
    }

    // Clear input focus so popup transitions cannot reopen the keyboard.
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    @Suppress("DEPRECATION")  // LocalWindowInfo replaces this in a future Compose bump
    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen) {
        if (isBigScreen && drawerState.isOpen) {
            drawerState.close()
        }
    }

    val startVoiceMode = rememberVoiceModeStarter(vm, setting, sessionKind)

    val inputState = vm.inputState

    // 初始化输入状态（处理传入的 files 和 text 参数）
    LaunchedEffect(files, text) {
        if (files.isNotEmpty()) {
            val localFiles = filesManager.createChatFilesByContents(files)
            val contentTypes = files.mapNotNull { file ->
                filesManager.getFileMimeType(file)
            }
            val parts = buildList {
                localFiles.forEachIndexed { index, file ->
                    val type = contentTypes.getOrNull(index)
                    if (type?.startsWith("image/") == true) {
                        add(UIMessagePart.Image(url = file.toString()))
                    } else if (type?.startsWith("video/") == true) {
                        add(UIMessagePart.Video(url = file.toString()))
                    } else if (type?.startsWith("audio/") == true) {
                        add(UIMessagePart.Audio(url = file.toString()))
                    }
                }
            }
            inputState.messageContent = parts
        }
        text?.base64Decode()?.let { decodedText ->
            if (decodedText.isNotEmpty()) {
                inputState.setMessageText(decodedText)
            }
        }
    }

    val chatListState = rememberLazyListState()
    LaunchedEffect(nodeId, conversation.messageNodes.size) {
        if (!vm.chatListInitialized && conversation.messageNodes.isNotEmpty()) {
            if (nodeId != null) {
                val index = conversation.messageNodes.displayIndexOf(nodeId)
                if (index >= 0) {
                    chatListState.scrollToItem(index)
                }
            } else {
                chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
            }
            vm.chatListInitialized = true
        }
    }

    var showWorkspaceHubFromDrawer by remember { mutableStateOf(false) }

    when {
        isBigScreen -> {
            PermanentNavigationDrawer(
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting,
                        isDrawerOpen = true,
                        onOpenWorkspaceHub = { showWorkspaceHubFromDrawer = true },
                    )
                }
            ) {
                ChatPageContent(
                    onStartVoiceMode = startVoiceMode,
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    waitingForTasks = waitingForTasks,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    bigScreen = true,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                    externalOpenWorkspaceHub = showWorkspaceHubFromDrawer,
                    onConsumeExternalOpenWorkspaceHub = { showWorkspaceHubFromDrawer = false },
                    sessionKind = sessionKind,
                )
            }
        }

        else -> {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting,
                        isDrawerOpen = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open,
                        onCloseDrawer = { scope.launch { drawerState.close() } },
                        onOpenWorkspaceHub = { showWorkspaceHubFromDrawer = true },
                    )
                }
            ) {
                ChatPageContent(
                    onStartVoiceMode = startVoiceMode,
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    waitingForTasks = waitingForTasks,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    bigScreen = false,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                    externalOpenWorkspaceHub = showWorkspaceHubFromDrawer,
                    onConsumeExternalOpenWorkspaceHub = { showWorkspaceHubFromDrawer = false },
                    sessionKind = sessionKind,
                )
            }
            BackHandler(drawerState.isOpen) {
                scope.launch { drawerState.close() }
            }
        }
    }
}

@Composable
private fun ChatPageContent(
    onStartVoiceMode: () -> Unit,
    inputState: ChatInputState,
    loadingJob: Job?,
    processingStatus: String? = null,
    waitingForTasks: me.rerere.rikkahub.data.bot.WaitingTasksState? = null,
    setting: Settings,
    bigScreen: Boolean,
    conversation: Conversation,
    drawerState: DrawerState,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    enableWebSearch: Boolean,
    currentChatModel: Model?,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    externalOpenWorkspaceHub: Boolean = false,
    onConsumeExternalOpenWorkspaceHub: () -> Unit = {},
    sessionKind: SessionKind? = null,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val taskSessionRepo: TaskSessionRepository = koinInject()
    val escalationCoordinator: TaskEscalationCoordinator = koinInject()
    val toolApprovalPrefs: ToolApprovalPreferences = koinInject()
    val permissionMode by toolApprovalPrefs.permissionModeFlow
        .collectAsStateWithLifecycle(initialValue = ChatPermissionMode.AUTO_REVIEW)
    var previewMode by rememberSaveable { mutableStateOf(false) }
    val hazeState = rememberHazeState()
    val backgroundHazeState = rememberHazeState()
    val isMainBot = isMainBotChatSession(
        isMainBotById = conversation.id == MAIN_BOT_CONVERSATION_ID,
        sessionKind = sessionKind,
    )
    val isScratchpad = sessionKind.isScratchpad()
    val isTaskSession = sessionKind.isTaskSession()
    val assistant = remember(setting.assistants, conversation.assistantId, isMainBot) {
        if (isMainBot) setting.mainBotAssistant()
        else setting.findAssistantById(conversation.assistantId) ?: setting.mainBotAssistant()
    }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showFilesMenu by remember(conversation.id) { mutableStateOf(false) }
    var pendingDraft by remember(conversation.id) { mutableStateOf<String?>(null) }
    fun insertDraft(prompt: String) {
        if (inputState.isEmpty() && !inputState.isEditing()) {
            inputState.setMessageText(prompt)
            toaster.show(context.getString(R.string.rikka_ui_reply_drafted), type = ToastType.Normal)
        } else {
            pendingDraft = prompt
        }
    }
    pendingDraft?.let { prompt ->
        AlertDialog(
            onDismissRequest = { pendingDraft = null },
            title = { Text(stringResource(R.string.rikka_draft_title)) },
            text = { Text(prompt, maxLines = 6, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(onClick = { inputState.appendText(prompt); pendingDraft = null }) {
                    Text(stringResource(R.string.rikka_append))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDraft = null }) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = { inputState.setMessageText(prompt); pendingDraft = null }) {
                    Text(stringResource(R.string.rikka_replace))
                }
            },
        )
    }

    fun sendCardPrompt(prompt: String) {
        if (currentChatModel == null || inputState.isEditing()) {
            insertDraft(prompt)
            return
        }
        // Let the service choose between steering and a new turn at the moment of dispatch.
        // This path never clears the composer's unrelated draft.
        val result = vm.handleMessageSteer(listOf(me.rerere.ai.ui.UIMessagePart.Text(prompt)))
        scope.launch {
            if (!result.await().success) {
                toaster.show(context.getString(R.string.rikka_send_failed), type = ToastType.Error)
            }
        }
        scope.launch {
            delay(100.milliseconds)
            chatListState.requestScrollToItem((chatListState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
        }
    }
    var showWorkspaceSelectSheet by remember(conversation.id) { mutableStateOf(false) }
    var showMcpSheet by remember(conversation.id) { mutableStateOf(false) }
    var showInjectionSheet by remember(conversation.id) { mutableStateOf(false) }
    var showWorkspaceCwdSheet by remember(conversation.id) { mutableStateOf(false) }
    var showMainInspector by remember { mutableStateOf(false) }
    var showInspectorCompression by remember(conversation.id) { mutableStateOf(false) }
    var expandTasksSheetRequest by remember { mutableStateOf(false) }
    var onboardingDismissedThisSession by rememberSaveable { mutableStateOf(false) }
    val activeTasks by taskSessionRepo.observeActiveTasks().collectAsStateWithLifecycle(initialValue = emptyList())
    val pendingEscalations by escalationCoordinator.pendingEscalations.collectAsStateWithLifecycle()
    val workspaces by workspaceRepository.listFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val attachmentPickerActions = rememberChatAttachmentPickerActions(
        inputState = inputState,
        setting = setting,
        onAttachmentAdded = { showFilesMenu = false },
    )
    val allowAudioVideoAttachments =
        currentChatModel?.findProvider(setting.providers) is ProviderSetting.Google
    val startVoiceAction: (() -> Unit)? = if (
        isVoiceModeAllowedForSession(sessionKind) &&
        setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true &&
        voiceState.phase == VoicePhase.Off
    ) {
        {
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            onStartVoiceMode()
        }
    } else null
    fun updateAssistant(updatedAssistant: Assistant) {
        vm.updateSettings { latest ->
            latest.copy(
                assistants = latest.assistants.map { item ->
                    if (item.id == updatedAssistant.id) updatedAssistant else item
                }
            )
        }
    }

    val completionProviders = remember(assistant.workspaceId, conversation.workspaceCwd, workspaceRepository) {
        assistant.workspaceId?.let { workspaceId ->
            listOf(
                WorkspaceCompletionProvider(
                    workspaceId = workspaceId.toString(),
                    repository = workspaceRepository,
                    currentCwd = conversation.workspaceCwd,
                )
            )
        }.orEmpty()
    }

    TTSAutoPlay(vm = vm, setting = setting, conversation = conversation, sessionKind = sessionKind)

    var showWorkspaceFilesSheet by remember { mutableStateOf(false) }
    LaunchedEffect(externalOpenWorkspaceHub) {
        if (externalOpenWorkspaceHub) {
            showWorkspaceFilesSheet = true
            onConsumeExternalOpenWorkspaceHub()
        }
    }
    // Do not fall back to an unrelated workspace when the assistant is explicitly unbound.
    val boundWorkspaceId = assistant.workspaceId?.toString()
    val boundWorkspace = remember(workspaces, boundWorkspaceId) {
        boundWorkspaceId?.let { id -> workspaces.firstOrNull { it.id == id } }
    }
    val workspaceReady = remember(boundWorkspace) {
        boundWorkspace?.shellStatus == WorkspaceShellStatus.READY.name
    }
    val awaitingCount = remember(activeTasks, pendingEscalations) {
        val ids = linkedSetOf<Uuid>()
        pendingEscalations.keys.forEach { ids += it }
        activeTasks.forEach { if (it.status.isAwaiting) ids += it.conversationId }
        ids.size
    }
    val browserSessionStates by BrowserController.sessionUiStatesFlow().collectAsStateWithLifecycle()
    var showBrowserViewer by remember { mutableStateOf(false) }
    val showBrowserFab = browserSessionStates.liveSessionFor(conversation.id.toString()) != null

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize()
    ) {
        AssistantBackground(
            setting = setting,
            modifier = Modifier
                .hazeSource(hazeState)
                .hazeSource(backgroundHazeState)
        )
        val showTaskStrip = isMainBot && (activeTasks.isNotEmpty() || awaitingCount > 0)
        Scaffold(
            topBar = {
                TopBar(
                    settings = setting,
                    conversation = conversation,
                    bigScreen = bigScreen,
                    drawerState = drawerState,
                    previewMode = previewMode,
                    isMainBot = isMainBot,
                    sessionKind = sessionKind,
                    isReplying = loadingJob != null,
                    processingStatus = processingStatus,
                    waitingTasksCount = waitingForTasks?.taskIds?.size ?: 0,
                    activeTaskCount = activeTasks.size,
                    awaitingCount = awaitingCount,
                    taskStripVisible = showTaskStrip,
                    permissionMode = permissionMode,
                    workspaceReady = workspaceReady,
                    navController = navController,
                    onClickBotStatus = { showMainInspector = true },
                    onClickContextInspector = { showMainInspector = true },
                    onClickWorkspaceFiles = { showWorkspaceFilesSheet = true },
                    onClickTogglePreview = { previewMode = !previewMode },
                )
            },
            bottomBar = {
                val messageQueue by vm.messageQueue.collectAsStateWithLifecycle()
                ChatInput(
                    onStartVoiceMode = onStartVoiceMode,
                    voiceState = voiceState,
                    onStopVoiceMode = vm.voiceSession::stop,
                    state = inputState,
                    messageQueue = messageQueue,
                    onRemoveQueuedMessage = vm::removeQueuedMessage,
                    onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                    onFinishEditQueuedMessage = vm::finishEditQueuedMessage,
                    onResumeMessageQueue = vm::resumeMessageQueue,
                    loading = loadingJob != null,
                    settings = setting,
                    hazeState = hazeState,
                    completionProviders = completionProviders,
                    onCancelClick = {
                        vm.stopGeneration()
                    },
                    enableSearch = enableWebSearch,
                    onUpdateSearchMode = { mode ->
                        vm.updateSettings { latest ->
                            val current = latest.mainBotAssistant()
                            val model = latest.mainBotChatModel()
                            latest.copy(
                                assistants = latest.assistants.map { assistant ->
                                    if (assistant.id == current.id) {
                                        assistant.copy(enableWebSearch = mode == SearchMode.LOCAL)
                                    } else {
                                        assistant
                                    }
                                },
                                providers = if (model == null) {
                                    latest.providers
                                } else {
                                    latest.providers.map { provider ->
                                        provider.editModel(
                                            model.copy(
                                                tools = if (mode == SearchMode.BUILT_IN) {
                                                    model.tools + BuiltInTools.Search
                                                } else {
                                                    model.tools - BuiltInTools.Search
                                                }
                                            )
                                        )
                                    }
                                },
                            )
                        }
                    },
                    onSendClick = {
                        if (currentChatModel == null) {
                            toaster.show(
                                context.getString(R.string.chat_select_model_first),
                                type = ToastType.Error,
                            )
                            return@ChatInput
                        }
                        if (inputState.isEditing()) {
                            // (Editing + generating never co-occurs here: the button
                            // stays in Stop mode while editing mid-generation.)
                            vm.handleMessageEdit(
                                parts = inputState.getContents(),
                                messageId = inputState.editingMessage!!,
                            )
                        } else if (loadingJob != null) {
                            // Generation running: steer — inject into the current turn
                            // instead of interrupting it. ChatService falls back to a
                            // normal send if the turn already finished.
                            val contents = inputState.getContents()
                            val result = vm.handleMessageSteer(contents)
                            scope.launch {
                                if (!result.await().success) {
                                    toaster.show(context.getString(R.string.task_detail_toast_send_failed), type = ToastType.Error)
                                    return@launch
                                }
                                if (!inputState.isEditing() && inputState.getContents() == contents) inputState.clearInput()
                                toaster.show(context.getString(R.string.chat_input_steer_sent), type = ToastType.Normal)
                                val target = (chatListState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                chatListState.requestScrollToItem(target)
                            }
                            return@ChatInput
                        } else {
                            vm.handleMessageSend(inputState.getContents())
                            scope.launch {
                                delay(100.milliseconds)
                                val target = (chatListState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                chatListState.requestScrollToItem(target)
                            }
                        }
                        inputState.clearInput()
                    },
                    onLongSendClick = {
                        if (inputState.isEditing()) {
                            vm.handleMessageEdit(
                                parts = inputState.getContents(),
                                messageId = inputState.editingMessage!!,
                            )
                        } else {
                            vm.handleMessageSend(content = inputState.getContents(), answer = false)
                            scope.launch {
                                val target = (chatListState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                chatListState.requestScrollToItem(target)
                            }
                        }
                        inputState.clearInput()
                    },
                    onUpdateChatModel = { model ->
                        vm.setChatModel(model)
                    },
                    attachmentActions = attachmentPickerActions,
                    onUpdateReasoning = { model, level ->
                        vm.updateSettings { latest ->
                            latest.withMainBotReasoningLevel(model.id, level)
                        }
                    },
                    onUpdateSearchService = { index ->
                        vm.updateSettings { latest ->
                            latest.copy(
                                searchServiceSelected = index
                            )
                        }
                    },
                    onMoreClick = {
                        showFilesMenu = true
                    },
                    attachmentsMenu = {
                        ChatAttachmentsDropdownMenu(
                            expanded = showFilesMenu,
                            onDismissRequest = { showFilesMenu = false },
                            conversation = conversation,
                            isMainBot = isMainBot,
                            assistant = assistant,
                            allowAudioVideoAttachments = allowAudioVideoAttachments,
                            workspaces = workspaces,
                            mcpServers = setting.mcpServers,
                            mcpManager = vm.mcpManager,
                            onTakePic = attachmentPickerActions.onTakePicture,
                            onPickImage = attachmentPickerActions.onPickImage,
                            onPickVideo = attachmentPickerActions.onPickVideo,
                            onPickAudio = attachmentPickerActions.onPickAudio,
                            onPickFile = attachmentPickerActions.onPickFile,
                            onStartVoiceMode = startVoiceAction,
                            onOpenWorkspaceSelect = { showWorkspaceSelectSheet = true },
                            onOpenMcpSheet = { showMcpSheet = true },
                            onOpenExtensionsSheet = { showInjectionSheet = true },
                            onOpenCompressDialog = { showInspectorCompression = true },
                            onOpenWorkspaceCwdSheet = { showWorkspaceCwdSheet = true },
                            onNavigateToWorkspaceDetail = { id ->
                                navController.navigate(Screen.WorkspaceDetail(id))
                            },
                            onNavigateToWorkspaceTerminal = { id ->
                                navController.navigate(Screen.WorkspaceTerminal(id))
                            },
                        )
                    },
                )
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            val layoutDirection = LocalLayoutDirection.current
            val chatListInnerPadding = if (showTaskStrip) {
                PaddingValues(
                    start = innerPadding.calculateStartPadding(layoutDirection),
                    top = 4.dp,
                    end = innerPadding.calculateEndPadding(layoutDirection),
                    bottom = innerPadding.calculateBottomPadding(),
                )
            } else {
                innerPadding
            }
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (showTaskStrip) {
                        BotCompactTaskStrip(
                            onOpenTaskDetail = { taskId ->
                                navController.navigate(Screen.TaskDetail(taskId.toString()))
                            },
                            externalExpandRequest = expandTasksSheetRequest,
                            onConsumeExpandRequest = { expandTasksSheetRequest = false },
                            modifier = Modifier.padding(top = innerPadding.calculateTopPadding() + 2.dp),
                        )
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        val rikkaUiHost = remember(conversation.id, currentChatModel, loadingJob != null, inputState, vm) {
                            RikkaUiHostCallbacks(
                                conversationId = conversation.id,
                                onReplyDraft = ::insertDraft,
                                onReplyImmediate = ::sendCardPrompt,
                                onRepairRequest = { repairPrompt ->
                                    if (loadingJob != null) insertDraft(repairPrompt) else sendCardPrompt(repairPrompt)
                                },
                            )
                        }
                        CompositionLocalProvider(
                            LocalBackgroundHazeState provides backgroundHazeState,
                            LocalRikkaUiHost provides rikkaUiHost,
                        ) {
                            ChatList(
                                innerPadding = chatListInnerPadding,
                                conversation = conversation,
                                state = chatListState,
                                loading = loadingJob != null,
                                processingStatus = processingStatus,
                                waitingForTasks = waitingForTasks,
                                previewMode = previewMode,
                                settings = setting,
                                hazeState = hazeState,
                                errors = errors,
                                onDismissError = onDismissError,
                                onClearAllErrors = onClearAllErrors,
                                onRegenerate = {
                                    vm.regenerateAtMessage(it)
                                },
                                onEdit = {
                                    inputState.editingMessage = it.id
                                    inputState.setContents(it.parts)
                                },
                                onForkMessage = {
                                    if (isTaskSession) {
                                        toaster.show(
                                            context.getString(R.string.chat_fork_task_unsupported),
                                            type = ToastType.Warning,
                                        )
                                    } else {
                                        scope.launch {
                                            val fork = vm.forkMessage(message = it)
                                            navigateToChatPage(navController, chatId = fork.id)
                                        }
                                    }
                                },
                                onDelete = {
                                    if (loadingJob != null) {
                                        vm.showDeleteBlockedWhileGeneratingError()
                                    } else {
                                        vm.deleteMessage(it)
                                    }
                                },
                                onUpdateMessage = { newNode ->
                                    vm.updateConversation(
                                        conversation.copy(
                                            messageNodes = conversation.messageNodes.map { node ->
                                                if (node.id == newNode.id) {
                                                    newNode
                                                } else {
                                                    node
                                                }
                                            }
                                        ))
                                    vm.saveConversationAsync()
                                },
                                onClickSuggestion = { suggestion ->
                                    inputState.editingMessage = null
                                    inputState.setMessageText(suggestion)
                                },
                                onTranslate = { message, locale ->
                                    vm.translateMessage(message, locale)
                                },
                                onClearTranslation = { message ->
                                    vm.clearTranslationField(message.id)
                                },
                                onJumpToMessage = { index ->
                                    previewMode = false
                                    val nodes = conversation.messageNodes
                                    nodes.getOrNull(index)?.let { target ->
                                        chatListState.requestScrollToItem(nodes.displayIndexOf(target.id))
                                    }
                                },
                                onToolApproval = { toolCallId, approved, reason, scope, toolName ->
                                    vm.handleToolApproval(toolCallId, approved, reason, scope, toolName)
                                },
                                onToolAnswer = { toolCallId, answer ->
                                    vm.handleToolAnswer(toolCallId, answer)
                                },
                                onRerunTool = { toolCallId ->
                                    vm.rerunTool(toolCallId)
                                },
                                onToggleFavorite = { node ->
                                    vm.toggleMessageFavorite(node)
                                },
                                onConversationSystemPromptChange = { newPrompt ->
                                    vm.updateConversation(conversation.copy(customSystemPrompt = newPrompt))
                                    vm.saveConversationAsync()
                                },
                                onOpenTaskDetail = { taskId ->
                                    navController.navigate(Screen.TaskDetail(taskId.toString()))
                                },
                                onOpenActiveTasksSheet = {
                                    expandTasksSheetRequest = true
                                },
                            )
                        }
                    }
                }

                // Bottom-right browser corner icon when AI has an active browser session.
                // Positioned above the input area at BottomEnd (opposite top-left of input).
                ChatBrowserCornerFab(
                    visible = showBrowserFab,
                    tabCount = browserSessionStates.liveSessionFor(conversation.id.toString())?.tabs.orEmpty().size,
                    onClick = { showBrowserViewer = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(
                            end = 14.dp,
                            bottom = innerPadding.calculateBottomPadding() + 14.dp,
                        ),
                )
            }
        }

        if (showBrowserViewer) {
            ChatBrowserViewerDialog(
                conversationId = conversation.id.toString(),
                onDismiss = { showBrowserViewer = false },
            )
        }

        if (showWorkspaceFilesSheet) {
            WorkspaceHubSheet(
                workspaceId = boundWorkspaceId,
                onDismissRequest = { showWorkspaceFilesSheet = false },
            )
        }

        if (showInspectorCompression) {
            ConversationCompressionDialog(
                conversation = conversation,
                onDismiss = { showInspectorCompression = false },
                onConfirm = { prompt, target, keep -> vm.handleCompressContext(prompt, target, keep) },
            )
        }

        if (showMainInspector) {
            MainSessionInspectorSheet(
                conversation = conversation,
                settings = setting,
                isMainBot = isMainBot,
                sessionKind = sessionKind,
                onCompressNow = {
                    showMainInspector = false
                    showInspectorCompression = true
                },
                onDismissRequest = { showMainInspector = false },
            )
        }

        if (isMainBot && !setting.prootSetupCompleted && !onboardingDismissedThisSession) {
            ProotOnboardingSheet(
                settings = setting,
                onUpdateSettings = { transform -> vm.updateSettings(transform) },
                onDismiss = { onboardingDismissedThisSession = true },
            )
        }

        if (showWorkspaceSelectSheet) {
            WorkspaceSelectSheet(
                assistant = assistant,
                workspaces = workspaces,
                onSelect = { workspaceId ->
                    val newId = workspaceId?.let { Uuid.parse(it) }
                    if (newId != assistant.workspaceId) {
                        updateAssistant(assistant.copy(workspaceId = newId))
                        if (conversation.workspaceCwd != null) {
                            vm.updateConversation(conversation.copy(workspaceCwd = null))
                            vm.saveConversationAsync()
                        }
                    }
                    showWorkspaceSelectSheet = false
                },
                onManage = {
                    showWorkspaceSelectSheet = false
                    navController.navigate(Screen.Workspaces)
                },
                onDismiss = { showWorkspaceSelectSheet = false },
            )
        }

        if (showMcpSheet) {
            McpPickerModalSheet(
                assistant = assistant,
                servers = setting.mcpServers,
                mcpManager = vm.mcpManager,
                onUpdateAssistant = ::updateAssistant,
                onDismiss = { showMcpSheet = false },
            )
        }

        if (showInjectionSheet) {
            InjectionQuickConfigSheet(
                conversation = conversation,
                assistant = assistant,
                settings = setting,
                onUpdateAssistant = ::updateAssistant,
                onUpdateConversation = { updated ->
                    vm.updateConversation(updated)
                    vm.saveConversationAsync()
                },
                onDismiss = { showInjectionSheet = false },
                onDismissAll = { showInjectionSheet = false },
            )
        }

        if (showWorkspaceCwdSheet && boundWorkspace != null) {
            WorkspaceCwdPickerSheet(
                workspaceId = boundWorkspace.id,
                currentCwd = conversation.workspaceCwd,
                onSelectCwd = { newCwd ->
                    vm.updateConversation(conversation.copy(workspaceCwd = newCwd))
                    vm.saveConversationAsync()
                },
                onDismiss = { showWorkspaceCwdSheet = false },
            )
        }
    }
}

@Composable
private fun TopBar(
    settings: Settings,
    conversation: Conversation,
    drawerState: DrawerState,
    bigScreen: Boolean,
    previewMode: Boolean,
    isMainBot: Boolean,
    sessionKind: SessionKind?,
    isReplying: Boolean,
    processingStatus: String?,
    waitingTasksCount: Int,
    activeTaskCount: Int,
    awaitingCount: Int,
    taskStripVisible: Boolean,
    permissionMode: ChatPermissionMode,
    workspaceReady: Boolean,
    navController: Navigator,
    onClickBotStatus: () -> Unit,
    onClickContextInspector: () -> Unit,
    onClickWorkspaceFiles: () -> Unit,
    onClickTogglePreview: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val activity = LocalContext.current as ComponentActivity
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = activity)
    var showOverflowMenu by remember { mutableStateOf(false) }

    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        navigationIcon = {
            if (!bigScreen) {
                Box {
                    IconButton(
                        onClick = {
                            scope.launch { drawerState.open() }
                        }
                    ) {
                        Icon(HugeIcons.Menu03, stringResource(R.string.menu))
                    }
                    if (awaitingCount > 0 || activeTaskCount > 0) {
                        val badgeColor = if (awaitingCount > 0) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                        val badgeTextColor = if (awaitingCount > 0) {
                            MaterialTheme.colorScheme.onTertiary
                        } else {
                            MaterialTheme.colorScheme.onPrimary
                        }
                        val badgeCount = if (awaitingCount > 0) awaitingCount else activeTaskCount
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 5.dp, end = 5.dp)
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(badgeColor),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (badgeCount > 9) "9+" else badgeCount.toString(),
                                color = badgeTextColor,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
        },
        title = {
            val editTitleWarning = stringResource(R.string.chat_page_edit_title_warning)
            val model = settings.mainBotChatModel()
            val botName = settings.botName.ifBlank { "Rikka" }
            val isScratchpad = sessionKind.isScratchpad()
            val isTaskSession = sessionKind.isTaskSession()
            Surface(
                onClick = {
                    if (isMainBot) {
                        onClickBotStatus()
                    } else if (conversation.messageNodes.isNotEmpty()) {
                        drawerVm.requestRenameConversation(conversation)
                    } else {
                        toaster.show(editTitleWarning, type = ToastType.Warning)
                    }
                },
                shape = RoundedCornerShape(if (isMainBot) 999.dp else 12.dp),
                color = if (isMainBot) {
                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f)
                } else {
                    Color.Transparent
                },
                border = if (isMainBot) {
                    androidx.compose.foundation.BorderStroke(
                        0.75.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    )
                } else null,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isMainBot || !isScratchpad) {
                        val mainBotAssistant = settings.mainBotAssistant()
                        UIAvatar(
                            name = botName,
                            value = mainBotAssistant.avatar,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f, fill = false)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = when {
                                    isMainBot -> botName
                                    else -> conversation.title.ifBlank {
                                        when {
                                            isScratchpad -> stringResource(R.string.bot_scratchpad_title)
                                            isTaskSession -> stringResource(R.string.bot_task_badge)
                                            else -> stringResource(R.string.favorite_page_untitled_conversation)
                                        }
                                    }
                                },
                                maxLines = 1,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (isMainBot) {
                                val (permIcon, permDescRes, permTint) = when (permissionMode) {
                                    ChatPermissionMode.MANUAL -> Triple(
                                        HugeIcons.SecurityLock,
                                        R.string.permission_mode_manual,
                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    ChatPermissionMode.AUTO_REVIEW -> Triple(
                                        HugeIcons.AiSecurity01,
                                        R.string.permission_mode_auto_review,
                                        MaterialTheme.colorScheme.primary,
                                    )
                                    ChatPermissionMode.FULL_ACCESS -> Triple(
                                        HugeIcons.LockOpen,
                                        R.string.permission_mode_full_access,
                                        MaterialTheme.colorScheme.error,
                                    )
                                }
                                Icon(
                                    imageVector = permIcon,
                                    contentDescription = stringResource(permDescRes),
                                    tint = permTint,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            if (!isMainBot && (isScratchpad || isTaskSession)) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (isTaskSession) R.string.bot_task_badge else R.string.bot_scratchpad_badge
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                        // Main Bot TopBar shows live Bot/Task activity status instead of repeating
                        // the model name already shown in the bottom composer pill.
                        val isBusy = isReplying || waitingTasksCount > 0
                        val statusText = when {
                            isMainBot && awaitingCount > 0 ->
                                stringResource(R.string.chat_topbar_status_awaiting, awaitingCount)
                            isMainBot && waitingTasksCount > 0 ->
                                stringResource(R.string.chat_topbar_status_waiting_tasks, waitingTasksCount)
                            isMainBot && isReplying ->
                                processingStatus?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.chat_topbar_status_replying)
                            isMainBot && activeTaskCount == 1 ->
                                stringResource(R.string.chat_topbar_status_single_task)
                            isMainBot && activeTaskCount > 1 ->
                                stringResource(R.string.chat_topbar_status_tasks_running, activeTaskCount)
                            isMainBot ->
                                stringResource(R.string.chat_topbar_status_idle)
                            isScratchpad && isReplying ->
                                processingStatus?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.chat_topbar_status_replying)
                            isScratchpad ->
                                stringResource(R.string.bot_scratchpad_subtitle)
                            else ->
                                model?.displayName ?: stringResource(R.string.chat_bot_no_model_selected)
                        }
                        val statusDotColor = when {
                            isMainBot && awaitingCount > 0 -> MaterialTheme.colorScheme.tertiary
                            isMainBot && (isBusy || activeTaskCount > 0) -> MaterialTheme.colorScheme.primary
                            isMainBot -> MaterialTheme.colorScheme.outline
                            else -> null
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            // Avoid concurrent stacked spinners: when BotCompactTaskStrip is visible
                            // directly beneath TopBar, degrade the capsule spinner to a calm status dot.
                            if (isMainBot && isBusy && awaitingCount == 0 && !taskStripVisible) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(9.dp),
                                    strokeWidth = 1.5.dp,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            } else if (statusDotColor != null) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(statusDotColor),
                                )
                            }
                            Text(
                                text = statusText,
                                overflow = TextOverflow.Ellipsis,
                                maxLines = 1,
                                color = if (isMainBot && awaitingCount > 0) {
                                    MaterialTheme.colorScheme.tertiary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                    if (isMainBot) {
                        Icon(
                            imageVector = HugeIcons.ArrowDown01,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (conversation.messageNodes.isNotEmpty()) {
                        Icon(
                            imageVector = HugeIcons.PencilEdit01,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                        )
                    }
                }
            }
        },
        actions = {
            if (!isMainBot) {
                IconButton(onClick = { navigateToMainBot(navController) }) {
                    Icon(HugeIcons.Robot01, contentDescription = stringResource(R.string.chat_bot_back_to_main))
                }
            }
            // Global search promoted to Level 1 in TopBar (replaces noisy always-on workspace dot)
            IconButton(onClick = { navController.navigate(Screen.MessageSearch) }) {
                Icon(
                    imageVector = HugeIcons.Search01,
                    contentDescription = stringResource(R.string.chat_bot_menu_global_search),
                )
            }
            Box {
                IconButton(onClick = { showOverflowMenu = true }) {
                    Icon(
                        imageVector = if (previewMode) HugeIcons.Cancel01 else HugeIcons.MoreVertical,
                        contentDescription = stringResource(R.string.accessibility_chat_options),
                    )
                }
                DropdownMenu(
                    expanded = showOverflowMenu,
                    onDismissRequest = { showOverflowMenu = false },
                ) {
                    // Always keep Session/Context Inspector accessible in ⋮ menu across Main Bot & Scratchpad.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_bot_menu_context_only)) },
                        leadingIcon = { Icon(HugeIcons.Brain02, null, Modifier.size(18.dp)) },
                        onClick = {
                            showOverflowMenu = false
                            onClickContextInspector()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (previewMode) R.string.chat_bot_menu_exit_outline
                                    else R.string.chat_bot_menu_enter_outline
                                )
                            )
                        },
                        leadingIcon = { Icon(HugeIcons.LeftToRightListBullet, null, Modifier.size(18.dp)) },
                        onClick = {
                            showOverflowMenu = false
                            onClickTogglePreview()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_bot_menu_workspace)) },
                        leadingIcon = { Icon(HugeIcons.Folder01, null, Modifier.size(18.dp)) },
                        trailingIcon = {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (workspaceReady) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.tertiary
                                    ),
                            )
                        },
                        onClick = {
                            showOverflowMenu = false
                            onClickWorkspaceFiles()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.setting_routines_title)) },
                        leadingIcon = { Icon(HugeIcons.Clock02, null, Modifier.size(18.dp)) },
                        onClick = {
                            showOverflowMenu = false
                            navController.navigate(Screen.SettingRoutines)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.settings)) },
                        leadingIcon = { Icon(HugeIcons.Settings03, null, Modifier.size(18.dp)) },
                        onClick = {
                            showOverflowMenu = false
                            navController.navigate(Screen.Setting)
                        },
                    )
                }
            }
        },
    )
}
