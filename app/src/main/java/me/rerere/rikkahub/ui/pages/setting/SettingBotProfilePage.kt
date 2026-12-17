package me.rerere.rikkahub.ui.pages.setting

import androidx.annotation.StringRes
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiMagic
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Book01
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.mainMemoryOwner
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
    @StringRes val labelRes: Int,
    @StringRes val contentRes: Int,
)

private val SOUL_PRESETS = listOf(
    SoulTemplatePreset(
        labelRes = R.string.setting_bot_profile_preset_pragmatic_label,
        contentRes = R.string.setting_bot_profile_preset_pragmatic_content,
    ),
    SoulTemplatePreset(
        labelRes = R.string.setting_bot_profile_preset_engineer_label,
        contentRes = R.string.setting_bot_profile_preset_engineer_content,
    ),
    SoulTemplatePreset(
        labelRes = R.string.setting_bot_profile_preset_concierge_label,
        contentRes = R.string.setting_bot_profile_preset_concierge_content,
    ),
)

@Composable
fun SettingBotProfilePage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val memoryRepository: MemoryRepository = koinInject()
    val owner = settings.mainMemoryOwner()
    val globalMemories by remember(owner) { memoryRepository.getMemoriesOfAssistantFlow(owner) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Pin Main Bot profile settings strictly to the Main Bot assistant so viewing an old
    // assistant conversation from History never hijacks Bot avatar or memory management.
    val currentAssistant = settings.assistants.firstOrNull {
        it.id == me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
    } ?: settings.getCurrentAssistant()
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

    val savedProfileToast = stringResource(R.string.setting_bot_profile_saved_toast)
    val avatarUpdatedToast = stringResource(R.string.setting_bot_profile_avatar_updated)
    val userAvatarUpdatedToast = stringResource(R.string.setting_bot_profile_user_avatar_updated)
    val nicknameSavedToast = stringResource(R.string.setting_bot_profile_nickname_saved)
    val meFallback = stringResource(R.string.setting_bot_profile_me_fallback)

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
            snackbarHostState.showSnackbar(savedProfileToast)
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_bot_profile_title)) },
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
                    title = { Text(stringResource(R.string.setting_bot_profile_section_identity)) },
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
                                        snackbarHostState.showSnackbar(avatarUpdatedToast)
                                    }
                                },
                                modifier = Modifier.size(56.dp),
                            )
                        },
                        headlineContent = { Text(stringResource(R.string.setting_bot_profile_avatar_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_bot_profile_avatar_desc))
                        },
                    )

                    item(
                        headlineContent = { Text(stringResource(R.string.setting_bot_profile_name_title)) },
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
                                Text(stringResource(R.string.setting_bot_profile_soul_title))
                                if (!isDirty && !settings.init) {
                                    Tag(type = TagType.SUCCESS) {
                                        Text(stringResource(R.string.setting_bot_profile_status_saved))
                                    }
                                } else if (isDirty) {
                                    Tag(type = TagType.WARNING) {
                                        Text(stringResource(R.string.setting_bot_profile_status_unsaved))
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
                                    text = stringResource(R.string.setting_bot_profile_soul_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SOUL_PRESETS.forEach { preset ->
                                        val presetContent = stringResource(preset.contentRes)
                                        AssistChip(
                                            onClick = { soulPromptDraft = presetContent },
                                            label = { Text(stringResource(preset.labelRes)) },
                                        )
                                    }
                                }

                                OutlinedTextField(
                                    value = soulPromptDraft,
                                    onValueChange = { soulPromptDraft = it },
                                    placeholder = {
                                        Text(stringResource(R.string.setting_bot_profile_soul_placeholder))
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
                                            Text(stringResource(R.string.setting_bot_profile_soul_clear))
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
                                        Text(stringResource(R.string.setting_bot_profile_save_changes))
                                    }
                                }
                            }
                        },
                    )
                }
            }

            item(key = "userProfile") {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_bot_profile_section_user)) },
                ) {
                    item(
                        leadingContent = {
                            UIAvatar(
                                name = userNicknameDraft.trim().ifEmpty { meFallback },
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
                                        snackbarHostState.showSnackbar(userAvatarUpdatedToast)
                                    }
                                },
                                modifier = Modifier.size(56.dp),
                            )
                        },
                        headlineContent = { Text(stringResource(R.string.setting_bot_profile_user_avatar_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_bot_profile_user_avatar_desc))
                        },
                    )

                    item(
                        headlineContent = { Text(stringResource(R.string.setting_bot_profile_nickname_title)) },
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
                                    placeholder = { Text(stringResource(R.string.setting_bot_profile_nickname_placeholder)) },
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
                                                snackbarHostState.showSnackbar(nicknameSavedToast)
                                            }
                                        },
                                        enabled = isUserProfileDirty && !settings.init,
                                    ) {
                                        Text(stringResource(R.string.setting_bot_profile_save_nickname))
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
                    title = { Text(stringResource(R.string.setting_bot_profile_section_memory)) },
                ) {
                    item(
                        onClick = {
                            navController.navigate(Screen.AssistantMemory(currentAssistant.id.toString()))
                        },
                        leadingContent = { Icon(HugeIcons.Book01, null) },
                        headlineContent = { Text(stringResource(R.string.setting_bot_profile_unified_memory_title)) },
                        supportingContent = {
                            Text(
                                stringResource(
                                    R.string.setting_bot_profile_memory_counts,
                                    prefCount,
                                    projCount,
                                    routineCount,
                                    decisionCount,
                                )
                            )
                        },
                        trailingContent = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Tag(type = TagType.INFO) {
                                    Text(stringResource(R.string.bot_count_items, globalMemories.size))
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
                        headlineContent = { Text(stringResource(R.string.setting_bot_profile_models_compaction_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_bot_profile_models_compaction_desc))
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
                        headlineContent = { Text(stringResource(R.string.setting_legacy_assistant_title)) },
                        supportingContent = {
                            Text(stringResource(R.string.setting_bot_profile_legacy_assistant_desc))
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
