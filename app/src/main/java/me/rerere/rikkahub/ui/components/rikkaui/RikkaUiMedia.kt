package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.*

internal val LocalMediaReferences = compositionLocalOf<Map<String, MediaCandidate>> { emptyMap() }

internal fun mediaSideBySide(widthDp: Float, fontScale: Float, aspect: Float?, layout: String): Boolean {
    val available = widthDp / fontScale.coerceAtLeast(1f)
    return when {
        layout == "stack" || available < 300 -> false
        layout == "side" -> true
        aspect == null -> false
        aspect < .95f -> true
        aspect <= 1.2f -> available >= 400
        else -> available >= 600
    }
}

// Avoid sending values from clocks, inputs, artifacts or timers to external hosts automatically.
internal fun staticMediaRequest(node: RikkaNode.ElementNode): Boolean = node.attrs.none { attr ->
    val name = attr.name.removePrefix("bind:")
    name == "..." || (name in setOf("src", "query", "kind", "context", "entity", "canonical", "language", "ratio", "ref") &&
        attr.value !is RikkaAttrValue.Static && (attr.value as? RikkaAttrValue.ExprVal)?.expr !is RikkaExpr.Literal)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RenderMedia(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val context = LocalContext.current
    fun field(key: String) = props[key]?.toString()?.trim().orEmpty().take(160)
    val ratio = field("ratio").ifEmpty { "auto" }
    val search = if (node.name == "SearchImage") MediaQuery(
        field("query"), field("kind").ifBlank { "auto" }, field("context"), ratio,
        field("entity"), field("canonical"), field("language"),
    ) else null
    val canSearch = search != null && search.query.isNotBlank()
    val hasRef = search == null && "ref" in props
    val refCandidate = if (hasRef) ctx.media[field("ref")] else null
    val rawSrc = props["src"]?.toString()
    // Direct image URLs keep the legacy streaming display path (large files, SVG, octet-stream,
    // HTTP fallback) instead of the search-candidate download validator. Network fetches still
    // use the egress-guarded Coil client.
    val directUrl = if (search == null && !hasRef) {
        if (RikkaUiChecker.isBlockedUrl(rawSrc)) null else directImageUrl(rawSrc)
    } else null
    val direct = if (search != null) null else refCandidate ?: directUrl?.let { MediaCandidate(it) }
    val alt = field("alt").ifBlank { search?.query ?: direct?.title.orEmpty() }
    val caption = props["caption"]?.toString().orEmpty()
    val ready = node.closed && (canSearch || refCandidate != null || directUrl != null)
    val fixed = staticMediaRequest(node)
    val auto = when {
        !ready -> false
        search != null -> ctx.allowMediaNetwork && fixed
        refCandidate != null -> ctx.allowMediaNetwork && fixed
        directUrl != null -> fixed
        else -> false
    }
    var attempt by remember(search, directUrl, refCandidate?.url, ctx.allowMediaNetwork) { mutableIntStateOf(0) }
    val online = auto || attempt > 0
    var rejected by remember(search, directUrl, refCandidate?.url, attempt) { mutableStateOf(emptySet<String>()) }
    var loaded by remember(search, directUrl, refCandidate?.url, attempt) { mutableStateOf<LoadedMedia?>(null) }
    var directFailed by remember(directUrl, attempt) { mutableStateOf(false) }
    var pending by remember(search, directUrl, refCandidate?.url, attempt) {
        mutableStateOf(ready && (search != null || refCandidate != null))
    }
    var aspect by remember(search, directUrl, refCandidate?.url) { mutableStateOf(direct?.aspect) }
    var source by remember(search, directUrl, refCandidate?.url) { mutableStateOf(direct) }
    LaunchedEffect(ctx.mediaOwner, search, directUrl, refCandidate?.url, ready, online, attempt, rejected) {
        if (!ready) {
            pending = false
            loaded = null
            return@LaunchedEffect
        }
        when {
            search != null -> {
                pending = true
                loaded = MediaQueryResolver.resolve(context, search, online, rejected, ctx.mediaOwner) {
                    aspect = it.aspect
                    source = it
                }
                loaded?.item?.aspect?.let { aspect = it }
                pending = false
            }
            refCandidate != null -> {
                if (refCandidate.url in rejected) {
                    loaded = null
                    pending = false
                    return@LaunchedEffect
                }
                pending = true
                loaded = MediaQueryResolver.load(context, refCandidate, online)
                loaded?.item?.aspect?.let { aspect = it }
                source = loaded?.item ?: refCandidate
                pending = false
            }
            else -> {
                pending = false
                loaded = null
                source = direct
                aspect = direct?.aspect
            }
        }
    }
    val palette = ctx.palette
    val scale = LocalDensity.current.fontScale
    val frameRatio = mediaRatio(ratio) ?: aspect ?: 4f / 3
    val loadedModel = loaded?.let { media ->
        media.localUri.ifBlank { publicImageUrl(media.item.url).orEmpty() }
    }.orEmpty()
    val directModel = directUrl?.takeIf { online && !directFailed }.orEmpty()
    val displayModel = when {
        search != null -> loadedModel
        refCandidate != null -> loadedModel
        else -> directModel
    }
    val isPending = pending
    val showAction = ready && !isPending && displayModel.isEmpty() &&
        (search != null || refCandidate != null || directUrl != null)
    BoxWithConstraints(Modifier.fillBlockWidth(ctx)) {
        val width = if (constraints.hasBoundedWidth) maxWidth else 320.dp
        val side = node.children.isNotEmpty() && mediaSideBySide(width.value, scale, aspect, field("layout"))
        val imageWidth = if (side) width * .38f else width
        FlowRow(Modifier.width(width), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.width(imageWidth), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val height = (imageWidth / frameRatio).coerceIn(64.dp, 320.dp)
                Box(Modifier.fillMaxWidth().then(if (displayModel.isNotEmpty() || isPending) Modifier.height(height) else Modifier.heightIn(min = 56.dp))
                    .clip(RoundedCornerShape(12.dp)).background(palette.muted.copy(alpha = .45f)),
                    contentAlignment = Alignment.Center) {
                    when {
                        displayModel.isNotEmpty() -> key(displayModel, attempt) {
                            ZoomableAsyncImage(displayModel, alt, Modifier.fillMaxSize(),
                                contentScale = if (props["fit"] == "cover") ContentScale.Crop else ContentScale.Fit,
                                onError = {
                                    val current = loaded
                                    if (current != null) {
                                        if (current.item.url !in rejected) rejected = rejected + current.item.url
                                        loaded = null
                                    } else if (directUrl != null) {
                                        directFailed = true
                                    }
                                })
                        }
                        isPending -> Text(stringResource(R.string.artifact_viewer_loading), fontSize = 12.sp, color = palette.mutedForeground)
                        else -> Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(alt.ifBlank { stringResource(R.string.rikka_ui_image_unavailable) },
                                color = palette.mutedForeground, fontSize = 13.sp)
                            if (showAction) {
                                Text(if (online) stringResource(R.string.rikka_ui_quiz_retry) else stringResource(R.string.rikka_ui_load_image),
                                    Modifier.clickable { attempt++ }.padding(10.dp), color = palette.accent, fontSize = 13.sp)
                            }
                        }
                    }
                }
                if (caption.isNotEmpty()) InlineMathText(text = caption, fontSize = 12.sp, color = palette.mutedForeground)
                if (!isPending) (loaded?.item ?: source)?.let { MediaCredit(it) }
            }
            if (node.children.isNotEmpty()) {
                Column(Modifier.width(if (side) width - imageWidth - 13.dp else width),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    RenderBlockSequence(node.children, ctx.copy(inRow = false))
                }
            }
        }
    }
}
