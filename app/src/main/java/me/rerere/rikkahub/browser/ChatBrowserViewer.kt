package me.rerere.rikkahub.browser

import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.SmartPhone01

/**
 * Compact floating browser icon shown at the bottom-right corner of the chat screen whenever
 * the AI has an active browser session. Tapping opens [ChatBrowserViewerDialog] to view and
 * directly interact with the live Chromium WebView (passwords, CAPTCHAs, tab switching) and
 * close back to the conversation at any time without tearing down the session.
 */
@Composable
fun ChatBrowserCornerFab(
    visible: Boolean,
    tabCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + scaleIn(initialScale = 0.85f),
        exit = fadeOut() + scaleOut(targetScale = 0.85f),
        modifier = modifier,
    ) {
        BadgedBox(
            badge = {
                if (tabCount > 1) {
                    Badge {
                        Text(text = tabCount.coerceAtMost(99).toString())
                    }
                }
            },
        ) {
            SmallFloatingActionButton(
                onClick = onClick,
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Icon(
                    imageVector = HugeIcons.Earth,
                    contentDescription = "Open live browser",
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** Viewer state of [conversationId]'s own session, or null when it has no live tabs. */
fun Map<String, BrowserSessionUiState>.liveSessionFor(conversationId: String): BrowserSessionUiState? =
    get(conversationId)?.takeIf { it.isVisibleForConversation(conversationId) }

/**
 * Clean full-screen interactive viewer over the AI's live multi-tab Chromium session.
 *
 * Intentionally omits the legacy "Stop AI" bar and mini-chat overlay: this surface exists
 * solely so the human can inspect the live browser, enter passwords/CAPTCHAs, manage tabs or
 * toggle desktop/mobile UA, and close back to the conversation whenever ready.
 */
@Composable
fun ChatBrowserViewerDialog(
    conversationId: String,
    onDismiss: () -> Unit,
) {
    val sessionStates by BrowserController.sessionUiStatesFlow().collectAsStateWithLifecycle()
    val visibleState = sessionStates.liveSessionFor(conversationId)
    if (visibleState == null) {
        LaunchedEffect(conversationId) { onDismiss() }
        return
    }
    val session = HeadlessBrowserSessionPool.findForConversation(conversationId)?.second
    if (session == null) {
        LaunchedEffect(conversationId) { onDismiss() }
        return
    }

    var addressText by remember { mutableStateOf(visibleState.currentUrl) }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(visibleState.currentUrl) {
        addressText = visibleState.currentUrl
    }

    // Re-parent the live WebView back to its offscreen host on exit so AI keeps the exact session.
    DisposableEffect(session) {
        onDispose {
            session.detachTabToOffscreen()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .imePadding(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Clean top toolbar: Close | URL input | Back | Forward | Reload | UA toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = "Close browser viewer",
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(18.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        BasicTextField(
                            value = addressText,
                            onValueChange = { addressText = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Go,
                            ),
                            keyboardActions = KeyboardActions(
                                onGo = {
                                    keyboard?.hide()
                                    val normalized = normalizeBrowserQuery(addressText)
                                    session.activeWebView()?.loadUrl(normalized)
                                }
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    IconButton(
                        onClick = { session.activeWebView()?.takeIf { it.canGoBack() }?.goBack() },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(HugeIcons.ArrowLeft01, contentDescription = "Back", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { session.activeWebView()?.takeIf { it.canGoForward() }?.goForward() },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(HugeIcons.ArrowRight01, contentDescription = "Forward", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { session.activeWebView()?.reload() },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(HugeIcons.Refresh01, contentDescription = "Reload", modifier = Modifier.size(18.dp))
                    }
                    // Quick Desktop <-> Mobile UA toggle
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (visibleState.isDesktopUa) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerHigh
                            )
                            .clickable {
                                val nextPreset = if (visibleState.isDesktopUa) "mobile" else "desktop"
                                session.setUserAgent(nextPreset, applyToAllTabs = false, reload = true)
                            }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = if (visibleState.isDesktopUa) HugeIcons.Earth else HugeIcons.SmartPhone01,
                                contentDescription = "Toggle Desktop/Mobile UA",
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = if (visibleState.isDesktopUa) "PC" else "M",
                                fontSize = 11.sp,
                            )
                        }
                    }
                }

                // Multi-tab strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    visibleState.tabs.forEach { tab ->
                        val active = tab.isActive
                        val bg = if (active) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        }
                        val fg = if (active) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(bg)
                                .border(
                                    width = if (active) 1.dp else 0.5.dp,
                                    color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                                    else MaterialTheme.colorScheme.outlineVariant,
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .clickable { session.selectTab(tab.id) }
                                .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = tab.title.ifBlank {
                                    tab.url.removePrefix("https://").removePrefix("http://").ifBlank { "New Tab" }
                                },
                                color = fg,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 130.dp),
                            )
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        val (closed, _) = session.closeTab(tab.id)
                                        if (shouldDismissBrowserViewerAfterTabClose(closed, session.listTabs().size)) {
                                            onDismiss()
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Cancel01,
                                    contentDescription = "Close tab",
                                    tint = fg,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable { session.newTab(url = "about:blank", select = true) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Add01,
                            contentDescription = "New tab",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                if (visibleState.loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { visibleState.loadProgress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                    )
                } else {
                    HorizontalDivider(thickness = 0.5.dp)
                }

                // Live re-parented Chromium WebView host
                val activeTabId = visibleState.activeTabId
                AndroidView(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    factory = { ctx ->
                        FrameLayout(ctx).also { host ->
                            session.attachActiveTabToContainer(host)
                        }
                    },
                    update = { host ->
                        // Read activeTabId inside update so tab switches always trigger re-parenting.
                        @Suppress("UNUSED_VARIABLE")
                        val currentTabId = activeTabId
                        val activeWv = session.activeWebView()
                        if (activeWv != null && activeWv.parent !== host) {
                            session.attachActiveTabToContainer(host)
                        }
                    },
                )
            }
        }
    }
}
