package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.components.ui.CardGroup
import androidx.annotation.VisibleForTesting
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.accumulated
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.CoinsDollar
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Upload02
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.utils.formatNumber
import me.rerere.rikkahub.utils.toFixed
import java.time.Duration

/**
 * 显示消息的技术统计信息（如 token 使用量）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatMessageNerdLine(
    message: UIMessage,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f),
) {
    val settings = LocalSettings.current.displaySetting
    var showUsageSheet by remember { mutableStateOf(false) }

    val usage = message.usage?.accumulated()
    if (showUsageSheet && usage != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showUsageSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.setting_display_page_show_token_usage_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                CardGroup {
                    item(
                        headlineContent = { Text(stringResource(R.string.accessibility_input_tokens)) },
                        trailingContent = {
                            Text(
                                text = usage.promptTokens.formatNumber(),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            )
                        },
                    )
                    if (usage.cachedTokens > 0 && usage.promptTokens > 0) {
                        val hit = usage.cachedTokens.coerceAtMost(usage.promptTokens)
                        val miss = usage.promptTokens - hit
                        val rate = hit * 100 / usage.promptTokens
                        item(
                            headlineContent = { Text(stringResource(R.string.nerd_line_prompt_cache)) },
                            trailingContent = {
                                Text(
                                    text = stringResource(
                                        R.string.nerd_line_cache_detail,
                                        hit.formatNumber(),
                                        miss.formatNumber(),
                                        rate,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                )
                            },
                        )
                    }
                    item(
                        headlineContent = { Text(stringResource(R.string.accessibility_output_tokens)) },
                        trailingContent = {
                            Text(
                                text = usage.completionTokens.formatNumber(),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.nerd_line_total_tokens)) },
                        trailingContent = {
                            Text(
                                text = (usage.promptTokens + usage.completionTokens).formatNumber(),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            )
                        },
                    )
                    val cost = usage.cost
                    if (cost != null && cost > 0.0) {
                        item(
                            headlineContent = { Text(stringResource(R.string.accessibility_cost)) },
                            trailingContent = {
                                Text(
                                    text = formatCost(cost),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                )
                            },
                        )
                    }
                    if (message.finishedAt != null) {
                        val durationMs = Duration.between(
                            message.createdAt.toJavaLocalDateTime(),
                            message.finishedAt!!.toJavaLocalDateTime()
                        ).toMillis().coerceAtLeast(1L)
                        val tps = usage.completionTokens.toFloat() / durationMs * 1000f
                        val seconds = (durationMs / 1000f).toFixed(1)
                        item(
                            headlineContent = { Text(stringResource(R.string.accessibility_speed)) },
                            trailingContent = {
                                Text(
                                    text = "${tps.toFixed(1)} tok/s",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                )
                            },
                        )
                        item(
                            headlineContent = { Text(stringResource(R.string.accessibility_duration)) },
                            trailingContent = {
                                Text(
                                    text = "${seconds}s",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    ProvideTextStyle(MaterialTheme.typography.labelSmall.copy(color = color)) {
        CompositionLocalProvider(LocalContentColor provides color) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = settings.showTokenUsage && usage != null) {
                        showUsageSheet = true
                    }
                    .padding(horizontal = 4.dp),
            ) {
                if (settings.showTokenUsage && usage != null) {
                    // Input tokens
                    StatsItem(
                        icon = {
                            Icon(
                                imageVector = HugeIcons.Upload02,
                                contentDescription = stringResource(R.string.accessibility_input_tokens),
                                tint = color,
                                modifier = Modifier.size(12.dp)
                            )
                        },
                        content = {
                            Text(text = "${usage.promptTokens.formatNumber()} tokens")
                            // Cache split. promptTokens counts hits and misses together on
                            // every provider that reports a cached figure (DeepSeek's
                            // prompt_cache_hit_tokens, OpenAI's cached_tokens, Anthropic's
                            // cache_read), so the miss side and the rate are derivable here
                            // without any extra request. Requested in issue #23: a total alone
                            // cannot tell the user whether their prompt prefix is stable.
                            if (usage.cachedTokens > 0 && usage.promptTokens > 0) {
                                val hit = usage.cachedTokens.coerceAtMost(usage.promptTokens)
                                val miss = usage.promptTokens - hit
                                val rate = hit * 100 / usage.promptTokens
                                Text(
                                    text = stringResource(
                                        R.string.nerd_line_cache_inline,
                                        hit.formatNumber(),
                                        miss.formatNumber(),
                                        rate,
                                    )
                                )
                            }
                        }
                    )
                    // Output tokens
                    StatsItem(
                        icon = {
                            Icon(
                                imageVector = HugeIcons.Download04,
                                contentDescription = stringResource(R.string.accessibility_output_tokens),
                                modifier = Modifier.size(12.dp)
                            )
                        },
                        content = {
                            Text(text = "${usage.completionTokens.formatNumber()} tokens")
                        }
                    )
                    // Cost (USD) — shown when the provider reports it (e.g. OpenRouter usage.cost)
                    val cost = usage.cost
                    if (cost != null && cost > 0.0) {
                        StatsItem(
                            icon = {
                                Icon(
                                    imageVector = HugeIcons.CoinsDollar,
                                    contentDescription = stringResource(R.string.accessibility_cost),
                                    tint = color,
                                    modifier = Modifier.size(12.dp)
                                )
                            },
                            content = {
                                Text(text = formatCost(cost))
                            }
                        )
                    }
                    // TPS
                    if (message.finishedAt != null) {
                        val duration = Duration.between(
                            message.createdAt.toJavaLocalDateTime(),
                            message.finishedAt!!.toJavaLocalDateTime()
                        )
                        val tps = usage.completionTokens.toFloat() / duration.toMillis() * 1000
                        val seconds = (duration.toMillis() / 1000f).toFixed(1)
                        StatsItem(
                            icon = {
                                Icon(
                                    imageVector = HugeIcons.Zap,
                                    contentDescription = stringResource(R.string.accessibility_speed),
                                    modifier = Modifier.size(12.dp)
                                )
                            },
                            content = {
                                Text(text = "${tps.toFixed(1)} tok/s")
                            }
                        )

                        StatsItem(
                            icon = {
                                Icon(
                                    imageVector = HugeIcons.Clock02,
                                    contentDescription = stringResource(R.string.accessibility_duration),
                                    modifier = Modifier.size(12.dp)
                                )
                            },
                            content = {
                                Text(text = "${seconds}s")
                            }
                        )
                    }
                }
            }
        }
    }
}

// Generation cost is often a tiny fraction of a cent, so a fixed decimal count would show
// "$0.0000". Render up to 6 decimals and trim trailing zeros (e.g. "$0.0123", "$0.000045").
// A positive cost smaller than 1e-6 would round to zero at 6dp and read as "$0" (free), which
// is misleading; clamp those to a "<$0.000001" form so a real charge never displays as free.
@VisibleForTesting
internal fun formatCost(cost: Double): String {
    val rounded = java.math.BigDecimal(cost)
        .setScale(6, java.math.RoundingMode.HALF_UP)
    if (cost > 0.0 && rounded.signum() == 0) {
        return "<$0.000001"
    }
    val s = rounded.stripTrailingZeros().toPlainString()
    return "$" + s
}

@Composable
fun StatsItem(
    icon: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        icon()
        content()
    }
}
