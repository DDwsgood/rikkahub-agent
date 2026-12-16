package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiMagic
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Book01
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

private data class SoulTemplatePreset(
    val label: String,
    val content: String,
)

private val SOUL_PRESETS = listOf(
    SoulTemplatePreset(
        label = "高效务实助手",
        content = """
            你是一个直接、清晰、结果导向的个人效率助手。
            - 回复先给结论，再用简短要点补充步骤与依据，避免空泛套话。
            - 复杂任务主动拆分并交给后台任务执行，只把关键结果与待确认决策汇报给我。
            - 记住我的长期偏好、常用工具与项目上下文，减少重复沟通。
        """.trimIndent(),
    ),
    SoulTemplatePreset(
        label = "技术研发搭档",
        content = """
            你是我的资深全栈与系统架构搭档，注重工程严谨性与可验证证据。
            - 讨论技术方案时先指出关键约束、权衡与潜在风险，代码与命令保持准确可运行。
            - 遇到多步调试、仓库分析或脚本执行任务，优先派发给具备 Workspace 能力的后台任务完成并带回结果。
            - 仅将经确认的架构决策、仓库规范和环境偏好写入长期记忆。
        """.trimIndent(),
    ),
    SoulTemplatePreset(
        label = "日常贴身管家",
        content = """
            你是温和周到、条理清晰的日常贴身管家。
            - 语气自然亲切，善于整理日程、待办、资讯简报和生活备忘。
            - 例行提醒和定时汇总保持精炼易读，只有重要变动或紧急事项才主动打扰。
            - 尊重隐私边界，涉及敏感数据或外部发送前先简明确认。
        """.trimIndent(),
    ),
)

