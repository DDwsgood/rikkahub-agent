package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.Select
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.hooks.rememberAmoledDarkMode
import me.rerere.rikkahub.ui.hooks.rememberColorMode
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel

/**
 * Flattened 4-tab Preferences screen:
 * - Tab 0: Appearance & UI (Theme + Color Mode + AMOLED + Dynamic Color + Display/Font/Code)
 * - Tab 1: General interaction & behavior
 * - Tab 2: Notifications & Battery optimization whitelist
 * - Tab 3: Network (Proxy & User-Agent)
 *
 * Replaces the previous 5-item pass-through menu and 4-level theme detour.
 */
@Composable
fun SettingPreferencesPage(
    initialTab: Int = 0,
    vm: SettingVM = koinViewModel(),
) {
    val navController = LocalNavController.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    var colorMode by rememberColorMode()
    var amoledDarkMode by rememberAmoledDarkMode()
    var selectedTab by rememberSaveable(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 3)) }

    val tabTitles = listOf(
        stringResource(R.string.setting_page_preferences_theme),
        stringResource(R.string.setting_page_preferences_general),
        stringResource(R.string.setting_page_preferences_notification),
        stringResource(R.string.setting_page_preferences_network),
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.setting_page_preferences))
                },
                navigationIcon = {
                    BackButton()
                },
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        ) {
            SecondaryTabRow(
                selectedTabIndex = selectedTab,
                containerColor = Color.Transparent,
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

            val innerPadding = PaddingValues(bottom = 16.dp)
            when (selectedTab) {
                0 -> SettingPreferencesUIContent(
                    vm = vm,
                    contentPadding = innerPadding,
                    headerContent = {
                        item("theme_and_colors") {
                            CardGroup(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp),
                                title = { Text(stringResource(R.string.setting_page_preferences_theme)) },
                            ) {
                                item(
                                    headlineContent = { Text(stringResource(R.string.setting_page_color_mode)) },
                                    trailingContent = {
                                        Select(
                                            options = ColorMode.entries,
                                            selectedOption = colorMode,
                                            onOptionSelected = { colorMode = it },
                                            optionToString = {
                                                when (it) {
                                                    ColorMode.SYSTEM -> stringResource(R.string.setting_page_color_mode_system)
                                                    ColorMode.LIGHT -> stringResource(R.string.setting_page_color_mode_light)
                                                    ColorMode.DARK -> stringResource(R.string.setting_page_color_mode_dark)
                                                }
                                            },
                                            modifier = Modifier.width(150.dp),
                                        )
                                    },
                                )
                                item(
                                    headlineContent = { Text(stringResource(R.string.setting_page_dynamic_color)) },
                                    supportingContent = { Text(stringResource(R.string.setting_page_dynamic_color_desc)) },
                                    trailingContent = {
                                        Switch(
                                            checked = settings.dynamicColor,
                                            onCheckedChange = { enabled ->
                                                vm.updateSettings { it.copy(dynamicColor = enabled) }
                                            },
                                        )
                                    },
                                )
                                item(
                                    headlineContent = { Text(stringResource(R.string.setting_display_page_amoled_dark_mode_title)) },
                                    supportingContent = { Text(stringResource(R.string.setting_display_page_amoled_dark_mode_desc)) },
                                    trailingContent = {
                                        Switch(
                                            checked = amoledDarkMode,
                                            onCheckedChange = { amoledDarkMode = it },
                                        )
                                    },
                                )
                                item(
                                    onClick = { navController.navigate(Screen.SettingTheme) },
                                    headlineContent = { Text(stringResource(R.string.setting_page_theme_setting)) },
                                    supportingContent = { Text(stringResource(R.string.setting_page_theme_setting_desc)) },
                                    trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                                )
                            }
                        }
                    },
                )
                1 -> SettingPreferencesGeneralContent(
                    vm = vm,
                    contentPadding = innerPadding,
                )
                2 -> SettingPreferencesNotificationContent(
                    vm = vm,
                    contentPadding = innerPadding,
                )
                3 -> SettingPreferencesNetworkContent(
                    vm = vm,
                    contentPadding = innerPadding,
                )
            }
        }
    }
}
