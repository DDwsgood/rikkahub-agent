package me.rerere.rikkahub.ui.pages.setting.bot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.ai.McpPicker
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.DraftTextState
import me.rerere.rikkahub.ui.components.ui.ExtensionSelector
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.ui.filterMaxTokensInput
import me.rerere.rikkahub.ui.components.ui.parseDecimalOrNull
import me.rerere.rikkahub.ui.components.ui.parseMaxTokensInput
import me.rerere.rikkahub.ui.components.ui.resolveDecimalDraft
import me.rerere.rikkahub.ui.components.ui.resolveIntDraft
import me.rerere.rikkahub.ui.components.ui.resolveMaxTokensDraft
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.setting.SettingVM
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import kotlin.math.roundToInt

private const val TAB_COUNT = 6

/**
 * Bot-level advanced settings. Every value here is stored on the Main Bot assistant row and is
 * read by the generation pipeline for the Main Bot, its scratchpads and its task sessions.
 */
@Composable
fun SettingBotAdvancedPage(
    initialTab: Int = 0,
    vm: SettingVM = koinViewModel(),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val editor = rememberBotAssistantEditor()
    val bot = settings.mainBotAssistant()
    val navController = LocalNavController.current

    var selectedTab by rememberSaveable(initialTab) {
        mutableIntStateOf(initialTab.coerceIn(0, TAB_COUNT - 1))
    }
    val tabTitles = listOf(
        stringResource(R.string.setting_bot_advanced_tab_generation),
        stringResource(R.string.setting_bot_advanced_tab_processing),
        stringResource(R.string.setting_bot_advanced_tab_extensions),
        stringResource(R.string.setting_bot_advanced_tab_mcp),
        stringResource(R.string.setting_bot_advanced_tab_request),
        stringResource(R.string.setting_bot_advanced_tab_appearance),
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_bot_advanced_title)) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            SecondaryScrollableTabRow(
                selectedTabIndex = selectedTab,
                containerColor = Color.Transparent,
                edgePadding = 12.dp,
            ) {
                tabTitles.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }

            when (selectedTab) {
                0 -> GenerationTab(bot = bot, onUpdate = editor::update)
                1 -> MessageProcessingTab(bot = bot, settings = settings, onUpdate = editor::update)
                2 -> Column(Modifier.fillMaxSize()) {
                    TabHint(stringResource(R.string.setting_bot_advanced_extensions_hint))
                    ExtensionSelector(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        assistant = bot,
                        settings = settings,
                        onUpdate = { updated -> editor.update { updated.withExtensionsOf(it) } },
                        onNavigateToQuickMessages = { navController.navigate(Screen.QuickMessages) },
                        onNavigateToPrompts = { navController.navigate(Screen.Prompts) },
                        onNavigateToSkills = { navController.navigate(Screen.Skills) },
                    )
                }

                3 -> Column(Modifier.fillMaxSize()) {
                    TabHint(stringResource(R.string.setting_bot_advanced_mcp_hint))
                    McpPicker(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 24.dp),
                        assistant = bot,
                        servers = settings.mcpServers,
                        onUpdateAssistant = { updated ->
                            editor.update { it.copy(mcpServers = updated.mcpServers) }
                        },
                    )
                }

                4 -> RequestTab(bot = bot, onUpdate = editor::update)
                5 -> AppearanceTab(bot = bot, onUpdate = editor::update)
            }
        }
    }
}

/** ExtensionSelector hands back a whole Assistant built from a snapshot; only copy the fields it edits. */
private fun Assistant.withExtensionsOf(latest: Assistant): Assistant = latest.copy(
    quickMessageIds = quickMessageIds,
    modeInjectionIds = modeInjectionIds,
    lorebookIds = lorebookIds,
    enabledSkills = enabledSkills,
)

@Composable
private fun TabHint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun TabColumn(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 24.dp)
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        content()
    }
}

