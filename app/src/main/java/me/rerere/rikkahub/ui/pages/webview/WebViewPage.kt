package me.rerere.rikkahub.ui.pages.webview

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Bug01
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.Refresh01
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.files.WorkspacePublicExport
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.openArtifactExternally
import me.rerere.rikkahub.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.previewWebViewSandboxFlags
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.JetbrainsMono

/**
 * All cached-HTML previews (Markdown preview, fullscreen interactive cards, HTML/SVG code
 * previews, Mermaid fullscreen) are untrusted documents and must always run in the
 * sandbox. The generic URL branch keeps normal browsing behavior unless a caller opts in.
 */
internal fun isSandboxedPreviewRequest(url: String, contentId: String, sandboxed: Boolean): Boolean =
    sandboxed || contentId.isNotEmpty()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebViewPage(
    url: String,
    contentId: String,
    sandboxed: Boolean = contentId.isNotEmpty(),
    title: String = "",
    externalFilePath: String = "",
    taskConversationId: String = "",
) {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val urlHandler = LocalUriHandler.current
    val useSandbox = isSandboxedPreviewRequest(url, contentId, sandboxed)
    val sandboxFlags = remember(useSandbox) {
        if (useSandbox) previewWebViewSandboxFlags() else null
    }
    val cachedContent = remember(contentId) {
        if (contentId.isNotEmpty()) WebViewContentCache.load(context.cacheDir, contentId).orEmpty() else ""
    }
    val state = if (url.isNotEmpty()) {
        rememberWebViewState(
            url = url,
            sandbox = sandboxFlags,
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            })
    } else {
        rememberWebViewState(
            data = cachedContent,
            baseUrl = WEB_VIEW_BASE_URL,
            mimeType = "text/html",
            sandbox = sandboxFlags,
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            }
        )
    }

    fun openInDefaultBrowser() {
        val liveUrl = state.currentUrl?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: url.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }
        if (!useSandbox && liveUrl != null) {
            runCatching { urlHandler.openUri(liveUrl) }
            return
        }
        scope.launch {
            if (externalFilePath.isNotBlank()) {
                openArtifactExternally(context, externalFilePath, "text/html")
            } else if (cachedContent.isNotEmpty()) {
                val safeName = title.trim()
                    .replace(Regex("""[^a-zA-Z0-9._\-\u4e00-\u9fff]+"""), "_")
                    .trim('_')
                    .ifBlank { "preview" }
                    .let { if (it.endsWith(".html", ignoreCase = true) || it.endsWith(".htm", ignoreCase = true)) it else "$it.html" }
                runCatching {
                    val staged = WorkspacePublicExport.stageToRestrictedShareCacheSuspend(
                        context = context,
                        fileName = safeName,
                    ) { out ->
                        out.write(cachedContent.toByteArray(Charsets.UTF_8))
                    }
                    WorkspacePublicExport.openCachedFileExternally(
                        context = context,
                        file = staged,
                        mimeOverride = "text/html",
                    )
                }
            } else if (liveUrl != null) {
                runCatching { urlHandler.openUri(liveUrl) }
            }
        }
    }

    val canOpenDefaultBrowser = (!useSandbox && (!state.currentUrl.isNullOrBlank() || url.isNotBlank())) ||
        externalFilePath.isNotBlank() ||
        cachedContent.isNotEmpty()

    var showDropdown by remember { mutableStateOf(false) }
    var showConsoleSheet by remember { mutableStateOf(false) }
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)

    BackHandler(state.canGoBack) {
        state.goBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = title.takeIf { it.isNotBlank() }
                            ?: state.pageTitle?.takeIf { it.isNotEmpty() }
                            ?: (if (useSandbox) "" else state.currentUrl.orEmpty()),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall
                    )
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    if (taskConversationId.isNotBlank()) {
                        TextButton(
                            onClick = {
                                navController.navigate(Screen.TaskDetail(conversationId = taskConversationId))
                            },
                        ) {
                            Icon(HugeIcons.Robot01, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.artifact_viewer_jump_to_task))
                        }
                    }

                    if (canOpenDefaultBrowser) {
                        IconButton(onClick = { openInDefaultBrowser() }) {
                            Icon(
                                HugeIcons.Earth,
                                contentDescription = stringResource(R.string.artifact_viewer_open_in_default_browser),
                            )
                        }
                    }

                    IconButton(onClick = { state.reload() }) {
                        Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.accessibility_refresh_page))
                    }

                    IconButton(
                        onClick = { showDropdown = true }
                    ) {
                        Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.accessibility_more_options))

                        DropdownMenu(
                            expanded = showDropdown,
                            onDismissRequest = { showDropdown = false }
                        ) {
                            if (canOpenDefaultBrowser) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.artifact_viewer_open_in_default_browser)) },
                                    leadingIcon = { Icon(HugeIcons.Earth, contentDescription = null) },
                                    onClick = {
                                        showDropdown = false
                                        openInDefaultBrowser()
                                    }
                                )
                            }
                            if (state.canGoForward) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.accessibility_forward)) },
                                    leadingIcon = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                                    onClick = {
                                        showDropdown = false
                                        state.goForward()
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.webview_console_logs)) },
                                leadingIcon = { Icon(HugeIcons.Bug01, contentDescription = null) },
                                onClick = {
                                    showDropdown = false
                                    showConsoleSheet = true
                                }
                            )
                        }
                    }
                }
            )
        }
    ) {
        WebView(
            state = state,
            modifier = Modifier
                .fillMaxSize()
                .padding(it),
        )
    }

    if (showConsoleSheet) {
        ModalBottomSheet(
            onDismissRequest = { showConsoleSheet = false },
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Text(
                    text = stringResource(R.string.webview_console_logs),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                SelectionContainer {
                    LazyColumn {
                        items(state.consoleMessages) { message ->
                            Text(
                                text = "${message.messageLevel().name}: ${message.message()}\n" +
                                    "Source: ${message.sourceId()}:${message.lineNumber()}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetbrainsMono,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                color = when (message.messageLevel().name) {
                                    "ERROR" -> MaterialTheme.colorScheme.error
                                    "WARNING" -> MaterialTheme.colorScheme.secondary
                                    else -> MaterialTheme.colorScheme.onSurface
                                }
                            )
                        }
                    }
                }

                if (state.consoleMessages.isEmpty()) {
                    Text(
                        text = stringResource(R.string.webview_console_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
}
