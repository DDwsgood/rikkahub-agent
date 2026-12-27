package me.rerere.rikkahub.ui.components.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

data class PillSegmentItem(
    val label: String,
    val badgeDotColor: Color? = null,
    val accentUnselectedColor: Color? = null,
    val status: String? = null,
)

/**
 * Unified rounded capsule segmented bar shared across Drawer 4-Tab, WorkspaceHubSheet,
 * and consistent with `rikka-ui`'s native `<Segmented>` and `<Tabs>` visual language.
 */
@Composable
fun PillSegmentedControl(
    items: List<PillSegmentItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val scroll = maxWidth < (items.size * 76 * LocalDensity.current.fontScale).dp
        SegmentRow(items, selectedIndex, onSelect, scroll)
    }
}

@Composable
private fun SegmentRow(
    items: List<PillSegmentItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    scroll: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(cs.surfaceContainerHigh)
            .border(0.75.dp, cs.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(3.dp)
            .then(if (scroll) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEachIndexed { index, item ->
            val isSelected = index == selectedIndex
            val bg by animateColorAsState(
                targetValue = if (isSelected) cs.surface else Color.Transparent,
                animationSpec = tween(180, easing = FastOutSlowInEasing),
                label = "PillSegBg",
            )
            val fg by animateColorAsState(
                targetValue = when {
                    isSelected -> cs.onSurface
                    item.accentUnselectedColor != null -> item.accentUnselectedColor
                    else -> cs.onSurfaceVariant
                },
                animationSpec = tween(180, easing = FastOutSlowInEasing),
                label = "PillSegFg",
            )
            Surface(
                shape = RoundedCornerShape(11.dp),
                color = bg,
                tonalElevation = if (isSelected) 2.dp else 0.dp,
                shadowElevation = if (isSelected) 1.dp else 0.dp,
                modifier = Modifier
                    .then(if (scroll) Modifier else Modifier.weight(1f))
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .semantics {
                        role = Role.Tab
                        selected = isSelected
                        item.status?.let { stateDescription = it }
                    }
                    .clickable { onSelect(index) },
            ) {
                Row(
                    modifier = Modifier.padding(vertical = 8.dp, horizontal = if (scroll) 12.dp else 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                ) {
                    if (item.badgeDotColor != null && !isSelected) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(item.badgeDotColor),
                        )
                    }
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
