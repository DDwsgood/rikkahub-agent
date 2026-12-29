package me.rerere.rikkahub.ui.components.rikkaui

import android.content.ClipData
import android.graphics.Bitmap
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton
import kotlin.uuid.Uuid
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.context.LocalSettings
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.ui.components.message.RikkaWidgetCard
import me.rerere.rikkahub.ui.components.richtext.InlineMathText
import me.rerere.rikkahub.ui.components.richtext.LegacyRichContent
import me.rerere.rikkahub.ui.components.richtext.MediaCandidate
import me.rerere.rikkahub.ui.components.richtext.RichContentParser
import me.rerere.rikkahub.ui.components.table.DataTable
import me.rerere.rikkahub.ui.components.ui.acrylicDividerColor
import me.rerere.rikkahub.ui.components.ui.acrylicSubSurfaceTint
import me.rerere.rikkahub.ui.components.ui.acrylicSurface
import me.rerere.rikkahub.utils.openUrl
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import java.util.Locale

/**
 * Pure Jetpack Compose native renderer for declarative `rikka-ui`.
 *
 * Visual language matches RikkaHub's signature frosted-glass (毛玻璃 / acrylicSurface + hazeBlur)
 * design: translucent frosted cards with luminous hairline borders, vibrant blue pill segmented
 * controls, cyan-to-mint gradient progress bars, crisp circular slider thumbs, 50 multi-color
 * vector icons + full Lucide icon support, and native Compose Canvas SVG & Chart rendering.
 */
