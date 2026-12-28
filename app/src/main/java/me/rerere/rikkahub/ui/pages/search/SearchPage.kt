package me.rerere.rikkahub.ui.pages.search

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Book01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Sorting01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.db.fts.FTS_HIGHLIGHT_END
import me.rerere.rikkahub.data.db.fts.FTS_HIGHLIGHT_START
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchScope
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.db.fts.MessageSearchSource
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.bot.displayLabel
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.toLocalDateTime
import org.koin.androidx.compose.koinViewModel
import kotlin.uuid.Uuid

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchPage(vm: SearchVM = koinViewModel()) {
    val navController = LocalNavController.current
    val focusRequester = remember { FocusRequester() }
    var showRebuildDialog by remember { mutableStateOf(false) }
    val sessionKindByConvId by vm.sessionKindByConvId.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    if (showRebuildDialog) {
        AlertDialog(
            onDismissRequest = { showRebuildDialog = false },
            title = { Text(stringResource(R.string.search_page_rebuild_index)) },
            text = { Text(stringResource(R.string.search_page_rebuild_index_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRebuildDialog = false
                        vm.rebuildIndex()
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRebuildDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    val rebuildError = vm.rebuildError
    if (rebuildError != null) {
        AlertDialog(
            onDismissRequest = { vm.clearRebuildError() },
            title = { Text(stringResource(R.string.search_page_rebuild_index)) },
            text = { Text(rebuildError) },
            confirmButton = {
                TextButton(onClick = { vm.clearRebuildError() }) {
                    Text(stringResource(R.string.confirm))
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { BackButton() },
                title = { Text(stringResource(R.string.search_page_title)) },
                actions = {
                    SortMenuButton(
                        current = vm.sortOrder,
                        onSortChange = { vm.onSortChange(it) },
                    )
                    IconButton(
                        onClick = { showRebuildDialog = true },
                        enabled = !vm.isRebuilding,
                    ) {
                        Icon(
                            HugeIcons.Refresh01,
                            contentDescription = stringResource(R.string.search_page_rebuild_button)
                        )
                    }
                },
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
        ) {
            OutlinedTextField(
                value = vm.searchQuery,
                onValueChange = { vm.onQueryChange(it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .focusRequester(focusRequester),
                placeholder = {
                    Text(
                        text = stringResource(R.string.search_page_placeholder_global),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = HugeIcons.Search01,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                },
                trailingIcon = {
                    if (vm.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { vm.clearQuery() }) {
                            Icon(
                                imageVector = HugeIcons.Cancel01,
                                contentDescription = stringResource(R.string.accessibility_clear_text),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                },
                shape = RoundedCornerShape(50),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = { vm.search() }
                ),
            )

            // Scope filter chips: All / Main Chat / Tasks / Artifacts / Memories
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MessageSearchScope.entries.forEach { scope ->
                    FilterChip(
                        selected = vm.selectedScope == scope,
                        onClick = { vm.onScopeChange(scope) },
                        label = { Text(scope.displayLabel()) },
                    )
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                if (vm.isLoading || vm.isRebuilding) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                when {
                    vm.isRebuilding -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            val (current, total) = vm.rebuildProgress
                            Text(
                                text = if (total > 0) stringResource(
                                    R.string.search_page_rebuilding,
                                    current,
                                    total
                                ) else stringResource(R.string.search_page_rebuilding_simple),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    vm.searchQuery.isBlank() -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 20.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            if (vm.recentQueries.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.search_page_recent_queries),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        TextButton(onClick = { vm.clearRecentQueries() }) {
                                            Text(stringResource(R.string.search_page_clear_recent))
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        vm.recentQueries.forEach { recent ->
                                            SuggestionChip(
                                                onClick = { vm.selectRecentQuery(recent) },
                                                icon = {
                                                    Icon(
                                                        imageVector = HugeIcons.Clock02,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(14.dp),
                                                    )
                                                },
                                                label = {
                                                    Text(
                                                        text = recent,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.height(12.dp))
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.search_page_hint_global),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = stringResource(R.string.search_page_privacy_note),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                                )
                            }
                        }
                    }

                    vm.results.isEmpty() && !vm.isLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (vm.selectedScope == MessageSearchScope.ALL) {
                                    stringResource(R.string.search_page_no_results)
                                } else {
                                    stringResource(
                                        R.string.search_page_no_results_scope,
                                        vm.selectedScope.displayLabel(),
                                    )
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            item(key = "results_count_bar") {
                                Text(
                                    text = if (vm.reachedLimit) {
                                        stringResource(R.string.search_page_results_capped, vm.results.size)
                                    } else {
                                        stringResource(R.string.search_page_results_count, vm.results.size)
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                            items(
                                items = vm.results,
                                key = { "${it.source.wire}:${it.conversationId}:${it.messageId}:${it.nodeId}" },
                            ) { result ->
                                val conversationId = remember(result.conversationId) {
                                    runCatching { Uuid.parse(result.conversationId) }.getOrNull()
                                }
                                val sessionKind = conversationId?.let { sessionKindByConvId[it] }
                                SearchResultItem(
                                    result = result,
                                    sessionKind = sessionKind,
                                    onClick = {
                                        vm.recordCurrentQuery()
                                        when (result.source) {
                                            MessageSearchSource.MEMORY -> {
                                                val memId = result.messageId
                                                    .removePrefix("memory:")
                                                    .toIntOrNull()
                                                if (memId != null) {
                                                    navController.navigate(Screen.SettingBotMemoryHighlight(memId))
                                                } else {
                                                    navController.navigate(Screen.SettingBotMemory)
                                                }
                                            }

                                            MessageSearchSource.ARTIFACT -> {
                                                val artifactId = result.messageId
                                                    .removePrefix("artifact:")
                                                    .takeIf { it.isNotBlank() && it != result.messageId }
                                                if (artifactId != null) {
                                                    navController.navigate(Screen.ArtifactViewer(artifactId))
                                                } else {
                                                    navController.navigate(
                                                        Screen.TaskDetail(
                                                            conversationId = result.conversationId,
                                                            initialTab = 1,
                                                        )
                                                    )
                                                }
                                            }

                                            MessageSearchSource.TASK -> {
                                                navController.navigate(
                                                    Screen.TaskDetail(
                                                        conversationId = result.conversationId,
                                                        initialTab = 0,
                                                    )
                                                )
                                            }

                                            MessageSearchSource.MESSAGE -> {
                                                if (sessionKind == SessionKind.TASK) {
                                                    navController.navigate(
                                                        Screen.TaskDetail(
                                                            conversationId = result.conversationId,
                                                            initialTab = 0,
                                                            targetNodeId = result.nodeId,
                                                        )
                                                    )
                                                } else if (conversationId != null) {
                                                    val parsedNodeId = runCatching { Uuid.parse(result.nodeId) }.getOrNull()
                                                    navigateToChatPage(
                                                        navController,
                                                        chatId = conversationId,
                                                        nodeId = parsedNodeId,
                                                    )
                                                }
                                            }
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
}

@Composable
private fun MessageSearchScope.displayLabel(): String = when (this) {
    MessageSearchScope.ALL -> stringResource(R.string.search_scope_all)
    MessageSearchScope.MAIN_CHAT -> stringResource(R.string.search_scope_main_chat)
    MessageSearchScope.TASKS -> stringResource(R.string.search_scope_tasks)
    MessageSearchScope.ARTIFACTS -> stringResource(R.string.search_scope_artifacts)
    MessageSearchScope.MEMORIES -> stringResource(R.string.search_scope_memories)
}

@Composable
private fun SortMenuButton(
    current: MessageSearchSort,
    onSortChange: (MessageSearchSort) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                HugeIcons.Sorting01,
                contentDescription = stringResource(R.string.search_page_sort)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            MessageSearchSort.entries.forEach { sort ->
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                when (sort) {
                                    MessageSearchSort.RELEVANCE -> R.string.search_page_sort_relevance
                                    MessageSearchSort.NEWEST_FIRST -> R.string.search_page_sort_newest
                                    MessageSearchSort.OLDEST_FIRST -> R.string.search_page_sort_oldest
                                }
                            )
                        )
                    },
                    leadingIcon = {
                        RadioButton(
                            selected = sort == current,
                            onClick = null,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSortChange(sort)
                    },
                )
            }
        }
    }
}

internal fun buildHighlightedSnippet(
    snippet: String,
    highlightBackground: Color,
    highlightContent: Color,
): AnnotatedString {
    val usesControlMarkers = snippet.contains(FTS_HIGHLIGHT_START)
    val startDelim = if (usesControlMarkers) FTS_HIGHLIGHT_START else "["
    val endDelim = if (usesControlMarkers) FTS_HIGHLIGHT_END else "]"
    return buildAnnotatedString {
        var index = 0
        while (index < snippet.length) {
            val start = snippet.indexOf(startDelim, index)
            if (start == -1) {
                append(snippet.substring(index))
                break
            }
            if (start > index) {
                append(snippet.substring(index, start))
            }
            val end = snippet.indexOf(endDelim, start + startDelim.length)
            if (end == -1) {
                append(snippet.substring(start + startDelim.length))
                break
            }
            val matched = snippet.substring(start + startDelim.length, end)
            withStyle(
                SpanStyle(
                    background = highlightBackground,
                    color = highlightContent,
                    fontWeight = FontWeight.SemiBold,
                )
            ) {
                append(matched)
            }
            index = end + endDelim.length
        }
    }
}

private data class SearchSourceBadgeSpec(
    val label: String,
    val icon: ImageVector,
    val containerColor: Color,
    val contentColor: Color,
)

@Composable
private fun SearchResultItem(
    result: MessageSearchResult,
    sessionKind: SessionKind?,
    onClick: () -> Unit,
) {
    val highlightBg = MaterialTheme.colorScheme.primaryContainer
    val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer
    val untitled = stringResource(R.string.search_page_untitled)
    val snippetText = remember(result.snippet, highlightBg, highlightFg) {
        buildHighlightedSnippet(
            snippet = result.snippet,
            highlightBackground = highlightBg,
            highlightContent = highlightFg,
        )
    }
    val formattedTime = remember(result.updateAt) {
        result.updateAt.toLocalDateTime()
    }

    val displayTitle = when (result.source) {
        MessageSearchSource.MEMORY -> MemoryCategory.fromWire(result.title).displayLabel()
        else -> result.title.ifBlank { untitled }
    }

    val badgeSpec: SearchSourceBadgeSpec? = when {
        result.source == MessageSearchSource.MEMORY -> SearchSourceBadgeSpec(
            label = stringResource(R.string.search_page_badge_memory),
            icon = HugeIcons.Book01,
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        )

        result.source == MessageSearchSource.ARTIFACT -> SearchSourceBadgeSpec(
            label = stringResource(R.string.search_page_badge_artifact),
            icon = HugeIcons.Sparkles,
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )

        result.source == MessageSearchSource.TASK || sessionKind == SessionKind.TASK -> SearchSourceBadgeSpec(
            label = stringResource(R.string.search_page_badge_task),
            icon = HugeIcons.Clock02,
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )

        sessionKind == SessionKind.MAIN_BOT -> SearchSourceBadgeSpec(
            label = stringResource(R.string.search_page_badge_main),
            icon = HugeIcons.Robot01,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        else -> SearchSourceBadgeSpec(
            label = stringResource(R.string.chat_page_history),
            icon = HugeIcons.Message02,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Surface(
        onClick = onClick,
        color = CustomColors.listItemColors.containerColor,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (badgeSpec != null) {
                    Surface(
                        color = badgeSpec.containerColor,
                        shape = RoundedCornerShape(999.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = badgeSpec.icon,
                                contentDescription = null,
                                tint = badgeSpec.contentColor,
                                modifier = Modifier.size(11.dp),
                            )
                            Text(
                                text = badgeSpec.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = badgeSpec.contentColor,
                            )
                        }
                    }
                }
            }
            Text(
                text = snippetText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = formattedTime,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
