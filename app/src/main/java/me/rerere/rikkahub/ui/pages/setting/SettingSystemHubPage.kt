package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.pages.setting.doctor.DoctorContent
import me.rerere.rikkahub.ui.theme.CustomColors

/**
 * Unified System, Health & Permissions Hub consolidating 5 previously overlapping top-level
 * settings rows into a single 5-tab destination:
 * - Tab 0: Doctor diagnostics
 * - Tab 1: Background keepalive & ROM reliability
 * - Tab 2: Android permission inventory
 * - Tab 3: Accessibility service & screen automation
 * - Tab 4: Notification listener & Telegram forwarding
 */
@Composable
fun SettingSystemHubPage(initialTab: Int = 0) {
    var selectedTab by rememberSaveable(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 4)) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val tabTitles = listOf(
        stringResource(R.string.setting_page_doctor),
        stringResource(R.string.setting_page_reliability),
        stringResource(R.string.setting_page_permissions),
        stringResource(R.string.setting_page_accessibility),
        stringResource(R.string.setting_page_notifications),
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tabTitles[selectedTab]) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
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

            val bodyPadding = PaddingValues(bottom = 16.dp)
            when (selectedTab) {
                0 -> DoctorContent(
                    contentPadding = bodyPadding,
                    onShowMessage = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                )
                1 -> SettingReliabilityContent(contentPadding = bodyPadding)
                2 -> SettingPermissionsContent(contentPadding = bodyPadding)
                3 -> SettingAccessibilityContent(contentPadding = bodyPadding)
                4 -> SettingNotificationsContent(contentPadding = bodyPadding)
            }
        }
    }
}
