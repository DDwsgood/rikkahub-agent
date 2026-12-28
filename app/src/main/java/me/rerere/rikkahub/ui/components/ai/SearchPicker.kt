package me.rerere.rikkahub.ui.components.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.supportsBuiltInTool
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.AiSearch02
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Globe
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.ToggleSurface
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.setting.AddProviderDialog
import me.rerere.rikkahub.ui.pages.setting.SearchAbilityTagLine
import me.rerere.rikkahub.ui.pages.setting.SearchServiceOptionsEditor
import me.rerere.rikkahub.ui.pages.setting.SearchTestSection
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import org.koin.compose.koinInject

enum class SearchMode {
    OFF,
    LOCAL,
    BUILT_IN,
}

private fun providerSupportsBuiltInSearch(model: Model?, settings: Settings): Boolean {
    val provider = model?.findProvider(settings.providers) ?: return false
    return provider.supportsBuiltInTool(BuiltInTools.Search)
}

/**
 * Compact circular trigger positioned next to the model search input inside [ModelListSheet].
 * Opens the all-in-one [UnifiedSearchSheet] for mode toggling, provider switching, and config.
 */
@Composable
internal fun SearchPickerIconButton(
    enableSearch: Boolean,
    settings: Settings,
    model: Model?,
    onUpdateSearchMode: (SearchMode) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showSheet by remember { mutableStateOf(false) }
    val hasBuiltIn = model?.tools?.contains(BuiltInTools.Search) == true &&
        providerSupportsBuiltInSearch(model, settings)
    val active = enableSearch || hasBuiltIn
    val currentService = settings.searchServices.getOrNull(settings.searchServiceSelected)
    val containerColor by animateColorAsState(
        if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        label = "search_icon_bg",
    )
    val contentColor by animateColorAsState(
        if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        label = "search_icon_fg",
    )

    Surface(
        onClick = { showSheet = true },
        modifier = modifier.size(52.dp),
        shape = CircleShape,
        color = containerColor,
        border = if (active) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)) else null,
    ) {
        Box(contentAlignment = Alignment.Center) {
            when {
                hasBuiltIn -> Icon(
                    imageVector = HugeIcons.AiSearch02,
                    contentDescription = stringResource(R.string.use_web_search),
                    modifier = Modifier.size(22.dp),
                    tint = contentColor,
                )
                enableSearch && currentService != null -> AutoAIIcon(
                    name = currentService.displayName,
                    modifier = Modifier.size(22.dp),
                    color = Color.Transparent,
                )
                else -> Icon(
                    imageVector = HugeIcons.Globe,
                    contentDescription = stringResource(R.string.use_web_search),
                    modifier = Modifier.size(22.dp),
                    tint = contentColor,
                )
            }
            if (active) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
        }
    }

    if (showSheet) {
        UnifiedSearchSheet(
            enableSearch = enableSearch,
            settings = settings,
            model = model,
            onUpdateSearchMode = onUpdateSearchMode,
            onUpdateSearchService = onUpdateSearchService,
            onDismiss = { showSheet = false },
        )
    }
}

