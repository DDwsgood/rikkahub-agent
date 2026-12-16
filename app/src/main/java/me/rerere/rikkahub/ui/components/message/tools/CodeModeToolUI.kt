package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.CODE_MODE_CALLS_METADATA_KEY
import me.rerere.rikkahub.data.ai.tools.CODE_MODE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.formatCodeModeInvocationSummary
import me.rerere.rikkahub.ui.components.richtext.DiffAddedColor
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.ui.acrylicDividerColor
import me.rerere.rikkahub.ui.components.ui.acrylicSubSurfaceTint
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.JsonInstantPretty

internal data class RecordedCodeModeCall(
    val toolName: String,
    val args: JsonObject,
    val ok: Boolean,
    val error: String? = null,
)

private const val MAX_INLINE_CALL_ROWS = 12
private val STATIC_TOOL_CALL_RX = Regex("""\btools\s*\.\s*([A-Za-z0-9_]+)\s*\(""")

internal fun extractCodeModeCalls(context: ToolUIContext): List<RecordedCodeModeCall> {
    val fromMetadata = context.tool.output
        .firstNotNullOfOrNull { part -> part.metadata?.get(CODE_MODE_CALLS_METADATA_KEY) as? JsonArray }
        ?.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val name = obj["tool"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val args = obj["args"] as? JsonObject ?: JsonObject(emptyMap())
            val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull ?: true
            val error = obj["error"]?.jsonPrimitive?.contentOrNull
            RecordedCodeModeCall(toolName = name, args = args, ok = ok, error = error)
        }
    if (!fromMetadata.isNullOrEmpty()) return fromMetadata

    // Before execution finishes (loading / pending approval), surface statically referenced
    // `tools.<name>(...)` calls so the user can see what tools the script intends to invoke.
    if (!context.tool.isExecuted) {
        val code = context.arguments.getStringContent("code").orEmpty()
        return STATIC_TOOL_CALL_RX.findAll(code)
            .map { it.groupValues[1] }
            .filter { it != "batch" && it != "call" }
            .map { name -> RecordedCodeModeCall(toolName = name, args = JsonObject(emptyMap()), ok = true) }
            .toList()
    }
    return emptyList()
}

/**
 * Code Mode (受限 QuickJS 运行时) 专属渲染器：
 * 仿照 opencode 风格，在标题下方直接列出实际调用的内部工具及其关键参数：
 * `› tool_name [key=val, ...]`
 */
object CodeModeToolUI : ToolUIRenderer {
    override val toolName: String = CODE_MODE_TOOL_NAME

    override fun icon(context: ToolUIContext): ImageVector {
        val hasError = context.content.getStringContent("error") != null
        return if (context.tool.isExecuted && !hasError) HugeIcons.Tick01 else HugeIcons.Code
    }

    @Composable
    override fun title(context: ToolUIContext): String {
        val calls = remember(context) { extractCodeModeCalls(context) }
        val base = stringResource(R.string.tool_display_code_mode)
        if (calls.isNotEmpty()) return base
        val summary = formatToolArgumentSummary(toolName, context.arguments)
        return if (summary.isNullOrBlank()) base else "$base: $summary"
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        extractCodeModeCalls(context).isNotEmpty() || context.content.getStringContent("error") != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val calls = remember(context) { extractCodeModeCalls(context) }
        val topError = context.content.getStringContent("error")
        if (calls.isEmpty() && topError == null) return

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .background(acrylicSubSurfaceTint())
                .border(0.5.dp, acrylicDividerColor(), MaterialTheme.shapes.small)
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .shimmer(isLoading = context.loading),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val visibleCalls = calls.take(MAX_INLINE_CALL_ROWS)
                visibleCalls.forEach { call ->
                    CodeModeCallRow(call = call)
                }
                if (calls.size > MAX_INLINE_CALL_ROWS) {
                    Text(
                        text = stringResource(
                            R.string.tool_ui_code_mode_more_calls,
                            calls.size - MAX_INLINE_CALL_ROWS,
                        ),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
                if (!topError.isNullOrBlank()) {
                    Text(
                        text = "✕ $topError",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val calls = remember(context) { extractCodeModeCalls(context) }
        val jsCode = context.arguments.getStringContent("code").orEmpty()
        val contentObj = context.content?.jsonObjectOrNull
        val logs = contentObj?.get("logs")?.jsonPrimitive?.contentOrNull
        val error = contentObj?.get("error")?.jsonPrimitive?.contentOrNull
        val resultElement = contentObj?.get("result")

        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.tool_display_code_mode),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (calls.isNotEmpty()) {
                    val allOk = calls.all { it.ok }
                    Text(
                        text = stringResource(R.string.tool_ui_code_mode_call_count, calls.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (allOk) DiffAddedColor else MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (calls.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.tool_ui_code_mode_calls),
                    style = MaterialTheme.typography.labelMedium,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(acrylicSubSurfaceTint())
                        .border(0.5.dp, acrylicDividerColor(), MaterialTheme.shapes.small)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        calls.forEach { call ->
                            CodeModeCallRow(call = call, maxLines = 3)
                            if (!call.ok && !call.error.isNullOrBlank()) {
                                Text(
                                    text = "    ${call.error}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }

            if (jsCode.isNotBlank()) {
                Text(
                    text = "JavaScript",
                    style = MaterialTheme.typography.labelMedium,
                )
                HighlightCodeBlock(
                    code = jsCode,
                    language = "javascript",
                    modifier = Modifier.fillMaxWidth(),
                    autoWrapOverride = true,
                )
            }

            if (!logs.isNullOrBlank()) {
                Text(
                    text = stringResource(R.string.tool_ui_code_mode_logs),
                    style = MaterialTheme.typography.labelMedium,
                )
                HighlightCodeBlock(
                    code = logs,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (!error.isNullOrBlank()) {
                Text(
                    text = stringResource(R.string.tool_ui_code_mode_error),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                HighlightCodeBlock(
                    code = error,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (resultElement != null) {
                Text(
                    text = stringResource(R.string.tool_ui_code_mode_result),
                    style = MaterialTheme.typography.labelMedium,
                )
                HighlightCodeBlock(
                    code = runCatching { JsonInstantPretty.encodeToString(resultElement) }
                        .getOrElse { resultElement.toString() },
                    language = "json",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun CodeModeCallRow(
    call: RecordedCodeModeCall,
    maxLines: Int = 1,
) {
    val line = remember(call) { formatCodeModeInvocationSummary(call.toolName, call.args) }
    val splitIdx = line.indexOf(" [")
    val namePart = if (splitIdx >= 0) line.substring(0, splitIdx) else line
    val argsPart = if (splitIdx >= 0) line.substring(splitIdx) else ""
    val prefixColor = if (call.ok) {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
    } else {
        MaterialTheme.colorScheme.error
    }
    val nameColor = if (call.ok) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.error
    }
    val argsColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)

    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = prefixColor)) {
                append(if (call.ok) "› " else "✕ ")
            }
            withStyle(SpanStyle(color = nameColor, fontWeight = FontWeight.Medium)) {
                append(namePart)
            }
            if (argsPart.isNotEmpty()) {
                withStyle(SpanStyle(color = argsColor)) {
                    append(argsPart)
                }
            }
        },
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
        fontSize = 11.sp,
        lineHeight = 15.sp,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
