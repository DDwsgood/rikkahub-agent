package me.rerere.rikkahub.ui.components.rikkaui

import android.graphics.Paint
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.InlineMathText
import me.rerere.rikkahub.ui.components.ui.QRCode
import me.rerere.rikkahub.ui.components.ui.acrylicDividerColor
import me.rerere.rikkahub.ui.components.ui.acrylicSubSurfaceTint
import me.rerere.rikkahub.ui.components.ui.acrylicSurface
import me.rerere.rikkahub.ui.modifier.shimmer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Next-generation mobile-first native components for declarative `rikka-ui` v2:
 * `<Collapsible>`, `<Tabs>`/`<Tab>`, `<TextInput>`, `<Steps>`/`<Step>`,
 * `<Flashcard>`, `<Quiz>`, `<QRCode>`, `<Gauge>`, and streaming auto-shimmer.
 */

@Composable
internal fun StreamingAutoShimmerBar(modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(0.62f)
                .height(10.dp)
                .clip(RoundedCornerShape(999.dp))
                .shimmer(
                    isLoading = true,
                    shimmerColor = cs.primary.copy(alpha = 0.28f),
                    backgroundColor = cs.onSurface.copy(alpha = 0.10f),
                    durationMillis = 1350,
                )
                .background(acrylicSubSurfaceTint()),
        )
        Box(
            modifier = Modifier
                .weight(0.38f)
                .height(10.dp)
                .clip(RoundedCornerShape(999.dp))
                .shimmer(
                    isLoading = true,
                    shimmerColor = cs.primary.copy(alpha = 0.22f),
                    backgroundColor = cs.onSurface.copy(alpha = 0.08f),
                    durationMillis = 1350,
                )
                .background(acrylicSubSurfaceTint()),
        )
    }
}

@Composable
internal fun RenderCollapsible(
    node: RikkaNode.ElementNode,
    props: Map<String, Any?>,
    ctx: RenderCtx,
) {
    val title = props["title"]?.toString().orEmpty()
    val badge = props["badge"]?.toString()?.takeIf { it.isNotBlank() }
    val iconName = props["icon"]?.toString()?.takeIf { it.isNotBlank() }
    val defaultOpen = RikkaUiExpr.isTruthy(props["defaultOpen"])
    val bindExpr = findBindExpr(node, "open")
    val changeExpr = findHandlerExpr(node, "change")
    val controlled = props.containsKey("open") || bindExpr != null

    var localOpen by remember(title, defaultOpen) { mutableStateOf(defaultOpen) }
    val isOpen = if (controlled) RikkaUiExpr.isTruthy(props["open"]) else localOpen
    val chevronAngle by animateFloatAsState(
        targetValue = if (isOpen) 180f else 0f,
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "CollapsibleChevron",
    )

    fun toggle() {
        val next = !isOpen
        localOpen = next
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, next, ctx.scope)
        if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, next)
    }

    val expansionState = stringResource(if (isOpen) R.string.rikka_expanded else R.string.rikka_collapsed)
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = Modifier
            .fillBlockWidth(ctx)
            .clip(shape)
            .background(acrylicSubSurfaceTint())
            .border(0.75.dp, acrylicDividerColor(), shape),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .semantics {
                    role = Role.Button
                    stateDescription = expansionState
                }
                .clickable(onClick = ::toggle)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (iconName != null) {
                RikkaUiIcons.RikkaIcon(
                    name = iconName,
                    size = 16.dp,
                    tint = ctx.palette.accent,
                    variant = "line",
                )
            }
            InlineMathText(
                text = title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (badge != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(ctx.palette.accent.copy(alpha = if (ctx.dark) 0.20f else 0.12f))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = badge,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = ctx.palette.accent,
                        maxLines = 1,
                    )
                }
            }
            RikkaUiIcons.RikkaIcon(
                name = "chevron-down",
                size = 16.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                variant = "line",
                modifier = Modifier.rotate(chevronAngle),
            )
        }

        AnimatedVisibility(
            visible = isOpen,
            enter = expandVertically(animationSpec = tween(220, easing = FastOutSlowInEasing)) + fadeIn(tween(180)),
            exit = shrinkVertically(animationSpec = tween(180, easing = FastOutSlowInEasing)) + fadeOut(tween(140)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp, top = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RenderBlockSequence(node.children, ctx.copy(inRow = false))
            }
        }
    }
}