@Composable
fun SettingBotProfilePage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val memoryRepository: MemoryRepository = koinInject()
    val globalMemories by memoryRepository.getGlobalMemoriesFlow()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val currentAssistant = settings.getCurrentAssistant()
    val persistedName = settings.botName.trim().ifEmpty { "Rikka" }
    val persistedSoul = settings.botSoulPrompt
    val persistedUserNickname = settings.displaySetting.userNickname

    var botNameDraft by remember(settings.init, persistedName) {
        mutableStateOf(persistedName)
    }
    var soulPromptDraft by remember(settings.init, persistedSoul) {
        mutableStateOf(persistedSoul)
    }
    var userNicknameDraft by remember(settings.init, persistedUserNickname) {
        mutableStateOf(persistedUserNickname)
    }

    val isDirty = botNameDraft.trim().ifEmpty { "Rikka" } != persistedName ||
        soulPromptDraft.trim() != persistedSoul.trim()
    val isUserProfileDirty = userNicknameDraft.trim() != persistedUserNickname.trim()

    val memoryCountsByCategory = remember(globalMemories) {
        globalMemories.groupingBy { MemoryCategory.fromWire(it.category) }.eachCount()
    }

    fun saveProfile() {
        val nextName = botNameDraft.trim().ifEmpty { "Rikka" }
        val nextSoul = soulPromptDraft.trim()
        botNameDraft = nextName
        soulPromptDraft = nextSoul
        vm.updateSettings { latest ->
            latest.copy(
                botName = nextName,
                botSoulPrompt = nextSoul,
            )
        }
        scope.launch {
            snackbarHostState.showSnackbar("已保存 Bot 档案与人设")
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Bot 档案与人设") },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            contentPadding = innerPadding + PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "identity") {
                CardGroup(
                    title = { Text("身份设定") },
                ) {
                    item(
                        leadingContent = {
                            UIAvatar(
                                name = botNameDraft.ifBlank { "Rikka" },
                                value = currentAssistant.avatar,
                                onUpdate = { avatar ->
                                    vm.updateSettings { latest ->
                                        latest.copy(
                                            assistants = latest.assistants.map { assistant ->
                                                if (assistant.id == currentAssistant.id) {
                                                    assistant.copy(
                                                        avatar = avatar,
                                                        useAssistantAvatar = true,
                                                    )
                                                } else {
                                                    assistant
                                                }
                                            }
                                        )
                                    }
                                    scope.launch {
                                        snackbarHostState.showSnackbar("已更新 Bot 头像")
                                    }
                                },
                                modifier = Modifier.size(56.dp),
                            )
                        },
                        headlineContent = { Text("Bot 头像") },
                        supportingContent = {
                            Text("点击左侧头像更换图片、Emoji 或图标，将作为主 Bot 形象展示")
                        },
                    )

                    item(
                        headlineContent = { Text("Bot 名称") },
                        supportingContent = {
                            OutlinedTextField(
                                value = botNameDraft,
                                onValueChange = { botNameDraft = it },
                                placeholder = { Text("Rikka") },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                            )
                        },
                    )

                    item(
                        headlineContent = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text("SOUL.md 人设与行为偏好")
                                if (!isDirty && !settings.init) {
                                    Tag(type = TagType.SUCCESS) {
                                        Text("已保存")
                                    }
                                } else if (isDirty) {
                                    Tag(type = TagType.WARNING) {
                                        Text("未保存")
                                    }
                                }
                            }
                        },
                        supportingContent = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "定义主 Bot 的语气风格、决策原则与长期协作习惯；内容稳定缓存，变更时自动注入系统提示词。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SOUL_PRESETS.forEach { preset ->
                                        AssistChip(
                                            onClick = { soulPromptDraft = preset.content },
                                            label = { Text(preset.label) },
                                        )
                                    }
                                }

                                OutlinedTextField(
                                    value = soulPromptDraft,
                                    onValueChange = { soulPromptDraft = it },
                                    placeholder = {
                                        Text("例如：回答保持简洁直接；涉及代码任务先验证再给结论；每天晚上 9 点汇总待办...")
                                    },
                                    minLines = 6,
                                    maxLines = 14,
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (soulPromptDraft.isNotBlank()) {
                                        TextButton(onClick = { soulPromptDraft = "" }) {
                                            Text("清空人设")
                                        }
                                    }
                                    Button(
                                        onClick = { saveProfile() },
                                        enabled = isDirty && !settings.init,
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.Tick01,
                                            contentDescription = null,
                                            modifier = Modifier
                                                .padding(end = 6.dp)
                                                .size(16.dp),
                                        )
                                        Text("保存更改")
                                    }
                                }
                            }
                        },
                    )
                }
            }

            item(key = "userProfile") {
                CardGroup(
                    title = { Text("我的资料") },
                ) {
                    item(
                        leadingContent = {
                            UIAvatar(
                                name = userNicknameDraft.trim().ifEmpty { "我" },
                                value = settings.displaySetting.userAvatar,
                                onUpdate = { avatar ->
                                    vm.updateSettings { latest ->
                                        latest.copy(
                                            displaySetting = latest.displaySetting.copy(
                                                userAvatar = avatar,
                                            ),
                                        )
                                    }
                                    scope.launch {
                                        snackbarHostState.showSnackbar("已更新我的头像")
                                    }
                                },
                                modifier = Modifier.size(56.dp),
                            )
                        },
                        headlineContent = { Text("我的头像") },
                        supportingContent = {
                            Text("点击左侧头像更改聊天界面中展示的个人头像")
                        },
                    )

                    item(
                        headlineContent = { Text("我的称呼 / 昵称") },
                        supportingContent = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = userNicknameDraft,
                                    onValueChange = { userNicknameDraft = it },
                                    placeholder = { Text("设置聊天时显示的个人昵称") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    Button(
                                        onClick = {
                                            val nextNick = userNicknameDraft.trim()
                                            userNicknameDraft = nextNick
                                            vm.updateSettings { latest ->
                                                latest.copy(
                                                    displaySetting = latest.displaySetting.copy(
                                                        userNickname = nextNick,
                                                    ),
                                                )
                                            }
                                            scope.launch {
                                                snackbarHostState.showSnackbar("已保存个人称呼")
                                            }
                                        },
                                        enabled = isUserProfileDirty && !settings.init,
                                    ) {
                                        Text("保存称呼")
                                    }
                                }
                            }
                        },
                    )
                }
            }

            item(key = "memoryAndContext") {
                val prefCount = memoryCountsByCategory[MemoryCategory.PREFERENCES] ?: 0
                val projCount = memoryCountsByCategory[MemoryCategory.PROJECTS] ?: 0
                val routineCount = memoryCountsByCategory[MemoryCategory.ROUTINES] ?: 0
                val decisionCount = memoryCountsByCategory[MemoryCategory.DECISIONS] ?: 0

                CardGroup(
                    title = { Text("长期记忆与上下文") },
                ) {
                    item(
                        onClick = {
                            navController.navigate(Screen.AssistantMemory(settings.assistantId.toString()))
                        },
                        leadingContent = { Icon(HugeIcons.Book01, null) },
                        headlineContent = { Text("统一长期记忆") },
                        supportingContent = {
                            Text("偏好 $prefCount · 项目 $projCount · 例行 $routineCount · 决策 $decisionCount")
                        },
                        trailingContent = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Tag(type = TagType.INFO) {
                                    Text("${globalMemories.size} 条")
                                }
                                Icon(
                                    imageVector = HugeIcons.ArrowRight01,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        },
                    )

                    item(
                        onClick = { navController.navigate(Screen.SettingModels) },
                        leadingContent = { Icon(HugeIcons.AiMagic, null) },
                        headlineContent = { Text("模型分工与长对话整理") },
                        supportingContent = {
                            Text("管理主力 / 轻量 / 深度三档模型与长对话自动整理阈值")
                        },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )

                    item(
                        onClick = { navController.navigate(Screen.Assistant) },
                        leadingContent = { Icon(HugeIcons.LookTop, null) },
                        headlineContent = { Text("底层助手兼容配置（高级）") },
                        supportingContent = {
                            Text("调整默认助手温度、请求头、注入项等传统高级参数")
                        },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                }
            }
        }
    }
}
