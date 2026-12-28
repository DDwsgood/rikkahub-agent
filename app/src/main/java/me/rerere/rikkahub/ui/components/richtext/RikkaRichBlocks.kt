package me.rerere.rikkahub.ui.components.richtext

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import me.rerere.rikkahub.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.File02
import me.rerere.rikkahub.data.ai.net.guardedImageModel
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.files.DeliverableSourceGuard
import me.rerere.rikkahub.data.files.decodeBoundedUtf8
import me.rerere.rikkahub.data.files.readBoundedBytes
import me.rerere.rikkahub.data.files.WorkspacePublicExport
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.message.RikkaWidgetCard
import me.rerere.rikkahub.ui.components.rikkaui.MediaCallbackGeneration
import me.rerere.rikkahub.ui.components.rikkaui.MediaResolutionKind
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiChecker
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiFormatDetector
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiView
import me.rerere.rikkahub.ui.components.rikkaui.mediaFailureTransition
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.utils.openUrl
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.compose.koinInject
import org.koin.core.context.GlobalContext
import java.io.File

/**
 * Unified two-layer glassmorphic renderer for assistant messages:
 * mixes standard Markdown, Layer 1 native glassmorphic rich blocks (KPI, MediaCard,
 * Gallery, LinkCard, VideoCard, Badges, Citations), and Layer 2 sandboxed `rikka-ui` widgets.
 */
@Composable
internal fun RichMarkdownContent(
    content: String,
    loading: Boolean,
    allowMediaQueryNetwork: Boolean,
    onClickCitation: (String) -> Unit,
    surfaceKey: String? = null,
    modifier: Modifier = Modifier,
    renderMarkdown: @Composable (String) -> Unit,
) {
    val isDeclarative = remember(content) {
        RikkaUiFormatDetector.isDeclarativeRikkaUi(content)
    }
    if (isDeclarative) {
        RikkaUiView(
            source = content,
            streaming = loading,
            allowMediaQueryNetwork = allowMediaQueryNetwork,
            onClickCitation = onClickCitation,
            renderMarkdown = renderMarkdown,
            renderArtifact = { artifactId ->
                GlassArtifactCard(
                    artifactId = artifactId,
                    allowMediaQueryNetwork = allowMediaQueryNetwork,
                    onClickCitation = onClickCitation,
                    renderMarkdown = renderMarkdown,
                )
            },
            surfaceKey = surfaceKey,
            modifier = modifier,
        )
        return
    }

    LegacyRichContent(content, loading, allowMediaQueryNetwork, onClickCitation, surfaceKey, modifier, renderMarkdown)
}

@Composable
internal fun LegacyRichContent(
    content: String,
    loading: Boolean,
    allowMediaQueryNetwork: Boolean,
    onClickCitation: (String) -> Unit,
    surfaceKey: String? = null,
    modifier: Modifier = Modifier,
    renderMarkdown: @Composable (String) -> Unit,
) {
    val hasRichSyntax = remember(content) {
        content.contains("<citation", ignoreCase = true) || RichContentParser.hasRichBlocks(content)
    }
    if (!hasRichSyntax) {
        // Ordinary Markdown streams through the same render call site during loading and
        // completion; never parse or allocate a one-element block list per delta.
        if (content.isNotEmpty()) {
            renderMarkdown(content)
        }
        return
    }
    val blocks = remember(content, loading) {
        RichContentParser.parse(content, streaming = loading)
    }

    if (blocks.size == 1 && blocks[0] is RichBlock.Markdown) {
        renderMarkdown((blocks[0] as RichBlock.Markdown).text)
        return
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        blocks.forEachIndexed { idx, block ->
            when (block) {
                is RichBlock.Markdown -> renderMarkdown(block.text)
                is RichBlock.Widget -> {
                    if (RikkaUiFormatDetector.isLegacyHtmlWidget(block.html)) {
                        RikkaWidgetCard(
                            html = block.html,
                            complete = block.complete,
                        )
                    } else {
                        RikkaUiView(
                            source = block.html,
                            streaming = !block.complete,
                            allowMediaQueryNetwork = allowMediaQueryNetwork,
                            onClickCitation = onClickCitation,
                            renderMarkdown = renderMarkdown,
                            surfaceKey = surfaceKey?.let { "${it}_w$idx" },
                        )
                    }
                }
                is RichBlock.KpiGrid -> GlassKpiGrid(items = block.items)
                is RichBlock.MediaCard -> GlassMediaCard(
                    card = block,
                    allowNetwork = allowMediaQueryNetwork,
                    onClickCitation = onClickCitation,
                    renderMarkdown = renderMarkdown,
                )
                is RichBlock.Gallery -> GlassGallery(
                    photos = block.photos,
                    allowNetwork = allowMediaQueryNetwork,
                )
                is RichBlock.LinkCard -> GlassLinkCard(card = block)
                is RichBlock.VideoCard -> GlassVideoCard(card = block)
                is RichBlock.ArtifactRef -> GlassArtifactCard(
                    artifactId = block.id,
                    allowMediaQueryNetwork = allowMediaQueryNetwork,
                    onClickCitation = onClickCitation,
                    renderMarkdown = renderMarkdown,
                )
            }
        }
    }
}

