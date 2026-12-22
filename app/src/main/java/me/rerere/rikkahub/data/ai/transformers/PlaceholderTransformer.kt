package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.Temporal
import java.util.Locale
import java.util.TimeZone

data class PlaceholderCtx(
    val context: Context,
    val settingsStore: SettingsStore,
    val model: Model,
    val assistant: Assistant,
    val pinnedDate: LocalDate? = null,
    val pinnedBatteryLevel: Int? = null,
)

interface PlaceholderProvider {
    val placeholders: Map<String, PlaceholderInfo>
}

data class PlaceholderInfo(
    val displayName: @Composable () -> Unit,
    val resolver: (PlaceholderCtx) -> String
)

class PlaceholderBuilder {
    private val placeholders = mutableMapOf<String, PlaceholderInfo>()

    fun placeholder(
        key: String,
        displayName: @Composable () -> Unit,
        resolver: (PlaceholderCtx) -> String
    ) {
        placeholders[key] = PlaceholderInfo(displayName, resolver)
    }

    fun build(): Map<String, PlaceholderInfo> = placeholders.toMap()
}

fun buildPlaceholders(block: PlaceholderBuilder.() -> Unit): Map<String, PlaceholderInfo> {
    return PlaceholderBuilder().apply(block).build()
}

object DefaultPlaceholderProvider : PlaceholderProvider {
    override val placeholders: Map<String, PlaceholderInfo> = buildPlaceholders {
        placeholder("cur_date", { Text(stringResource(R.string.placeholder_current_date)) }) {
            (it.pinnedDate ?: LocalDate.now(ZoneOffset.UTC)).toDateString()
        }

        placeholder("model_id", { Text(stringResource(R.string.placeholder_model_id)) }) {
            it.model.modelId
        }

        placeholder("model_name", { Text(stringResource(R.string.placeholder_model_name)) }) {
            it.model.displayName
        }

        placeholder("locale", { Text(stringResource(R.string.placeholder_locale)) }) {
            // Language tag is locale-independent in shape (unlike Locale.displayName, which
            // changes with the device locale and busts prompt caches).
            Locale.getDefault().toLanguageTag()
        }

        placeholder("timezone", { Text(stringResource(R.string.placeholder_timezone)) }) {
            // Use the stable IANA id instead of TimeZone.displayName, which is localized.
            TimeZone.getDefault().id
        }

        placeholder("system_version", { Text(stringResource(R.string.placeholder_system_version)) }) {
            "Android SDK v${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})"
        }

        placeholder("device_info", { Text(stringResource(R.string.placeholder_device_info)) }) {
            "${Build.BRAND} ${Build.MODEL}"
        }

        placeholder("battery_level", { Text(stringResource(R.string.placeholder_battery_level)) }) {
            (it.pinnedBatteryLevel?.takeIf { lvl -> lvl >= 0 } ?: it.context.batteryLevel()).toString()
        }

        placeholder("nickname", { Text(stringResource(R.string.placeholder_nickname)) }) {
            it.settingsStore.settingsFlow.value.displaySetting.userNickname.ifBlank { "user" }
        }

        placeholder("char", { Text(stringResource(R.string.placeholder_char)) }) {
            it.assistant.name.ifBlank { "assistant" }
        }

        placeholder("user", { Text(stringResource(R.string.placeholder_user)) }) {
            it.settingsStore.settingsFlow.value.displaySetting.userNickname.ifBlank { "user" }
        }
    }

    private fun Temporal.toDateString() = DateTimeFormatter
        .ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(Locale.US)
        .format(this)

    private fun Context.batteryLevel(): Int {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }
}

internal const val MAX_PLACEHOLDER_INPUT_CHARS = 64 * 1024

