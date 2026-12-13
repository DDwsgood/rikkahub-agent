package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ai.McpPicker
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.hooks.heroAnimation
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * Flattened directly-editable Assistant Detail screen with scrollable tabs:
 * eliminates the previous 7-link pass-through menu so every section (Basic, Prompt,
 * Local Tools, MCP, Extensions, Memory, Request) is reachable in one tap.
 */
@Composable
fun AssistantDetailPage(
    id: String,
    initialTab: Int = 0,
) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val providers by vm.providers.collectAsStateWithLifecycle()
    val tags by vm.tags.collectAsStateWithLifecycle()
    val workspaces by vm.workspaces.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val mcpServerConfigs by vm.mcpServerConfigs.collectAsStateWithLifecycle()
    val memories by vm.memories.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable(id, initialTab) {
        mutableIntStateOf(initialTab.coerceIn(0, 6))
    }

    val tabTitles = listOf(
        stringResource(R.string.assistant_page_tab_basic),
        stringResource(R.string.assistant_page_tab_prompt),
        stringResource(R.string.assistant_page_tab_local_tools),
        stringResource(R.string.assistant_page_tab_mcp),
        stringResource(R.string.assistant_page_tab_extensions),
        stringResource(R.string.assistant_page_tab_memory),
        stringResource(R.string.assistant_page_tab_request),
    )

    val displayName = assistant.name.ifBlank {
        stringResource(R.string.assistant_page_default_assistant)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        UIAvatar(
                            value = assistant.avatar,
                            name = displayName,
                            onUpdate = null,
                            modifier = Modifier
                                .size(32.dp)
                                .heroAnimation("assistant_${assistant.id}"),
                        )
                        Text(
                            text = displayName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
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
                        text = {
                            Text(
                                text = title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }

            val bodyPadding = PaddingValues(top = 8.dp, bottom = 24.dp)
            when (selectedTab) {
                0 -> AssistantBasicContent(
                    innerPadding = bodyPadding,
                    assistant = assistant,
                    providers = providers,
                    tags = tags,
                    workspaces = workspaces,
                    onUpdate = { vm.update(it) },
                    vm = vm,
                )
                1 -> AssistantPromptContent(
                    innerPadding = bodyPadding,
                    assistant = assistant,
                    settings = settings,
                    onUpdate = { vm.update(it) },
                )
                2 -> AssistantLocalToolContent(
                    modifier = Modifier.fillMaxSize(),
                    assistant = assistant,
                    onUpdate = { vm.update(it) },
                    onUpdateAssistant = { transform -> vm.updateAssistant(transform) },
                )
                3 -> McpPicker(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        top = 8.dp,
                        end = 16.dp,
                        bottom = 24.dp,
                    ),
                    assistant = assistant,
                    servers = mcpServerConfigs,
                    onUpdateAssistant = { vm.update(it) },
                )
                4 -> AssistantExtensionsContent(
                    vm = vm,
                    modifier = Modifier.fillMaxSize(),
                )
                5 -> AssistantMemoryContent(
                    innerPadding = bodyPadding,
                    assistant = assistant,
                    memories = memories,
                    onUpdateAssistant = { vm.update(it) },
                    onAddMemory = { vm.addMemory(it) },
                    onUpdateMemory = { vm.updateMemory(it) },
                    onDeleteMemory = { vm.deleteMemory(it) },
                )
                6 -> AssistantRequestContent(
                    innerPadding = bodyPadding,
                    assistant = assistant,
                    onUpdate = { vm.update(it) },
                )
            }
        }
    }
}