@Composable
private fun glassSurfaceColor(dark: Boolean): Color =
    if (dark) Color.White.copy(alpha = 0.065f)
    else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f)

@Composable
private fun glassBorderColor(dark: Boolean): Color =
    if (dark) Color.White.copy(alpha = 0.13f)
    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)

@Composable
private fun glassSubSurfaceColor(dark: Boolean): Color =
    if (dark) Color.White.copy(alpha = 0.05f)
    else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f)

@Composable
private fun GlassKpiGrid(items: List<KpiItem>) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val rows = remember(items) { items.chunked(2) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        rows.forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pair.forEach { kpi ->
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(glassSurfaceColor(dark))
                            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(14.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        if (kpi.label.isNotEmpty()) {
                            Text(
                                text = kpi.label,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = kpi.value,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (kpi.sub.isNotEmpty()) {
                            Text(
                                text = kpi.sub,
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (pair.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
internal fun MediaCredit(item: MediaCandidate) {
    val context = LocalContext.current
    val page = publicImageUrl(item.page)
    val license = publicImageUrl(item.licenseUrl)
    val colors = MaterialTheme.colorScheme
    if (page != null) {
        Text(listOf(item.author, RichContentParser.extractDomain(page)).filter(String::isNotBlank).joinToString(" · "),
            Modifier.clickable { context.openUrl(page) }, color = colors.primary, fontSize = 12.sp)
    }
    if (item.license.isNotBlank()) Text(item.license,
        if (license != null) Modifier.clickable { context.openUrl(license) } else Modifier,
        color = if (license == null) colors.onSurfaceVariant else colors.primary, fontSize = 12.sp)
}

private data class LegacyImageUi(
    val model: String? = null,
    val item: MediaCandidate? = null,
    val loading: Boolean = false,
    val canRequest: Boolean = false,
    val retrying: Boolean = false,
    val onRequest: () -> Unit = {},
    val onError: () -> Unit = {},
)

@Composable
private fun rememberLegacyImage(src: String, query: String, ratio: String, allowNetwork: Boolean): LegacyImageUi {
    val context = LocalContext.current
    val directUrl = remember(src) {
        if (RikkaUiChecker.isBlockedUrl(src)) null else directImageUrl(src)
    }
    val requestKey = listOf(src, query, ratio, allowNetwork)
    val callbackGeneration = remember { MediaCallbackGeneration() }
    var attempt by remember(requestKey) { mutableIntStateOf(0) }
    var directFailed by remember(requestKey, attempt) { mutableStateOf(false) }
    var queryResult by remember(requestKey, attempt) { mutableStateOf<LoadedMedia?>(null) }
    var queryFinished by remember(requestKey) { mutableStateOf(false) }
    var queryImageFailed by remember(requestKey, attempt) { mutableStateOf(false) }
    var rejected by remember(requestKey, attempt) { mutableStateOf(emptySet<String>()) }
    var loading by remember(requestKey) { mutableStateOf(false) }
    val canNetwork = allowNetwork || attempt > 0
    val shouldResolveQuery = directUrl == null || directFailed
    LaunchedEffect(src, query, ratio, allowNetwork, attempt, directFailed, rejected) {
        if (!shouldResolveQuery) {
            queryResult = null
            queryFinished = false
            loading = false
            return@LaunchedEffect
        }
        if (query.isBlank()) {
            queryResult = null
            queryFinished = true
            loading = false
            return@LaunchedEffect
        }
        loading = true
        queryFinished = false
        queryImageFailed = false
        queryResult = null
        val result = MediaQueryResolver.resolve(context, MediaQuery(query, ratio = ratio), canNetwork, rejected)
        queryResult = result
        loading = false
        queryFinished = true
    }
    val directModel = directUrl?.takeIf { !directFailed }
    val queryModel = queryResult
        ?.takeUnless { queryImageFailed }
        ?.let { it.localUri.ifBlank { publicImageUrl(it.item.url).orEmpty() } }
        ?.takeIf { it.isNotBlank() }
    val model = directModel ?: queryModel
    val queryItemUrl = queryResult?.item?.url
    val item = if (directModel == null) queryResult?.item else null
    // Show the loading state immediately while the LaunchedEffect is about to resolve, so a
    // retry/load button never flashes for one frame on a static/auto request.
    val resolving = shouldResolveQuery && query.isNotBlank() && !queryFinished
    val effectiveLoading = loading || resolving
    val canRequest = model == null && !effectiveLoading && (directUrl != null || query.isNotBlank())
    val retrying = attempt > 0 || (directFailed && query.isBlank()) ||
        (allowNetwork && queryFinished && query.isNotBlank())
    val imageToken = remember(requestKey, attempt, model, shouldResolveQuery, queryFinished, queryImageFailed, directFailed) {
        callbackGeneration.next()
    }
    return LegacyImageUi(
        model = model,
        item = item,
        loading = effectiveLoading,
        canRequest = canRequest,
        retrying = retrying,
        onRequest = {
            // Enter the loading state in the same frame as attempt++ so retry never flashes a button.
            if (shouldResolveQuery && query.isNotBlank()) {
                loading = true
                queryFinished = false
            }
            attempt++
        },
        onError = error@{
            if (!callbackGeneration.isCurrent(imageToken)) return@error
            if (directModel != null) {
                if (!directFailed) directFailed = true
            } else if (queryModel != null) {
                val liveResult = queryResult
                if (liveResult == null || liveResult.item.url != queryItemUrl) return@error
                val transition = mediaFailureTransition(MediaResolutionKind.SEARCH, queryItemUrl, rejected)
                queryImageFailed = true
                queryResult = null
                rejected = transition.rejected
                loading = transition.pending
                queryFinished = !transition.pending
            }
        },
    )
}

@Composable
private fun LegacyImagePlaceholder(
    loading: Boolean,
    canRequest: Boolean,
    retrying: Boolean,
    onRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when {
            loading -> Text(
                text = stringResource(R.string.artifact_viewer_loading),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            canRequest -> TextButton(onClick = onRequest) {
                Text(stringResource(if (retrying) R.string.rikka_ui_quiz_retry else R.string.rikka_ui_load_image))
            }
        }
    }
}

@Composable
private fun GlassMediaCard(
    card: RichBlock.MediaCard,
    allowNetwork: Boolean,
    onClickCitation: (String) -> Unit,
    renderMarkdown: @Composable (String) -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val context = LocalContext.current
    val image = rememberLegacyImage(card.img, card.query, card.ratio, allowNetwork)
    val resolvedImg = image.model.orEmpty()
    val aspectRatio = mediaRatio(card.ratio.trim()) ?: image.item?.aspect?.coerceIn(.5f, 2f) ?: 4f / 3f
    val hasImage = resolvedImg.isNotEmpty()
    val isPortrait = aspectRatio < 0.9f
    val isHeroBanner = hasImage && !isPortrait && aspectRatio >= 1.5f
    val showFooterSource = card.source.isNotEmpty() &&
        !card.body.contains("citation,${card.source}", ignoreCase = true)

    val containerModifier = if (isHeroBanner) {
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glassSurfaceColor(dark))
            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(16.dp))
            .padding(12.dp)
    } else {
        // Borderless Cradle-style editorial flow on chat canvas for maximum text breathing room
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    }

    val showPlaceholder = !hasImage && (image.loading || image.canRequest)

    @Composable
    fun PlaceholderBox(modifier: Modifier) {
        Box(
            modifier = modifier
                .clip(RoundedCornerShape(12.dp))
                .background(glassSubSurfaceColor(dark))
                .border(0.75.dp, glassBorderColor(dark), RoundedCornerShape(12.dp)),
        ) {
            LegacyImagePlaceholder(
                loading = image.loading,
                canRequest = image.canRequest,
                retrying = image.retrying,
                onRequest = image.onRequest,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }

    Column(
        modifier = containerModifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (isHeroBanner) {
            // Wide 16:9 hero banner on top
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspectRatio)
                    .clip(RoundedCornerShape(12.dp))
                    .background(glassSubSurfaceColor(dark)),
            ) {
                ZoomableAsyncImage(
                    model = resolvedImg,
                    contentDescription = card.title.takeIf { it.isNotEmpty() },
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                    onError = image.onError,
                )
            }
            MediaCardTextColumn(
                card = card,
                dark = dark,
                showFooterSource = showFooterSource,
                onOpenHref = { if (card.href.isNotEmpty()) context.openUrl(card.href) },
                renderMarkdown = renderMarkdown,
            )
        } else {
            androidx.compose.foundation.layout.BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val hasSlot = hasImage || showPlaceholder
                val stackOnNarrow = hasSlot && maxWidth < 252.dp
                if (stackOnNarrow) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (hasImage) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(aspectRatio.coerceAtLeast(1.2f))
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(glassSubSurfaceColor(dark))
                                    .border(0.75.dp, glassBorderColor(dark), RoundedCornerShape(12.dp)),
                            ) {
                                AsyncImage(
                                    model = guardedImageModel(context, resolvedImg),
                                    contentDescription = card.title.takeIf { it.isNotEmpty() },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clickable {
                                            if (card.href.isNotEmpty()) context.openUrl(card.href)
                                        },
                                    contentScale = ContentScale.Fit,
                                    onState = { state ->
                                        if (state is AsyncImagePainter.State.Error) image.onError()
                                    },
                                )
                            }
                        } else if (showPlaceholder) {
                            PlaceholderBox(
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(aspectRatio.coerceAtLeast(1.2f)),
                            )
                        }
                        MediaCardTextColumn(
                            card = card,
                            dark = dark,
                            showFooterSource = showFooterSource,
                            onOpenHref = { if (card.href.isNotEmpty()) context.openUrl(card.href) },
                            renderMarkdown = renderMarkdown,
                        )
                    }
                } else {
                    // Cradle-style left-image + right-text editorial row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        if (hasImage) {
                            val imgWidth = if (isPortrait) 118.dp else 120.dp
                            Box(
                                modifier = Modifier
                                    .width(imgWidth)
                                    .aspectRatio(aspectRatio)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(glassSubSurfaceColor(dark))
                                    .border(0.75.dp, glassBorderColor(dark), RoundedCornerShape(12.dp)),
                            ) {
                                AsyncImage(
                                    model = guardedImageModel(context, resolvedImg),
                                    contentDescription = card.title.takeIf { it.isNotEmpty() },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clickable {
                                            if (card.href.isNotEmpty()) context.openUrl(card.href)
                                        },
                                    contentScale = ContentScale.Fit,
                                    onState = { state ->
                                        if (state is AsyncImagePainter.State.Error) image.onError()
                                    },
                                )
                            }
                        } else if (showPlaceholder) {
                            val imgWidth = if (isPortrait) 118.dp else 120.dp
                            PlaceholderBox(
                                Modifier
                                    .width(imgWidth)
                                    .aspectRatio(aspectRatio),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            MediaCardTextColumn(
                                card = card,
                                dark = dark,
                                showFooterSource = showFooterSource,
                                onOpenHref = { if (card.href.isNotEmpty()) context.openUrl(card.href) },
                                renderMarkdown = renderMarkdown,
                            )
                        }
                    }
                }
            }
        }
        image.item?.let { MediaCredit(it) }
    }
}

