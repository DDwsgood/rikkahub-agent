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
    if (!available.isFinite() || available <= 0f) return false
    val safeAspect = aspect?.takeIf { it.isFinite() && it > 0f }
    return when {
        layout == "stack" || available < 300 -> false
        layout == "side" -> true
        safeAspect == null -> false
        safeAspect < .95f -> true
        safeAspect <= 1.2f -> available >= 400
        else -> available >= 600
    }
}

private fun isStaticMediaAttr(value: RikkaAttrValue): Boolean = when (value) {
    is RikkaAttrValue.Static -> true
    is RikkaAttrValue.TemplateVal -> value.parts.none { it is TemplatePart.Dyn }
    is RikkaAttrValue.ExprVal -> when (val expr = value.expr) {
        is RikkaExpr.Literal -> true
        is RikkaExpr.TemplateStr -> expr.exprs.isEmpty()
        is RikkaExpr.Unary -> expr.op in setOf("+", "-") && expr.arg is RikkaExpr.Literal
        else -> false
    }
}

/** Monotonic callback token; never resets across retries or request changes. */
internal class MediaCallbackGeneration {
    private var currentToken = 0L
    fun next(): Long {
        currentToken += 1
        return currentToken
    }
    fun isCurrent(token: Long): Boolean = token == currentToken
    val current: Long get() = currentToken
}

internal enum class MediaResolutionKind { SEARCH, REF, DIRECT }

internal data class MediaFailureTransition(
    val rejected: Set<String>,
    val clearLoaded: Boolean,
    val pending: Boolean,
    val directFailed: Boolean,
)

/**
 * Pure image-error transition shared by native and legacy media cards. A search failure enters
 * loading only when the rejected URL is new and will actually trigger another resolution pass;
 * otherwise it settles on the error action instead of getting stuck loading forever.
 */
internal fun mediaFailureTransition(
    kind: MediaResolutionKind,
    failedLoadedUrl: String?,
    rejected: Set<String>,
): MediaFailureTransition {
    if (kind == MediaResolutionKind.DIRECT) {
        return MediaFailureTransition(rejected = rejected, clearLoaded = false, pending = false, directFailed = true)
    }
    if (failedLoadedUrl.isNullOrBlank()) {
        return MediaFailureTransition(rejected = rejected, clearLoaded = true, pending = false, directFailed = false)
    }
    val isNew = failedLoadedUrl !in rejected
    val next = if (isNew) rejected + failedLoadedUrl else rejected
    return MediaFailureTransition(
        rejected = next,
        clearLoaded = true,
        pending = kind == MediaResolutionKind.SEARCH && isNew,
        directFailed = false,
    )
}

