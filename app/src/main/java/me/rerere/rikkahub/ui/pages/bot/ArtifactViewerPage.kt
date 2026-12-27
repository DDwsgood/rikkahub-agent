package me.rerere.rikkahub.ui.pages.bot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.launch
import me.rerere.highlight.CodeHighlightText
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.files.WorkspacePublicExport
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.RichContentParser
import me.rerere.rikkahub.ui.components.richtext.copyPathToClipboard
import me.rerere.rikkahub.ui.components.richtext.openArtifactExternally
import me.rerere.rikkahub.ui.components.message.RikkaWidgetCard
import me.rerere.rikkahub.ui.components.richtext.resolveArtifactImageModel
import me.rerere.rikkahub.ui.components.richtext.tryReadArtifactTextForInAppPreview
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiFormatDetector
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiView
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.previewWebViewSandboxFlags
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.AtomOneDarkPalette
import me.rerere.rikkahub.ui.theme.AtomOneLightPalette
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import org.koin.compose.koinInject

internal fun detectHighlightLanguage(path: String?, mimeType: String?): String {
    val fileName = path?.trim()?.substringAfterLast('/')?.lowercase().orEmpty()
    when (fileName) {
        "dockerfile" -> return "dockerfile"
        "makefile" -> return "bash"
        "cmakelists.txt" -> return "cmake"
    }
    val ext = fileName.substringAfterLast('.', "")
    val byExt = when (ext) {
        "py", "pyw", "pyi" -> "python"
        "md", "markdown", "mdx" -> "markdown"
        "html", "htm", "xhtml", "xml", "svg" -> "xml"
        "kt", "kts" -> "kotlin"
        "java" -> "java"
        "js", "mjs", "cjs", "jsx" -> "javascript"
        "ts", "tsx" -> "typescript"
        "json", "jsonl" -> "json"
        "yml", "yaml" -> "yaml"
        "sh", "bash", "zsh" -> "bash"
        "c", "h" -> "c"
        "cpp", "cc", "cxx", "hpp", "hh" -> "cpp"
        "cs" -> "csharp"
        "rs" -> "rust"
        "go" -> "go"
        "rb" -> "ruby"
        "php" -> "php"
        "lua" -> "lua"
        "sql" -> "sql"
        "css", "scss", "less" -> "css"
        "swift" -> "swift"
        "dart" -> "dart"
        "diff", "patch" -> "diff"
        "ini", "toml", "conf", "cfg" -> "ini"
        "properties" -> "properties"
        "ps1", "psm1" -> "powershell"
        "tex", "latex" -> "latex"
        "cmake" -> "cmake"
        "glsl", "frag", "vert" -> "glsl"
        "gradle" -> "kotlin"
        else -> ""
    }
    if (byExt.isNotEmpty()) return byExt

    val mime = mimeType?.trim()?.lowercase().orEmpty()
    return when {
        mime.contains("python") -> "python"
        mime == "text/markdown" -> "markdown"
        mime == "text/html" || mime.contains("xml") || mime == "image/svg+xml" -> "xml"
        mime.contains("json") -> "json"
        mime.contains("yaml") -> "yaml"
        mime.contains("javascript") -> "javascript"
        mime.contains("typescript") -> "typescript"
        mime == "text/css" -> "css"
        mime.contains("shellscript") || mime == "text/x-sh" -> "bash"
        mime.contains("sql") -> "sql"
        else -> ""
    }
}

internal fun isHtmlArtifact(artifact: TaskArtifact): Boolean {
    val path = artifact.uriOrPath?.trim().orEmpty().lowercase()
    val mime = artifact.mimeType?.trim()?.lowercase().orEmpty()
    return path.endsWith(".html") || path.endsWith(".htm") || mime == "text/html"
}

internal fun isRikkaUiArtifact(artifact: TaskArtifact): Boolean =
    artifact.type == ArtifactType.RIKKA_UI

