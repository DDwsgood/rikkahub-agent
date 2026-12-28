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
    name == "..." || (name in setOf("src", "query", "kind", "context", "entity", "canonical", "language", "ratio") &&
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
    val direct = when {
        search != null -> null
        "ref" in props -> ctx.media[field("ref")]
        else -> publicImageUrl(props["src"]?.toString())?.let { MediaCandidate(it) }
    }
    val alt = field("alt").ifBlank { search?.query ?: direct?.title.orEmpty() }
    val caption = props["caption"]?.toString().orEmpty()
    val ready = node.closed && (direct != null || !search?.query.isNullOrBlank())
    val fixed = staticMediaRequest(node)
    val auto = ctx.allowMediaNetwork && fixed
    var attempt by remember(search, direct, ctx.allowMediaNetwork) { mutableIntStateOf(0) }
    val online = auto || (attempt > 0 && fixed && direct != null)
    var rejected by remember(search, direct, attempt) { mutableStateOf(emptySet<String>()) }
    var loaded by remember(search, direct, attempt) { mutableStateOf<LoadedMedia?>(null) }
    var pending by remember(search, direct, attempt) { mutableStateOf(ready) }
    var aspect by remember(search, direct) { mutableStateOf(direct?.aspect) }
    var source by remember(search, direct) { mutableStateOf(direct) }
    LaunchedEffect(ctx.mediaOwner, search, direct, ready, online, attempt, rejected) {
        if (!ready) return@LaunchedEffect
        pending = true
        loaded = if (search != null) {
            MediaQueryResolver.resolve(context, search, online, rejected, ctx.mediaOwner) {
                aspect = it.aspect
                source = it
            }
        } else direct?.takeUnless { it.url in rejected }?.let { MediaQueryResolver.load(context, it, online) }
        loaded?.item?.aspect?.let { aspect = it }
        pending = false
    }
    val palette = ctx.palette
    val scale = LocalDensity.current.fontScale
    val frameRatio = mediaRatio(ratio) ?: aspect ?: 4f / 3
    BoxWithConstraints(Modifier.fillBlockWidth(ctx)) {
        val width = if (constraints.hasBoundedWidth) maxWidth else 320.dp
        val side = node.children.isNotEmpty() && mediaSideBySide(width.value, scale, aspect, field("layout"))
        val imageWidth = if (side) width * .38f else width
        FlowRow(Modifier.width(width), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.width(imageWidth), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val image = loaded
                val height = (imageWidth / frameRatio).coerceIn(64.dp, 320.dp)
                Box(Modifier.fillMaxWidth().then(if (image != null || pending) Modifier.height(height) else Modifier.heightIn(min = 56.dp))
                    .clip(RoundedCornerShape(12.dp)).background(palette.muted.copy(alpha = .45f)),
                    contentAlignment = Alignment.Center) {
                    when {
                        image != null -> key(image.localUri) {
                            ZoomableAsyncImage(image.localUri, alt, Modifier.fillMaxSize(),
                                contentScale = if (props["fit"] == "cover") ContentScale.Crop else ContentScale.Fit,
                                onError = {
                                    if (loaded == image) {
                                        loaded = null
                                        rejected = rejected + image.item.url
                                    }
                                })
                        }
                        pending -> Text(stringResource(R.string.artifact_viewer_loading), fontSize = 12.sp, color = palette.mutedForeground)
                        else -> Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(alt.ifBlank { stringResource(R.string.rikka_ui_image_unavailable) },
                                color = palette.mutedForeground, fontSize = 13.sp)
                            if (ready && fixed && (direct != null || ctx.allowMediaNetwork)) {
                                Text(if (online) stringResource(R.string.rikka_ui_quiz_retry) else stringResource(R.string.rikka_ui_load_image),
                                    Modifier.clickable { attempt++ }.padding(10.dp), color = palette.accent, fontSize = 13.sp)
                            }
                        }
                    }
                }
                if (caption.isNotEmpty()) InlineMathText(text = caption, fontSize = 12.sp, color = palette.mutedForeground)
                if (!pending) (image?.item ?: source)?.let { MediaCredit(it) }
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