@Composable
private fun GenerationTab(bot: Assistant, onUpdate: ((Assistant) -> Assistant) -> Unit) {
    TabColumn {
        TabHint(stringResource(R.string.setting_bot_advanced_generation_hint))
        Card(colors = CustomColors.cardColorsOnSurfaceContainer) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.assistant_page_temperature)) },
                description = { Text(stringResource(R.string.assistant_page_temperature_warning)) },
                tail = {
                    Switch(
                        checked = bot.temperature != null,
                        onCheckedChange = { enabled ->
                            onUpdate { it.copy(temperature = if (enabled) 1.0f else null) }
                        },
                    )
                },
            ) {
                bot.temperature?.let { current ->
                    DecimalField(
                        key = "temperature",
                        value = current,
                        range = 0f..2f,
                        hint = "0 - 2",
                        onCommit = { next -> onUpdate { it.copy(temperature = next) } },
                    )
                }
            }
            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.assistant_page_top_p)) },
                description = { Text(stringResource(R.string.assistant_page_top_p_warning)) },
                tail = {
                    Switch(
                        checked = bot.topP != null,
                        onCheckedChange = { enabled ->
                            onUpdate { it.copy(topP = if (enabled) 1.0f else null) }
                        },
                    )
                },
            ) {
                bot.topP?.let { current ->
                    DecimalField(
                        key = "topP",
                        value = current,
                        range = 0f..1f,
                        hint = "0 - 1",
                        onCommit = { next -> onUpdate { it.copy(topP = next) } },
                    )
                }
            }
            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.assistant_page_max_tokens)) },
                description = { Text(stringResource(R.string.assistant_page_max_tokens_desc)) },
            ) {
                val external = bot.maxTokens?.toString().orEmpty()
                var draft by remember {
                    mutableStateOf(DraftTextState(text = external, baseline = external))
                }
                LaunchedEffect(external) {
                    draft = draft.syncExternal(external)
                }
                val focusManager = LocalFocusManager.current
                OutlinedTextField(
                    value = draft.text,
                    onValueChange = { text ->
                        val filtered = filterMaxTokensInput(text)
                        draft = draft.onEdit(filtered)
                        if (filtered.isBlank()) {
                            onUpdate { it.copy(maxTokens = null) }
                        } else {
                            parseMaxTokensInput(filtered)?.let { tokens ->
                                onUpdate { it.copy(maxTokens = tokens) }
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { state ->
                            val wasFocused = draft.focused
                            var updated = draft
                            if (wasFocused && !state.isFocused) {
                                updated = updated.syncExternal(external)
                                val resolution = resolveMaxTokensDraft(updated.text, bot.maxTokens)
                                // Keep showing the authoritative value until an accepted value echoes back.
                                updated = updated.copy(text = external)
                                if (resolution.commit) {
                                    onUpdate { it.copy(maxTokens = resolution.value) }
                                }
                            }
                            draft = updated.onFocusChanged(state.isFocused)
                        },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    placeholder = { Text(stringResource(R.string.assistant_page_max_tokens_no_limit)) },
                    supportingText = {
                        val limit = bot.maxTokens
                        Text(
                            if (limit != null) {
                                stringResource(R.string.assistant_page_max_tokens_limit, limit)
                            } else {
                                stringResource(R.string.assistant_page_max_tokens_no_token_limit)
                            }
                        )
                    },
                )
            }
        }

        Card(colors = CustomColors.cardColorsOnSurfaceContainer) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.assistant_page_context_message_limit)) },
                description = { Text(stringResource(R.string.assistant_page_context_message_limit_desc)) },
            ) {
                ContextLimitField(
                    value = bot.contextMessageLimit,
                    onCommit = { next -> onUpdate { it.copy(contextMessageLimit = next) } },
                )
                if (bot.contextMessageLimit > 0) {
                    Text(
                        text = stringResource(R.string.assistant_page_context_message_limit_warning),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.assistant_page_stream_output)) },
                description = { Text(stringResource(R.string.assistant_page_stream_output_desc)) },
                tail = {
                    Switch(
                        checked = bot.streamOutput,
                        onCheckedChange = { checked -> onUpdate { it.copy(streamOutput = checked) } },
                    )
                },
            )
            HorizontalDivider()
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.assistant_page_fast_path_router)) },
                description = { Text(stringResource(R.string.assistant_page_fast_path_router_desc)) },
                tail = {
                    Switch(
                        checked = bot.fastPathRouterEnabled,
                        onCheckedChange = { checked -> onUpdate { it.copy(fastPathRouterEnabled = checked) } },
                    )
                },
            )
        }
    }
}

@Composable
private fun DecimalField(
    key: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    hint: String,
    onCommit: (Float) -> Unit,
) {
    val external = value.toString()
    var draft by remember(key) {
        mutableStateOf(DraftTextState(text = external, baseline = external))
    }
    LaunchedEffect(key, external) {
        draft = draft.syncExternal(external)
    }
    val focusManager = LocalFocusManager.current
    val parsed = parseDecimalOrNull(draft.text)
    OutlinedTextField(
        value = draft.text,
        onValueChange = { text ->
            draft = draft.onEdit(text)
            parseDecimalOrNull(text)?.takeIf { it in range }?.let(onCommit)
        },
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { state ->
                val wasFocused = draft.focused
                var updated = draft
                if (wasFocused && !state.isFocused) {
                    updated = updated.syncExternal(external)
                    val resolution = resolveDecimalDraft(updated.text, value, range)
                    // Keep showing the authoritative value until an accepted value is echoed back.
                    updated = updated.copy(text = external)
                    resolution.commit?.let(onCommit)
                }
                draft = updated.onFocusChanged(state.isFocused)
            },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Decimal,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        singleLine = true,
        isError = parsed == null || parsed !in range,
        supportingText = { Text(hint) },
    )
}