// Avoid sending values from clocks, inputs, artifacts or timers to external hosts automatically.
internal fun staticMediaRequest(node: RikkaNode.ElementNode): Boolean = node.attrs.none { attr ->
    val name = attr.name.removePrefix("bind:")
    name == "..." || (name in setOf("src", "query", "kind", "context", "entity", "canonical", "language", "ratio", "ref") &&
        !isStaticMediaAttr(attr.value))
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
    // Parser only emits a node after its attributes are complete; streaming children/captions must
    // not block image loading until the closing tag arrives.
    val ready = canSearch || refCandidate != null || directUrl != null
    val fixed = staticMediaRequest(node)
    val auto = when {
        !ready -> false
        search != null -> ctx.allowMediaNetwork && fixed
        refCandidate != null -> ctx.allowMediaNetwork && fixed
        directUrl != null -> fixed
        else -> false
    }
    val requestKey = listOf(search, directUrl, refCandidate, ctx.allowMediaNetwork)
    val callbackGeneration = remember { MediaCallbackGeneration() }
    var attempt by remember(requestKey) { mutableIntStateOf(0) }
    val online = auto || attempt > 0
    var rejected by remember(requestKey, attempt) { mutableStateOf(emptySet<String>()) }
    var loaded by remember(requestKey, attempt) { mutableStateOf<LoadedMedia?>(null) }
    var directFailed by remember(directUrl, attempt) { mutableStateOf(false) }
    var pending by remember(requestKey, attempt, ready) {
        mutableStateOf(ready && (search != null || refCandidate != null))
    }
    var aspect by remember(search, direct, refCandidate) { mutableStateOf(direct?.aspect) }
    var source by remember(search, direct, refCandidate) { mutableStateOf(direct) }
    LaunchedEffect(ctx.mediaOwner, search, directUrl, refCandidate, ready, online, attempt, rejected) {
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
    val frameRatio = (mediaRatio(ratio) ?: aspect?.takeIf { it.isFinite() && it > 0f } ?: 4f / 3)
    val loadedNow = loaded
    val hadLoaded = loadedNow != null
    val failedLoadedUrl = loadedNow?.item?.url
    val loadedModel = loadedNow?.let { media ->
        media.localUri.ifBlank { publicImageUrl(media.item.url).orEmpty() }
    }.orEmpty()
    val directModel = directUrl?.takeIf { online && !directFailed }.orEmpty()
    val displayModel = when {
        search != null -> loadedModel
        refCandidate != null -> loadedModel
        else -> directModel
    }
    val resolutionKind = when {
        search != null -> MediaResolutionKind.SEARCH
        refCandidate != null -> MediaResolutionKind.REF
        else -> MediaResolutionKind.DIRECT
    }
    val imageToken = remember(requestKey, attempt, ready, displayModel) { callbackGeneration.next() }
    val isPending = pending
    val showAction = ready && !isPending && displayModel.isEmpty() &&
        (search != null || refCandidate != null || directUrl != null)
    val hasVisibleChildren = RikkaUiVisibility.hasVisibleNodes(node.children, ctx.surface, ctx.scope)
    BoxWithConstraints(Modifier.fillBlockWidth(ctx)) {
        val width = if (constraints.hasBoundedWidth) maxWidth else 320.dp
        val side = hasVisibleChildren && mediaSideBySide(width.value, scale, aspect, field("layout"))
        val imageWidth = if (side) width * .38f else width
        FlowRow(Modifier.width(width), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.width(imageWidth), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val height = (imageWidth / frameRatio).coerceIn(64.dp, 320.dp)
                Box(Modifier.fillMaxWidth().then(if (displayModel.isNotEmpty() || isPending) Modifier.height(height) else Modifier.heightIn(min = 56.dp))
                    .clip(RoundedCornerShape(12.dp)).background(palette.muted.copy(alpha = .45f)),
                    contentAlignment = Alignment.Center) {
                    when {
                        displayModel.isNotEmpty() -> key(imageToken) {
                            ZoomableAsyncImage(displayModel, alt, Modifier.fillMaxSize(),
                                contentScale = if (props["fit"] == "cover") ContentScale.Crop else ContentScale.Fit,
                                onError = {
                                    if (callbackGeneration.isCurrent(imageToken)) {
                                        val liveLoadedUrl = loaded?.item?.url
                                        if (hadLoaded && liveLoadedUrl == failedLoadedUrl) {
                                            val transition = mediaFailureTransition(resolutionKind, failedLoadedUrl, rejected)
                                            rejected = transition.rejected
                                            if (transition.clearLoaded) loaded = null
                                            pending = transition.pending
                                        } else if (!hadLoaded && loaded == null && directUrl != null && !directFailed) {
                                            val transition = mediaFailureTransition(MediaResolutionKind.DIRECT, null, rejected)
                                            rejected = transition.rejected
                                            if (transition.clearLoaded) loaded = null
                                            pending = transition.pending
                                            if (transition.directFailed) directFailed = true
                                        }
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
                if (!isPending) (loadedNow?.item ?: source)?.let { MediaCredit(it) }
            }
            if (hasVisibleChildren) {
                Column(Modifier.width(if (side) width - imageWidth - 13.dp else width),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    RenderBlockSequence(node.children, ctx.copy(inRow = false))
                }
            }
        }
    }
}