internal fun isMarkdownArtifact(artifact: TaskArtifact): Boolean {
    if (isHtmlArtifact(artifact) || isRikkaUiArtifact(artifact)) return false
    val path = artifact.uriOrPath?.trim().orEmpty().lowercase()
    val mime = artifact.mimeType?.trim()?.lowercase().orEmpty()
    if (path.endsWith(".md") || path.endsWith(".markdown") || mime == "text/markdown") return true
    if (artifact.type == ArtifactType.TEXT) {
        val lang = detectHighlightLanguage(artifact.uriOrPath, artifact.mimeType)
        return lang.isEmpty() || lang == "markdown"
    }
    return false
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtifactViewerPage(
    artifactId: String,
    taskArtifactRepo: TaskArtifactRepository = koinInject(),
    taskSessionRepo: TaskSessionRepository = koinInject(),
) {
    val navController = LocalNavController.current
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val settings = LocalSettings.current
    val scope = rememberCoroutineScope()

    val artifact by remember(artifactId) { taskArtifactRepo.observeById(artifactId) }
        .collectAsStateWithLifecycle(initialValue = null)
    var resolvedInitially by remember(artifactId) { mutableStateOf(false) }
    LaunchedEffect(artifactId) {
        taskArtifactRepo.getById(artifactId)
        resolvedInitially = true
    }

    val resolvedArtifact = artifact
    val taskSession by remember(resolvedArtifact?.taskConversationId) {
        val taskId = resolvedArtifact?.taskConversationId
        if (taskId != null) taskSessionRepo.observeById(taskId) else kotlinx.coroutines.flow.flowOf(null)
    }.collectAsStateWithLifecycle(initialValue = null)

    var loadedText by remember(artifactId, resolvedArtifact?.uriOrPath, resolvedArtifact?.content) {
        mutableStateOf<String?>(resolvedArtifact?.content?.takeIf { it.isNotBlank() })
    }
    var isLoadingText by remember(artifactId, resolvedArtifact?.uriOrPath) { mutableStateOf(false) }

    LaunchedEffect(resolvedArtifact?.id, resolvedArtifact?.uriOrPath, resolvedArtifact?.content) {
        val art = resolvedArtifact ?: return@LaunchedEffect
        val inline = art.content?.takeIf { it.isNotBlank() }
        if (inline != null) {
            loadedText = inline
            isLoadingText = false
            return@LaunchedEffect
        }
        val path = art.uriOrPath?.trim().orEmpty()
        if (path.isNotEmpty() && (art.type == ArtifactType.FILE || art.type == ArtifactType.TEXT || art.type == ArtifactType.RIKKA_UI)) {
            isLoadingText = true
            loadedText = tryReadArtifactTextForInAppPreview(context, path, art.mimeType)
            isLoadingText = false
        } else {
            loadedText = null
            isLoadingText = false
        }
    }

    var showSourceMode by remember(artifactId) { mutableStateOf(false) }
    var wrapCodeLines by remember(artifactId, settings.displaySetting.codeBlockAutoWrap) {
        mutableStateOf(settings.displaySetting.codeBlockAutoWrap)
    }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showZoomImage by remember { mutableStateOf(false) }

    val isHtml = resolvedArtifact?.let(::isHtmlArtifact) == true
    val isRikkaUi = resolvedArtifact?.let(::isRikkaUiArtifact) == true
    val isMarkdown = resolvedArtifact?.let(::isMarkdownArtifact) == true
    val normalizedUrl = remember(resolvedArtifact?.uriOrPath, resolvedArtifact?.content) {
        resolvedArtifact?.let {
            RichContentParser.normalizeExternalUrl(it.uriOrPath ?: it.content)
        }.orEmpty()
    }
    val isUrlArtifact = resolvedArtifact?.type == ArtifactType.URL && normalizedUrl.isNotEmpty()
    val highlightLanguage = remember(resolvedArtifact?.uriOrPath, resolvedArtifact?.mimeType) {
        detectHighlightLanguage(resolvedArtifact?.uriOrPath, resolvedArtifact?.mimeType)
    }

    fun openHtmlInDefaultBrowser(art: TaskArtifact, htmlBody: String?) {
        scope.launch {
            val path = art.uriOrPath?.trim().orEmpty()
            if (path.isNotEmpty()) {
                openArtifactExternally(context, path, "text/html")
            } else if (!htmlBody.isNullOrBlank()) {
                val safeName = art.title.trim()
                    .replace(Regex("""[^a-zA-Z0-9._\-\u4e00-\u9fff]+"""), "_")
                    .trim('_')
                    .ifBlank { "artifact" }
                    .let { if (it.endsWith(".html", true) || it.endsWith(".htm", true)) it else "$it.html" }
                runCatching {
                    val staged = WorkspacePublicExport.stageToRestrictedShareCacheSuspend(
                        context = context,
                        fileName = safeName,
                    ) { out ->
                        out.write(htmlBody.toByteArray(Charsets.UTF_8))
                    }
                    WorkspacePublicExport.openCachedFileExternally(
                        context = context,
                        file = staged,
                        mimeOverride = "text/html",
                    )
                }
            }
        }
    }

    fun openInBuiltInBrowserPage(art: TaskArtifact, htmlBody: String) {
        val contentId = WebViewContentCache.store(context.cacheDir, htmlBody)
        navController.navigate(
            Screen.WebView(
                contentId = contentId,
                title = art.title.ifBlank { art.uriOrPath?.substringAfterLast('/').orEmpty() },
                externalFilePath = art.uriOrPath?.trim().orEmpty(),
                taskConversationId = art.taskConversationId.toString(),
            )
        )
    }

    Scaffold(
        containerColor = CustomColors.topBarColors.containerColor,
        topBar = {
            TopAppBar(
                navigationIcon = { BackButton() },
                title = {
                    Column {
                        Text(
                            text = resolvedArtifact?.title?.takeIf { it.isNotBlank() }
                                ?: resolvedArtifact?.uriOrPath?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.drawer_tab_artifacts),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = resolvedArtifact?.let { art ->
                            art.uriOrPath?.takeIf { it.isNotBlank() }
                                ?: taskSession?.title?.takeIf { it.isNotBlank() }
                                    ?.let { stringResource(R.string.artifact_viewer_from_task, it) }
                                ?: art.type.displayLabel()
                        }
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                actions = {
                    if (resolvedArtifact != null) {
                        TextButton(
                            onClick = {
                                navController.navigate(
                                    Screen.TaskDetail(
                                        conversationId = resolvedArtifact.taskConversationId.toString(),
                                        initialTab = 0,
                                    )
                                )
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Robot01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.artifact_viewer_jump_to_task),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }

                        if ((isHtml || isMarkdown || isRikkaUi) && !loadedText.isNullOrBlank()) {
                            IconButton(onClick = { showSourceMode = !showSourceMode }) {
                                Icon(
                                    imageVector = if (showSourceMode) HugeIcons.Eye else HugeIcons.Code,
                                    contentDescription = stringResource(
                                        if (showSourceMode) R.string.artifact_viewer_mode_preview
                                        else R.string.artifact_viewer_mode_source
                                    ),
                                )
                            }
                        }

                        if (isHtml || isUrlArtifact) {
                            IconButton(
                                onClick = {
                                    if (isUrlArtifact) {
                                        runCatching { uriHandler.openUri(normalizedUrl) }
                                    } else {
                                        openHtmlInDefaultBrowser(resolvedArtifact, loadedText)
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Earth,
                                    contentDescription = stringResource(R.string.artifact_viewer_open_in_default_browser),
                                )
                            }
                        }

                        Box {
                            IconButton(onClick = { showOverflowMenu = true }) {
                                Icon(
                                    imageVector = HugeIcons.MoreVertical,
                                    contentDescription = stringResource(R.string.accessibility_more_options),
                                )
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false },
                            ) {
                                if (isHtml && !loadedText.isNullOrBlank()) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.artifact_viewer_open_fullscreen_browser)) },
                                        leadingIcon = { Icon(HugeIcons.Eye, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            openInBuiltInBrowserPage(resolvedArtifact, loadedText.orEmpty())
                                        },
                                    )
                                }
                                if (isHtml || isUrlArtifact) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.artifact_viewer_open_in_default_browser)) },
                                        leadingIcon = { Icon(HugeIcons.Earth, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            if (isUrlArtifact) {
                                                runCatching { uriHandler.openUri(normalizedUrl) }
                                            } else {
                                                openHtmlInDefaultBrowser(resolvedArtifact, loadedText)
                                            }
                                        },
                                    )
                                }
                                if (!loadedText.isNullOrBlank()) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.artifact_viewer_copy_content)) },
                                        leadingIcon = { Icon(HugeIcons.Copy01, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            copyTextToClipboard(context, loadedText.orEmpty())
                                        },
                                    )
                                }
                                if (showSourceMode || (!isMarkdown && !isHtml && !isRikkaUi && !loadedText.isNullOrBlank())) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                stringResource(R.string.artifact_viewer_toggle_wrap) +
                                                    if (wrapCodeLines) " ✓" else "",
                                            )
                                        },
                                        leadingIcon = { Icon(HugeIcons.Code, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            wrapCodeLines = !wrapCodeLines
                                        },
                                    )
                                }
                                val path = resolvedArtifact.uriOrPath?.trim().orEmpty()
                                if (path.isNotEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.rich_block_file_copy_path)) },
                                        leadingIcon = { Icon(HugeIcons.Copy01, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            copyPathToClipboard(context, path)
                                        },
                                    )
                                    if (!isHtml && !isUrlArtifact) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.rich_block_file_open_external)) },
                                            leadingIcon = { Icon(HugeIcons.Earth, contentDescription = null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                scope.launch {
                                                    openArtifactExternally(context, path, resolvedArtifact.mimeType)
                                                }
                                            },
                                        )
                                    }
                                }
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = stringResource(R.string.artifact_viewer_delete),
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            HugeIcons.Delete02,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        showDeleteConfirm = true
                                    },
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when {
                resolvedArtifact == null && !resolvedInitially -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }

                resolvedArtifact == null -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            imageVector = HugeIcons.File02,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(36.dp),
                        )
                        Text(
                            text = stringResource(R.string.artifact_viewer_not_found),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                isLoadingText -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = stringResource(R.string.artifact_viewer_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                isUrlArtifact -> {
                    ArtifactBuiltInBrowserBody(
                        url = normalizedUrl,
                        htmlContent = null,
                        onOpenDefaultBrowser = { runCatching { uriHandler.openUri(normalizedUrl) } },
                        onOpenFullscreenBrowser = {
                            navController.navigate(
                                Screen.WebView(
                                    url = normalizedUrl,
                                    title = resolvedArtifact.title,
                                    taskConversationId = resolvedArtifact.taskConversationId.toString(),
                                )
                            )
                        },
                    )
                }

                isHtml && !loadedText.isNullOrBlank() && !showSourceMode -> {
                    ArtifactBuiltInBrowserBody(
                        url = null,
                        htmlContent = loadedText.orEmpty(),
                        onOpenDefaultBrowser = { openHtmlInDefaultBrowser(resolvedArtifact, loadedText) },
                        onOpenFullscreenBrowser = { openInBuiltInBrowserPage(resolvedArtifact, loadedText.orEmpty()) },
                    )
                }

                isRikkaUi && !loadedText.isNullOrBlank() && !showSourceMode -> {
                    val rawUi = loadedText.orEmpty()
                    val useLegacyHtml = remember(rawUi) { RikkaUiFormatDetector.isLegacyHtmlWidget(rawUi) }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (resolvedArtifact.description.isNotBlank()) {
                            Text(
                                text = resolvedArtifact.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        }
                        if (useLegacyHtml) {
                            RikkaWidgetCard(
                                html = rawUi,
                                complete = true,
                                showFullscreenButton = false,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            RikkaUiView(
                                source = rawUi,
                                streaming = false,
                                allowMediaQueryNetwork = false,
                                onClickCitation = { url -> runCatching { uriHandler.openUri(url) } },
                                renderMarkdown = { md ->
                                    SelectionContainer {
                                        MarkdownBlock(
                                            content = md,
                                            style = MaterialTheme.typography.bodyMedium,
                                            onClickCitation = { url -> runCatching { uriHandler.openUri(url) } },
                                        )
                                    }
                                },
                                surfaceKey = "artifact_${resolvedArtifact.id}",
                                viewerId = resolvedArtifact.taskConversationId,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                }

                resolvedArtifact.type == ArtifactType.IMAGE -> {
                    val imgModel = resolveArtifactImageModel(resolvedArtifact.uriOrPath)
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerLow),
                            contentAlignment = Alignment.Center,
                        ) {
                            AsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(imgModel)
                                    .crossfade(true)
                                    .build(),
                                contentDescription = resolvedArtifact.title,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(8.dp),
                            )
                        }
                        if (resolvedArtifact.description.isNotBlank()) {
                            Text(
                                text = resolvedArtifact.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { showZoomImage = true },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.artifact_viewer_fullscreen_preview))
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        openArtifactExternally(
                                            context,
                                            resolvedArtifact.uriOrPath,
                                            resolvedArtifact.mimeType ?: "image/*",
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.rich_block_file_open_external))
                            }
                        }
                    }
                    if (showZoomImage && !resolvedArtifact.uriOrPath.isNullOrBlank()) {
                        ImagePreviewDialog(
                            images = listOf(resolvedArtifact.uriOrPath),
                            onDismissRequest = { showZoomImage = false },
                        )
                    }
                }

                !loadedText.isNullOrBlank() && isMarkdown && !showSourceMode -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (resolvedArtifact.description.isNotBlank()) {
                            Text(
                                text = resolvedArtifact.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        }
                        SelectionContainer {
                            MarkdownBlock(
                                content = loadedText.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                onClickCitation = { url -> runCatching { uriHandler.openUri(url) } },
                            )
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                }

                !loadedText.isNullOrBlank() -> {
                    ArtifactFullScreenCodeView(
                        code = loadedText.orEmpty(),
                        language = if (isHtml || isRikkaUi) "xml" else highlightLanguage,
                        wrapLines = wrapCodeLines,
                        description = resolvedArtifact.description,
                        onCopy = { copyTextToClipboard(context, loadedText.orEmpty()) },
                        onToggleWrap = { wrapCodeLines = !wrapCodeLines },
                    )
                }

                else -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            imageVector = resolvedArtifact.type.icon(),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(40.dp),
                        )
                        Text(
                            text = resolvedArtifact.title.ifBlank { resolvedArtifact.type.displayLabel() },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (resolvedArtifact.description.isNotBlank()) {
                            Text(
                                text = resolvedArtifact.description,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val path = resolvedArtifact.uriOrPath?.trim().orEmpty()
                        if (path.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Text(
                                    text = path,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                )
                            }
                        } else {
                            Text(
                                text = stringResource(R.string.artifact_viewer_file_unavailable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (path.isNotEmpty()) {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            openArtifactExternally(context, path, resolvedArtifact.mimeType)
                                        }
                                    },
                                ) {
                                    Text(stringResource(R.string.rich_block_file_open_external))
                                }
                                OutlinedButton(onClick = { copyPathToClipboard(context, path) }) {
                                    Text(stringResource(R.string.rich_block_file_copy_path))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDeleteConfirm && resolvedArtifact != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.drawer_delete_artifact_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.drawer_delete_artifact_message,
                        resolvedArtifact.title.ifBlank { resolvedArtifact.id },
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        scope.launch {
                            taskArtifactRepo.deleteById(resolvedArtifact)
                            Toast.makeText(
                                context,
                                context.getString(R.string.artifact_viewer_deleted),
                                Toast.LENGTH_SHORT,
                            ).show()
                            navController.popBackStack()
                        }
                    },
                ) {
                    Text(
                        text = stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun ArtifactBuiltInBrowserBody(
    url: String?,
    htmlContent: String?,
    onOpenDefaultBrowser: () -> Unit,
    onOpenFullscreenBrowser: () -> Unit,
) {
    val sandboxFlags = remember(htmlContent) {
        if (htmlContent != null) previewWebViewSandboxFlags() else null
    }
    val webViewState = if (htmlContent != null) {
        rememberWebViewState(
            data = htmlContent,
            baseUrl = WEB_VIEW_BASE_URL,
            mimeType = "text/html",
            sandbox = sandboxFlags,
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            },
        )
    } else {
        rememberWebViewState(
            url = url.orEmpty(),
            sandbox = null,
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            },
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onOpenDefaultBrowser,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(HugeIcons.Earth, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.artifact_viewer_open_in_default_browser),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                OutlinedButton(
                    onClick = onOpenFullscreenBrowser,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(HugeIcons.Eye, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.artifact_viewer_open_fullscreen_browser),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        WebView(
            state = webViewState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        )
    }
}

@Composable
private fun ArtifactFullScreenCodeView(
    code: String,
    language: String,
    wrapLines: Boolean,
    description: String,
    onCopy: () -> Unit,
    onToggleWrap: () -> Unit,
) {
    val darkMode = LocalDarkMode.current
    val palette = if (darkMode) AtomOneDarkPalette else AtomOneLightPalette
    val lines = remember(code) { code.lines() }
    val lineNumberWidth = remember(lines.size) { lines.size.toString().length.coerceAtLeast(2) }
    val vScroll = rememberScrollState()
    val hScroll = rememberScrollState()

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (language.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = language.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = "${lines.size} lines",
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onToggleWrap,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.artifact_viewer_toggle_wrap) + if (wrapLines) " ✓" else "",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                TextButton(
                    onClick = onCopy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Icon(HugeIcons.Copy01, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.copy),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
        if (description.isNotBlank()) {
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .verticalScroll(vScroll)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            if (wrapLines) {
                SelectionContainer {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        lines.forEachIndexed { idx, line ->
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = (idx + 1).toString().padStart(lineNumberWidth, ' '),
                                    fontSize = 12.5.sp,
                                    lineHeight = 19.sp,
                                    fontFamily = JetbrainsMono,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                    softWrap = false,
                                    modifier = Modifier.padding(end = 10.dp),
                                )
                                CodeHighlightText(
                                    code = line,
                                    language = language,
                                    fontSize = 12.5.sp,
                                    lineHeight = 19.sp,
                                    colors = palette,
                                    overflow = TextOverflow.Visible,
                                    softWrap = true,
                                    fontFamily = JetbrainsMono,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(hScroll),
                ) {
                    Column(modifier = Modifier.padding(end = 10.dp)) {
                        lines.forEachIndexed { idx, _ ->
                            Text(
                                text = (idx + 1).toString().padStart(lineNumberWidth, ' '),
                                fontSize = 12.5.sp,
                                lineHeight = 19.sp,
                                fontFamily = JetbrainsMono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                softWrap = false,
                            )
                        }
                    }
                    SelectionContainer {
                        CodeHighlightText(
                            code = code,
                            language = language,
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            colors = palette,
                            overflow = TextOverflow.Visible,
                            softWrap = false,
                            fontFamily = JetbrainsMono,
                        )
                    }
                }
            }
        }
    }
}

private fun copyTextToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("artifact", text))
    Toast.makeText(context, context.getString(R.string.artifact_viewer_content_copied), Toast.LENGTH_SHORT).show()
}