@Composable
private fun ContextLimitField(value: Int, onCommit: (Int) -> Unit) {
    var draft by remember {
        mutableStateOf(DraftTextState(text = value.toString(), baseline = value.toString()))
    }
    LaunchedEffect(value) {
        draft = draft.syncExternal(value.toString())
    }
    val focusManager = LocalFocusManager.current

    OutlinedTextField(
        value = draft.text,
        onValueChange = { text ->
            if (text.all(Char::isDigit) && (text.isEmpty() || text.toIntOrNull() != null)) {
                draft = draft.onEdit(text)
                text.toIntOrNull()?.takeIf { it != value }?.let(onCommit)
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { state ->
                val wasFocused = draft.focused
                var updated = draft
                if (wasFocused && !state.isFocused) {
                    updated = updated.syncExternal(value.toString())
                    val resolution = resolveIntDraft(updated.text, value)
                    // Keep showing the authoritative value until an accepted value is echoed back.
                    updated = updated.copy(text = value.toString())
                    resolution.commit?.let(onCommit)
                }
                draft = updated.onFocusChanged(state.isFocused)
            },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        singleLine = true,
        supportingText = { Text(stringResource(R.string.assistant_page_context_message_limit_hint)) },
    )
}

@Composable
private fun RequestTab(bot: Assistant, onUpdate: ((Assistant) -> Assistant) -> Unit) {
    TabColumn {
        TabHint(stringResource(R.string.setting_bot_advanced_request_hint))
        CustomHeaders(
            headers = bot.customHeaders,
            onUpdate = { transform ->
                onUpdate { latest -> latest.copy(customHeaders = transform(latest.customHeaders)) }
            },
        )
        HorizontalDivider()
        CustomBodies(
            customBodies = bot.customBodies,
            onUpdate = { transform ->
                onUpdate { latest -> latest.copy(customBodies = transform(latest.customBodies)) }
            },
        )
    }
}

@Composable
private fun AppearanceTab(bot: Assistant, onUpdate: ((Assistant) -> Assistant) -> Unit) {
    TabColumn {
        Card(colors = CustomColors.cardColorsOnSurfaceContainer) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.setting_bot_advanced_use_bot_identity)) },
                description = { Text(stringResource(R.string.setting_bot_advanced_use_bot_identity_desc)) },
                tail = {
                    Switch(
                        checked = bot.useAssistantAvatar,
                        onCheckedChange = { checked -> onUpdate { it.copy(useAssistantAvatar = checked) } },
                    )
                },
            )
        }
        Card(colors = CustomColors.cardColorsOnSurfaceContainer) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.assistant_page_gradient_background)) },
                description = { Text(stringResource(R.string.assistant_page_gradient_background_desc)) },
                tail = {
                    Switch(
                        checked = bot.useGradientBackground,
                        onCheckedChange = { checked -> onUpdate { it.copy(useGradientBackground = checked) } },
                    )
                },
            )
            if (!bot.useGradientBackground) {
                HorizontalDivider()
                BackgroundPicker(
                    modifier = Modifier.padding(8.dp),
                    background = bot.background,
                    backgroundOpacity = bot.backgroundOpacity,
                    onUpdate = { background -> onUpdate { it.copy(background = background) } },
                )
            }
            if (!bot.useGradientBackground && bot.background != null) {
                val opacity = bot.backgroundOpacity.coerceIn(0f, 1f)
                HorizontalDivider()
                FormItem(
                    modifier = Modifier.padding(8.dp),
                    label = { Text(stringResource(R.string.assistant_page_background_opacity)) },
                    description = { Text(stringResource(R.string.assistant_page_background_opacity_desc)) },
                ) {
                    Slider(
                        value = opacity,
                        onValueChange = { next ->
                            val rounded = ((next * 100f).roundToInt() / 100f).coerceIn(0f, 1f)
                            onUpdate { it.copy(backgroundOpacity = rounded) }
                        },
                        valueRange = 0f..1f,
                        steps = 19,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = stringResource(
                            R.string.assistant_page_background_opacity_value,
                            (opacity * 100).roundToInt(),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.75f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageProcessingTab(
    bot: Assistant,
    settings: Settings,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
) {
    TabColumn {
        Card(colors = CustomColors.cardColorsOnSurfaceContainer) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = { Text(stringResource(R.string.assistant_page_allow_conversation_prompt_injection)) },
                description = { Text(stringResource(R.string.assistant_page_allow_conversation_prompt_injection_desc)) },
                tail = {
                    Switch(
                        checked = bot.allowConversationPromptInjection,
                        onCheckedChange = { checked ->
                            onUpdate { it.copy(allowConversationPromptInjection = checked) }
                        },
                    )
                },
            )
        }
        MessageTemplateCard(bot = bot, settings = settings, onUpdate = onUpdate)
        RegexListCard(bot = bot, onUpdate = onUpdate)
    }
}