internal object PlaceholderReplacer {
    private val pattern: Regex by lazy {
        val keys = DefaultPlaceholderProvider.placeholders.keys
            .sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) }
        Regex("""\{\{(?:$keys)\}\}|\{(?:$keys)\}""", RegexOption.IGNORE_CASE)
    }

    fun replace(
        text: String,
        resolve: (String) -> String,
    ): String {
        if (text.isEmpty() || text.length > MAX_PLACEHOLDER_INPUT_CHARS || '{' !in text) return text
        return text.replaceOutsideCode(pattern) { match ->
            val key = match.value.trim('{', '}').lowercase(Locale.ROOT)
            resolve(key)
        }
    }

    /**
     * Applies [transform] in a single pass over [text], skipping fenced code blocks
     * (triple backticks) and inline code spans (`...`). Placeholders are never re-scanned
     * from replacement values, preventing recursive / second-order expansion.
     */
    private fun String.replaceOutsideCode(pattern: Regex, transform: (MatchResult) -> String): String {
        val out = StringBuilder(length)
        var i = 0
        var plainStart = 0

        fun flushPlain(endExclusive: Int) {
            if (endExclusive <= plainStart) return
            val chunk = substring(plainStart, endExclusive)
            out.append(pattern.replace(chunk) { m -> transform(m) })
        }

        while (i < length) {
            if (this[i] != '`') {
                i++
                continue
            }
            // Fenced code block: ``` ... ``` (or to end of text if unclosed).
            if (i + 2 < length && this[i + 1] == '`' && this[i + 2] == '`') {
                flushPlain(i)
                val close = indexOf("```", startIndex = i + 3)
                if (close < 0) {
                    out.append(substring(i))
                    return out.toString()
                }
                out.append(substring(i, close + 3))
                i = close + 3
                plainStart = i
                continue
            }
            // Inline code span: `...` (unclosed runs to end of line/text; leave literal).
            val close = indexOf('`', startIndex = i + 1)
            if (close < 0) {
                flushPlain(i)
                out.append(substring(i))
                return out.toString()
            }
            flushPlain(i)
            out.append(substring(i, close + 1))
            i = close + 1
            plainStart = i
        }
        flushPlain(length)
        return out.toString()
    }
}

object PlaceholderTransformer : InputMessageTransformer, KoinComponent {
    private val defaultProvider = DefaultPlaceholderProvider

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> = transformMessages(
        ctx = ctx,
        messages = messages,
        settingsStore = get<SettingsStore>(),
        batteryLevelProvider = { ctx.context.batteryLevel() },
    )

    /**
     * Shared implementation; [batteryLevelProvider] is only invoked at most once per call and
     * is a parameter so JVM tests can verify the single-resolution/cache semantics without an
     * Android BatteryManager.
     */
    internal fun transformMessages(
        ctx: TransformerContext,
        messages: List<UIMessage>,
        settingsStore: SettingsStore,
        batteryLevelProvider: () -> Int,
    ): List<UIMessage> {
        // Resolve each placeholder value at most once per transform call. In particular this
        // avoids repeated BatteryManager binder IPC for every Text part/message.
        val pCtx = PlaceholderCtx(
            context = ctx.context,
            settingsStore = settingsStore,
            model = ctx.model,
            assistant = ctx.assistant,
            pinnedDate = ctx.pinnedDate,
            pinnedBatteryLevel = ctx.pinnedBatteryLevel,
        )
        val resolved = mutableMapOf<String, String>()
        val needsBattery = ctx.pinnedBatteryLevel == null || ctx.pinnedBatteryLevel < 0
        var batteryResolved = !needsBattery
        var batteryValue: Int? = ctx.pinnedBatteryLevel
        val resolver: (String) -> String = { key ->
            resolved.getOrPut(key) {
                if (key == "battery_level" && !batteryResolved) {
                    batteryValue = batteryLevelProvider().coerceAtLeast(0)
                    batteryResolved = true
                }
                val info = defaultProvider.placeholders.entries
                    .firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
                info?.resolver?.invoke(
                    if (key == "battery_level" && batteryValue != null) {
                        pCtx.copy(pinnedBatteryLevel = batteryValue)
                    } else {
                        pCtx
                    }
                ) ?: ""
            }
        }
        return messages.map { message ->
            // SYSTEM prompts are intentionally synthetic in GenerationLoop, yet they carry the
            // assistant/custom/migrated system prompt where {{char}}/{{model_name}}/{{cur_date}}
            // placeholders live; expand them too. Assistant/tool history and synthetic
            // non-system injections (time reminders, injected tool/workspace text) must stay
            // byte-identical for prefix caching and are never rewritten. PlaceholderReplacer
            // additionally skips fenced/inline code and expands in a single pass so code/JSON
            // literals and replacement values are not re-expanded.
            val shouldExpand = when (message.role) {
                MessageRole.SYSTEM -> true
                MessageRole.USER -> !message.isSynthetic
                else -> false
            }
            if (!shouldExpand) {
                return@map message
            }
            message.copy(
                parts = message.parts.map { part ->
                    if (part is UIMessagePart.Text) {
                        part.copy(text = PlaceholderReplacer.replace(part.text, resolver))
                    } else {
                        part
                    }
                }
            )
        }
    }

    private fun Context.batteryLevel(): Int {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }
}
