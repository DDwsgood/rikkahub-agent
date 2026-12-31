package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelsDevCatalog
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.automaticCapabilities
import me.rerere.ai.provider.manualMatches
import me.rerere.ai.provider.reasoningOptions
import me.rerere.ai.provider.resolveCapabilities
import me.rerere.ai.provider.withManualCapabilities
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.ui.components.ai.label
import me.rerere.rikkahub.ui.context.LocalSettings

@Composable
internal fun ModelCapabilityFields(model: Model, provider: ProviderSetting, update: (Model) -> Unit) {
    val settings = LocalSettings.current
    val manual = model.manualCapabilities?.takeIf { model.manualMatches(provider) }
    val auto = model.automaticCapabilities().resolveCapabilities(provider)
    val catalog = ModelsDevCatalog.lookup(provider, model.modelId)
    val window = manual?.context ?: auto.contextLength
    val mode = manual?.reasoning
    val levels = manual?.efforts.orEmpty()
    val supported = model.withManualCapabilities(provider, null, true, ReasoningLevel.entries)
        .reasoningOptions(provider) - ReasoningLevel.AUTO
    val source = when {
        manual?.context != null -> stringResource(R.string.model_manual)
        auto.advertised?.context != null -> stringResource(R.string.model_context_provider)
        catalog?.context != null -> "models.dev"
        else -> stringResource(R.string.model_context_builtin)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (manual == null && model.manualCapabilities != null) {
            Text(stringResource(R.string.model_scope_changed), color = MaterialTheme.colorScheme.error)
        }
        OutlinedTextField(
            value = manual?.context?.toString().orEmpty(),
            onValueChange = { raw ->
                val n = raw.trim().toIntOrNull()
                if (raw.isBlank() || n != null && n > 0) {
                    update(model.withManualCapabilities(provider, n, mode, levels))
                }
            },
            label = { Text(stringResource(R.string.model_context_tokens)) },
            placeholder = { Text(stringResource(R.string.model_context_auto)) },
            supportingText = {
                Text(if (window == null) stringResource(R.string.model_context_unknown)
                    else stringResource(R.string.model_context_source, source, window))
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        if (window != null && settings.autoCompactionThresholdMode == AutoCompactionThresholdMode.TOKENS &&
            settings.autoCompactionThresholdTokensK.toLong() * 1000 > window) {
            Text(stringResource(R.string.model_threshold_warning), color = MaterialTheme.colorScheme.error)
        }
        Text(stringResource(R.string.model_reasoning_support), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(null to R.string.reasoning_auto, false to R.string.prompt_page_disabled, true to R.string.model_manual)
                .forEach { (option, label) ->
                    FilterChip(
                        selected = mode == option,
                        enabled = mode != option,
                        onClick = {
                            update(model.withManualCapabilities(provider, manual?.context, option,
                                auto.reasoningOptions(provider).intersect(supported.toSet()).toList()))
                        },
                        label = { Text(stringResource(label)) },
                    )
                }
        }
        if (mode == true) {
            Text(stringResource(R.string.model_reasoning_hint), style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                supported.forEach { level ->
                    FilterChip(
                        selected = level in levels,
                        onClick = {
                            val next = if (level in levels) levels - level else levels + level
                            update(model.withManualCapabilities(provider, manual?.context, true, next))
                        },
                        label = { Text(if (level == ReasoningLevel.OFF) stringResource(R.string.model_supports_off) else level.label()) },
                    )
                }
            }
        } else if (mode == null) {
            val choices = auto.reasoningOptions(provider).map { it.label() }
            Text(choices.joinToString(" · ").ifEmpty { stringResource(R.string.prompt_page_disabled) })
        }
        val reported = auto.advertised
        val advertisedWindow = reported?.context
        val manualWindow = manual?.context
        if ((mode == true && (reported?.reasoning == false ||
                reported?.efforts?.let { known -> levels.any { it != ReasoningLevel.OFF && it !in known } } == true ||
                (ReasoningLevel.OFF in levels && reported?.toggle == false))) ||
            (manualWindow != null && advertisedWindow != null && manualWindow > advertisedWindow)) {
            Text(stringResource(R.string.model_conflict), color = MaterialTheme.colorScheme.error)
        }
        if (model.manualCapabilities != null) {
            TextButton(onClick = { update(auto) }) { Text(stringResource(R.string.model_reset_auto)) }
        }
    }
}