@Composable
fun SearchPickerButton(
    enableSearch: Boolean,
    settings: Settings,
    modifier: Modifier = Modifier,
    onUpdateSearchMode: (SearchMode) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    model: Model?,
) {
    var showSearchPicker by remember { mutableStateOf(false) }
    val currentService = settings.searchServices.getOrNull(settings.searchServiceSelected)
    val hasBuiltInSearch = model?.tools?.contains(BuiltInTools.Search) == true &&
        providerSupportsBuiltInSearch(model, settings)

    ToggleSurface(
        modifier = modifier,
        checked = enableSearch || hasBuiltInSearch,
        onClick = { showSearchPicker = true }
    ) {
        Row(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center
            ) {
                if (hasBuiltInSearch) {
                    Icon(HugeIcons.AiSearch02, contentDescription = null)
                } else if (enableSearch && currentService != null) {
                    AutoAIIcon(name = currentService.displayName, color = Color.Transparent)
                } else {
                    Icon(HugeIcons.Search01, contentDescription = null)
                }
            }
            Text(stringResource(R.string.use_web_search), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    if (showSearchPicker) {
        UnifiedSearchSheet(
            enableSearch = enableSearch,
            settings = settings,
            model = model,
            onUpdateSearchMode = onUpdateSearchMode,
            onUpdateSearchService = onUpdateSearchService,
            onDismiss = { showSearchPicker = false },
        )
    }
}

@Composable
private fun UnifiedSearchSheet(
    enableSearch: Boolean,
    settings: Settings,
    model: Model?,
    onUpdateSearchMode: (SearchMode) -> Unit,
    onUpdateSearchService: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val navBackStack = LocalNavController.current
    val settingsStore: SettingsStore = koinInject()
    val approvalPreferences: ToolApprovalPreferences = koinInject()
    val scope = rememberCoroutineScope()

    val provider = model?.findProvider(settings.providers)
    val supportsBuiltInSearch = provider?.supportsBuiltInTool(BuiltInTools.Search) == true
    val hasBuiltInSearchEnabled = model?.tools?.contains(BuiltInTools.Search) == true &&
        supportsBuiltInSearch
    val showBuiltInOption = model != null && supportsBuiltInSearch
    val permissionMode by approvalPreferences.permissionModeFlow.collectAsStateWithLifecycle(
        initialValue = ChatPermissionMode.AUTO_REVIEW,
    )
    val allowBuiltInInManual by approvalPreferences.allowBuiltInServerToolsInManualFlow
        .collectAsStateWithLifecycle(initialValue = false)
    val currentMode = when {
        hasBuiltInSearchEnabled -> SearchMode.BUILT_IN
        enableSearch -> SearchMode.LOCAL
        else -> SearchMode.OFF
    }
    val builtInSuppressedInManual = currentMode == SearchMode.BUILT_IN &&
        permissionMode == ChatPermissionMode.MANUAL &&
        !allowBuiltInInManual
    val selectedIndex = settings.searchServiceSelected.coerceIn(
        0,
        (settings.searchServices.size - 1).coerceAtLeast(0),
    )
    val selectedService = settings.searchServices.getOrNull(selectedIndex)

    var showAddDialog by remember { mutableStateOf(false) }
    var showTestPanel by remember(selectedService?.id) { mutableStateOf(false) }

    fun saveServiceOptions(updated: SearchServiceOptions) {
        scope.launch {
            settingsStore.update { latest ->
                val idx = latest.searchServices.indexOfFirst { it.id == updated.id }
                if (idx < 0) latest else latest.copy(
                    searchServices = latest.searchServices.toMutableList().apply { this[idx] = updated },
                )
            }
        }
    }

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
                .fillMaxHeight(0.84f)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Header: title + live mode pill + shortcut to full search settings
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.GlobalSearch,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = if (currentMode != SearchMode.OFF) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Text(
                    text = stringResource(R.string.search_picker_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                val statusText = when (currentMode) {
                    SearchMode.OFF -> stringResource(R.string.search_picker_mode_off)
                    SearchMode.LOCAL -> selectedService?.displayName ?: stringResource(R.string.search_picker_mode_local)
                    SearchMode.BUILT_IN -> stringResource(R.string.search_picker_mode_builtin)
                }
                Surface(
                    shape = CircleShape,
                    color = if (currentMode != SearchMode.OFF) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (currentMode != SearchMode.OFF) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
                IconButton(
                    onClick = {
                        onDismiss()
                        navBackStack.navigate(Screen.SettingSearch)
                    },
                ) {
                    Icon(HugeIcons.Settings03, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }

            // 2. Search mode segmented toggle (Off / Search tool / Built-in)
            val modes = buildList {
                add(SearchMode.OFF to stringResource(R.string.search_picker_mode_off))
                add(SearchMode.LOCAL to stringResource(R.string.search_picker_mode_local))
                if (showBuiltInOption) {
                    add(SearchMode.BUILT_IN to stringResource(R.string.search_picker_mode_builtin))
                }
            }
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                modes.forEachIndexed { index, (mode, title) ->
                    SegmentedButton(
                        selected = currentMode == mode,
                        onClick = {
                            if (currentMode != mode) onUpdateSearchMode(mode)
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                    ) {
                        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            if (builtInSuppressedInManual) {
                Text(
                    text = stringResource(R.string.search_picker_builtin_manual_fallback),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // 3. Search tool common switches (Web fetch toggle + result count stepper)
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.setting_page_search_web_fetch_tools_title),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = stringResource(R.string.setting_page_search_web_fetch_tools_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Switch(
                            checked = settings.enableWebFetchTools,
                            onCheckedChange = { enabled ->
                                scope.launch {
                                    settingsStore.update { it.copy(enableWebFetchTools = enabled) }
                                }
                            },
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.setting_page_search_result_size),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        val resultSize = settings.searchCommonOptions.resultSize
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Surface(
                                onClick = {
                                    val next = (resultSize - 1).coerceAtLeast(1)
                                    if (next != resultSize) {
                                        scope.launch {
                                            settingsStore.update {
                                                it.copy(searchCommonOptions = it.searchCommonOptions.copy(resultSize = next))
                                            }
                                        }
                                    }
                                },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text("−", style = MaterialTheme.typography.titleMedium)
                                }
                            }
                            Text(
                                text = resultSize.toString(),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.widthIn(min = 24.dp),
                            )
                            Surface(
                                onClick = {
                                    val next = (resultSize + 1).coerceAtMost(30)
                                    if (next != resultSize) {
                                        scope.launch {
                                            settingsStore.update {
                                                it.copy(searchCommonOptions = it.searchCommonOptions.copy(resultSize = next))
                                            }
                                        }
                                    }
                                },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text("+", style = MaterialTheme.typography.titleMedium)
                                }
                            }
                        }
                    }
                }
            }

            // 4. Provider selector strip + inline Add Provider
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.search_picker_select_provider),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { showAddDialog = true },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Icon(HugeIcons.Add01, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(stringResource(R.string.setting_page_search_add_provider))
                    }
                }

                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(settings.searchServices, key = { _, service -> service.id }) { index, service ->
                        val isSelected = selectedIndex == index
                        val cardBg by animateColorAsState(
                            if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            label = "provider_card_bg",
                        )
                        val cardFg by animateColorAsState(
                            if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            label = "provider_card_fg",
                        )
                        Card(
                            onClick = { onUpdateSearchService(index) },
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = cardBg, contentColor = cardFg),
                            border = if (isSelected) {
                                BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                            } else {
                                null
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AutoAIIcon(
                                    name = service.displayName,
                                    modifier = Modifier.size(22.dp),
                                    color = Color.Transparent,
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = service.displayName,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                    )
                                    SearchAbilityTagLine(options = service)
                                }
                                if (isSelected) {
                                    Icon(
                                        imageVector = HugeIcons.CheckmarkCircle02,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 5. Inline configuration & live test for the selected provider
            if (selectedService != null) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    Column(
                        modifier = Modifier
                            .animateContentSize()
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AutoAIIcon(
                                name = selectedService.displayName,
                                modifier = Modifier.size(20.dp),
                                color = Color.Transparent,
                            )
                            Text(
                                text = "${selectedService.displayName} · ${stringResource(R.string.setting_page_search_config)}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            FilterChip(
                                selected = showTestPanel,
                                onClick = { showTestPanel = !showTestPanel },
                                label = { Text(stringResource(R.string.search_picker_test_toggle)) },
                                leadingIcon = {
                                    Icon(HugeIcons.Play, contentDescription = null, modifier = Modifier.size(14.dp))
                                },
                            )
                            if (settings.searchServices.size > 1) {
                                IconButton(
                                    onClick = {
                                        scope.launch {
                                            settingsStore.update { latest ->
                                                if (latest.searchServices.size <= 1) return@update latest
                                                val idx = latest.searchServices.indexOfFirst { it.id == selectedService.id }
                                                if (idx < 0) return@update latest
                                                val updatedList = latest.searchServices.toMutableList().apply { removeAt(idx) }
                                                val nextSelected = latest.searchServiceSelected
                                                    .coerceAtMost(updatedList.lastIndex)
                                                    .coerceAtLeast(0)
                                                latest.copy(
                                                    searchServices = updatedList,
                                                    searchServiceSelected = nextSelected,
                                                )
                                            }
                                        }
                                    },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Delete01,
                                        contentDescription = stringResource(R.string.delete),
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        if (selectedService is SearchServiceOptions.BingLocalOptions ||
                            selectedService is SearchServiceOptions.DuckDuckGoOptions
                        ) {
                            Text(
                                text = stringResource(R.string.search_picker_no_extra_config),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            SearchServiceOptionsEditor(
                                options = selectedService,
                                onUpdateOptions = ::saveServiceOptions,
                            )
                        }

                        ProvideTextStyle(MaterialTheme.typography.labelMedium) {
                            SearchService.getService(selectedService).Description()
                        }

                        AnimatedVisibility(visible = showTestPanel) {
                            SearchTestSection(
                                options = selectedService,
                                commonOptions = settings.searchCommonOptions,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddProviderDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { created ->
                showAddDialog = false
                scope.launch {
                    settingsStore.update { latest ->
                        latest.copy(
                            searchServices = listOf(created) + latest.searchServices,
                            searchServiceSelected = 0,
                        )
                    }
                }
            },
        )
    }
}