private data class TabEntry(
    val value: String,
    val label: String,
    val icon: String?,
    val badge: String?,
    val bodyNodes: List<RikkaNode>,
    val bodyCtx: RenderCtx,
)

@Composable
internal fun RenderTabs(
    node: RikkaNode.ElementNode,
    props: Map<String, Any?>,
    ctx: RenderCtx,
) {
    val flattened = flattenFlowEntries(node.children, ctx, mergeContiguousText = false)
    val childTabs = flattened.mapNotNull { (child, childCtx) ->
        if (child is RikkaNode.ElementNode && child.name == "Tab") {
            val cProps = evalPropsMap(child, childCtx)
            val v = cProps["value"]?.toString()?.takeIf { it.isNotEmpty() }
                ?: cProps["label"]?.toString()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val lbl = cProps["label"]?.toString()?.takeIf { it.isNotEmpty() } ?: v
            TabEntry(
                value = v,
                label = lbl,
                icon = cProps["icon"]?.toString()?.takeIf { it.isNotBlank() },
                badge = cProps["badge"]?.toString()?.takeIf { it.isNotBlank() },
                bodyNodes = child.children,
                bodyCtx = childCtx.copy(inRow = false),
            )
        } else null
    }

    val tabs = if (RikkaUiVisibility.hasDeclaredElement(node.children, "Tab")) {
        // Explicit <Tab> declarations own the tab set. If every declared tab is hidden,
        // render nothing instead of reviving a hidden page from the legacy options fallback.
        childTabs
    } else {
        (props["options"] as? List<*>)?.mapNotNull { item ->
            when (item) {
                is String -> TabEntry(item, item, null, null, emptyList(), ctx)
                is Number -> TabEntry(RikkaUiExpr.formatNum(item.toDouble()), RikkaUiExpr.formatNum(item.toDouble()), null, null, emptyList(), ctx)
                is Map<*, *> -> {
                    val v = item["value"]?.toString() ?: return@mapNotNull null
                    val lbl = item["label"]?.toString() ?: v
                    TabEntry(v, lbl, item["icon"]?.toString(), item["badge"]?.toString(), emptyList(), ctx)
                }
                else -> null
            }
        }.orEmpty()
    }
    if (tabs.isEmpty()) return

    val bindExpr = findBindExpr(node, "value")
    val changeExpr = findHandlerExpr(node, "change")
    val controlledVal = props["value"]?.toString()
    var localVal by remember(node.pos, ctx.surface) {
        mutableStateOf(controlledVal?.takeIf { v -> tabs.any { it.value == v } } ?: tabs.first().value)
    }
    val visibleValues = tabs.map { it.value }
    LaunchedEffect(visibleValues, controlledVal) {
        if (controlledVal == null && tabs.none { it.value == localVal }) {
            localVal = tabs.first().value
        }
    }
    val currentVal = controlledVal ?: localVal
    val activeTab = tabs.firstOrNull { it.value == currentVal } ?: tabs.first()

    fun select(v: String) {
        localVal = v
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, v, ctx.scope)
        if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, v)
    }

    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val barShape = RoundedCornerShape(14.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(barShape)
                .background(acrylicSubSurfaceTint())
                .border(0.75.dp, acrylicDividerColor(), barShape)
                .horizontalScroll(rememberScrollState())
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { tab ->
                val isSelected = tab.value == activeTab.value
                val pillBg by animateColorAsState(
                    targetValue = if (isSelected) ctx.palette.accent else Color.Transparent,
                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                    label = "TabPillBg",
                )
                val contentCol by animateColorAsState(
                    targetValue = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                    label = "TabPillFg",
                )
                Row(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(pillBg)
                        .semantics {
                            role = Role.Tab
                            selected = isSelected
                        }
                        .clickable { select(tab.value) }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (tab.icon != null) {
                        RikkaUiIcons.RikkaIcon(
                            name = tab.icon,
                            size = 14.dp,
                            tint = contentCol,
                            variant = "line",
                        )
                    }
                    Text(
                        text = tab.label,
                        fontSize = 12.5.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = contentCol,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (tab.badge != null) {
                        Text(
                            text = tab.badge,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = contentCol.copy(alpha = 0.85f),
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        if (activeTab.bodyNodes.isNotEmpty()) {
            RenderBlockSequence(activeTab.bodyNodes, activeTab.bodyCtx)
        }
    }
}

@Composable
internal fun RenderTextInput(
    node: RikkaNode.ElementNode,
    props: Map<String, Any?>,
    ctx: RenderCtx,
) {
    val label = props["label"]?.toString().orEmpty()
    val inputType = props["type"]?.toString()?.lowercase() ?: "text"
    val isNumber = inputType == "number"
    val prefix = props["prefix"]?.toString().orEmpty()
    val suffix = props["suffix"]?.toString().orEmpty()
    val placeholder = props["placeholder"]?.toString().orEmpty()
    val bindExpr = findBindExpr(node, "value")
    val changeExpr = findHandlerExpr(node, "change")
    val readOnly = bindExpr == null && changeExpr == null
    val fitFn = props["fit"] as? RikkaUiExpr.PureArrow

    val externalStr = when (val v = props["value"]) {
        null -> ""
        is Number -> RikkaUiExpr.formatNum(v.toDouble())
        else -> v.toString()
    }
    var focused by remember { mutableStateOf(false) }
    var wasFocused by remember { mutableStateOf(false) }
    var invalidFlash by remember { mutableStateOf(false) }
    var textBuf by remember { mutableStateOf(externalStr) }
    LaunchedEffect(externalStr, focused) {
        if (!focused && textBuf != externalStr) {
            textBuf = externalStr
        }
    }

    fun emitText(next: String, applyFitNow: Boolean = false) {
        textBuf = next
        invalidFlash = false
        var emitted: Any = if (isNumber) {
            val cleaned = next.trim()
            if (cleaned.isEmpty() || cleaned == "-" || cleaned == ".") {
                if (applyFitNow && fitFn != null) {
                    textBuf = externalStr
                    invalidFlash = true
                }
                return
            }
            val parsed = cleaned.toDoubleOrNull() ?: return
            if (!parsed.isFinite()) return
            parsed
        } else {
            next
        }
        if (applyFitNow && fitFn != null) {
            val res = evalTextFit(fitFn, emitted, isNumber, onWarn = ctx.surface::warnRuntime)
            if (res.rejected) {
                textBuf = externalStr
                invalidFlash = true
                return
            }
            emitted = res.value!!
            textBuf = if (emitted is Number) RikkaUiExpr.formatNum(emitted.toDouble()) else emitted.toString()
        }
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, emitted, ctx.scope)
        if (changeExpr != null) ctx.surface.runHandler(changeExpr, ctx.scope, emitted)
    }

    val borderCol by animateColorAsState(
        targetValue = when {
            invalidFlash -> ctx.palette.danger
            focused -> ctx.palette.accent
            else -> acrylicDividerColor()
        },
        animationSpec = tween(160),
        label = "TextInputBorder",
    )

    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (label.isNotEmpty()) {
            InlineMathText(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(acrylicSubSurfaceTint())
                .border(if (focused) 1.4.dp else 0.85.dp, borderCol, RoundedCornerShape(12.dp))
                .padding(start = 12.dp, end = if (!readOnly && textBuf.isNotEmpty() && !isNumber) 2.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (inputType == "search") {
                RikkaUiIcons.RikkaIcon(
                    name = "search",
                    size = 15.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    variant = "line",
                )
            }
            if (prefix.isNotEmpty()) {
                Text(
                    text = prefix,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (textBuf.isEmpty() && placeholder.isNotEmpty()) {
                    Text(
                        text = placeholder,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = textBuf,
                    onValueChange = { raw ->
                        if (readOnly) return@BasicTextField
                        if (isNumber) {
                            if (raw.isEmpty() || Regex("""^-?\d*\.?\d*$""").matches(raw)) {
                                if (fitFn != null) {
                                    textBuf = raw
                                    invalidFlash = false
                                } else {
                                    emitText(raw)
                                }
                            }
                        } else {
                            if (fitFn != null) {
                                textBuf = raw
                                invalidFlash = false
                            } else {
                                emitText(raw)
                            }
                        }
                    },
                    readOnly = readOnly,
                    singleLine = true,
                    textStyle = LocalTextStyle.current.copy(
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontFeatureSettings = if (isNumber) "tnum" else null,
                    ),
                    cursorBrush = SolidColor(ctx.palette.accent),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (isNumber) KeyboardType.Decimal else KeyboardType.Text,
                        imeAction = if (inputType == "search") ImeAction.Search else ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { if (fitFn != null) emitText(textBuf, applyFitNow = true) },
                        onSearch = { if (fitFn != null) emitText(textBuf, applyFitNow = true) },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { fs ->
                            val nowFocused = fs.isFocused
                            if (wasFocused && !nowFocused && fitFn != null) {
                                emitText(textBuf, applyFitNow = true)
                            }
                            if (nowFocused) invalidFlash = false
                            wasFocused = nowFocused
                            focused = nowFocused
                        },
                )
            }
            if (suffix.isNotEmpty()) {
                Text(
                    text = suffix,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!readOnly && textBuf.isNotEmpty() && !isNumber) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { emitText("", applyFitNow = fitFn != null) },
                    contentAlignment = Alignment.Center,
                ) {
                    RikkaUiIcons.RikkaIcon(
                        name = "x",
                        size = 17.dp,
                        contentDescription = stringResource(R.string.accessibility_clear_text),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        variant = "line",
                    )
                }
            }
        }
    }
}

@Composable
internal fun RenderSteps(
    node: RikkaNode.ElementNode,
    ctx: RenderCtx,
) {
    val entries = flattenFlowEntries(node.children, ctx, mergeContiguousText = false).filter {
        it.first is RikkaNode.ElementNode && (it.first as RikkaNode.ElementNode).name == "Step"
    }
    if (entries.isEmpty()) return

    Column(modifier = Modifier.fillBlockWidth(ctx)) {
        entries.forEachIndexed { idx, (stepNode, stepCtx) ->
            val el = stepNode as RikkaNode.ElementNode
            val props = evalPropsMap(el, stepCtx)
            RenderStepItem(
                node = el,
                props = props,
                ctx = stepCtx.copy(inRow = false),
                stepNumber = idx + 1,
                isLast = idx == entries.lastIndex,
            )
        }
    }
}

@Composable
internal fun RenderStepItem(
    node: RikkaNode.ElementNode,
    props: Map<String, Any?>,
    ctx: RenderCtx,
    stepNumber: Int = 1,
    isLast: Boolean = true,
) {
    val title = props["title"]?.toString().orEmpty()
    val status = props["status"]?.toString()?.lowercase() ?: "pending"
    val time = props["time"]?.toString()?.takeIf { it.isNotBlank() }
    val iconName = props["icon"]?.toString()?.takeIf { it.isNotBlank() }
    val hasVisibleContent = RikkaUiVisibility.hasVisibleNodes(node.children, ctx.surface, ctx.scope)

    val nodeColor = when (status) {
        "done", "success" -> ctx.palette.success
        "active", "running" -> ctx.palette.accent
        "warn", "warning" -> ctx.palette.warning
        "error", "danger" -> ctx.palette.danger
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // Left vertical timeline rail
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.width(24.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(
                        when (status) {
                            "done", "success", "warn", "warning", "error", "danger" -> nodeColor.copy(alpha = 0.18f)
                            "active", "running" -> nodeColor.copy(alpha = 0.22f)
                            else -> Color.Transparent
                        }
                    )
                    .border(
                        width = if (status == "active" || status == "running") 1.8.dp else 1.2.dp,
                        color = nodeColor,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    iconName != null -> RikkaUiIcons.RikkaIcon(iconName, size = 12.dp, tint = nodeColor, variant = "line")
                    status == "done" || status == "success" -> Text("✓", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = nodeColor)
                    status == "warn" || status == "warning" -> Text("!", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = nodeColor)
                    status == "error" || status == "danger" -> Text("×", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = nodeColor)
                    status == "active" || status == "running" -> Box(
                        modifier = Modifier.size(8.dp).clip(CircleShape).background(nodeColor)
                    )
                    else -> Text(
                        text = "$stepNumber",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = nodeColor,
                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                    )
                }
            }
            if (!isLast) {
                Box(
                    modifier = Modifier
                        .width(1.5.dp)
                        .height(if (hasVisibleContent) 36.dp else 20.dp)
                        .background(
                            if (status == "done" || status == "success") nodeColor.copy(alpha = 0.45f)
                            else acrylicDividerColor()
                        ),
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = if (isLast) 0.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AdaptiveKeyValueRow(
                gap = 8.dp,
                minLeadReadableDp = 84.dp,
                minTrailReadableDp = 42.dp,
                maxTrailFraction = 0.36f,
                modifier = Modifier.fillMaxWidth(),
                leading = {
                    if (title.isNotEmpty()) {
                        InlineMathText(
                            text = title,
                            fontSize = 13.5.sp,
                            fontWeight = if (status == "active" || status == "running") FontWeight.Bold else FontWeight.SemiBold,
                            color = if (status == "pending") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                },
                trailing = {
                    if (time != null) {
                        Text(
                            text = time,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                            maxLines = 1,
                        )
                    }
                },
            )
            if (hasVisibleContent) {
                RenderBlockSequence(node.children, ctx)
            }
        }
    }
}

@Composable
internal fun RenderFlashcard(
    node: RikkaNode.ElementNode,
    props: Map<String, Any?>,
    ctx: RenderCtx,
) {
    val front = props["front"]?.toString().orEmpty()
    val back = props["back"]?.toString().orEmpty()
    val hint = props["hint"]?.toString()?.takeIf { it.isNotBlank() }
    val tag = props["tag"]?.toString()?.takeIf { it.isNotBlank() }
    val bindExpr = findBindExpr(node, "flipped")
    val flipExpr = findHandlerExpr(node, "flip")
    val controlled = props.containsKey("flipped") || bindExpr != null

    var localFlipped by remember(front, back) { mutableStateOf(false) }
    var showHint by remember(front, back) { mutableStateOf(false) }
    val isFlipped = if (controlled) RikkaUiExpr.isTruthy(props["flipped"]) else localFlipped

    val rotation by animateFloatAsState(
        targetValue = if (isFlipped) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow),
        label = "FlashcardFlip",
    )
    val density = LocalDensity.current.density

    fun flip() {
        val next = !isFlipped
        localFlipped = next
        if (bindExpr != null) ctx.surface.writeBinding(bindExpr, next, ctx.scope)
        if (flipExpr != null) ctx.surface.runHandler(flipExpr, ctx.scope, next)
    }

    val shape = RoundedCornerShape(16.dp)
    val showingBack = rotation > 90f
    val face = stringResource(if (showingBack) R.string.rikka_card_back else R.string.rikka_card_front)

    Box(
        modifier = Modifier
            .fillBlockWidth(ctx)
            .graphicsLayer {
                rotationY = rotation
                cameraDistance = 12f * density
            }
            .acrylicSurface(shape = shape, highOpacity = false)
            .border(
                width = 1.dp,
                color = if (showingBack) ctx.palette.accent.copy(alpha = 0.45f) else acrylicDividerColor(),
                shape = shape,
            )
            .semantics {
                role = Role.Button
                stateDescription = face
            }
            .clickable(onClick = ::flip)
            .padding(16.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 112.dp)
                .graphicsLayer {
                    // Counter-rotate back face so text reads left-to-right
                    if (showingBack) rotationY = 180f
                },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            (if (showingBack) ctx.palette.success else ctx.palette.accent)
                                .copy(alpha = if (ctx.dark) 0.20f else 0.12f)
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = if (showingBack) "A" else (tag ?: "Q"),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (showingBack) ctx.palette.success else ctx.palette.accent,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RikkaUiIcons.RikkaIcon(
                        name = "rotate-ccw",
                        size = 12.dp,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        variant = "line",
                    )
                    Text(
                        text = stringResource(R.string.rikka_ui_flashcard_tap_hint),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            InlineMathText(
                text = if (showingBack) back else front,
                fontSize = if (showingBack) 14.sp else 15.5.sp,
                lineHeight = 22.sp,
                fontWeight = if (showingBack) FontWeight.Normal else FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            if (!showingBack && hint != null) {
                if (showHint) {
                    Text(
                        text = hint,
                        fontSize = 12.5.sp,
                        color = ctx.palette.accent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(ctx.palette.accent.copy(alpha = if (ctx.dark) 0.14f else 0.08f))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {}
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                } else {
                    Text(
                        text = stringResource(R.string.rikka_ui_flashcard_show_hint),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = ctx.palette.accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showHint = true }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun RenderQuiz(
    node: RikkaNode.ElementNode,
    props: Map<String, Any?>,
    ctx: RenderCtx,
) {
    val question = props["question"]?.toString().orEmpty()
    val explanation = props["explanation"]?.toString()?.takeIf { it.isNotBlank() }
    val rawOpts = (props["options"] as? List<*>).orEmpty()
    val options: List<Pair<String, String>> = rawOpts.mapIndexedNotNull { idx, item ->
        when (item) {
            is String -> item to item
            is Number -> RikkaUiExpr.formatNum(item.toDouble()).let { it to it }
            is Map<*, *> -> {
                val v = item["value"]?.toString() ?: idx.toString()
                val l = item["label"]?.toString() ?: v
                v to l
            }
            else -> null
        }
    }
    if (question.isEmpty() || options.isEmpty()) return

    val rawAnswer = props["answer"]
    val correctIndex: Int = when (rawAnswer) {
        is Number -> rawAnswer.toInt().takeIf { it in options.indices } ?: -1
        else -> {
            val ansStr = rawAnswer?.toString()?.trim().orEmpty()
            options.indexOfFirst { (v, l) ->
                v.equals(ansStr, ignoreCase = true) || l.equals(ansStr, ignoreCase = true)
            }.takeIf { it >= 0 } ?: ansStr.toIntOrNull()?.takeIf { it in options.indices } ?: -1
        }
    }

    var selectedIdx by remember(question, options) { mutableStateOf<Int?>(null) }
    val onAnswerExpr = findHandlerExpr(node, "answer") ?: findHandlerExpr(node, "change")
    val answered = selectedIdx != null
    val isCorrect = answered && correctIndex >= 0 && selectedIdx == correctIndex

    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = Modifier
            .fillBlockWidth(ctx)
            .clip(shape)
            .background(acrylicSubSurfaceTint())
            .border(0.75.dp, acrylicDividerColor(), shape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        InlineMathText(
            text = question,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            lineHeight = 21.sp,
        )

        options.forEachIndexed { idx, (optVal, optLabel) ->
            val isChosen = selectedIdx == idx
            val isRightOpt = idx == correctIndex
            val (bg, border, fg) = when {
                !answered -> Triple(
                    if (ctx.dark) Color.White.copy(alpha = 0.05f) else Color.White.copy(alpha = 0.6f),
                    acrylicDividerColor(),
                    MaterialTheme.colorScheme.onSurface,
                )
                correctIndex < 0 && isChosen -> Triple(
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.secondary,
                    MaterialTheme.colorScheme.onSecondaryContainer,
                )
                isRightOpt -> Triple(
                    ctx.palette.success.copy(alpha = if (ctx.dark) 0.22f else 0.14f),
                    ctx.palette.success.copy(alpha = 0.65f),
                    ctx.palette.success,
                )
                isChosen && !isRightOpt -> Triple(
                    ctx.palette.danger.copy(alpha = if (ctx.dark) 0.22f else 0.14f),
                    ctx.palette.danger.copy(alpha = 0.65f),
                    ctx.palette.danger,
                )
                else -> Triple(
                    Color.Transparent,
                    acrylicDividerColor().copy(alpha = 0.5f),
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
            val letter = ('A' + idx).toString()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(bg)
                    .border(1.dp, border, RoundedCornerShape(10.dp))
                    .semantics {
                        role = Role.Button
                        selected = isChosen
                    }
                    .clickable(enabled = !answered) {
                        selectedIdx = idx
                        val right = if (correctIndex >= 0) idx == correctIndex else null
                        if (onAnswerExpr != null) {
                            ctx.surface.runHandler(
                                expr = onAnswerExpr,
                                scope = ctx.scope,
                                eventValue = mapOf(
                                    "index" to idx.toDouble(),
                                    "value" to optVal,
                                    "correct" to right,
                                ),
                            )
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(fg.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            answered && isChosen && correctIndex < 0 -> "●"
                            answered && isRightOpt -> "✓"
                            answered && isChosen && !isRightOpt -> "×"
                            else -> letter
                        },
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = fg,
                    )
                }
                InlineMathText(
                    text = optLabel,
                    fontSize = 14.sp,
                    color = fg,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        AnimatedVisibility(visible = answered) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (correctIndex >= 0) {
                        Text(
                            text = stringResource(if (isCorrect) R.string.rikka_ui_quiz_correct else R.string.rikka_ui_quiz_incorrect),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isCorrect) ctx.palette.success else ctx.palette.danger,
                        )
                    }
                    TextButton(onClick = { selectedIdx = null }) {
                        Text(stringResource(R.string.rikka_ui_quiz_retry))
                    }
                }
                if (explanation != null) {
                    InlineMathText(
                        text = explanation,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun RenderQRCode(
    props: Map<String, Any?>,
    ctx: RenderCtx,
) {
    val value = props["value"]?.toString().orEmpty()
    if (value.isBlank()) return
    val label = props["label"]?.toString()?.takeIf { it.isNotBlank() }
    val sizeDp = RikkaUiExpr.toDouble(props["size"]).let {
        if (it.isFinite() && it > 0.0) it.toFloat().coerceIn(96f, 260f).dp else 160.dp
    }

    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // High-contrast light quiet-zone ensures reliable scanning on both light and AMOLED themes
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(Color.White)
                .border(0.75.dp, acrylicDividerColor(), RoundedCornerShape(14.dp))
                .padding(10.dp),
            contentAlignment = Alignment.Center,
        ) {
            QRCode(
                value = value,
                size = 384,
                color = Color(0xFF0F172A),
                backgroundColor = Color.White,
                modifier = Modifier.size(sizeDp),
            )
        }
        if (label != null) {
            Text(
                text = label,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

internal data class GaugeZone(
    val to: Double,
    val color: Color,
    val label: String?,
)

@Composable
internal fun RenderGauge(
    props: Map<String, Any?>,
    ctx: RenderCtx,
) {
    val model = resolveRikkaGaugeModel(props)
    val range = model.range
    val minVal = range.min
    val maxVal = range.max
    val clamped = model.current
    val targetFrac = model.fraction
    val label = props["label"]?.toString().orEmpty()
    val unit = props["unit"]?.toString().orEmpty()
    val shouldAnimate = props["animate"] == null || RikkaUiExpr.isTruthy(props["animate"])
    val isDragging = ctx.isDraggingControl.value

    val animFrac = rikkaAnimatedFloat(targetFrac, shouldAnimate && !isDragging)

    val zones: List<GaugeZone> = (props["zones"] as? List<*>)?.mapNotNull { item ->
        val m = item as? Map<*, *> ?: return@mapNotNull null
        val to = RikkaUiExpr.toDouble(m["to"] ?: m["max"])
        if (!to.isFinite()) return@mapNotNull null
        val col = toneColor(m["color"] ?: m["tone"], ctx.palette, ctx.palette.accent)
        GaugeZone(range.clamp(to), col, m["label"]?.toString())
    }?.sortedBy { it.to }.orEmpty()

    val effectiveZones = zones.ifEmpty {
        listOf(
            GaugeZone(range.valueAt(0.5f), ctx.palette.success, null),
            GaugeZone(range.valueAt(0.8f), ctx.palette.warning, null),
            GaugeZone(range.max, ctx.palette.danger, null),
        )
    }

    val activeZone = effectiveZones.firstOrNull { clamped <= it.to } ?: effectiveZones.last()
    val needleColor = activeZone.color

    Column(
        modifier = Modifier.fillBlockWidth(ctx),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(132.dp),
            ) {
                val strokeW = 14.dp.toPx()
                val diameter = min(size.width - strokeW * 2f, (size.height - strokeW) * 2f).coerceAtLeast(80f)
                val radius = diameter / 2f
                val cx = size.width / 2f
                val cy = size.height - 14.dp.toPx()
                val arcTopLeft = Offset(cx - radius, cy - radius)
                val arcSize = Size(diameter, diameter)

                // Draw zone segments across the 180-degree top semicircle
                var prevFrac = 0f
                effectiveZones.forEach { z ->
                    val endFrac = range.fraction(z.to).coerceIn(prevFrac, 1f)
                    val segSweep = (endFrac - prevFrac) * 180f
                    if (segSweep > 0.5f) {
                        drawArc(
                            color = z.color.copy(alpha = 0.26f),
                            startAngle = 180f + prevFrac * 180f,
                            sweepAngle = (segSweep - 1.5f).coerceAtLeast(0.5f),
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = Stroke(width = strokeW, cap = StrokeCap.Butt),
                        )
                    }
                    prevFrac = endFrac
                }

                // Active progress arc
                if (animFrac > 0.005f) {
                    drawArc(
                        color = needleColor,
                        startAngle = 180f,
                        sweepAngle = animFrac * 180f,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round),
                    )
                }

                // Indicator knob at arc tip
                val angleRad = PI + animFrac * PI
                val tipX = cx + (radius * cos(angleRad)).toFloat()
                val tipY = cy + (radius * sin(angleRad)).toFloat()
                drawCircle(color = Color.White, radius = 6.dp.toPx(), center = Offset(tipX, tipY))
                drawCircle(color = needleColor, radius = 3.8.dp.toPx(), center = Offset(tipX, tipY))
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(bottom = 10.dp),
            ) {
                Text(
                    text = RikkaUiExpr.formatNum(clamped) + if (unit.isNotEmpty()) " $unit" else "",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                )
                val sub = activeZone.label?.takeIf { it.isNotBlank() } ?: label
                if (sub.isNotEmpty()) {
                    Text(
                        text = sub,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (!activeZone.label.isNullOrBlank()) needleColor else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = RikkaUiExpr.formatNum(minVal),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            )
            if (label.isNotEmpty() && !activeZone.label.isNullOrBlank()) {
                Text(
                    text = label,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = RikkaUiExpr.formatNum(maxVal),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            )
        }
    }
}