@Composable
private fun MediaCardTextColumn(
    card: RichBlock.MediaCard,
    dark: Boolean,
    showFooterSource: Boolean,
    onOpenHref: () -> Unit,
    renderMarkdown: @Composable (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (card.title.isNotEmpty()) {
            val hasLink = card.href.isNotEmpty()
            val underlineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (dark) 0.48f else 0.42f)
            val titleModifier = if (hasLink) {
                Modifier
                    .clickable(onClick = onOpenHref)
                    .drawBehind {
                        val y = size.height + 1.dp.toPx()
                        drawLine(
                            color = underlineColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()), 0f),
                        )
                    }
                    .padding(bottom = 2.dp)
            } else {
                Modifier
            }
            Text(
                text = card.title,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = titleModifier,
            )
        }
        if (card.subtitle.isNotEmpty()) {
            Text(
                text = card.subtitle,
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (card.body.isNotEmpty()) {
            renderMarkdown(card.body)
        }
        if (showFooterSource) {
            Spacer(modifier = Modifier.height(2.dp))
            GlassSourcePill(
                domain = card.source,
                url = card.href.ifEmpty { "https://${card.source}" },
                dark = dark,
                onClick = onOpenHref,
            )
        }
    }
}

@Composable
private fun GlassGallery(
    photos: List<GalleryPhoto>,
    allowNetwork: Boolean,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(photos) { photo ->
            val image = rememberLegacyImage(photo.src, photo.query, "4:3", allowNetwork)
            val resolvedSrc = image.model.orEmpty()
            if (resolvedSrc.isEmpty() && !image.loading && !image.canRequest) return@items
            Column(
                modifier = Modifier
                    .width(210.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(glassSurfaceColor(dark))
                    .border(1.dp, glassBorderColor(dark), RoundedCornerShape(14.dp)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(4f / 3f)
                        .background(glassSubSurfaceColor(dark)),
                ) {
                    if (resolvedSrc.isNotEmpty()) {
                        ZoomableAsyncImage(
                            model = resolvedSrc,
                            contentDescription = photo.caption.takeIf { it.isNotEmpty() },
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                            onError = image.onError,
                        )
                    } else {
                        LegacyImagePlaceholder(
                            loading = image.loading,
                            canRequest = image.canRequest,
                            retrying = image.retrying,
                            onRequest = image.onRequest,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                image.item?.let { MediaCredit(it) }
                if (photo.caption.isNotEmpty() || photo.source.isNotEmpty()) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (photo.caption.isNotEmpty()) {
                            Text(
                                text = photo.caption,
                                fontSize = 12.5.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (photo.source.isNotEmpty()) {
                            Text(
                                text = photo.source,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GlassLinkCard(card: RichBlock.LinkCard) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val context = LocalContext.current
    val domain = remember(card.url) { RichContentParser.extractDomain(card.url) }
    var thumbFailed by remember(card.img) { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(glassSurfaceColor(dark))
            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(14.dp))
            .clickable { context.openUrl(card.url) }
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Favicon(url = card.url, modifier = Modifier.size(16.dp))
                Text(
                    text = domain.ifEmpty { card.url },
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = card.title,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (card.desc.isNotEmpty()) {
                Text(
                    text = card.desc,
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (card.img.isNotEmpty() && !thumbFailed) {
            AsyncImage(
                model = guardedImageModel(context, card.img),
                contentDescription = card.title,
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(glassSubSurfaceColor(dark)),
                contentScale = ContentScale.Crop,
                onState = { if (it is AsyncImagePainter.State.Error) thumbFailed = true },
            )
        }
    }
}

@Composable
private fun GlassVideoCard(card: RichBlock.VideoCard) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val context = LocalContext.current
    var thumbFailed by remember(card.thumb) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glassSurfaceColor(dark))
            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(16.dp))
            .clickable { context.openUrl(card.url) },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(
                    Brush.linearGradient(
                        listOf(
                            Color(0xFF13263E),
                            Color(0xFF1B2340),
                        )
                    )
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (card.thumb.isNotEmpty() && !thumbFailed) {
                AsyncImage(
                    model = guardedImageModel(context, card.thumb),
                    contentDescription = card.title,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    onState = { if (it is AsyncImagePainter.State.Error) thumbFailed = true },
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.22f)),
            )
            Box(
                modifier = Modifier
                    .size(50.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.52f))
                    .border(1.5.dp, Color.White.copy(alpha = 0.55f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(18.dp)) {
                    val path = Path().apply {
                        moveTo(size.width * 0.25f, size.height * 0.12f)
                        lineTo(size.width * 0.88f, size.height * 0.5f)
                        lineTo(size.width * 0.25f, size.height * 0.88f)
                        close()
                    }
                    drawPath(path, color = Color.White)
                }
            }
            if (card.source.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = card.source,
                        fontSize = 11.sp,
                        color = Color.White,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = card.title,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = RichContentParser.extractDomain(card.url).ifEmpty { card.source },
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun GlassSourcePill(
    domain: String,
    url: String,
    dark: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                if (dark) Color.White.copy(alpha = 0.08f)
                else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f)
            )
            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Favicon(url = url, modifier = Modifier.size(13.dp))
        Text(
            text = domain,
            fontSize = 11.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GlassArtifactCard(
    artifactId: String,
    allowMediaQueryNetwork: Boolean = false,
    onClickCitation: (String) -> Unit = {},
    renderMarkdown: @Composable (String) -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val canInjectRepo = remember {
        runCatching { GlobalContext.getOrNull()?.get<TaskArtifactRepository>() != null }.getOrDefault(false)
    }
    val artifactRepo: TaskArtifactRepository? = if (canInjectRepo) koinInject() else null
    val artifactFlow = remember(artifactRepo, artifactId) {
        artifactRepo?.observeById(artifactId) ?: flowOf(null)
    }
    val artifact by artifactFlow.collectAsStateWithLifecycle(initialValue = null)

    val resolved = artifact
    if (resolved == null) {
        GlassArtifactFallbackPill(artifactId = artifactId, dark = dark)
        return
    }

    when (resolved.type) {
        ArtifactType.RIKKA_UI -> GlassRikkaUiArtifactCard(
            artifact = resolved,
            dark = dark,
            allowMediaQueryNetwork = allowMediaQueryNetwork,
            onClickCitation = onClickCitation,
            renderMarkdown = renderMarkdown,
        )
        ArtifactType.IMAGE -> GlassImageArtifactCard(artifact = resolved, dark = dark)
        ArtifactType.VIDEO -> GlassVideoArtifactCard(artifact = resolved, dark = dark)
        ArtifactType.URL -> {
            val normalizedUrl = RichContentParser.normalizeExternalUrl(resolved.uriOrPath ?: resolved.content)
            if (normalizedUrl.isNotEmpty()) {
                GlassLinkCard(
                    card = RichBlock.LinkCard(
                        url = normalizedUrl,
                        title = resolved.title.ifBlank { RichContentParser.extractDomain(normalizedUrl) },
                        desc = resolved.description,
                        img = "",
                    ),
                )
            } else {
                GlassTextOrFileArtifactCard(
                    artifact = resolved,
                    dark = dark,
                    renderMarkdown = renderMarkdown,
                )
            }
        }

        ArtifactType.TEXT, ArtifactType.FILE -> GlassTextOrFileArtifactCard(
            artifact = resolved,
            dark = dark,
            renderMarkdown = renderMarkdown,
        )
    }
}

@Composable
private fun GlassArtifactFallbackPill(
    artifactId: String,
    dark: Boolean,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(glassSubSurfaceColor(dark))
            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.rich_block_artifact_id, artifactId),
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GlassRikkaUiArtifactCard(
    artifact: TaskArtifact,
    dark: Boolean,
    allowMediaQueryNetwork: Boolean,
    onClickCitation: (String) -> Unit,
    renderMarkdown: @Composable (String) -> Unit,
) {
    val body = artifact.content.orEmpty()
    val useLegacyHtml = remember(body, artifact.mimeType) {
        artifact.mimeType.equals("text/html", ignoreCase = true) ||
            RikkaUiFormatDetector.isLegacyHtmlWidget(body)
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (artifact.title.isNotBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(glassSurfaceColor(dark))
                    .border(1.dp, glassBorderColor(dark), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = artifact.title,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "UI",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(glassSubSurfaceColor(dark))
                            .border(0.75.dp, glassBorderColor(dark), RoundedCornerShape(999.dp))
                            .padding(horizontal = 7.dp, vertical = 1.dp),
                    )
                }
                if (artifact.description.isNotBlank()) {
                    Text(
                        text = artifact.description,
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (useLegacyHtml) {
            RikkaWidgetCard(
                html = body,
                complete = true,
            )
        } else {
            RikkaUiView(
                source = body,
                streaming = false,
                allowMediaQueryNetwork = allowMediaQueryNetwork,
                onClickCitation = onClickCitation,
                renderMarkdown = renderMarkdown,
                surfaceKey = "artifact_${artifact.id}",
            )
        }
    }
}

@Composable
private fun GlassImageArtifactCard(
    artifact: TaskArtifact,
    dark: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val model = remember(artifact.uriOrPath) { resolveArtifactImageModel(artifact.uriOrPath) }
    var imageFailed by remember(artifact.uriOrPath) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glassSurfaceColor(dark))
            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(16.dp)),
    ) {
        if (model != null && !imageFailed) {
            AsyncImage(
                model = guardedImageModel(context, model),
                contentDescription = artifact.title.ifBlank { artifact.id },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 320.dp)
                    .background(glassSubSurfaceColor(dark))
                    .clickable {
                        scope.launch {
                            openArtifactExternally(context, artifact.uriOrPath, artifact.mimeType ?: "image/*")
                        }
                    },
                contentScale = ContentScale.Fit,
                onState = { if (it is AsyncImagePainter.State.Error) imageFailed = true },
            )
        }
        if (artifact.title.isNotBlank() || artifact.description.isNotBlank() || imageFailed) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (artifact.title.isNotBlank()) {
                    Text(
                        text = artifact.title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (artifact.description.isNotBlank()) {
                    Text(
                        text = artifact.description,
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val uriOrPath = artifact.uriOrPath
                if ((imageFailed || model == null) && !uriOrPath.isNullOrBlank()) {
                    Text(
                        text = uriOrPath,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun GlassVideoArtifactCard(
    artifact: TaskArtifact,
    dark: Boolean,
) {
    val normalizedWebUrl = remember(artifact.uriOrPath) {
        RichContentParser.normalizeExternalUrl(artifact.uriOrPath)
    }
    if (normalizedWebUrl.isNotEmpty()) {
        GlassVideoCard(
            card = RichBlock.VideoCard(
                url = normalizedWebUrl,
                title = artifact.title.ifBlank { RichContentParser.extractDomain(normalizedWebUrl) },
                source = RichContentParser.extractDomain(normalizedWebUrl).ifEmpty { "Video" },
                thumb = RichContentParser.resolveVideoThumb(normalizedWebUrl, null),
            ),
        )
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glassSurfaceColor(dark))
            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(16.dp))
            .clickable(enabled = !artifact.uriOrPath.isNullOrBlank()) {
                scope.launch {
                    openArtifactExternally(context, artifact.uriOrPath, artifact.mimeType ?: "video/*")
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(
                    Brush.linearGradient(
                        listOf(
                            Color(0xFF13263E),
                            Color(0xFF1B2340),
                        ),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(50.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.52f))
                    .border(1.5.dp, Color.White.copy(alpha = 0.55f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(18.dp)) {
                    val path = Path().apply {
                        moveTo(size.width * 0.25f, size.height * 0.12f)
                        lineTo(size.width * 0.88f, size.height * 0.5f)
                        lineTo(size.width * 0.25f, size.height * 0.88f)
                        close()
                    }
                    drawPath(path, color = Color.White)
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = "VIDEO",
                    fontSize = 11.sp,
                    color = Color.White,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = artifact.title.ifBlank { stringResource(R.string.rich_block_artifact_id, artifact.id) },
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (artifact.description.isNotBlank()) {
                Text(
                    text = artifact.description,
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val uriOrPath = artifact.uriOrPath
            if (!uriOrPath.isNullOrBlank()) {
                Text(
                    text = uriOrPath,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun GlassTextOrFileArtifactCard(
    artifact: TaskArtifact,
    dark: Boolean,
    renderMarkdown: @Composable (String) -> Unit,
) {
    val navController = me.rerere.rikkahub.ui.context.LocalNavController.current
    var expanded by remember(artifact.id) { mutableStateOf(false) }
    val hasContent = !artifact.content.isNullOrBlank()
    val path = artifact.uriOrPath?.trim().orEmpty()

    fun openFullScreenViewer() {
        navController.navigate(me.rerere.rikkahub.Screen.ArtifactViewer(artifactId = artifact.id))
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(glassSurfaceColor(dark))
            .border(1.dp, glassBorderColor(dark), RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = hasContent || path.isNotEmpty()) {
                    if (hasContent && artifact.type == ArtifactType.TEXT) {
                        expanded = !expanded
                    } else {
                        openFullScreenViewer()
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = HugeIcons.File02,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = artifact.title.ifBlank { stringResource(R.string.rich_block_artifact_id, artifact.id) },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (artifact.description.isNotBlank()) {
                    Text(
                        text = artifact.description,
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (expanded) 4 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (hasContent && artifact.type == ArtifactType.TEXT) {
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                TextButton(
                    onClick = { openFullScreenViewer() },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.artifact_viewer_fullscreen_preview),
                        fontSize = 12.sp,
                    )
                }
            }
        }

        if (path.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(glassSubSurfaceColor(dark))
                    .border(0.75.dp, glassBorderColor(dark), RoundedCornerShape(8.dp))
                    .clickable { openFullScreenViewer() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = path,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        AnimatedVisibility(visible = expanded && hasContent) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HorizontalDivider(color = glassBorderColor(dark))
                renderMarkdown(artifact.content.orEmpty())
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { openFullScreenViewer() }) {
                        Text(
                            text = stringResource(R.string.artifact_viewer_fullscreen_preview),
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

private const val MAX_INAPP_TEXT_PREVIEW_BYTES = 512 * 1024L

private val TEXT_PREVIEW_EXTENSIONS = setOf(
    "txt", "md", "markdown", "json", "jsonl", "csv", "tsv", "xml", "yaml", "yml", "toml",
    "ini", "conf", "cfg", "properties", "log", "diff", "patch", "sh", "bash", "zsh",
    "py", "kt", "kts", "java", "js", "mjs", "cjs", "ts", "tsx", "jsx", "html", "htm",
    "css", "scss", "sql", "c", "h", "cpp", "hpp", "cc", "rs", "go", "rb", "php", "lua",
    "r", "swift", "dart", "gradle", "dockerfile", "makefile", "gitignore",
)

internal fun isPreviewableTextTarget(path: String, mimeType: String?): Boolean {
    val mime = mimeType?.trim()?.lowercase().orEmpty()
    if (mime.startsWith("text/") || mime == "application/json" || mime == "application/xml") return true
    val fileName = path.substringAfterLast('/').lowercase()
    if (fileName == "dockerfile" || fileName == "makefile" || fileName == "readme") return true
    val ext = fileName.substringAfterLast('.', "")
    return ext in TEXT_PREVIEW_EXTENSIONS
}

internal fun isRootfsVirtualPath(raw: String): Boolean {
    val norm = runCatching { WorkspacePublicExport.normalizeRootfsPath(raw) }.getOrNull() ?: return false
    return norm == "/workspace" || norm.startsWith("/workspace/") || norm == "/tmp" || norm.startsWith("/tmp/")
}

internal suspend fun resolveDefaultWorkspaceId(): String? {
    val koin = GlobalContext.getOrNull() ?: return null
    val wsRepo = runCatching { koin.get<WorkspaceRepository>() }.getOrNull() ?: return null
    val configuredId = runCatching {
        koin.get<SettingsStore>().settingsFlow.value
            .getAssistantById(DEFAULT_ASSISTANT_ID)
            ?.workspaceId
            ?.toString()
    }.getOrNull()
    if (!configuredId.isNullOrBlank() && wsRepo.getById(configuredId) != null) {
        return configuredId
    }
    val all = runCatching { wsRepo.getAll() }.getOrDefault(emptyList())
    return all.firstOrNull { it.shellStatus == WorkspaceShellStatus.READY.name }?.id
        ?: all.firstOrNull()?.id
}

internal suspend fun tryReadArtifactTextForInAppPreview(
    context: Context,
    rawPath: String,
    mimeType: String?,
): String? = withContext(Dispatchers.IO) {
    val raw = rawPath.trim()
    if (raw.isEmpty() || RichContentParser.normalizeExternalUrl(raw).isNotEmpty()) return@withContext null
    if (!isPreviewableTextTarget(raw, mimeType)) return@withContext null

    val (bytes, truncated) = runCatching {
        when {
            isRootfsVirtualPath(raw) -> {
                val koin = GlobalContext.getOrNull() ?: return@runCatching null
                val wsRepo = koin.get<WorkspaceRepository>()
                val wsId = resolveDefaultWorkspaceId() ?: return@runCatching null
                wsRepo.readRootfsBytes(wsId, raw, MAX_INAPP_TEXT_PREVIEW_BYTES) to false
            }
            raw.startsWith("content://", ignoreCase = true) -> {
                context.contentResolver.openInputStream(raw.toUri())?.use { input ->
                    readBoundedBytes(input, MAX_INAPP_TEXT_PREVIEW_BYTES.toInt())
                }
            }
            else -> {
                val file = if (raw.startsWith("file://", ignoreCase = true)) {
                    raw.toUri().path?.let(::File)
                } else {
                    File(raw)
                } ?: return@runCatching null
                val publicSource = DeliverableSourceGuard.resolvePublicStorageSource(file.path)
                val stream = if (publicSource != null) {
                    DeliverableSourceGuard.openTrustedFileNoFollow(publicSource.first, publicSource.second, file.path)
                } else {
                    if (!file.isFile) return@runCatching null
                    file.inputStream()
                }
                stream.use { readBoundedBytes(it, MAX_INAPP_TEXT_PREVIEW_BYTES.toInt()) }
            }
        }
    }.getOrNull() ?: return@withContext null

    if (bytes.isEmpty() || bytes.any { it == 0.toByte() }) return@withContext null
    val text = decodeBoundedUtf8(bytes, truncated) ?: return@withContext null
    if (truncated) "$text\n\n[… ${MAX_INAPP_TEXT_PREVIEW_BYTES / 1024} KiB …]" else text
}

internal fun copyPathToClipboard(context: Context, path: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("path", path))
    Toast.makeText(context, context.getString(R.string.rich_block_file_path_copied), Toast.LENGTH_SHORT).show()
}

internal fun resolveArtifactImageModel(uriOrPath: String?): Any? {
    val raw = uriOrPath?.trim().orEmpty()
    if (raw.isEmpty()) return null
    return if (raw.startsWith("/")) File(raw) else raw
}

internal suspend fun openArtifactExternally(
    context: Context,
    uriOrPath: String?,
    mimeType: String?,
) {
    val raw = uriOrPath?.trim().orEmpty()
    if (raw.isEmpty()) return
    val normalizedWeb = RichContentParser.normalizeExternalUrl(raw)
    if (normalizedWeb.isNotEmpty()) {
        context.openUrl(normalizedWeb)
        return
    }

    val opened = runCatching {
        when {
            raw.startsWith("content://", ignoreCase = true) -> {
                val uri = raw.toUri()
                val mime = mimeType?.takeIf { it.isNotBlank() }
                    ?: context.contentResolver.getType(uri)
                    ?: "*/*"
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(
                    Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            }

            isRootfsVirtualPath(raw) -> {
                val koin = GlobalContext.getOrNull() ?: return@runCatching false
                val wsRepo = koin.get<WorkspaceRepository>()
                val wsId = resolveDefaultWorkspaceId() ?: return@runCatching false
                val normalized = WorkspacePublicExport.normalizeRootfsPath(raw)
                val fileName = normalized.substringAfterLast('/').ifBlank { "file.bin" }
                val staged = WorkspacePublicExport.stageToRestrictedShareCacheSuspend(
                    context = context,
                    fileName = fileName,
                ) { out ->
                    wsRepo.exportRootfsFile(wsId, normalized, out)
                }
                WorkspacePublicExport.openCachedFileExternally(
                    context = context,
                    file = staged,
                    mimeOverride = mimeType?.takeIf { it.isNotBlank() },
                )
            }

            else -> {
                val hostPath = if (raw.startsWith("file://", ignoreCase = true)) {
                    raw.toUri().path ?: return@runCatching false
                } else {
                    raw
                }
                val publicSrc = DeliverableSourceGuard.resolvePublicStorageSource(hostPath)
                if (publicSrc == null) {
                    val directFile = File(hostPath)
                    if (!directFile.isFile) return@runCatching false
                    WorkspacePublicExport.openCachedFileExternally(
                        context = context,
                        file = directFile,
                        mimeOverride = mimeType?.takeIf { it.isNotBlank() },
                    )
                } else {
                    // Grant access only to a bounded copy, never to the public storage tree.
                    val staged = WorkspacePublicExport.stageToRestrictedShareCacheSuspend(
                        context = context,
                        fileName = publicSrc.second.substringAfterLast('/').ifBlank { "file.bin" },
                    ) { out ->
                        DeliverableSourceGuard.openTrustedFileNoFollow(publicSrc.first, publicSrc.second, hostPath).use { input ->
                            WorkspacePublicExport.copyBoundedCancellable(
                                input = input,
                                output = out,
                                maxBytes = WorkspacePublicExport.DEFAULT_STAGE_MAX_BYTES,
                            )
                        }
                    }
                    WorkspacePublicExport.openCachedFileExternally(
                        context = context,
                        file = staged,
                        mimeOverride = mimeType?.takeIf { it.isNotBlank() },
                    )
                }
            }
        }
    }.getOrDefault(false)

    if (!opened) {
        withContext(Dispatchers.Main) {
            Toast.makeText(
                context,
                context.getString(R.string.rich_block_file_open_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
}