@Composable
internal fun RikkaUiView(
    source: String,
    streaming: Boolean,
    allowMediaQueryNetwork: Boolean,
    onClickCitation: (String) -> Unit,
    renderMarkdown: @Composable (String) -> Unit,
    renderArtifact: @Composable (String) -> Unit = {},
    surfaceKey: String? = null,
    viewerId: Uuid? = LocalRikkaUiHost.current.conversationId,
    pinnedId: String? = null,
    media: Map<String, MediaCandidate> = LocalMediaReferences.current,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val settings = LocalSettings.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val hostCallbacks = LocalRikkaUiHost.current
    val latestHost by rememberUpdatedState(hostCallbacks)
    val stateStore = remember(context) { RikkaUiStateStore.getInstance(context) }
    val pinnedWidgets by stateStore.pinnedWidgets.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()
    val effectiveSurfaceKey = remember(viewerId, surfaceKey) {
        if (surfaceKey == null) "anon" else "${viewerId ?: "local"}:$surfaceKey"
    }
    var toastMsg by remember(effectiveSurfaceKey) { mutableStateOf<String?>(null) }
    var isVisibleOnScreen by remember(effectiveSurfaceKey) { mutableStateOf(true) }
    val isDraggingControl = remember(effectiveSurfaceKey) { mutableStateOf(false) }
    var repairResult by remember(effectiveSurfaceKey) { mutableStateOf<RikkaCheckResult?>(null) }
    var repairDismissed by remember(effectiveSurfaceKey) { mutableStateOf(false) }

    // Silent post-stream syntax validation; surfaces a low-profile one-tap micro-repair pill on fatal errors.
    LaunchedEffect(effectiveSurfaceKey, source, streaming) {
        if (streaming) {
            repairResult = null
            return@LaunchedEffect
        }
        val checked = withContext(Dispatchers.Default) {
            runCatching { RikkaUiChecker.check(source) }.getOrNull()
        }
        val hasFatal = checked?.issues?.any {
            it.severity == DiagnosticSeverity.ERROR && it.code in RikkaUiChecker.REPAIR_FATAL_CODES
        } == true
        repairResult = if (hasFatal) checked else null
        repairDismissed = false
    }

    val doc = remember(source, streaming) { RikkaUiParser.parse(source, streaming = streaming) }
    val exportSurfaceHolder = remember { arrayOfNulls<RikkaUiSurface>(1) }
    val exportCsvFn by rememberUpdatedState<(List<Map<*, *>>, List<Pair<String, String>>?) -> Unit>({ rows, cols ->
        coroutineScope.launch {
            val csv = withContext(Dispatchers.Default) { RikkaUiDataBridge.toCsv(rows, cols) }
            val titleSurface = exportSurfaceHolder[0]
            val extractedTitle = if (titleSurface != null) {
                extractRikkaDocTitle(doc.children, titleSurface, titleSurface.rootScope)
            } else {
                extractRikkaDocTitle(doc.children)
            }
            val ok = rows.isNotEmpty() && exportRikkaTableCsv(context, csv, extractedTitle ?: "rikka-table")
            toastMsg = context.getString(if (ok) R.string.rikka_ui_export_success else R.string.rikka_ui_export_failed)
        }
    })

    val surface = remember(effectiveSurfaceKey) {
        RikkaUiSurface(
            onToast = { toastMsg = it },
            onCopy = { txt ->
                coroutineScope.launch {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("rikka-ui", txt)))
                }
            },
            onOpenUrl = { url ->
                if (!RikkaUiChecker.isBlockedUrl(url)) {
                    val safe = RichContentParser.normalizeExternalUrl(url)
                    if (safe.isNotEmpty()) context.openUrl(safe)
                }
            },
            onReply = { text, immediate ->
                val host = latestHost
                if (immediate && host.onReplyImmediate != null) {
                    host.onReplyImmediate.invoke(text)
                } else if (host.onReplyDraft != null) {
                    host.onReplyDraft.invoke(text)
                } else {
                    coroutineScope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("rikka-ui", text)))
                    }
                    toastMsg = context.getString(R.string.chat_message_copied)
                }
            },
            onDataDraft = { text ->
                latestHost.onReplyDraft?.invoke(text)
                    ?: run { toastMsg = context.getString(R.string.rikka_ui_no_draft) }
            },
            onInvalidData = { toastMsg = context.getString(R.string.rikka_ui_invalid_data) },
            onIntent = { spec ->
                val ok = launchRikkaIntent(context, spec)
                if (!ok) toastMsg = context.getString(R.string.rikka_ui_intent_failed)
            },
            onExportCard = { mode, payload ->
                if (mode == "csv") {
                    val rows = (payload as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                    exportCsvFn(rows, null)
                } else {
                    // A PNG must have an enclosing card. Never fall back to the entire message.
                    toastMsg = context.getString(R.string.rikka_ui_export_failed)
                }
            },
            onSavePersisted = { key, values ->
                val namespace = key.namespace(effectiveSurfaceKey, viewerId?.toString())
                if (surfaceKey != null && namespace != null) stateStore.savePersisted(namespace, key.name, values)
            },
            onSnapshotChanged = { snap -> RikkaUiMemoryCache.put(effectiveSurfaceKey, snap) },
            initialSnapshot = RikkaUiMemoryCache.get(effectiveSurfaceKey),
        )
    }

    exportSurfaceHolder[0] = surface
    surface.update(doc)
    // Load on IO before allowing gestures/timers, so a late restore cannot replace an edit.
    val persistKeys = if (surfaceKey == null) emptyList() else surface.persistKeys.filter { !it.shared || viewerId != null }
    var restored by remember(surface) { mutableStateOf(emptySet<RikkaPersistKey>()) }
    for (key in persistKeys) {
        LaunchedEffect(surface, key) {
            val namespace = key.namespace(effectiveSurfaceKey, viewerId?.toString()) ?: return@LaunchedEffect
            stateStore.observePersisted(namespace, key.name).collect { values ->
                surface.restorePersisted(key, values)
                if (key !in restored) restored = restored + key
            }
        }
    }
    if (!restored.containsAll(persistKeys)) {
        StreamingAutoShimmerBar(modifier)
        return
    }

    // Zero-token `<query artifact="art_xxx" format="json|csv" into="rows" />` async loader
    val querySignature = remember(surface.queries) {
        surface.queries.joinToString("|") { "${it.artifactId}:${it.format}:${it.into}" }
    }
    LaunchedEffect(effectiveSurfaceKey, querySignature, streaming) {
        if (streaming || surface.queries.isEmpty()) return@LaunchedEffect
        for (q in surface.queries) {
            val viewer = viewerId ?: continue
            val parsed = try {
                withContext(Dispatchers.IO) {
                    val (raw, hint) = defaultQueryArtifact(viewer, q.artifactId)
                    raw?.let { RikkaUiDataBridge.parseArtifactPayload(it, q.format, hint) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            surface.set(q.into, parsed ?: q.defaultValue)
        }
    }

    // Read wall time on every tick and on resume. Never advance a persisted counter.
    LaunchedEffect(surface, surface.clocks, isVisibleOnScreen, lifecycleOwner) {
        if (!isVisibleOnScreen || surface.clocks.isEmpty()) return@LaunchedEffect
        val interval = if (surface.clocks.containsValue(true)) 1000L else 60_000L
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                surface.refreshClocks(java.time.ZonedDateTime.now())
                delay(interval - System.currentTimeMillis() % interval)
            }
        }
    }

    // Lifecycle & visibility-aware `<timer interval={...} running={...} maxTicks={...} on:tick={...} />`
    for (timerDecl in surface.timers) {
        val tickRead = surface.version.intValue
        val timerRunning = remember(timerDecl, tickRead) {
            timerDecl.runningAttr == null || RikkaUiExpr.isTruthy(surface.evalAttr(timerDecl.runningAttr, surface.rootScope))
        }
        val intervalMs = remember(timerDecl, tickRead) {
            val v = RikkaUiExpr.toDouble(surface.evalAttr(timerDecl.intervalAttr, surface.rootScope))
            (if (v.isFinite() && v > 0.0) v.toLong() else 1000L).coerceIn(40L, 60_000L)
        }
        val maxTicks = remember(timerDecl, tickRead) {
            val v = RikkaUiExpr.toDouble(surface.evalAttr(timerDecl.maxTicksAttr, surface.rootScope))
            (if (v.isFinite() && v > 0.0) v.toInt() else 600).coerceIn(1, 3_600)
        }
        LaunchedEffect(effectiveSurfaceKey, timerDecl.id, timerRunning, intervalMs, maxTicks, isVisibleOnScreen, streaming, lifecycleOwner) {
            if (streaming || !timerRunning || !isVisibleOnScreen) return@LaunchedEffect
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var ticks = 0
                while (isActive && ticks < maxTicks) {
                    delay(intervalMs)
                    if (!isVisibleOnScreen) break
                    ticks++
                    surface.runHandler(
                        expr = timerDecl.onTickExpr,
                        scope = surface.rootScope,
                        eventValue = ticks.toDouble(),
                        origin = RikkaHandlerOrigin.TIMER_SYSTEM,
                    )
                }
            }
        }
    }

    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val palette = rememberRikkaPalette(dark)

    // Hold last non-empty child list while streaming so mid-token parses never flash empty.
    var lastStable by remember(effectiveSurfaceKey) { mutableStateOf<List<RikkaNode>>(emptyList()) }
    if (doc.children.isNotEmpty() || !streaming) {
        lastStable = doc.children
    }
    val visibleNodes = if (streaming && doc.children.isEmpty()) lastStable else doc.children
    val expanded = remember(surface, visibleNodes, surface.version.intValue) {
        RikkaUiExpansion(surface).expand(visibleNodes)
    }
    if (expanded == null) {
        Text(context.getString(R.string.rikka_ui_too_complex), modifier = modifier)
        return
    }

    val pinCandidates = remember(doc, pinnedId, effectiveSurfaceKey) {
        if (surfaceKey == null || streaming) emptyMap() else doc.children
            .filterIsInstance<RikkaNode.ElementNode>()
            .filter { it.name == "card" && it.closed }
            .associate { it.pos to (pinnedId ?: "${effectiveSurfaceKey}:card:${it.pos}") }
    }

    val ctx = RenderCtx(
        surface = surface,
        scope = surface.rootScope,
        palette = palette,
        dark = dark,
        streaming = streaming,
        allowMediaNetwork = allowMediaQueryNetwork,
        mediaOwner = effectiveSurfaceKey.takeIf { surfaceKey != null },
        media = media,
        onClickCitation = onClickCitation,
        renderMarkdown = renderMarkdown,
        renderArtifact = renderArtifact,
        isDraggingControl = isDraggingControl,
        onExportCsv = exportCsvFn,
        hasExportHandler = remember(source) { "exportCard" in source },
        pinIds = pinCandidates,
        pinnedIds = pinnedWidgets.mapTo(mutableSetOf()) { it.id },
        onTogglePin = { card, id ->
            if (stateStore.isPinned(id)) {
                stateStore.unpinWidget(id)
                toastMsg = context.getString(R.string.rikka_ui_unpinned_toast)
            } else {
                val cardSource = RikkaUiDataBridge.pinSource(source, doc, card)
                if (cardSource != null) {
                    val title = extractRikkaDocTitle(listOf(card), surface, surface.rootScope)
                        ?: collectPlainText(card.children, surface, surface.rootScope).takeIf { it.isNotBlank() }
                    stateStore.pinWidget(PinnedRikkaWidget(
                        id = id,
                        title = title?.take(32) ?: "rikka-ui",
                        source = cardSource,
                        surfaceKey = surfaceKey,
                        conversationId = viewerId?.toString(),
                        persistKey = surface.primaryPersistKey,
                        pinnedAtMs = System.currentTimeMillis(),
                        media = media.filterKeys { it in cardSource },
                    ))
                    toastMsg = context.getString(R.string.rikka_ui_pinned_toast)
                }
            }
        },
        showFeedback = { toastMsg = context.getString(it) },
    )

    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings.displaySetting)
    val rikkaTextStyle = LocalTextStyle.current.copy(fontFamily = chatFontFamily)

    ProvideTextStyle(rikkaTextStyle) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .onGloballyPositioned { coords ->
                    if (!coords.isAttached) {
                        isVisibleOnScreen = false
                    } else {
                        val bounds = coords.boundsInWindow()
                        isVisibleOnScreen = bounds.width > 1f && bounds.height > 1f && bounds.bottom > 0f
                    }
                },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RenderBlockSequence(expanded, ctx)
            val pendingRepair = repairResult
            if (!streaming && pendingRepair != null && !repairDismissed) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(ctx.palette.warning.copy(alpha = if (dark) 0.16f else 0.12f))
                            .border(0.75.dp, ctx.palette.warning.copy(alpha = 0.42f), RoundedCornerShape(999.dp))
                            .clickable {
                                val prompt = RikkaUiChecker.repairMessage(pendingRepair)
                                if (prompt.isNotBlank()) {
                                    repairDismissed = true
                                    if (hostCallbacks.onRepairRequest != null) {
                                        hostCallbacks.onRepairRequest.invoke(prompt)
                                    } else if (hostCallbacks.onReplyDraft != null) {
                                        hostCallbacks.onReplyDraft.invoke(prompt)
                                    } else {
                                        coroutineScope.launch {
                                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("rikka-ui-repair", prompt)))
                                        }
                                        toastMsg = context.getString(R.string.chat_message_copied)
                                    }
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RikkaUiIcons.RikkaIcon(
                            name = "sparkles",
                            size = 12.dp,
                            tint = ctx.palette.warning,
                            variant = "line",
                        )
                        Text(
                            text = stringResource(R.string.rikka_ui_syntax_repair_pill),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = ctx.palette.warning,
                        )
                    }
                }
            }
            val toast = toastMsg
            if (!toast.isNullOrBlank()) {
                LaunchedEffect(toast) {
                    delay(2400)
                    toastMsg = null
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .acrylicSurface(shape = RoundedCornerShape(10.dp), highOpacity = false)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    Text(text = toast, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

private fun isStaticallyHidden(node: RikkaNode.ElementNode): Boolean {
    var present = false
    var value: Any? = null
    var resolved = true
    for (attr in node.attrs) {
        when {
            attr.name == "show" || attr.name == "bind:show" -> when (val attrValue = attr.value) {
                is RikkaAttrValue.Static -> {
                    present = true
                    value = attrValue.value
                }
                is RikkaAttrValue.ExprVal -> {
                    val literal = attrValue.expr as? RikkaExpr.Literal
                    if (literal != null) {
                        present = true
                        value = literal.value
                    } else {
                        resolved = false
                    }
                }
                is RikkaAttrValue.TemplateVal -> {
                    if (attrValue.parts.all { it is TemplatePart.Lit }) {
                        present = true
                        value = attrValue.parts.joinToString("") { (it as TemplatePart.Lit).text }
                    } else {
                        resolved = false
                    }
                }
            }
            attr.name == "..." -> resolved = false
        }
    }
    return resolved && present && !RikkaUiExpr.isTruthy(value)
}

internal fun extractRikkaDocTitle(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface? = null,
    scope: RikkaUiExpr.RikkaScope? = null,
): String? {
    var currentScope = scope
    var scopeOwned = false
    for (n in nodes) {
        when (n) {
            is RikkaNode.ConstNode -> {
                val sc = currentScope
                if (surface != null && sc != null) {
                    if (!scopeOwned) {
                        currentScope = sc.child()
                        scopeOwned = true
                    }
                    RikkaUiExpr.declarePattern(
                        currentScope!!,
                        n.pattern,
                        surface.evalExpr(n.expr, currentScope!!),
                    )
                }
            }
            is RikkaNode.ElementNode -> {
                val sc = currentScope
                if (surface != null && sc != null) {
                    if (!RikkaUiVisibility.isElementVisible(n, surface, sc)) continue
                } else if (isStaticallyHidden(n)) {
                    continue
                }
                if (n.name == "title") {
                    val txt = if (surface != null && sc != null) {
                        collectPlainText(n.children, surface, sc)
                    } else {
                        n.children.mapNotNull {
                            when (it) {
                                is RikkaNode.Text -> it.value
                                is RikkaNode.Markdown -> it.text
                                else -> null
                            }
                        }.joinToString("").trim()
                    }
                    if (txt.isNotEmpty()) return txt
                }
                extractRikkaDocTitle(n.children, surface, sc)?.let { return it }
            }
            is RikkaNode.Scoped -> {
                if (surface == null || RikkaUiVisibility.isScopedVisible(n, surface)) {
                    extractRikkaDocTitle(n.children, surface, n.scope)?.let { return it }
                }
            }
            is RikkaNode.IfNode -> if (surface != null && currentScope != null) {
                val branch = n.branches.firstOrNull { branch ->
                    branch.test == null || RikkaUiExpr.isTruthy(surface.evalExpr(branch.test, currentScope!!))
                }
                if (branch != null) {
                    extractRikkaDocTitle(branch.children, surface, currentScope)?.let { return it }
                }
            } else {
                n.branches.forEach { b -> extractRikkaDocTitle(b.children)?.let { return it } }
            }
            else -> {}
        }
    }
    return null
}

internal data class RenderCtx(
    val surface: RikkaUiSurface,
    val scope: RikkaUiExpr.RikkaScope,
    val palette: SvgPalette,
    val dark: Boolean,
    val streaming: Boolean,
    val allowMediaNetwork: Boolean,
    val onClickCitation: (String) -> Unit,
    val renderMarkdown: @Composable (String) -> Unit,
    val renderArtifact: @Composable (String) -> Unit,
    val media: Map<String, MediaCandidate> = emptyMap(),
    val mediaOwner: String? = null,
    val inRow: Boolean = false,
    val cardDepth: Int = 0,
    val isDraggingControl: MutableState<Boolean> = mutableStateOf(false),
    val onExportPng: (() -> Unit)? = null,
    val hasExportHandler: Boolean = false,
    val onExportCsv: ((List<Map<*, *>>, List<Pair<String, String>>?) -> Unit)? = null,
    val pinIds: Map<Int, String> = emptyMap(),
    val pinnedIds: Set<String> = emptySet(),
    val onTogglePin: ((RikkaNode.ElementNode, String) -> Unit)? = null,
    val showFeedback: (Int) -> Unit = {},
)

internal fun Modifier.fillBlockWidth(ctx: RenderCtx): Modifier =
    if (ctx.inRow) this else this.fillMaxWidth()

/**
 * Pure visibility-aware flow flattening shared by rows, lists, tabs, steps, and tests.
 * Hidden elements (and hidden template/slot scoped wrappers) never enter layout budgets or
 * composite child selection; `show` is evaluated live against [surface]/[scope].
 */
internal fun flattenVisibleFlowEntries(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    mergeContiguousText: Boolean,
): List<Pair<RikkaNode, RikkaUiExpr.RikkaScope>> {
    val out = mutableListOf<Pair<RikkaNode, RikkaUiExpr.RikkaScope>>()
    var currentScope = scope
    var scopeOwned = false
    fun ensureOwnScope() {
        if (!scopeOwned) {
            currentScope = scope.child()
            scopeOwned = true
        }
    }
    var i = 0
    while (i < nodes.size) {
        val node = nodes[i]
        if (node is RikkaNode.ConstNode) {
            ensureOwnScope()
            RikkaUiExpr.declarePattern(
                currentScope,
                node.pattern,
                surface.evalExpr(node.expr, currentScope),
            )
            i++
            continue
        }
        if (node is RikkaNode.Scoped) {
            if (RikkaUiVisibility.isScopedVisible(node, surface)) {
                out.addAll(flattenVisibleFlowEntries(node.children, surface, node.scope, mergeContiguousText))
            }
            i++
            continue
        }
        if (node is RikkaNode.ElementNode && !RikkaUiVisibility.isElementVisible(node, surface, currentScope)) {
            i++
            continue
        }
        if (mergeContiguousText && isTextualFlowNode(node)) {
            val sb = StringBuilder()
            while (i < nodes.size) {
                val cur = nodes[i]
                if (cur is RikkaNode.ElementNode) {
                    if (!RikkaUiVisibility.isElementVisible(cur, surface, currentScope)) {
                        i++
                        continue
                    }
                    break
                }
                if (!isTextualFlowNode(cur)) break
                when (cur) {
                    is RikkaNode.Markdown -> sb.append(cur.text)
                    is RikkaNode.Text -> sb.append(cur.value)
                    is RikkaNode.ExprNode -> sb.append(
                        RikkaUiExpr.displayValue(surface.evalExpr(cur.expr, currentScope)).orEmpty()
                    )
                    else -> {}
                }
                i++
            }
            val merged = sb.toString().trim()
            if (merged.isNotEmpty()) {
                out.add(RikkaNode.Markdown(merged) to currentScope)
            }
            continue
        }
        if (node is RikkaNode.ElementNode && !node.svg && node.name in RikkaUiTags.DECLARATION_TAGS) {
            i++
            continue
        }
        if (node is RikkaNode.Markdown && node.text.isBlank()) {
            i++
            continue
        }
        if (node is RikkaNode.Text && node.value.isBlank()) {
            i++
            continue
        }
        out.add(node to currentScope)
        i++
    }
    return out
}

/**
 * Unwraps [RikkaNode.Scoped] and evaluates [RikkaNode.ConstNode] bindings so horizontal rows and
 * lists inspect the real expanded child elements produced by `{#if}`, `{#each}`, and `<define>`.
 */
internal fun flattenFlowEntries(
    nodes: List<RikkaNode>,
    ctx: RenderCtx,
    mergeContiguousText: Boolean,
): List<Pair<RikkaNode, RenderCtx>> =
    flattenVisibleFlowEntries(nodes, ctx.surface, ctx.scope, mergeContiguousText)
        .map { (node, scope) -> node to ctx.copy(scope = scope) }

/**
 * Two-phase adaptive horizontal row layout that guarantees no sibling text or card/box container
 * is ever starved into 1-character-per-line vertical wrapping ("竖向排版").
 */
@Composable
private fun AdaptiveRikkaRow(
    entries: List<Pair<RikkaNode, RenderCtx>>,
    gap: Dp,
    wrap: Boolean,
    justify: String,
    verticalAlignment: Alignment.Vertical,
    fillRowWidth: Boolean,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) return
    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceIn(1f, 1.35f)

    SubcomposeLayout(modifier = modifier) { constraints ->
        val hasBounded = constraints.hasBoundedWidth && constraints.maxWidth < Constraints.Infinity
        val availW = if (hasBounded) constraints.maxWidth else Int.MAX_VALUE
        val gapPx = gap.roundToPx().coerceAtLeast(0)
        val minTextColPx = (84f * fontScale).dp.roundToPx()
        val minBlockColPx = (124f * fontScale).dp.roundToPx()
        val minButtonColPx = (68f * fontScale).dp.roundToPx()

        val p1Constraints = Constraints(
            minWidth = 0,
            maxWidth = if (hasBounded) availW else Constraints.Infinity,
            minHeight = 0,
            maxHeight = Constraints.Infinity,
        )

        val p1Placeables = arrayOfNulls<Placeable>(entries.size)
        val measures = ArrayList<RowItemMeasure>(entries.size)

        for (idx in entries.indices) {
            val (childNode, childCtx) = entries[idx]
            val kind = RikkaUiLayoutPlanner.classifyNode(childNode)
            if (kind == RowItemKind.SPACER) {
                measures.add(RowItemMeasure(idx, kind, 0))
                continue
            }
            // Only measure lightweight inline content speculatively. Composing a chart,
            // image or interactive subtree twice starts its effects twice and forks local state.
            if (hasBounded && kind == RowItemKind.CONTAINER_BLOCK) {
                measures.add(RowItemMeasure(idx, kind, availW))
                continue
            }
            val rowChildCtx = childCtx.copy(inRow = true)
            val measurables = subcompose("p1_$idx") {
                RenderSingleNode(childNode, rowChildCtx)
            }
            val measured = measurables.firstOrNull()?.measure(p1Constraints)
            p1Placeables[idx] = measured
            measures.add(RowItemMeasure(idx, kind, measured?.width ?: 0))
        }

        val plan = RikkaUiLayoutPlanner.computeAdaptiveRowPlan(
            items = measures,
            availWidthPx = availW,
            gapPx = gapPx,
            explicitWrap = wrap,
            minTextColPx = minTextColPx,
            minBlockColPx = minBlockColPx,
            minButtonColPx = minButtonColPx,
        )

        data class PlacedCell(val placeable: Placeable?, val width: Int, val height: Int)

        val resolvedLines = plan.lines.map { line ->
            line.map { cell ->
                val (childNode, childCtx) = entries[cell.index]
                val kind = measures[cell.index].kind
                if (kind == RowItemKind.SPACER) {
                    PlacedCell(null, cell.allocatedWidthPx, 0)
                } else if (!cell.needsRemeasure && p1Placeables[cell.index] != null) {
                    val p = p1Placeables[cell.index]!!
                    PlacedCell(p, p.width, p.height)
                } else {
                    val targetW = cell.allocatedWidthPx.coerceAtLeast(0)
                    val c2 = Constraints(
                        minWidth = if (cell.fillExactWidth) targetW else 0,
                        maxWidth = targetW,
                        minHeight = 0,
                        maxHeight = Constraints.Infinity,
                    )
                    // When a block container is given an exact column width, allow inner elements to fill it.
                    val rowChildCtx = childCtx.copy(inRow = !cell.fillExactWidth)
                    val measurables = subcompose("p2_${cell.index}") {
                        RenderSingleNode(childNode, rowChildCtx)
                    }
                    val p = measurables.firstOrNull()?.measure(c2)
                    PlacedCell(p, p?.width ?: targetW, p?.height ?: 0)
                }
            }
        }

        val lineWidths = IntArray(resolvedLines.size) { lineIdx ->
            val line = resolvedLines[lineIdx]
            if (line.isEmpty()) 0 else line.sumOf { it.width } + gapPx * (line.size - 1)
        }
        val lineHeights = IntArray(resolvedLines.size) { lineIdx ->
            resolvedLines[lineIdx].maxOfOrNull { it.height } ?: 0
        }

        val contentMaxW = lineWidths.maxOrNull() ?: 0
        val shouldSpanFull = hasBounded && (
            fillRowWidth ||
                justify == "between" ||
                justify == "space-between" ||
                justify == "center" ||
                justify == "end" ||
                resolvedLines.size > 1 ||
                measures.any { it.kind == RowItemKind.SPACER }
            )
        val layoutW = if (shouldSpanFull) {
            availW.coerceIn(constraints.minWidth, constraints.maxWidth)
        } else {
            contentMaxW.coerceIn(constraints.minWidth, constraints.maxWidth)
        }
        val totalH = (if (lineHeights.isEmpty()) 0 else lineHeights.sum() + gapPx * (lineHeights.size - 1))
            .coerceIn(constraints.minHeight, constraints.maxHeight)

        layout(layoutW, totalH) {
            var y = 0
            for (lineIdx in resolvedLines.indices) {
                val line = resolvedLines[lineIdx]
                val lineH = lineHeights[lineIdx]
                val lineW = lineWidths[lineIdx]
                val extra = (layoutW - lineW).coerceAtLeast(0)

                val isBetween = (justify == "between" || justify == "space-between") &&
                    line.size >= 2 &&
                    line.none { it.placeable == null }

                var x = when {
                    isBetween -> 0
                    justify == "center" -> extra / 2
                    justify == "end" -> extra
                    else -> 0
                }
                val betweenStep = if (isBetween && line.size > 1) extra.toFloat() / (line.size - 1) else 0f

                for (cellIdx in line.indices) {
                    val cell = line[cellIdx]
                    val drawX = if (isBetween) {
                        (x + (betweenStep * cellIdx).roundToInt())
                    } else {
                        x
                    }
                    cell.placeable?.let { p ->
                        val dy = verticalAlignment.align(p.height, lineH)
                        p.placeRelative(drawX, y + dy)
                    }
                    x += cell.width + gapPx
                }
                y += lineH + gapPx
            }
        }
    }
}

/**
 * Adaptive 2-slot key/value (or label/control) row that keeps Leading and Trailing side-by-side
 * whenever Leading retains readable horizontal width, and stacks cleanly onto 2 rows on narrow
 * cards or large font scales instead of turning Leading or Trailing into 1-char vertical text.
 */
@Composable
internal fun AdaptiveKeyValueRow(
    gap: Dp = 10.dp,
    stackedGap: Dp = 4.dp,
    minLeadReadableDp: Dp = 84.dp,
    minTrailReadableDp: Dp = 64.dp,
    maxTrailFraction: Float = 0.48f,
    trailCanWrap: Boolean = true,
    alignStackedTrailEnd: Boolean = false,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    modifier: Modifier = Modifier,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceIn(1f, 1.35f)

    SubcomposeLayout(modifier = modifier) { constraints ->
        val hasBounded = constraints.hasBoundedWidth && constraints.maxWidth < Constraints.Infinity
        val availW = if (hasBounded) constraints.maxWidth else Int.MAX_VALUE
        val gapPx = gap.roundToPx().coerceAtLeast(0)
        val stackedGapPx = stackedGap.roundToPx().coerceAtLeast(0)
        val minLeadPx = (minLeadReadableDp.value * fontScale).dp.roundToPx()
        val minTrailPx = (minTrailReadableDp.value * fontScale).dp.roundToPx()

        val p1Constraints = Constraints(
            minWidth = 0,
            maxWidth = if (hasBounded) availW else Constraints.Infinity,
            minHeight = 0,
            maxHeight = Constraints.Infinity,
        )

        val leadP1 = subcompose("lead_1", leading).firstOrNull()?.measure(p1Constraints)
        val trailP1 = subcompose("trail_1", trailing).firstOrNull()?.measure(p1Constraints)

        val plan = RikkaUiLayoutPlanner.computeKeyValueRowPlan(
            availWidthPx = availW,
            gapPx = gapPx,
            leadNaturalPx = leadP1?.width ?: 0,
            trailNaturalPx = trailP1?.width ?: 0,
            minLeadReadablePx = minLeadPx,
            minTrailReadablePx = minTrailPx,
            maxTrailFraction = maxTrailFraction,
            trailCanWrap = trailCanWrap,
        )

        val finalLead = if (!plan.remeasureLead && leadP1 != null) {
            leadP1
        } else {
            val w = plan.leadWidthPx.coerceAtLeast(0)
            subcompose("lead_2", leading).firstOrNull()?.measure(
                Constraints(minWidth = 0, maxWidth = w, minHeight = 0, maxHeight = Constraints.Infinity)
            )
        }
        val finalTrail = if (!plan.remeasureTrail && trailP1 != null) {
            trailP1
        } else {
            val w = plan.trailWidthPx.coerceAtLeast(0)
            subcompose("trail_2", trailing).firstOrNull()?.measure(
                Constraints(minWidth = 0, maxWidth = w, minHeight = 0, maxHeight = Constraints.Infinity)
            )
        }

        val leadW = finalLead?.width ?: 0
        val leadH = finalLead?.height ?: 0
        val trailW = finalTrail?.width ?: 0
        val trailH = finalTrail?.height ?: 0

        if (plan.stacked) {
            val layoutW = (if (hasBounded) availW else max(leadW, trailW))
                .coerceIn(constraints.minWidth, constraints.maxWidth)
            val totalH = (leadH + (if (leadH > 0 && trailH > 0) stackedGapPx else 0) + trailH)
                .coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(layoutW, totalH) {
                finalLead?.placeRelative(0, 0)
                val trailY = if (leadH > 0) leadH + stackedGapPx else 0
                val trailX = if (alignStackedTrailEnd) (layoutW - trailW).coerceAtLeast(0) else 0
                finalTrail?.placeRelative(trailX, trailY)
            }
        } else {
            val naturalRowW = leadW + (if (leadW > 0 && trailW > 0) gapPx else 0) + trailW
            val layoutW = (if (hasBounded) availW else naturalRowW)
                .coerceIn(constraints.minWidth, constraints.maxWidth)
            val rowH = max(leadH, trailH).coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(layoutW, rowH) {
                finalLead?.placeRelative(0, verticalAlignment.align(leadH, rowH))
                finalTrail?.placeRelative(
                    (layoutW - trailW).coerceAtLeast(0),
                    verticalAlignment.align(trailH, rowH),
                )
            }
        }
    }
}

@Composable
private fun rememberRikkaPalette(dark: Boolean): SvgPalette {
    val cs = MaterialTheme.colorScheme
    return remember(dark, cs) {
        val success = if (dark) Color(0xFF34D399) else Color(0xFF116334)
        val warning = if (dark) Color(0xFFFBBF24) else Color(0xFF844205)
        val danger = if (dark) Color(0xFFF87171) else Color(0xFFA51D2D)
        val info = lerp(cs.tertiary, if (dark) Color(0xFF38BDF8) else Color(0xFF0284C7), 0.55f)
        SvgPalette(
            background = cs.background,
            surface = cs.surfaceContainerHigh,
            foreground = cs.onSurface,
            muted = cs.surfaceContainerLow,
            mutedForeground = cs.onSurfaceVariant,
            border = cs.outlineVariant.copy(alpha = if (dark) 0.55f else 0.72f),
            primary = cs.primary,
            accent = cs.primary,
            success = success,
            warning = warning,
            danger = danger,
            info = info,
            chartColors = listOf(
                cs.primary,
                success,
                warning,
                cs.tertiary,
                danger,
                cs.secondary,
            ),
        )
    }
}

private fun isTextualFlowNode(node: RikkaNode): Boolean =
    node is RikkaNode.Markdown || node is RikkaNode.Text || node is RikkaNode.ExprNode

private fun isInlineTagNode(node: RikkaNode): Boolean =
    node is RikkaNode.ElementNode && !node.svg && node.name in RikkaUiTags.INLINE_TAGS

private fun isInlineCompatibleNode(node: RikkaNode): Boolean =
    isTextualFlowNode(node) || isInlineTagNode(node)

private fun isVisibleInlineTagNode(node: RikkaNode, ctx: RenderCtx): Boolean =
    isInlineTagNode(node) && RikkaUiVisibility.isElementVisible(node as RikkaNode.ElementNode, ctx.surface, ctx.scope)

private val BLOCK_MARKDOWN_LINE_REGEX = Regex("""^(?:\s*#{1,6}\s|\s*[-*+]\s|\s*\d+\.\s|\s*>\s|\s*```|\s*~~~|\s*\|)""")

internal fun hasBlockMarkdownStructure(text: String): Boolean {
    // A line of prose followed by an indented <text> is a separate paragraph, even
    // without a blank line. Keep genuinely inline badges and numbers in the same run.
    if (text.contains("\n\n") || text.trimEnd(' ', '\t').endsWith('\n') ||
        text.trimStart(' ', '\t').startsWith('\n')) return true
    return text.lines().any { BLOCK_MARKDOWN_LINE_REGEX.containsMatchIn(it) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderMixedInlineRun(nodes: List<RikkaNode>, ctx: RenderCtx) {
    val inlineCtx = ctx.copy(inRow = true)
    FlowRow(
        modifier = Modifier.fillBlockWidth(ctx),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        var idx = 0
        while (idx < nodes.size) {
            val current = nodes[idx]
            if (current is RikkaNode.ElementNode &&
                !RikkaUiVisibility.isElementVisible(current, ctx.surface, ctx.scope)
            ) {
                idx++
                continue
            }
            if (isTextualFlowNode(current)) {
                val sb = StringBuilder()
                while (idx < nodes.size && isTextualFlowNode(nodes[idx])) {
                    when (val cur = nodes[idx]) {
                        is RikkaNode.Markdown -> sb.append(cur.text)
                        is RikkaNode.Text -> sb.append(cur.value)
                        is RikkaNode.ExprNode -> sb.append(
                            RikkaUiExpr.displayValue(ctx.surface.evalExpr(cur.expr, ctx.scope)).orEmpty()
                        )
                        else -> {}
                    }
                    idx++
                }
                val chunk = sb.toString().trim()
                if (chunk.isNotEmpty()) {
                    ctx.renderMarkdown(chunk)
                }
            } else {
                RenderSingleNode(current, inlineCtx)
                idx++
            }
        }
    }
}

@Composable
internal fun RenderBlockSequence(nodes: List<RikkaNode>, ctx: RenderCtx) {
    // Subscribe to reactive version so `{expr}` and `{#if}`/`{#each}` recompose live on state change.
    @Suppress("UNUSED_VARIABLE")
    val tick = ctx.surface.version.intValue

    var currentCtx = ctx
    var i = 0
    while (i < nodes.size) {
        val node = nodes[i]
        if (node is RikkaNode.ConstNode) {
            if (currentCtx === ctx) currentCtx = ctx.copy(scope = ctx.scope.child())
            RikkaUiExpr.declarePattern(currentCtx.scope, node.pattern, currentCtx.surface.evalExpr(node.expr, currentCtx.scope))
            i++
            continue
        }
        if (node is RikkaNode.ElementNode &&
            !RikkaUiVisibility.isElementVisible(node, currentCtx.surface, currentCtx.scope)
        ) {
            i++
            continue
        }

        // Check if this starts a mixed inline paragraph containing both text and INLINE_TAGS
        // (e.g. "Status: <badge>OK</badge> · <Number value={12} unit=\"ms\" />").
        if (isInlineCompatibleNode(node)) {
            var endIdx = i
            var hasInlineTag = false
            var hasText = false
            while (endIdx < nodes.size && isInlineCompatibleNode(nodes[endIdx])) {
                val cur = nodes[endIdx]
                if (isVisibleInlineTagNode(cur, currentCtx)) hasInlineTag = true
                if (cur is RikkaNode.Markdown) {
                    if (hasBlockMarkdownStructure(cur.text)) {
                        if (endIdx == i) break
                        // Split at first blank line so trailing block markdown stays separate.
                        break
                    }
                    if (cur.text.isNotBlank()) hasText = true
                } else if (cur is RikkaNode.Text && cur.value.isNotBlank()) {
                    hasText = true
                } else if (cur is RikkaNode.ExprNode) {
                    hasText = true
                }
                endIdx++
            }
            // Also check trailing paragraph split: Markdown("Heading\n\nPrefix ") followed immediately by <badge>
            if (endIdx == i && node is RikkaNode.Markdown && i + 1 < nodes.size &&
                isVisibleInlineTagNode(nodes[i + 1], currentCtx)
            ) {
                val sep = node.text.lastIndexOf("\n\n")
                if (sep >= 0) {
                    val before = node.text.substring(0, sep).trim()
                    val tail = node.text.substring(sep + 2)
                    if (before.isNotEmpty()) currentCtx.renderMarkdown(before)
                    val inlineRun = mutableListOf<RikkaNode>()
                    if (tail.isNotBlank()) inlineRun.add(RikkaNode.Text(tail))
                    var j = i + 1
                    while (j < nodes.size && isInlineCompatibleNode(nodes[j])) {
                        val c = nodes[j]
                        if (c is RikkaNode.ElementNode &&
                            !RikkaUiVisibility.isElementVisible(c, currentCtx.surface, currentCtx.scope)
                        ) {
                            j++
                            continue
                        }
                        if (c is RikkaNode.Markdown && hasBlockMarkdownStructure(c.text)) {
                            val nextSep = c.text.indexOf("\n\n")
                            if (nextSep > 0) {
                                val head = c.text.substring(0, nextSep)
                                if (head.isNotBlank()) inlineRun.add(RikkaNode.Text(head))
                                RenderMixedInlineRun(inlineRun, currentCtx)
                                val rest = c.text.substring(nextSep + 2).trim()
                                if (rest.isNotEmpty()) currentCtx.renderMarkdown(rest)
                                i = j + 1
                                inlineRun.clear()
                                break
                            }
                            break
                        }
                        inlineRun.add(c)
                        j++
                    }
                    if (inlineRun.isNotEmpty()) {
                        RenderMixedInlineRun(inlineRun, currentCtx)
                        i = j
                    }
                    continue
                }
            }
            if (hasInlineTag && (hasText || endIdx - i > 1)) {
                val slice = nodes.subList(i, endIdx)
                RenderMixedInlineRun(slice, currentCtx)
                i = endIdx
                continue
            }
        }

        // Merge contiguous Markdown / Text / ExprNode runs so inline `{var}` interpolates right inside Markdown!
        if (isTextualFlowNode(node)) {
            val sb = StringBuilder()
            while (i < nodes.size) {
                val cur = nodes[i]
                if (cur is RikkaNode.ElementNode) {
                    if (!RikkaUiVisibility.isElementVisible(cur, currentCtx.surface, currentCtx.scope)) {
                        i++
                        continue
                    }
                    break
                }
                if (!isTextualFlowNode(cur)) break
                when (cur) {
                    is RikkaNode.Markdown -> sb.append(cur.text)
                    is RikkaNode.Text -> sb.append(cur.value)
                    is RikkaNode.ExprNode -> sb.append(
                        RikkaUiExpr.displayValue(currentCtx.surface.evalExpr(cur.expr, currentCtx.scope)).orEmpty()
                    )
                    else -> {}
                }
                i++
            }
            val merged = sb.toString().trim()
            if (merged.isNotEmpty()) {
                currentCtx.renderMarkdown(merged)
            }
            continue
        }

        RenderSingleNode(node, currentCtx)
        i++
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderInlineFlow(nodes: List<RikkaNode>, ctx: RenderCtx) {
    @Suppress("UNUSED_VARIABLE")
    val tick = ctx.surface.version.intValue
    val visible = nodes.filterNot {
        (it is RikkaNode.ElementNode && !RikkaUiVisibility.isElementVisible(it, ctx.surface, ctx.scope)) ||
            (it is RikkaNode.Scoped && !RikkaUiVisibility.isScopedVisible(it, ctx.surface))
    }
    // If purely textual, render via Markdown directly for crisp inline bold/code/wrap.
    if (visible.all { isTextualFlowNode(it) }) {
        val sb = StringBuilder()
        visible.forEach { n ->
            when (n) {
                is RikkaNode.Markdown -> sb.append(n.text)
                is RikkaNode.Text -> sb.append(n.value)
                is RikkaNode.ExprNode -> sb.append(RikkaUiExpr.displayValue(ctx.surface.evalExpr(n.expr, ctx.scope)).orEmpty())
                else -> {}
            }
        }
        val txt = sb.toString().trim()
        if (txt.isNotEmpty()) ctx.renderMarkdown(txt)
        return
    }
    if (visible.all { isInlineCompatibleNode(it) && (it !is RikkaNode.Markdown || !hasBlockMarkdownStructure(it.text)) }) {
        RenderMixedInlineRun(visible, ctx)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        RenderBlockSequence(visible, ctx)
    }
}

@Composable
private fun RenderSingleNode(node: RikkaNode, ctx: RenderCtx) {
    when (node) {
        is RikkaNode.Markdown -> if (node.text.isNotBlank()) ctx.renderMarkdown(node.text.trim())
        is RikkaNode.Text -> if (node.value.isNotBlank()) {
            InlineMathText(text = node.value, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
        }
        is RikkaNode.ExprNode -> {
            val s = RikkaUiExpr.displayValue(ctx.surface.evalExpr(node.expr, ctx.scope))
            if (!s.isNullOrEmpty()) InlineMathText(text = s, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
        }
        is RikkaNode.ConstNode -> {}
        is RikkaNode.LegacyHtmlWidget -> RikkaWidgetCard(html = node.html, complete = node.complete)
        is RikkaNode.LegacyBlock -> LegacyRichContent(
            content = node.source,
            loading = ctx.streaming,
            allowMediaQueryNetwork = ctx.allowMediaNetwork,
            onClickCitation = ctx.onClickCitation,
            renderMarkdown = ctx.renderMarkdown,
        )
        is RikkaNode.ArtifactRef -> ctx.renderArtifact(node.id)
        is RikkaNode.Scoped -> if (RikkaUiVisibility.isScopedVisible(node, ctx.surface)) {
            RenderBlockSequence(node.children, ctx.copy(scope = node.scope))
        }
        is RikkaNode.IfNode, is RikkaNode.EachNode -> Unit // resolved by RikkaUiExpansion
        is RikkaNode.ElementNode -> RenderElement(node, ctx)
    }
}

internal fun evalPropsMap(node: RikkaNode.ElementNode, ctx: RenderCtx): Map<String, Any?> {
    val map = LinkedHashMap<String, Any?>()
    for (attr in node.attrs) {
        if (attr.name == "...") {
            val sp = ctx.surface.evalAttr(attr.value, ctx.scope)
            if (sp is Map<*, *>) sp.forEach { (k, v) -> if (k != null) map[k.toString()] = v }
            continue
        }
        if (attr.name.startsWith("on:") || attr.name == "onClick" || attr.name == "class" || attr.name == "style" ||
            attr.name.startsWith("class:") || attr.name.startsWith("style:") || attr.name.startsWith("let:")
        ) continue
        if (attr.name.startsWith("bind:")) {
            val targetProp = attr.name.substring(5)
            map[targetProp] = ctx.surface.evalAttr(attr.value, ctx.scope)
            continue
        }
        map[attr.name] = ctx.surface.evalAttr(attr.value, ctx.scope)
    }
    return map
}

internal fun findBindExpr(node: RikkaNode.ElementNode, prop: String): RikkaExpr? =
    (node.attrs.firstOrNull { it.name == "bind:$prop" }?.value as? RikkaAttrValue.ExprVal)?.expr

internal fun findHandlerExpr(node: RikkaNode.ElementNode, event: String): RikkaExpr? {
    val camel = "on" + event.replaceFirstChar { it.uppercaseChar() }
    return (node.attrs.firstOrNull { it.name == "on:$event" || it.name == camel }?.value as? RikkaAttrValue.ExprVal)?.expr
}

internal fun collectPlainText(nodes: List<RikkaNode>, ctx: RenderCtx): String =
    collectPlainText(nodes, ctx.surface, ctx.scope)

internal fun collectPlainText(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
): String {
    val sb = StringBuilder()
    var currentScope = scope
    var scopeOwned = false
    fun ensureOwnScope() {
        if (!scopeOwned) {
            currentScope = scope.child()
            scopeOwned = true
        }
    }
    for (n in nodes) {
        when (n) {
            is RikkaNode.ConstNode -> {
                ensureOwnScope()
                RikkaUiExpr.declarePattern(currentScope, n.pattern, surface.evalExpr(n.expr, currentScope))
            }
            is RikkaNode.Text -> sb.append(n.value)
            is RikkaNode.Markdown -> sb.append(n.text)
            is RikkaNode.ExprNode -> sb.append(
                RikkaUiExpr.displayValue(surface.evalExpr(n.expr, currentScope)).orEmpty()
            )
            is RikkaNode.Scoped -> if (RikkaUiVisibility.isScopedVisible(n, surface)) {
                sb.append(collectPlainText(n.children, surface, n.scope))
            }
            is RikkaNode.ElementNode -> if (RikkaUiVisibility.isElementVisible(n, surface, currentScope)) {
                sb.append(collectPlainText(n.children, surface, currentScope))
            }
            else -> {}
        }
    }
    return sb.toString().trim()
}

internal fun spacingDp(v: Any?, default: Dp): Dp = when (v?.toString()?.trim()?.lowercase()) {
    null, "" -> default
    "0", "none" -> 0.dp
    "xs", "1" -> 4.dp
    "sm", "2" -> 8.dp
    "md", "3" -> 12.dp
    "lg", "4" -> 16.dp
    "xl", "5" -> 20.dp
    "2xl", "6" -> 24.dp
    else -> parseFiniteStyleFloat(v)?.let { (it * 4f).coerceIn(0f, 36f).dp } ?: default
}

internal fun radiusDp(v: Any?, default: Dp): Dp = when (v?.toString()?.trim()?.lowercase()) {
    null, "" -> default
    "none", "0" -> 0.dp
    "sm" -> 8.dp
    "md" -> 12.dp
    "lg" -> 16.dp
    "xl" -> 20.dp
    "full" -> 999.dp
    else -> default
}

internal fun toneColor(tone: Any?, palette: SvgPalette, fallback: Color): Color = when (tone?.toString()?.trim()?.lowercase()) {
    "accent", "primary" -> palette.accent
    "success", "ok" -> palette.success
    "warning", "warn" -> palette.warning
    "danger", "err", "error" -> palette.danger
    "info" -> palette.info
    "muted", "muted-foreground", "subtle", "neutral" -> palette.mutedForeground
    "foreground", "default" -> palette.foreground
    null, "" -> fallback
    else -> resolveSvgColor(tone.toString(), palette) ?: fallback
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderElement(node: RikkaNode.ElementNode, ctx: RenderCtx) {
    val name = node.name
    if (!node.svg && name in RikkaUiTags.DECLARATION_TAGS) return
    if (name == "svg") {
        val svgProps = evalPropsMap(node, ctx)
        if (!RikkaUiVisibility.isVisibleProps(svgProps)) return
        RikkaSvgCanvas(
            node = node,
            surface = ctx.surface,
            scope = ctx.scope,
            palette = ctx.palette,
            animate = RikkaUiExpr.isTruthy(svgProps["animate"]),
            isDragging = ctx.isDraggingControl.value,
            onDraggingChange = { ctx.isDraggingControl.value = it },
            unclosedStreaming = ctx.streaming && !node.closed,
        )
        return
    }

    val props = evalPropsMap(node, ctx)
    if (!RikkaUiVisibility.isVisibleProps(props)) return

    when (name) {
        // ==================== Primitives ====================
        "card" -> RenderCard(node, props, ctx)
        "box" -> RenderBox(node, props, ctx)
        "row" -> RenderRow(node, props, ctx)
        "grid" -> RenderGrid(node, props, ctx)
        "grid-item" -> Column(verticalArrangement = Arrangement.spacedBy(spacingDp(props["gap"], 8.dp))) {
            RenderBlockSequence(node.children, ctx)
        }
        "title" -> RenderTitle(node, props, ctx)
        "text" -> RenderText(node, props, ctx)
        "badge" -> RenderBadge(node, props, ctx)
        "icon" -> {
            val iconName = props["name"]?.toString()
            val sz = RikkaUiIcons.resolveSizeDp(props["size"])
            val rawColor = props["color"]?.toString()
            val tint = rawColor?.let { toneColor(it, ctx.palette, ctx.palette.foreground) }
            val variant = props["variant"]?.toString() ?: "auto"
            RikkaUiIcons.RikkaIcon(name = iconName, size = sz, tint = tint, variant = variant)
        }
        "divider" -> {
            val vertical = RikkaUiExpr.isTruthy(props["vertical"]) || props["orientation"]?.toString() == "vertical"
            if (vertical) {
                VerticalDivider(thickness = 0.75.dp, color = acrylicDividerColor(), modifier = Modifier.height(18.dp))
            } else {
                HorizontalDivider(
                    thickness = 0.75.dp,
                    color = acrylicDividerColor(),
                    modifier = Modifier.padding(vertical = spacingDp(props["spacing"], 2.dp)),
                )
            }
        }
        "spacer" -> Spacer(modifier = Modifier.size(spacingDp(props["size"], 8.dp)))
        "list" -> RenderList(node, props, ctx)
        "list-item" -> RenderListItem(node, props, ctx, marker = "bullet", index = 0)
        "link" -> RenderLink(node, props, ctx)
        "image", "Media", "SearchImage" -> RenderMedia(node, props, ctx)

        // ==================== Interactive & Data Catalog ====================
        "Slider" -> RenderSlider(node, props, ctx, forcedKind = null)
        "DiscreteSlider" -> RenderSlider(node, props, ctx, forcedKind = "discrete")
        "ContinuousSlider" -> RenderSlider(node, props, ctx, forcedKind = "continuous")
        "Segmented" -> RenderSegmented(node, props, ctx)
        "Button" -> RenderButton(node, props, ctx)
        "Stepper" -> RenderStepper(node, props, ctx)
        "Toggle" -> RenderToggle(node, props, ctx)
        "MetricRow" -> RenderMetricRow(props, ctx)
        "Callout" -> RenderCallout(node, props, ctx)
        "Progress" -> RenderProgress(props, ctx)
        "Stat" -> RenderStat(props, ctx)
        "Flow", "Tree" -> RenderFlow(node, props, ctx)
        "Sequence" -> RenderSequence(node, props, ctx)
        "Plot" -> RenderPlot(node, props, ctx)
        "Chart" -> RikkaChartView(
            type = props["type"]?.toString() ?: "bar",
            rawData = props["data"],
            xKeyProp = props["x"]?.toString(),
            yProp = props["y"],
            namesProp = props["names"],
            colorsProp = props["colors"],
            heightDp = RikkaUiExpr.toDouble(props["height"]).toFloat().let { if (it.isFinite() && it > 0f) it else 0f },
            unit = props["unit"]?.toString(),
            palette = ctx.palette,
            title = props["title"]?.toString()?.takeIf { it.isNotBlank() },
            goal = props["goal"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() },
            goalLabel = props["goalLabel"]?.toString(),
            formatProp = props["format"],
            colorProp = props["color"],
            animate = RikkaUiExpr.isTruthy(props["animate"]),
            isDragging = ctx.isDraggingControl.value,
            unclosedStreaming = ctx.streaming && !node.closed,
        )
        "DataTable" -> RenderDataTable(props, ctx)
        "SourceList" -> RenderSourceList(props, ctx)
        "Collapsible" -> RenderCollapsible(node, props, ctx)
        "Tabs" -> RenderTabs(node, props, ctx)
        "Tab" -> RenderBlockSequence(node.children, ctx)
        "TextInput" -> RenderTextInput(node, props, ctx)
        "Steps" -> RenderSteps(node, ctx)
        "Step" -> RenderStepItem(node, props, ctx)
        "Flashcard" -> RenderFlashcard(node, props, ctx)
        "Quiz" -> RenderQuiz(node, props, ctx)
        "QRCode" -> RenderQRCode(props, ctx)
        "Gauge" -> RenderGauge(props, ctx)
        "Number" -> {
            val v = RikkaUiExpr.toDouble(props["value"])
            val shouldAnimate = RikkaUiExpr.isTruthy(props["animate"])
            val animVal = rikkaAnimatedFloat(
                if (v.isFinite()) v.toFloat() else 0f,
                shouldAnimate && !ctx.isDraggingControl.value,
            )
            val displayNum = if (shouldAnimate && v.isFinite()) animVal.toDouble() else v
            val txt = if (v.isFinite()) RikkaUiExpr.formatNum(displayNum) + (props["unit"]?.toString().orEmpty()) else ""
            Text(
                text = txt,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            )
        }
        "CodeBlock" -> {
            val code = props["code"]?.toString() ?: collectPlainText(node.children, ctx)
            val lang = props["lang"]?.toString().orEmpty()
            ctx.renderMarkdown("```$lang\n$code\n```")
        }
        "Skeleton" -> Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(spacingDp(props["height"], 24.dp))
                .clip(RoundedCornerShape(8.dp))
                .background(acrylicSubSurfaceTint()),
        )

        // Blocked raw HTML or unknown PascalCase components -> gracefully unwrap children so content survives!
        else -> RenderBlockSequence(node.children, ctx)
    }
}

// ==================== Glassmorphic Primitives ====================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderCard(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val variant = props["variant"]?.toString()?.lowercase() ?: "default"
    val pad = spacingDp(props["padding"], 14.dp)
    val gap = spacingDp(props["gap"], 10.dp)
    val shape = RoundedCornerShape(radiusDp(props["radius"], 16.dp))
    val clickExpr = findHandlerExpr(node, "click")
    val exportable = RikkaUiExpr.isTruthy(props["exportable"])
    val pinnable = RikkaUiExpr.isTruthy(props["pinnable"]) || ctx.surface.primaryPersistKey != null
    val topLevel = ctx.cardDepth == 0 && !ctx.streaming
    val pinId = ctx.pinIds[node.pos]?.takeIf { topLevel && pinnable }
    val pinned = pinId != null && pinId in ctx.pinnedIds
    val scope = rememberCoroutineScope()
    val layer = if (topLevel && (exportable || ctx.hasExportHandler)) rememberGraphicsLayer() else null
    val exportLayer = if (layer != null) rememberGraphicsLayer() else null
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val exportBackground = MaterialTheme.colorScheme.surface
    var preview by remember(node.pos) { mutableStateOf<Bitmap?>(null) }
    val export: (() -> Unit)? = if (layer == null || exportLayer == null) ctx.onExportPng else ({
        scope.launch {
            try {
                check(layer.size.width.toLong() * layer.size.height in 1L..12_000_000L)
                // Only the exported bitmap needs an opaque backdrop. Keep the live layer transparent.
                exportLayer.record(density, direction, layer.size) {
                    drawRect(exportBackground)
                    drawLayer(layer)
                }
                val image = exportLayer.toImageBitmap()
                preview = image.asAndroidBitmap()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                ctx.showFeedback(R.string.rikka_ui_export_failed)
            }
        }
    })
    preview?.let { CardExportPreview(it, onDismiss = { preview = null }, onResult = ctx.showFeedback) }
    val clickMod = if (clickExpr == null) Modifier else Modifier.clickable {
        ctx.surface.runHandler(clickExpr, ctx.scope, exportPng = export)
    }

    val surfaceMod = when (variant) {
        "ghost" -> Modifier.clip(shape)
        "outline" -> Modifier
            .clip(shape)
            .border(1.dp, acrylicDividerColor(), shape)
        "muted", "soft" -> Modifier
            .clip(shape)
            .background(acrylicSubSurfaceTint())
            .border(0.75.dp, acrylicDividerColor(), shape)
        else -> Modifier.acrylicSurface(shape = shape, highOpacity = false)
    }

    val hAlign = when (props["align"]?.toString()?.lowercase()) {
        "center" -> Alignment.CenterHorizontally
        "end", "right" -> Alignment.End
        else -> Alignment.Start
    }

    Column(modifier = Modifier.fillBlockWidth(ctx).then(surfaceMod)) {
        Column(
            modifier = Modifier.fillBlockWidth(ctx)
                .then(if (layer == null) Modifier else Modifier.drawWithContent {
                    layer.record { this@drawWithContent.drawContent() }
                    drawLayer(layer)
                })
                .then(clickMod)
                .padding(pad),
            verticalArrangement = Arrangement.spacedBy(gap),
            horizontalAlignment = hAlign,
        ) {
            RenderBlockSequence(node.children, ctx.copy(
                inRow = false, cardDepth = ctx.cardDepth + 1, onExportPng = export,
            ))
            if (ctx.streaming && !node.closed) StreamingAutoShimmerBar()
        }
        if (topLevel && (exportable || pinId != null)) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                if (pinId != null && ctx.onTogglePin != null) {
                    TextButton(onClick = { ctx.onTogglePin.invoke(node, pinId) }) {
                        Text(stringResource(if (pinned) R.string.rikka_ui_unpin_widget else R.string.rikka_ui_pin_widget))
                    }
                }
                if (exportable && export != null) {
                    TextButton(onClick = export) { Text(stringResource(R.string.rikka_ui_export_png)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderBox(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val gap = spacingDp(props["gap"], 8.dp)
    val pad = spacingDp(props["padding"], 0.dp)
    val shape = RoundedCornerShape(radiusDp(props["radius"], 12.dp))
    val bg = props["background"]?.toString()?.lowercase()
    val hasBorder = RikkaUiExpr.isTruthy(props["border"])
    val isRow = props["direction"]?.toString()?.equals("row", ignoreCase = true) == true
    val wrap = RikkaUiExpr.isTruthy(props["wrap"])
    val clickExpr = findHandlerExpr(node, "click")

    var mod: Modifier = Modifier.fillBlockWidth(ctx)
    mod = when (bg) {
        "surface" -> mod.acrylicSurface(shape = shape, highOpacity = false)
        "muted" -> mod.clip(shape).background(acrylicSubSurfaceTint())
        "background" -> mod.clip(shape).background(MaterialTheme.colorScheme.background.copy(alpha = 0.55f))
        null, "" -> if (hasBorder || clickExpr != null) mod.clip(shape) else mod
        else -> resolveSvgColor(bg, ctx.palette)?.let { mod.clip(shape).background(it.copy(alpha = 0.18f)) } ?: mod
    }
    if (hasBorder && bg != "surface") mod = mod.border(0.75.dp, acrylicDividerColor(), shape)
    if (clickExpr != null) {
        mod = mod.clickable { ctx.surface.runHandler(clickExpr, ctx.scope, exportPng = ctx.onExportPng) }
    }
    if (pad > 0.dp) mod = mod.padding(pad)

    if (isRow) {
        val entries = flattenFlowEntries(node.children, ctx, mergeContiguousText = true)
        val vAlign = when (props["align"]?.toString()?.lowercase()) {
            "start", "top" -> Alignment.Top
            "end", "bottom" -> Alignment.Bottom
            else -> Alignment.CenterVertically
        }
        AdaptiveRikkaRow(
            entries = entries,
            gap = gap,
            wrap = wrap,
            justify = props["justify"]?.toString()?.lowercase() ?: "start",
            verticalAlignment = vAlign,
            fillRowWidth = !ctx.inRow,
            modifier = mod,
        )
    } else {
        val hAlign = when (props["align"]?.toString()?.lowercase()) {
            "center" -> Alignment.CenterHorizontally
            "end", "right" -> Alignment.End
            else -> Alignment.Start
        }
        Column(modifier = mod, verticalArrangement = Arrangement.spacedBy(gap), horizontalAlignment = hAlign) {
            RenderBlockSequence(node.children, ctx.copy(inRow = false))
        }
    }
}

@Composable
private fun RenderRow(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val gap = spacingDp(props["gap"], 8.dp)
    val wrap = RikkaUiExpr.isTruthy(props["wrap"])
    val justify = props["justify"]?.toString()?.lowercase() ?: "start"
    val align = when (props["align"]?.toString()?.lowercase()) {
        "start", "top" -> Alignment.Top
        "end", "bottom" -> Alignment.Bottom
        else -> Alignment.CenterVertically
    }
    val clickExpr = findHandlerExpr(node, "click")
    val rowMod = if (clickExpr == null) Modifier.fillBlockWidth(ctx) else {
        Modifier.fillBlockWidth(ctx).clickable { ctx.surface.runHandler(clickExpr, ctx.scope, exportPng = ctx.onExportPng) }
    }
    val entries = flattenFlowEntries(node.children, ctx, mergeContiguousText = true)
    AdaptiveRikkaRow(
        entries = entries,
        gap = gap,
        wrap = wrap,
        justify = justify,
        verticalAlignment = align,
        fillRowWidth = !ctx.inRow,
        modifier = rowMod,
    )
}

private data class GridMeasuredCell(
    val placeable: Placeable?,
    val x: Int,
    val y: Int,
)

@Composable
private fun RenderGrid(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val gap = spacingDp(props["gap"], 10.dp)
    val requestedCols = RikkaUiExpr.toDouble(props["columns"]).let {
        if (it.isFinite() && it >= 1.0) it.roundToInt().coerceIn(1, 4) else 2
    }
    val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.35f)
    val safeFloorDp = 136f * fontScale
    val minColW = RikkaUiExpr.toDouble(props["minColumnWidth"]).let {
        if (it.isFinite() && it >= 80.0) max(it.toFloat(), safeFloorDp).dp else max(152f, safeFloorDp).dp
    }

    // Flatten immediate {#if} / {#each} into concrete renderable, visible grid cells
    val cells = collectVisibleGridCells(node.children, ctx.surface, ctx.scope)
        .map { (cellNode, cellScope) -> cellNode to ctx.copy(scope = cellScope, inRow = false) }
    if (cells.isEmpty()) return

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val maxFitCols = if (maxWidth.value.isFinite()) {
            ((maxWidth + gap) / (minColW + gap)).toInt().coerceIn(1, 4)
        } else 4
        val cols = minOf(requestedCols, maxFitCols).coerceAtLeast(1)

        if (cols == 1) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                cells.forEach { (cellNode, cellCtx) ->
                    RenderSingleNode(cellNode, cellCtx)
                }
            }
        } else {
            val spans = cells.map { (cellNode, cellCtx) ->
                resolveGridCellSpan(cellNode, cellCtx.surface, cellCtx.scope, cols)
            }
            val rowPlan = RikkaUiLayoutPlanner.planGridRows(spans, cols)
            val fallbackWidthDp = (minColW.value * cols + gap.value * (cols - 1))
                .takeIf { it.isFinite() && it > 0f } ?: 320f
            SubcomposeLayout(modifier = Modifier.fillMaxWidth()) { constraints ->
                val gapPx = gap.roundToPx().coerceAtLeast(0)
                val totalWidth = if (constraints.hasBoundedWidth && constraints.maxWidth < Constraints.Infinity) {
                    constraints.maxWidth
                } else {
                    fallbackWidthDp.dp.roundToPx().coerceAtLeast(0)
                }
                val columnWidths = RikkaUiLayoutPlanner.gridColumnWidthsPx(totalWidth, gapPx, cols)
                val measuredCells = mutableListOf<GridMeasuredCell>()
                var y = 0
                for ((rowIdx, row) in rowPlan.withIndex()) {
                    val rowPlaceables = mutableListOf<Pair<GridCellPlacement, Placeable?>>()
                    var rowHeight = 0
                    for (placement in row.placements) {
                        val cellWidth = RikkaUiLayoutPlanner.gridSpanWidthPx(
                            columnWidths, gapPx, placement.startColumn, placement.span,
                        )
                        val childConstraints = Constraints(
                            minWidth = cellWidth,
                            maxWidth = cellWidth,
                            minHeight = 0,
                            maxHeight = Constraints.Infinity,
                        )
                        val (cellNode, cellCtx) = cells[placement.index]
                        val key = "grid_${placement.index}_${(cellNode as? RikkaNode.ElementNode)?.pos ?: -1}"
                        val placeable = subcompose(key) {
                            // A cell can expand to multiple layout roots (unknown components,
                            // legacy blocks, custom artifact renderers). Wrap them in one Column
                            // so every visible root is measured and stacked instead of truncating.
                            Column(modifier = Modifier.fillMaxWidth()) {
                                RenderSingleNode(cellNode, cellCtx)
                            }
                        }.firstOrNull()?.measure(childConstraints)
                        rowPlaceables += placement to placeable
                        rowHeight = maxOf(rowHeight, placeable?.height ?: 0)
                    }
                    for ((placement, placeable) in rowPlaceables) {
                        var x = 0
                        for (col in 0 until placement.startColumn.coerceIn(0, columnWidths.size)) {
                            x += columnWidths[col] + gapPx
                        }
                        measuredCells += GridMeasuredCell(placeable = placeable, x = x, y = y)
                    }
                    y += rowHeight
                    if (rowIdx < rowPlan.lastIndex) y += gapPx
                }
                val layoutWidth = totalWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
                val layoutHeight = y.coerceIn(constraints.minHeight, constraints.maxHeight)
                layout(layoutWidth, layoutHeight) {
                    for (cell in measuredCells) {
                        cell.placeable?.placeRelative(cell.x, cell.y)
                    }
                }
            }
        }
    }
}

internal fun collectVisibleGridCells(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
): List<Pair<RikkaNode, RikkaUiExpr.RikkaScope>> {
    val out = mutableListOf<Pair<RikkaNode, RikkaUiExpr.RikkaScope>>()
    var currentScope = scope
    var scopeOwned = false
    fun ensureOwnScope() {
        if (!scopeOwned) {
            currentScope = scope.child()
            scopeOwned = true
        }
    }
    for (n in nodes) {
        when (n) {
            is RikkaNode.ConstNode -> {
                ensureOwnScope()
                RikkaUiExpr.declarePattern(currentScope, n.pattern, surface.evalExpr(n.expr, currentScope))
            }
            is RikkaNode.Scoped -> if (RikkaUiVisibility.isScopedVisible(n, surface)) {
                out.addAll(collectVisibleGridCells(n.children, surface, n.scope))
            }
            is RikkaNode.LegacyBlock, is RikkaNode.LegacyHtmlWidget, is RikkaNode.ArtifactRef ->
                out.add(n to currentScope)
            is RikkaNode.Markdown -> if (n.text.isNotBlank()) out.add(n to currentScope)
            is RikkaNode.ElementNode ->
                if (n.name !in RikkaUiTags.DECLARATION_TAGS &&
                    RikkaUiVisibility.isElementVisible(n, surface, currentScope)
                ) out.add(n to currentScope)
            else -> {}
        }
    }
    return out
}

internal fun resolveGridCellSpan(
    node: RikkaNode,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    cols: Int,
): Int {
    if (node !is RikkaNode.ElementNode || node.name != "grid-item") return 1
    val (present, raw) = RikkaUiVisibility.resolveProp(node, "span", surface, scope)
    if (!present) return 1
    return RikkaUiLayoutPlanner.normalizeGridSpan(RikkaUiExpr.toDouble(raw), cols)
}

@Composable
private fun RenderTitle(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val level = RikkaUiExpr.toDouble(props["level"]).let {
        if (it.isFinite() && it > 0.0) it.roundToInt().coerceIn(1, 6) else 3
    }
    val fontSize = when (props["size"]?.toString()?.lowercase()) {
        "xs" -> 12.sp
        "sm" -> 13.5.sp
        "md" -> 15.5.sp
        "lg" -> 17.5.sp
        "xl" -> 21.sp
        "2xl" -> 26.sp
        "3xl" -> 32.sp
        else -> when (level) {
            1 -> 22.sp
            2 -> 18.sp
            3 -> 16.sp
            4 -> 15.sp
            else -> 14.sp
        }
    }
    val weight = parseFontWeight(props["weight"], FontWeight.SemiBold)
    val color = toneColor(props["color"], ctx.palette, MaterialTheme.colorScheme.onSurface)
    val txt = collectPlainText(node.children, ctx)
    if (txt.isEmpty()) return
    InlineMathText(
        text = txt,
        fontSize = fontSize,
        lineHeight = fontSize * 1.28f,
        fontWeight = weight,
        color = color,
        style = if (RikkaUiExpr.isTruthy(props["tabular"])) {
            LocalTextStyle.current.copy(fontFeatureSettings = "tnum")
        } else LocalTextStyle.current,
    )
}

@Composable
private fun RenderText(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val fontSize = when (props["size"]?.toString()?.lowercase()) {
        "xs" -> 11.5.sp
        "sm" -> 12.5.sp
        "md" -> 14.sp
        "lg" -> 16.sp
        "xl" -> 20.sp
        "2xl" -> 25.sp
        else -> 14.sp
    }
    val weight = parseFontWeight(props["weight"], FontWeight.Normal)
    val color = toneColor(props["color"], ctx.palette, MaterialTheme.colorScheme.onSurface)
    val align = when (props["align"]?.toString()?.lowercase()) {
        "center" -> TextAlign.Center
        "right", "end" -> TextAlign.End
        else -> TextAlign.Start
    }
    val txt = collectPlainText(node.children, ctx)
    if (txt.isEmpty()) return
    InlineMathText(
        text = txt,
        fontSize = fontSize,
        lineHeight = fontSize * 1.45f,
        fontWeight = weight,
        color = color,
        textAlign = align,
        fontStyle = if (RikkaUiExpr.isTruthy(props["italic"])) FontStyle.Italic else FontStyle.Normal,
        fontFamily = if (RikkaUiExpr.isTruthy(props["mono"])) FontFamily.Monospace else FontFamily.Default,
        textDecoration = if (RikkaUiExpr.isTruthy(props["strike"])) TextDecoration.LineThrough else TextDecoration.None,
        style = if (RikkaUiExpr.isTruthy(props["tabular"])) {
            LocalTextStyle.current.copy(fontFeatureSettings = "tnum")
        } else LocalTextStyle.current,
        maxLines = if (RikkaUiExpr.isTruthy(props["truncate"])) 1 else Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun RenderBadge(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val tone = props["color"] ?: props["tone"]
    val accent = toneColor(tone, ctx.palette, ctx.palette.mutedForeground)
    val variant = props["variant"]?.toString()?.lowercase() ?: "soft"
    val iconName = props["icon"]?.toString()
    val txt = collectPlainText(node.children, ctx)
    if (txt.isEmpty() && iconName.isNullOrBlank()) return

    val (bg, fg, borderCol) = when (variant) {
        "solid" -> Triple(accent, if (accent.luminance() > 0.55f) Color(0xFF0F172A) else Color.White, accent)
        "outline" -> Triple(Color.Transparent, accent, accent.copy(alpha = 0.55f))
        else -> Triple(
            accent.copy(alpha = if (ctx.dark) 0.20f else 0.13f),
            if (ctx.dark) accent.copy(alpha = 0.96f) else accent,
            accent.copy(alpha = if (ctx.dark) 0.36f else 0.28f),
        )
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(0.85.dp, borderCol, RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!iconName.isNullOrBlank()) {
            RikkaUiIcons.RikkaIcon(name = iconName, size = 12.dp, tint = fg, variant = "line")
        }
        if (txt.isNotEmpty()) {
            InlineMathText(
                text = txt,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RenderList(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val marker = props["marker"]?.toString()?.lowercase() ?: "bullet"
    val gap = spacingDp(props["gap"], 8.dp)
    val entries = flattenFlowEntries(node.children, ctx.copy(inRow = false), mergeContiguousText = false)
    if (entries.isEmpty()) return
    var itemIdx = 0
    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        entries.forEach { (child, childCtx) ->
            if (child is RikkaNode.ElementNode && child.name == "list-item") {
                itemIdx++
                RenderListItem(child, evalPropsMap(child, childCtx), childCtx, marker, itemIdx)
            } else {
                RenderSingleNode(child, childCtx)
            }
        }
    }
}

@Composable
private fun RenderListItem(
    node: RikkaNode.ElementNode,
    props: Map<String, Any?>,
    ctx: RenderCtx,
    marker: String,
    index: Int,
) {
    val iconName = props["icon"]?.toString()
    Row(
        modifier = Modifier.fillBlockWidth(ctx),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.Top,
    ) {
        when {
            !iconName.isNullOrBlank() -> Box(modifier = Modifier.padding(top = 3.dp)) {
                RikkaUiIcons.RikkaIcon(name = iconName, size = 15.dp, tint = ctx.palette.accent, variant = "line")
            }
            marker == "number" -> Box(
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(acrylicSubSurfaceTint()),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = index.toString(),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            marker == "check" -> Box(
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(ctx.palette.success.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Text("✓", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ctx.palette.success)
            }
            marker != "none" -> Box(
                modifier = Modifier
                    .padding(top = 8.dp)
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant),
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            RenderInlineFlow(node.children, ctx)
        }
    }
}

@Composable
private fun RenderLink(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val context = LocalContext.current
    val rawHref = (props["href"] ?: props["xlink:href"])?.toString()
    val href = if (RikkaUiChecker.isBlockedUrl(rawHref)) "" else RichContentParser.normalizeExternalUrl(rawHref)
    val clickExpr = findHandlerExpr(node, "click")
    val txt = collectPlainText(node.children, ctx)
    if (txt.isEmpty()) return
    InlineMathText(
        text = txt,
        fontSize = 14.sp,
        color = ctx.palette.accent,
        textDecoration = TextDecoration.Underline,
        modifier = Modifier.clickable {
            if (clickExpr != null) ctx.surface.runHandler(clickExpr, ctx.scope)
            else if (href.isNotEmpty()) context.openUrl(href)
        },
    )
}

// ==================== Glassmorphic Catalog Components ====================

private fun formatSliderEndpoint(value: Double): String {
    if (!value.isFinite()) return "—"
    if (abs(value) < 1e-9) return "0"
    val q = value / PI
    for (d in intArrayOf(1, 2, 3, 4, 6)) {
        val n = round(q * d).toInt()
        if (n != 0 && abs(n) <= 24 && abs(q * d - n) < 1e-6 * d) {
            val sign = if (n < 0) "−" else ""
            val numPart = if (abs(n) == 1) "" else abs(n).toString()
            return "$sign${numPart}π${if (d == 1) "" else "/$d"}"
        }
    }
    val a = abs(value)
    if (a >= 1e5 || a < 1e-3) return String.format(Locale.ROOT, "%.2g", value)
    val scale = when {
        a >= 1000.0 -> 1.0
        a >= 100.0 -> 10.0
        a >= 10.0 -> 100.0
        else -> 1000.0
    }
    return RikkaUiExpr.formatNum(round(value * scale) / scale)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderSlider(
    node: RikkaNode.ElementNode,
    props: Map<String, Any?>,
    ctx: RenderCtx,
    forcedKind: String? = null,
) {
    val model = resolveRikkaSliderModel(props, forcedKind = forcedKind, onWarn = ctx.surface::warnRuntime)
    val range = model.range
    val isInterval = model.isInterval
    val isContinuous = model.isContinuous
    val bounds = model.bounds
    val label = props["label"]?.toString().orEmpty()
    val unit = props["unit"]?.toString().orEmpty()
    val leftBrk = if (bounds.leftOpen) "(" else "["
    val rightBrk = if (bounds.rightOpen) ")" else "]"
    val curPair = model.currentRange
    val defaultText = if (isInterval && curPair != null) {
        if (isContinuous || props["bounds"] != null) {
            "$leftBrk${formatSliderEndpoint(curPair.first)}, ${formatSliderEndpoint(curPair.second)}$rightBrk$unit"
        } else {
            "${formatSliderEndpoint(curPair.first)} ~ ${formatSliderEndpoint(curPair.second)}$unit"
        }
    } else {
        RikkaUiExpr.formatNum(model.current) + unit
    }
    val valueText = props["valueText"]?.toString() ?: defaultText
    val snappedA = if (isInterval && curPair != null) model.snapAt(curPair.first) else null
    val snappedB = if (isInterval && curPair != null) model.snapAt(curPair.second) else model.snapAt(model.current)
    val snapDesc = buildList {
        snappedA?.label?.takeIf { it.isNotBlank() }?.let { add("起点吸附 $it") }
        snappedB?.label?.takeIf { it.isNotBlank() }?.let {
            add(if (isInterval) "终点吸附 $it" else "吸附 $it")
        }
    }.joinToString("，")
    val sliderStateDesc = if (snapDesc.isNotEmpty()) "$valueText · $snapDesc" else valueText
    val bindExpr = findBindExpr(node, "value")
    val bindBoundsExpr = findBindExpr(node, "bounds")
    val onChangeExpr = findHandlerExpr(node, "change")
    val enabled = bindExpr != null || onChangeExpr != null || bindBoundsExpr != null
    val allowPan = props["pan"] != false

    fun commitBounds(nextLeftOpen: Boolean, nextRightOpen: Boolean) {
        val code = (if (nextLeftOpen) "(" else "[") + (if (nextRightOpen) ")" else "]")
        if (bindBoundsExpr != null) ctx.surface.writeBinding(bindBoundsExpr, code, ctx.scope)
    }

    fun commitScalar(next: Double, snapRadiusFrac: Double = 0.0) {
        val resolved = model.resolveWrite(next, snapRadiusFrac) ?: return
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, resolved, ctx.scope)
        if (onChangeExpr != null) ctx.surface.runHandler(onChangeExpr, ctx.scope, resolved)
    }

    fun commitInterval(a: Double, b: Double, anchor: String? = null, snapRadiusFrac: Double = 0.0) {
        val pair = model.resolveIntervalWrite(a, b, anchor, snapRadiusFrac) ?: return
        val out = listOf(pair.first, pair.second)
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, out, ctx.scope)
        if (onChangeExpr != null) ctx.surface.runHandler(onChangeExpr, ctx.scope, out)
    }

    fun commitExactInterval(pair: Pair<Double, Double>?) {
        if (pair == null) return
        val out = listOf(pair.first, pair.second)
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, out, ctx.scope)
        if (onChangeExpr != null) ctx.surface.runHandler(onChangeExpr, ctx.scope, out)
    }

    val latestModel = rememberUpdatedState(model)
    val latestCurPair = rememberUpdatedState(curPair)

    val hasPresets = props["presets"] is List<*>
    val rawMarkList = (props["presets"] as? List<*>) ?: (props["marks"] as? List<*>)
    val scalarMarks: List<Triple<Double, Double, String>> = if (!isInterval) {
        rawMarkList?.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val mv = RikkaUiExpr.toDouble(m["value"])
            if (!mv.isFinite()) return@mapNotNull null
            Triple(mv, model.fracOf(mv), m["label"]?.toString() ?: RikkaUiExpr.formatNum(mv))
        }.orEmpty()
    } else emptyList()
    val intervalPresets: List<Pair<Pair<Double, Double>, String>> = if (isInterval) {
        rawMarkList?.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            val pairList = m["value"] as? List<*> ?: return@mapNotNull null
            val a = RikkaUiExpr.toDouble(pairList.getOrNull(0))
            val b = RikkaUiExpr.toDouble(pairList.getOrNull(1))
            if (!a.isFinite() || !b.isFinite()) return@mapNotNull null
            val lbl = m["label"]?.toString() ?: "${RikkaUiExpr.formatNum(a)}~${RikkaUiExpr.formatNum(b)}"
            (a to b) to lbl
        }.orEmpty()
    } else emptyList()

    val fStart = if (isInterval && curPair != null) model.fracOf(curPair.first).toFloat().coerceIn(0f, 1f) else 0f
    val fEnd = if (isInterval && curPair != null) model.fracOf(curPair.second).toFloat().coerceIn(0f, 1f) else model.fraction

    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        AdaptiveKeyValueRow(
            gap = 8.dp,
            minLeadReadableDp = 78.dp,
            minTrailReadableDp = 56.dp,
            maxTrailFraction = 0.50f,
            trailCanWrap = true,
            modifier = Modifier.fillBlockWidth(ctx),
            leading = {
                if (label.isNotEmpty()) {
                    InlineMathText(
                        text = label,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            trailing = {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(acrylicSubSurfaceTint())
                        .border(0.75.dp, acrylicDividerColor(), RoundedCornerShape(999.dp))
                        .padding(horizontal = if (isInterval && bindBoundsExpr != null) 6.dp else 9.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (isInterval && bindBoundsExpr != null && props["valueText"] == null && curPair != null) {
                        Text(
                            text = leftBrk,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (bounds.leftOpen) ctx.palette.warning else ctx.palette.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { commitBounds(!bounds.leftOpen, bounds.rightOpen) }
                                .padding(horizontal = 3.dp),
                        )
                        Text(
                            text = "${formatSliderEndpoint(curPair.first)}, ${formatSliderEndpoint(curPair.second)}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                        )
                        Text(
                            text = rightBrk,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (bounds.rightOpen) ctx.palette.warning else ctx.palette.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { commitBounds(bounds.leftOpen, !bounds.rightOpen) }
                                .padding(horizontal = 3.dp),
                        )
                        if (unit.isNotEmpty()) {
                            Text(text = unit, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                        }
                    } else {
                        InlineMathText(
                            text = valueText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                }
            },
        )

        val sliderLabel = label.ifEmpty { stringResource(R.string.rikka_slider_label) }
        val accent = ctx.palette.accent
        val surfaceColor = ctx.palette.surface
        val trackBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (ctx.dark) 0.22f else 0.16f)
        val forbidColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (ctx.dark) 0.48f else 0.42f)
        val dangerColor = ctx.palette.danger
        val warningColor = ctx.palette.warning

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .semantics {
                    contentDescription = sliderLabel
                    stateDescription = sliderStateDesc
                }
                .then(
                    if (!enabled) Modifier
                    else Modifier
                        .pointerInput(isInterval, allowPan, node, ctx.scope) {
                            detectTapGestures { offset ->
                                val m = latestModel.value
                                val padPx = 8.dp.toPx()
                                val trackW = (size.width - padPx * 2f).coerceAtLeast(1f)
                                val frac = ((offset.x - padPx) / trackW).coerceIn(0f, 1f).toDouble()
                                val snapRad = (5.5.dp.toPx() / trackW).toDouble().coerceIn(0.01, 0.022)
                                val raw = m.valAt(frac)
                                if (!isInterval) {
                                    commitScalar(raw, if (m.snaps.isNotEmpty()) snapRad else 0.0)
                                } else {
                                    val pair = latestCurPair.value ?: return@detectTapGestures
                                    val fa = m.fracOf(pair.first)
                                    val fb = m.fracOf(pair.second)
                                    val anchor = if (abs(frac - fa) <= abs(frac - fb)) "start" else "end"
                                    if (anchor == "start") commitInterval(raw, pair.second, "start", if (m.snaps.isNotEmpty()) snapRad else 0.0)
                                    else commitInterval(pair.first, raw, "end", if (m.snaps.isNotEmpty()) snapRad else 0.0)
                                }
                            }
                        }
                        .pointerInput(isInterval, allowPan, node, ctx.scope) {
                            var dragMode: String? = null
                            var downX = 0f
                            var downFrac = 0.0
                            var initPair = 0.0 to 1.0
                            detectHorizontalDragGestures(
                                onDragStart = { startOffset ->
                                    ctx.isDraggingControl.value = true
                                    val m = latestModel.value
                                    val padPx = 8.dp.toPx()
                                    val trackW = (size.width - padPx * 2f).coerceAtLeast(1f)
                                    downX = startOffset.x
                                    downFrac = ((startOffset.x - padPx) / trackW).coerceIn(0f, 1f).toDouble()
                                    if (!isInterval) {
                                        dragMode = "single"
                                    } else {
                                        val pair = latestCurPair.value ?: (m.range.min to m.range.max)
                                        initPair = pair
                                        val fa = m.fracOf(pair.first)
                                        val fb = m.fracOf(pair.second)
                                        val dStartPx = abs((downFrac - fa) * trackW)
                                        val dEndPx = abs((downFrac - fb) * trackW)
                                        val gapPx = (fb - fa) * trackW
                                        val hitPx = 18.dp.toPx()
                                        dragMode = when {
                                            dStartPx <= hitPx && dEndPx <= hitPx && gapPx < 24.dp.toPx() -> "pending"
                                            dStartPx <= hitPx && dStartPx <= dEndPx -> "start"
                                            dEndPx <= hitPx -> "end"
                                            allowPan && downFrac > fa && downFrac < fb && gapPx >= 28.dp.toPx() -> "pan"
                                            else -> if (dStartPx <= dEndPx) "start" else "end"
                                        }
                                    }
                                },
                                onDragEnd = { ctx.isDraggingControl.value = false; dragMode = null },
                                onDragCancel = { ctx.isDraggingControl.value = false; dragMode = null },
                                onHorizontalDrag = { change, _ ->
                                    change.consume()
                                    val m = latestModel.value
                                    val padPx = 8.dp.toPx()
                                    val trackW = (size.width - padPx * 2f).coerceAtLeast(1f)
                                    val curF = ((change.position.x - padPx) / trackW).coerceIn(0f, 1f).toDouble()
                                    val snapRad = (5.5.dp.toPx() / trackW).toDouble().coerceIn(0.01, 0.022)
                                    if (dragMode == "pending") {
                                        if (abs(change.position.x - downX) < 3.dp.toPx()) return@detectHorizontalDragGestures
                                        dragMode = if (change.position.x < downX) "start" else "end"
                                    }
                                    when (dragMode) {
                                        "single" -> commitScalar(m.valAt(curF), if (m.snaps.isNotEmpty()) snapRad else 0.0)
                                        "pan" -> {
                                            var nextPair = m.panInterval(initPair, curF - downFrac)
                                            if (nextPair != null && m.snaps.isNotEmpty()) {
                                                val tight = snapRad * 0.55
                                                val sA = m.applySnap(nextPair.first, tight)
                                                val sB = m.applySnap(nextPair.second, tight)
                                                if (sA.snap != null) nextPair = m.panInterval(initPair, m.fracOf(sA.value) - m.fracOf(initPair.first)) ?: nextPair
                                                else if (sB.snap != null) nextPair = m.panInterval(initPair, m.fracOf(sB.value) - m.fracOf(initPair.second)) ?: nextPair
                                            }
                                            commitExactInterval(nextPair)
                                        }
                                        "start" -> commitInterval(m.valAt(curF), initPair.second, "start", if (m.snaps.isNotEmpty()) snapRad else 0.0)
                                        "end" -> commitInterval(initPair.first, m.valAt(curF), "end", if (m.snaps.isNotEmpty()) snapRad else 0.0)
                                    }
                                },
                            )
                        },
                ),
        ) {
            val padPx = 8.dp.toPx()
            val trackW = (size.width - padPx * 2f).coerceAtLeast(1f)
            val cy = size.height / 2f
            val railH = 4.dp.toPx()
            val corner = CornerRadius(railH / 2f, railH / 2f)

            // Base rail
            drawRoundRect(
                color = trackBg,
                topLeft = Offset(padPx, cy - railH / 2f),
                size = Size(trackW, railH),
                cornerRadius = corner,
            )
            // Active fill
            val fillL = padPx + fStart * trackW
            val fillW = ((fEnd - fStart) * trackW).coerceAtLeast(0f)
            if (fillW > 0f) {
                drawRoundRect(
                    color = if (enabled) accent else accent.copy(alpha = 0.45f),
                    topLeft = Offset(fillL, cy - railH / 2f),
                    size = Size(fillW, railH),
                    cornerRadius = corner,
                )
            }
            // Forbidden intervals & isolated forbidden points (fit)
            for ((fa, fb) in model.forbiddenRanges) {
                val x0 = padPx + fa.toFloat().coerceIn(0f, 1f) * trackW
                val wSeg = ((fb - fa).toFloat() * trackW).coerceAtLeast(4.dp.toPx())
                drawRoundRect(
                    color = forbidColor,
                    topLeft = Offset(x0, cy - railH * 0.7f),
                    size = Size(wSeg, railH * 1.4f),
                    cornerRadius = corner,
                )
            }
            for (fp in model.forbiddenPoints) {
                val fx = padPx + fp.frac.toFloat().coerceIn(0f, 1f) * trackW
                drawCircle(surfaceColor, 3.5.dp.toPx(), Offset(fx, cy))
                drawCircle(dangerColor, 3.5.dp.toPx(), Offset(fx, cy), style = Stroke(width = 1.5.dp.toPx()))
            }
            // Subtle discrete micro-ticks (<= 20 steps)
            if (!isContinuous && model.tickCount in 2..20) {
                for (i in 0..model.tickCount) {
                    val f = i.toFloat() / model.tickCount
                    val onFill = f >= fStart - 1e-5f && f <= fEnd + 1e-5f
                    drawCircle(
                        color = if (onFill) Color.White.copy(alpha = 0.75f) else forbidColor,
                        radius = 1.4.dp.toPx(),
                        center = Offset(padPx + f * trackW, cy),
                    )
                }
            }
            // Snap & pole markers (poles displayed as dashed red-amber ring, never snap)
            val poleDash = PathEffect.dashPathEffect(floatArrayOf(4f, 3f))
            for (sp in model.snaps) {
                val sx = padPx + model.fracOf(sp.value).toFloat().coerceIn(0f, 1f) * trackW
                val hit = (snappedA != null && snappedA.value == sp.value) ||
                    (snappedB != null && snappedB.value == sp.value)
                when (sp.kind) {
                    "pole" -> {
                        drawCircle(surfaceColor, 3.8.dp.toPx(), Offset(sx, cy))
                        drawCircle(dangerColor, 3.8.dp.toPx(), Offset(sx, cy), style = Stroke(width = 1.5.dp.toPx(), pathEffect = poleDash))
                    }
                    "break" -> {
                        if (hit) drawCircle(warningColor.copy(alpha = 0.26f), 5.6.dp.toPx(), Offset(sx, cy))
                        drawCircle(surfaceColor, if (hit) 3.9.dp.toPx() else 3.3.dp.toPx(), Offset(sx, cy))
                        drawCircle(warningColor, if (hit) 3.9.dp.toPx() else 3.3.dp.toPx(), Offset(sx, cy), style = Stroke(width = if (hit) 2.dp.toPx() else 1.5.dp.toPx()))
                    }
                    else -> {
                        if (hit) drawCircle(accent.copy(alpha = 0.26f), 5.2.dp.toPx(), Offset(sx, cy))
                        drawCircle(
                            if (hit) accent else accent.copy(alpha = 0.78f),
                            if (hit) 3.2.dp.toPx() else 2.5.dp.toPx(),
                            Offset(sx, cy),
                        )
                    }
                }
            }
            // Thumb(s): closed = solid accent with surface border, open = hollow ring; highlight when snapped
            val thumbR = 7.dp.toPx()
            fun drawThumb(frac: Float, isOpen: Boolean, snapped: SliderSnap?) {
                val tx = padPx + frac * trackW
                if (snapped != null) {
                    val snapRing = if (snapped.kind == "break") warningColor else accent
                    drawCircle(snapRing.copy(alpha = 0.28f), thumbR + 3.5.dp.toPx(), Offset(tx, cy))
                }
                if (isOpen) {
                    drawCircle(surfaceColor, thumbR, Offset(tx, cy))
                    drawCircle(accent, thumbR, Offset(tx, cy), style = Stroke(width = 2.4.dp.toPx()))
                } else {
                    drawCircle(accent, thumbR, Offset(tx, cy))
                    drawCircle(surfaceColor, thumbR, Offset(tx, cy), style = Stroke(width = 2.dp.toPx()))
                }
            }
            if (isInterval) {
                drawThumb(fStart, bounds.leftOpen, snappedA)
                drawThumb(fEnd, bounds.rightOpen, snappedB)
            } else {
                drawThumb(fEnd, false, snappedB)
            }
        }

        if (isInterval && intervalPresets.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                intervalPresets.forEach { (pair, ml) ->
                    val active = curPair != null &&
                        abs(model.fracOf(curPair.first) - model.fracOf(pair.first)) < 0.015 &&
                        abs(model.fracOf(curPair.second) - model.fracOf(pair.second)) < 0.015
                    Text(
                        text = ml,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (active) ctx.palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (active) ctx.palette.accent.copy(alpha = 0.12f) else acrylicSubSurfaceTint())
                            .border(0.75.dp, if (active) ctx.palette.accent.copy(alpha = 0.45f) else acrylicDividerColor(), RoundedCornerShape(7.dp))
                            .clickable(enabled = enabled) { commitInterval(pair.first, pair.second) }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        } else if (!isInterval && scalarMarks.isNotEmpty()) {
            val sortedFracs = scalarMarks.map { it.second }.sorted()
            val canPosition = !hasPresets && scalarMarks.size in 2..6 &&
                scalarMarks.all { it.third.length <= 10 } &&
                (1 until sortedFracs.size).all { sortedFracs[it] - sortedFracs[it - 1] >= 0.14 }
            if (canPosition) {
                Layout(
                    content = {
                        scalarMarks.forEach { (mv, _, ml) ->
                            val tol = if (isContinuous) (range.max - range.min) * 0.008 else model.step / 2.0
                            val active = abs(model.current - mv) <= tol
                            Text(
                                text = ml,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) ctx.palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = enabled) { commitScalar(mv) }
                                    .padding(horizontal = 3.dp, vertical = 1.dp),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 7.dp),
                ) { measurables, constraints ->
                    val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0)) }
                    val h = placeables.maxOfOrNull { it.height } ?: 0
                    layout(constraints.maxWidth, h) {
                        placeables.forEachIndexed { idx, p ->
                            val frac = scalarMarks[idx].second.toFloat().coerceIn(0f, 1f)
                            val rawX = (frac * constraints.maxWidth - p.width / 2f).roundToInt()
                            val x = rawX.coerceIn(0, (constraints.maxWidth - p.width).coerceAtLeast(0))
                            p.placeRelative(x, 0)
                        }
                    }
                }
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    scalarMarks.forEach { (mv, _, ml) ->
                        val tol = if (isContinuous) (range.max - range.min) * 0.008 else model.step / 2.0
                        val active = abs(model.current - mv) <= tol
                        Text(
                            text = ml,
                            fontSize = 11.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) ctx.palette.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (active) ctx.palette.accent.copy(alpha = 0.12f) else acrylicSubSurfaceTint())
                                .border(0.75.dp, if (active) ctx.palette.accent.copy(alpha = 0.45f) else acrylicDividerColor(), RoundedCornerShape(7.dp))
                                .clickable(enabled = enabled) { commitScalar(mv) }
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RenderSegmented(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val rawOpts = props["options"] as? List<*> ?: emptyList<Any?>()
    val items: List<Pair<Any, String>> = rawOpts.mapNotNull { opt ->
        when (opt) {
            null -> null
            is String -> opt to opt
            is Number -> opt to RikkaUiExpr.formatNum(opt.toDouble())
            is Map<*, *> -> {
                val v = opt["value"] ?: return@mapNotNull null
                val l = opt["label"]?.toString() ?: v.toString()
                v to l
            }
            else -> null
        }
    }
    if (items.isEmpty()) return

    val activeVal = props["value"]
    val bindExpr = findBindExpr(node, "value")
    val changeExpr = findHandlerExpr(node, "change")
    val small = props["size"]?.toString() == "sm"
    val blockProp = props["block"]
    val fillWidth = if (blockProp != null) RikkaUiExpr.isTruthy(blockProp) else !ctx.inRow

    fun select(v: Any) {
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, v, ctx.scope)
        if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, v)
    }

    @Composable
    fun TabPill(v: Any, label: String, modifier: Modifier) {
        val active = activeVal?.toString() == v.toString() ||
            (activeVal is Number && v is Number && activeVal.toDouble() == v.toDouble())
        val activeBg = MaterialTheme.colorScheme.primary
        val activeFg = MaterialTheme.colorScheme.onPrimary
        val inactiveBg = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (ctx.dark) 0.52f else 0.72f)
        Box(
            modifier = modifier
                .heightIn(min = if (small) 38.dp else 42.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (active) activeBg else inactiveBg)
                .border(
                    width = 0.75.dp,
                    color = if (active) Color.Transparent else acrylicDividerColor(),
                    shape = RoundedCornerShape(12.dp),
                )
                .semantics {
                    role = Role.Tab
                    selected = active
                }
                .clickable { select(v) }
                .padding(horizontal = if (small) 8.dp else 10.dp, vertical = if (small) 6.dp else 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = if (small) 12.sp else 13.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                color = if (active) activeFg else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (!fillWidth) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items.forEach { (v, l) -> TabPill(v, l, Modifier) }
        }
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.35f)
        val minPillWidth = (76f * fontScale).dp
        val perItemWidth = (maxWidth - 6.dp * (items.size - 1).coerceAtLeast(0)) / items.size
        val cols = when {
            maxWidth < minPillWidth * 2 + 6.dp && items.any { it.second.length >= 4 } -> 1
            (items.size >= 4 && items.any { it.second.length >= 4 }) || perItemWidth < minPillWidth -> 2
            else -> items.size
        }.coerceAtLeast(1)

        if (cols >= items.size) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items.forEach { (v, l) -> TabPill(v, l, Modifier.weight(1f)) }
            }
        } else if (cols == 1) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items.forEach { (v, l) -> TabPill(v, l, Modifier.fillMaxWidth()) }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        pair.forEach { (v, l) -> TabPill(v, l, Modifier.weight(1f)) }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

private fun contrastRatio(a: Color, b: Color): Float {
    val la = a.luminance()
    val lb = b.luminance()
    val lighter = max(la, lb)
    val darker = min(la, lb)
    return (lighter + 0.05f) / (darker + 0.05f)
}

@Composable
private fun RenderButton(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val variant = props["variant"]?.toString()?.lowercase() ?: "outline"
    val tone = props["tone"]?.toString()?.lowercase() ?: "default"
    val small = props["size"]?.toString()?.lowercase() == "sm"
    val disabled = RikkaUiExpr.isTruthy(props["disabled"])
    val block = RikkaUiExpr.isTruthy(props["block"])
    val iconName = props["icon"]?.toString()
    val clickExpr = findHandlerExpr(node, "click")
    val label = collectPlainText(node.children, ctx)

    val semantic = when (tone) {
        "accent" -> ctx.palette.accent
        "success" -> ctx.palette.success
        "warning" -> ctx.palette.warning
        "danger" -> ctx.palette.danger
        else -> if (ctx.dark) Color(0xFF334155) else Color(0xFF1E293B)
    }

    val (bg, fg, border) = if (disabled) {
        Triple(
            if (ctx.dark) Color(0xFF222B3D) else Color(0xFFE8EDF4),
            if (ctx.dark) Color(0xFFB8C4D9) else Color(0xFF475569),
            if (ctx.dark) Color(0xFF465066) else Color(0xFFCBD5E1),
        )
    } else when (variant) {
        "solid" -> {
            val darkInk = Color(0xFF0F172A)
            val fgCol = if (contrastRatio(semantic, Color.White) >= contrastRatio(semantic, darkInk)) {
                Color.White
            } else {
                darkInk
            }
            Triple(semantic, fgCol, Color.Transparent)
        }
        "soft" -> {
            val tint = if (tone == "default") MaterialTheme.colorScheme.onSurface else semantic
            Triple(
                if (tone == "default") acrylicSubSurfaceTint() else semantic.copy(alpha = if (ctx.dark) 0.20f else 0.14f),
                tint,
                if (tone == "default") acrylicDividerColor() else semantic.copy(alpha = 0.28f),
            )
        }
        "ghost" -> Triple(Color.Transparent, if (tone == "default") MaterialTheme.colorScheme.onSurface else semantic, Color.Transparent)
        else -> Triple(
            if (ctx.dark) Color.White.copy(alpha = 0.05f) else Color.White.copy(alpha = 0.55f),
            if (tone == "default") MaterialTheme.colorScheme.onSurface else semantic,
            if (tone == "default") acrylicDividerColor() else semantic.copy(alpha = 0.45f),
        )
    }

    Row(
        modifier = (if (block) Modifier.fillMaxWidth() else Modifier)
            .heightIn(min = if (small) 38.dp else 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .then(
                if (border != Color.Transparent) Modifier.border(0.9.dp, border, RoundedCornerShape(10.dp))
                else Modifier
            )
            .semantics { role = Role.Button }
            .clickable(enabled = !disabled && clickExpr != null) {
                if (clickExpr != null) ctx.surface.runHandler(
                    expr = clickExpr,
                    scope = ctx.scope,
                    origin = RikkaHandlerOrigin.USER_BUTTON,
                    exportPng = ctx.onExportPng,
                )
            }
            .padding(horizontal = if (small) 10.dp else 13.dp, vertical = if (small) 6.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!iconName.isNullOrBlank()) {
            RikkaUiIcons.RikkaIcon(name = iconName, size = if (small) 13.dp else 15.dp, tint = fg, variant = "line")
        }
        if (label.isNotEmpty()) {
            Text(
                text = label,
                fontSize = if (small) 12.sp else 13.sp,
                fontWeight = FontWeight.Medium,
                color = fg,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RenderStepper(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val model = resolveRikkaStepperModel(props, onWarn = ctx.surface::warnRuntime)
    val step = model.step
    val curVal = model.current
    val label = props["label"]?.toString().orEmpty()
    val unit = props["unit"]?.toString().orEmpty()
    val bindExpr = findBindExpr(node, "value")
    val changeExpr = findHandlerExpr(node, "change")

    fun write(next: Double, dir: Int) {
        val rounded = model.resolveWrite(next, directionHint = dir) ?: return
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, rounded, ctx.scope)
        if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, rounded)
    }

    AdaptiveKeyValueRow(
        gap = 8.dp,
        minLeadReadableDp = 78.dp,
        minTrailReadableDp = 108.dp,
        trailCanWrap = false,
        alignStackedTrailEnd = label.isNotEmpty(),
        modifier = Modifier.fillBlockWidth(ctx),
        leading = {
            if (label.isNotEmpty()) {
                InlineMathText(
                    text = label,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailing = {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(acrylicSubSurfaceTint())
                    .border(0.75.dp, acrylicDividerColor(), RoundedCornerShape(999.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepperBtn(
                    enabled = model.canDecrease,
                    symbol = "−",
                    description = if (label.isNotEmpty()) "Decrease $label" else "Decrease",
                    ctx = ctx,
                ) { write(curVal - step, -1) }
                Text(
                    text = RikkaUiExpr.formatNum(curVal) + if (unit.isNotEmpty()) " $unit" else "",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(min = 28.dp),
                    textAlign = TextAlign.Center,
                )
                StepperBtn(
                    enabled = model.canIncrease,
                    symbol = "+",
                    description = if (label.isNotEmpty()) "Increase $label" else "Increase",
                    ctx = ctx,
                ) { write(curVal + step, 1) }
            }
        },
    )
}

@Composable
private fun StepperBtn(
    enabled: Boolean,
    symbol: String,
    description: String,
    ctx: RenderCtx,
    onClick: () -> Unit,
) {
    // 44dp accessible hit target wrapping a sleek 32dp visual circular button
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .semantics {
                role = Role.Button
                contentDescription = description
            }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = if (ctx.dark) 0.72f else 0.92f))
                .border(0.6.dp, acrylicDividerColor(), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = symbol,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.35f),
            )
        }
    }
}

@Composable
private fun RenderToggle(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val checked = RikkaUiExpr.isTruthy(props["checked"])
    val label = props["label"]?.toString().orEmpty()
    val desc = props["description"]?.toString().orEmpty()
    val bindExpr = findBindExpr(node, "checked")
    val changeExpr = findHandlerExpr(node, "change")

    fun flip(next: Boolean) {
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, next, ctx.scope)
        if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, next)
    }

    AdaptiveKeyValueRow(
        gap = 12.dp,
        minLeadReadableDp = 84.dp,
        minTrailReadableDp = 56.dp,
        trailCanWrap = false,
        alignStackedTrailEnd = true,
        modifier = Modifier
            .fillBlockWidth(ctx)
            .heightIn(min = 48.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Switch
                stateDescription = if (checked) "On" else "Off"
            }
            .clickable { flip(!checked) }
            .padding(vertical = 2.dp),
        leading = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                InlineMathText(text = label, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                if (desc.isNotEmpty()) {
                    InlineMathText(text = desc, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = ::flip,
                colors = SwitchDefaults.colors(checkedTrackColor = ctx.palette.accent),
            )
        },
    )
}

@Composable
private fun RenderMetricRow(props: Map<String, Any?>, ctx: RenderCtx) {
    val label = props["label"]?.toString().orEmpty()
    val value = RikkaUiExpr.displayValue(props["value"]) ?: props["value"]?.toString().orEmpty()
    val sub = props["sub"]?.toString().orEmpty()
    val iconName = props["icon"]?.toString()
    val valColor = toneColor(props["tone"], ctx.palette, MaterialTheme.colorScheme.onSurface)
    val minLead = if (iconName.isNullOrBlank()) 82.dp else 102.dp

    AdaptiveKeyValueRow(
        gap = 10.dp,
        stackedGap = 3.dp,
        minLeadReadableDp = minLead,
        minTrailReadableDp = 64.dp,
        maxTrailFraction = 0.46f,
        trailCanWrap = true,
        alignStackedTrailEnd = false,
        modifier = Modifier
            .fillBlockWidth(ctx)
            .padding(vertical = 3.dp),
        leading = {
            Column(
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!iconName.isNullOrBlank()) {
                        RikkaUiIcons.RikkaIcon(
                            name = iconName,
                            size = 14.dp,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            variant = "line",
                        )
                    }
                    InlineMathText(
                        text = label,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (sub.isNotEmpty()) {
                    InlineMathText(
                        text = sub,
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.80f),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        trailing = {
            InlineMathText(
                text = value,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = valColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            )
        },
    )
}

@Composable
private fun RenderCallout(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val tone = props["tone"]?.toString()?.lowercase() ?: "info"
    val title = props["title"]?.toString().orEmpty()
    val iconName = props["icon"]?.toString() ?: when (tone) {
        "success" -> "circle-check"
        "warning" -> "triangle-alert"
        "danger" -> "circle-x"
        "neutral", "accent" -> "sparkles"
        else -> "info"
    }
    val accent = when (tone) {
        "success" -> ctx.palette.success
        "warning" -> ctx.palette.warning
        "danger" -> ctx.palette.danger
        "neutral", "accent" -> ctx.palette.accent
        else -> ctx.palette.info
    }

    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillBlockWidth(ctx)
            .acrylicSurface(shape = shape, highOpacity = false)
            .background(accent.copy(alpha = if (ctx.dark) 0.13f else 0.08f), shape)
            .border(1.dp, accent.copy(alpha = if (ctx.dark) 0.34f else 0.25f), shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(modifier = Modifier.padding(top = 2.dp)) {
            RikkaUiIcons.RikkaIcon(name = iconName, size = 18.dp, tint = accent, variant = "line")
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (title.isNotEmpty()) {
                InlineMathText(
                    text = title,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            RenderInlineFlow(node.children, ctx.copy(inRow = false))
        }
    }
}

@Composable
private fun RenderProgress(props: Map<String, Any?>, ctx: RenderCtx) {
    val maxVal = RikkaUiExpr.toDouble(props["max"]).let { if (it.isFinite() && it > 0.0) it else 100.0 }
    val curVal = RikkaUiExpr.toDouble(props["value"]).let { if (it.isFinite()) it else 0.0 }
    val pct = (curVal / maxVal).toFloat().coerceIn(0f, 1f)
    val shouldAnimate = props["animate"] == null || RikkaUiExpr.isTruthy(props["animate"])
    val animatedPct = rikkaAnimatedFloat(pct, shouldAnimate && !ctx.isDraggingControl.value)
    val label = props["label"]?.toString().orEmpty()
    val valueText = props["valueText"]?.toString() ?: "${(pct * 100f).roundToInt()}%"
    val tone = props["tone"]?.toString()?.lowercase() ?: "accent"

    val barBrush = when (tone) {
        "success" -> Brush.horizontalGradient(listOf(ctx.palette.success, ctx.palette.success.copy(alpha = 0.8f)))
        "warning" -> Brush.horizontalGradient(listOf(ctx.palette.warning, ctx.palette.warning.copy(alpha = 0.8f)))
        "danger" -> Brush.horizontalGradient(listOf(ctx.palette.danger, ctx.palette.danger.copy(alpha = 0.8f)))
        "info" -> Brush.horizontalGradient(listOf(ctx.palette.info, ctx.palette.accent))
        else -> Brush.horizontalGradient(listOf(ctx.palette.accent, lerp(ctx.palette.accent, MaterialTheme.colorScheme.tertiary, 0.45f)))
    }
    val trackBg = MaterialTheme.colorScheme.onSurface.copy(alpha = if (ctx.dark) 0.12f else 0.09f)

    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (label.isNotEmpty() || valueText.isNotEmpty()) {
            AdaptiveKeyValueRow(
                gap = 8.dp,
                minLeadReadableDp = 78.dp,
                minTrailReadableDp = 48.dp,
                maxTrailFraction = 0.45f,
                trailCanWrap = true,
                modifier = Modifier.fillBlockWidth(ctx),
                leading = {
                    if (label.isNotEmpty()) {
                        InlineMathText(
                            text = label,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                trailing = {
                    if (valueText.isNotEmpty()) {
                        InlineMathText(
                            text = valueText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                },
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(trackBg),
        ) {
            if (animatedPct > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(animatedPct)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(999.dp))
                        .background(barBrush),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderStat(props: Map<String, Any?>, ctx: RenderCtx) {
    val label = props["label"]?.toString().orEmpty()
    val rawVal = RikkaUiExpr.displayValue(props["value"]) ?: props["value"]?.toString().orEmpty()
    val unit = props["unit"]?.toString().orEmpty()
    val delta = props["delta"]?.toString().orEmpty()
    val trend = props["trend"]?.toString()?.lowercase()
    val caption = props["caption"]?.toString().orEmpty()
    val iconName = props["icon"]?.toString()
    val toneStr = props["tone"]?.toString()
    val valColor = toneColor(toneStr, ctx.palette, MaterialTheme.colorScheme.onSurface)
    val iconTint = if (!toneStr.isNullOrBlank() && toneStr.lowercase() !in setOf("default", "muted", "foreground")) {
        valColor
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (label.isNotEmpty() || !iconName.isNullOrBlank()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!iconName.isNullOrBlank()) {
                    RikkaUiIcons.RikkaIcon(
                        name = iconName,
                        size = 14.dp,
                        tint = iconTint,
                        variant = "line",
                    )
                }
                if (label.isNotEmpty()) {
                    InlineMathText(
                        text = label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        InlineMathText(
            text = rawVal + if (unit.isNotEmpty()) " $unit" else "",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = valColor,
            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (delta.isNotEmpty() || caption.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (delta.isNotEmpty()) {
                    val deltaCol = when (trend) {
                        "up" -> ctx.palette.success
                        "down" -> ctx.palette.danger
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val arrow = when (trend) {
                        "up" -> "↑ "
                        "down" -> "↓ "
                        else -> ""
                    }
                    InlineMathText(
                        text = arrow + delta,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = deltaCol,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (caption.isNotEmpty()) {
                    InlineMathText(
                        text = caption,
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun RenderDataTable(props: Map<String, Any?>, ctx: RenderCtx) {
    val dataProp = props["data"]
    val columnsProp = props["columns"]
    val rawRows = remember(dataProp) { RikkaUiDataTablePolicy.parseRows(dataProp) }
    val rawCols = remember(rawRows, columnsProp) {
        RikkaUiDataTablePolicy.parseColumns(rawRows, columnsProp)
    }
    if (rawCols.isEmpty() && (rawRows.isNotEmpty() || dataProp !is List<*> || columnsProp != null)) return

    if (rawRows.isEmpty()) {
        Column(
            modifier = Modifier
                .fillBlockWidth(ctx)
                .acrylicSurface(shape = RoundedCornerShape(14.dp), highOpacity = false)
                .border(1.dp, acrylicDividerColor(), RoundedCornerShape(14.dp))
                .padding(horizontal = 16.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(acrylicSubSurfaceTint()),
                contentAlignment = Alignment.Center,
            ) {
                RikkaUiIcons.RikkaIcon(
                    name = "table",
                    size = 20.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    variant = "line",
                )
            }
            Text(
                text = "暂无数据",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "当前没有可显示的记录",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val sortable = props["sortable"] == null || RikkaUiExpr.isTruthy(props["sortable"])
    var sortKey by remember { mutableStateOf<String?>(null) }
    var sortDesc by remember { mutableStateOf(false) }

    // Keep the full sorted dataset for CSV export, but only materialize bounded pages for Compose.
    val sortedRows = remember(rawRows, sortKey, sortDesc) {
        RikkaUiDataTablePolicy.sortRows(rawRows, sortKey, sortDesc)
    }
    val numericCols = remember(rawRows, rawCols) {
        RikkaUiDataTablePolicy.detectNumericColumns(rawRows, rawCols)
    }
    var visibleCount by remember(rawRows, sortKey, sortDesc) {
        mutableStateOf(RikkaUiDataTablePolicy.PAGE_SIZE)
    }
    val window = remember(sortedRows, rawCols, visibleCount) {
        RikkaUiDataTablePolicy.window(sortedRows, rawCols, visibleCount)
    }

    val headers: List<@Composable () -> Unit> = window.columns.map { column ->
        val isNumeric = column.key in numericCols
        @Composable {
            Box(
                modifier = if (isNumeric) Modifier.fillMaxWidth() else Modifier,
                contentAlignment = if (isNumeric) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(max = 198.dp)
                        .then(
                            if (sortable) {
                                Modifier.clickable {
                                    if (sortKey == column.key) {
                                        if (sortDesc) {
                                            sortKey = null
                                            sortDesc = false
                                        } else {
                                            sortDesc = true
                                        }
                                    } else {
                                        sortKey = column.key
                                        sortDesc = false
                                    }
                                }
                            } else Modifier
                        )
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InlineMathText(
                        text = column.label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (sortable && sortKey == column.key) {
                        Text(text = if (sortDesc) "↓" else "↑", fontSize = 11.sp, color = ctx.palette.accent)
                    }
                }
            }
        }
    }

    // Only create composable lambdas for the currently visible page (<= PAGE_SIZE rows initially).
    val bodyRows: List<List<@Composable () -> Unit>> = window.rows.map { row ->
        window.columns.map { column ->
            val isNumeric = column.key in numericCols
            @Composable {
                val raw = row[column.key]
                val colorTok = RikkaUiDataTablePolicy.cellColorToken(row, column)
                val cellCol = if (colorTok != null) toneColor(colorTok, ctx.palette, MaterialTheme.colorScheme.onSurface)
                else MaterialTheme.colorScheme.onSurface
                val formatted = RikkaUiDataTablePolicy.formattedCellText(row, column)
                val cellWeight = when {
                    colorTok != null -> FontWeight.SemiBold
                    isNumeric -> FontWeight.Medium
                    else -> FontWeight.Normal
                }
                Box(
                    modifier = if (isNumeric) Modifier.fillMaxWidth() else Modifier,
                    contentAlignment = if (isNumeric) Alignment.CenterEnd else Alignment.CenterStart,
                ) {
                    when {
                        formatted != null -> {
                            InlineMathText(
                                text = formatted,
                                fontSize = 12.5.sp,
                                fontWeight = cellWeight,
                                color = cellCol,
                                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                modifier = Modifier
                                    .widthIn(max = 198.dp)
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                        raw is Boolean -> {
                            val dotColor = if (colorTok != null) cellCol
                            else if (raw) ctx.palette.success else ctx.palette.mutedForeground
                            Row(
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                                )
                                Text(
                                    text = if (raw) "是" else "否",
                                    fontSize = 12.5.sp,
                                    fontWeight = if (colorTok != null) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (colorTok != null) cellCol else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        raw == null -> {
                            Text(
                                text = "—",
                                fontSize = 12.5.sp,
                                color = ctx.palette.mutedForeground,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                        else -> {
                            val cell = RikkaUiExpr.displayValue(raw) ?: raw.toString()
                            InlineMathText(
                                text = cell,
                                fontSize = 12.5.sp,
                                fontWeight = cellWeight,
                                color = cellCol,
                                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                                modifier = Modifier
                                    .widthIn(max = 198.dp)
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    val exportable = RikkaUiExpr.isTruthy(props["exportable"])
    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (exportable && sortedRows.isNotEmpty() && ctx.onExportCsv != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(acrylicSubSurfaceTint())
                        .border(0.75.dp, acrylicDividerColor(), RoundedCornerShape(999.dp))
                        .clickable {
                            ctx.onExportCsv.invoke(
                                sortedRows,
                                RikkaUiDataTablePolicy.exportColumns(rawCols),
                            )
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RikkaUiIcons.RikkaIcon(
                        name = "download",
                        size = 12.dp,
                        tint = ctx.palette.accent,
                        variant = "line",
                    )
                    Text(
                        text = stringResource(R.string.rikka_ui_export_csv),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = ctx.palette.accent,
                    )
                }
            }
        }
        DataTable(
            headers = headers,
            rows = bodyRows,
            cellPadding = 6.dp,
            columnMinWidths = List(window.columns.size) { 78.dp },
            columnMaxWidths = window.columns.map { if (it.key in numericCols) Dp.Infinity else 210.dp },
            shape = RoundedCornerShape(14.dp),
            outerBorder = BorderStroke(1.dp, acrylicDividerColor()),
        )
        if (window.columnsCapped) {
            Text(
                text = stringResource(
                    R.string.rikka_ui_table_columns_capped,
                    window.columns.size,
                    window.totalColumns,
                ),
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (window.totalRows > RikkaUiDataTablePolicy.PAGE_SIZE || window.rowsCapped) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (window.rowsCapped) {
                        stringResource(
                            R.string.rikka_ui_table_rows_capped,
                            window.rowLimit,
                            window.totalRows,
                        )
                    } else {
                        stringResource(R.string.rikka_ui_table_total_rows, window.totalRows)
                    },
                    modifier = Modifier.weight(1f),
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (window.hasMoreRows) {
                    TextButton(
                        onClick = {
                            visibleCount = RikkaUiDataTablePolicy.nextVisibleCount(
                                visibleCount,
                                window.totalRows,
                            )
                        },
                    ) {
                        Text(
                            text = stringResource(
                                R.string.rikka_ui_table_show_more,
                                window.remainingRows,
                            ),
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderSourceList(props: Map<String, Any?>, ctx: RenderCtx) {
    val context = LocalContext.current
    val items = (props["items"] as? List<*>)?.mapNotNull { entry ->
        val m = entry as? Map<*, *> ?: return@mapNotNull null
        val url = RichContentParser.normalizeExternalUrl(m["url"]?.toString())
        if (url.isEmpty()) return@mapNotNull null
        val domain = m["domain"]?.toString()?.takeIf { it.isNotBlank() } ?: RichContentParser.extractDomain(url)
        val title = m["title"]?.toString()?.takeIf { it.isNotBlank() } ?: domain
        Triple(domain, title, url)
    }.orEmpty()
    if (items.isEmpty()) return

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items.forEach { (domain, title, url) ->
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(acrylicSubSurfaceTint())
                    .border(0.75.dp, acrylicDividerColor(), RoundedCornerShape(999.dp))
                    .clickable { context.openUrl(url) }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = domain,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ctx.palette.accent,
                    maxLines = 1,
                )
                Text(
                    text = title,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 180.dp),
                )
                RikkaUiIcons.RikkaIcon(
                    name = "external-link",
                    size = 11.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    variant = "line",
                )
            }
        }
    }
}

private fun parseFontWeight(raw: Any?, default: FontWeight): FontWeight = when (raw?.toString()?.trim()?.lowercase()) {
    "regular", "normal", "400" -> FontWeight.Normal
    "medium", "500" -> FontWeight.Medium
    "semibold", "600" -> FontWeight.SemiBold
    "bold", "700" -> FontWeight.Bold
    else -> default
}
