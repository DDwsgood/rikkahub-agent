package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.util.fastForEachIndexed
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Duration
import java.util.Locale

/**
 * 思考步骤类型，用于分组 Reasoning、客户端 Tool 和 ServerTool
 */
sealed interface ThinkingStep {
    data class ReasoningStep(
        val reasoning: UIMessagePart.Reasoning,
    ) : ThinkingStep

    data class ToolStep(
        val tool: UIMessagePart.Tool,
    ) : ThinkingStep

    data class ServerToolStep(
        val tool: UIMessagePart.ServerTool,
    ) : ThinkingStep
}

/**
 * 消息部分块类型，用于保持渲染顺序
 */
sealed interface MessagePartBlock {
    data class ThinkingBlock(val steps: List<ThinkingStep>) : MessagePartBlock
    data class ContentBlock(val part: UIMessagePart, val index: Int) : MessagePartBlock
}

/**
 * 将 parts 分组成 ThinkingBlock 和 ContentBlock
 * 连续的 Reasoning、客户端 Tool 和 ServerTool 会被分组到一个 ThinkingBlock 中
 */
fun List<UIMessagePart>.groupMessageParts(
    indexOffset: Int = 0,
    expandTool: (UIMessagePart.Tool) -> List<UIMessagePart.Tool> = { it.expandBatchToolForDisplay() },
): List<MessagePartBlock> {
    val result = mutableListOf<MessagePartBlock>()
    var currentThinkingSteps = mutableListOf<ThinkingStep>()

    fun flushThinkingSteps() {
        if (currentThinkingSteps.isNotEmpty()) {
            result.add(MessagePartBlock.ThinkingBlock(currentThinkingSteps.toList()))
            currentThinkingSteps = mutableListOf()
        }
    }

    this.fastForEachIndexed { index, part ->
        when (part) {
            is UIMessagePart.Reasoning -> {
                currentThinkingSteps.add(ThinkingStep.ReasoningStep(part))
            }

            is UIMessagePart.Tool -> {
                expandTool(part).forEach { expanded ->
                    currentThinkingSteps.add(ThinkingStep.ToolStep(expanded))
                }
            }

            is UIMessagePart.ServerTool -> {
                currentThinkingSteps.add(ThinkingStep.ServerToolStep(part))
            }

            is UIMessagePart.Text if part.text.isEmpty() -> {
                // 只携带 metadata（例如 Gemini thoughtSignature）的空文本块，不渲染空气泡、不打断思考块
            }

            else -> {
                flushThinkingSteps()
                result.add(MessagePartBlock.ContentBlock(part, indexOffset + index))
            }
        }
    }
    flushThinkingSteps()
    return result
}

private val batchTools = setOf(
    "workspace_read_file", "workspace_write_file", "workspace_edit_file", "workspace_export_to_downloads",
    "search_web", "memory_tool",
)

/**
 * Expands a single batched tool call (e.g., `workspace_read_file` with `paths: [a, b]`,
 * `workspace_write_file` with `files: [...]`, `workspace_edit_file` with `edits: [...]`,
 * `workspace_export_to_downloads` with `paths: [...]`, `search_web` with `queries: [...]`,
 * or `memory_tool` with `operations: [...]`) into independent display-only
 * [UIMessagePart.Tool] steps so the UI renders each target as its own tool row
 * (e.g. "读取文件：file1.md", "读取文件：file2.md").
 *
 * When the tool is [isPending] (awaiting user approval), it stays unsplit so the single
 * approval action bar binds cleanly to the real `toolCallId`.
 */
internal fun UIMessagePart.Tool.expandBatchToolForDisplay(): List<UIMessagePart.Tool> {
    if (isPending || toolName !in batchTools) return listOf(this)
    val argsObj = inputAsJson() as? JsonObject ?: return listOf(this)
    val firstTextPart = output.firstOrNull { it is UIMessagePart.Text } as? UIMessagePart.Text
    val outputObj by lazy(LazyThreadSafetyMode.NONE) {
        firstTextPart?.let { runCatching { JsonInstant.parseToJsonElement(it.text) as? JsonObject }.getOrNull() }
    }

    fun sliceOutput(arrayKey: String, index: Int, extraMetadata: JsonObject? = null): List<UIMessagePart> {
        if (!isExecuted) return emptyList()
        val item = (outputObj?.get(arrayKey) as? JsonArray)?.getOrNull(index)
            ?: return output
        return listOf(UIMessagePart.Text(text = item.toString(), metadata = extraMetadata))
    }

    return when (toolName) {
        "workspace_read_file" -> {
            val paths = (argsObj["paths"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                ?.takeIf { it.isNotEmpty() }
                ?: return listOf(this)
            paths.mapIndexed { idx, path ->
                copy(
                    toolCallId = "${toolCallId}#read_$idx",
                    input = buildJsonObject { put("path", path) }.toString(),
                    output = sliceOutput("files", idx),
                )
            }
        }

        "workspace_write_file" -> {
            val files = (argsObj["files"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.takeIf { it.isNotEmpty() }
                ?: return listOf(this)
            files.mapIndexed { idx, fileObj ->
                copy(
                    toolCallId = "${toolCallId}#write_$idx",
                    input = fileObj.toString(),
                    output = sliceOutput("files", idx),
                )
            }
        }

        "workspace_edit_file" -> {
            val edits = (argsObj["edits"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.takeIf { it.isNotEmpty() }
                ?: return listOf(this)
            val defaultPath = argsObj["path"]?.jsonPrimitive?.contentOrNull
            val batchDiffs = (firstTextPart?.metadata?.get("batch_diffs") as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.associate { diffObj ->
                    (diffObj["index"]?.jsonPrimitive?.intOrNull ?: -1) to
                        diffObj["diff"]?.jsonPrimitive?.contentOrNull
                }
                .orEmpty()
            edits.mapIndexed { idx, editObj ->
                val effectiveInput = if (editObj["path"] != null || defaultPath == null) {
                    editObj
                } else {
                    JsonObject(editObj.toMutableMap().apply { put("path", JsonPrimitive(defaultPath)) })
                }
                val itemDiffMeta = batchDiffs[idx]?.let { DiffMetadata(diff = it).toMetadata() }
                copy(
                    toolCallId = "${toolCallId}#edit_$idx",
                    input = effectiveInput.toString(),
                    output = sliceOutput("edits", idx, extraMetadata = itemDiffMeta),
                )
            }
        }

        "workspace_export_to_downloads" -> {
            val paths = (argsObj["paths"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                ?.takeIf { it.isNotEmpty() }
                ?: return listOf(this)
            paths.mapIndexed { idx, path ->
                copy(
                    toolCallId = "${toolCallId}#export_$idx",
                    input = buildJsonObject { put("path", path) }.toString(),
                    output = sliceOutput("files", idx),
                )
            }
        }

        "search_web" -> {
            val queries = (argsObj["queries"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                ?.takeIf { it.isNotEmpty() }
                ?: return listOf(this)
            queries.mapIndexed { idx, query ->
                copy(
                    toolCallId = "${toolCallId}#search_$idx",
                    input = buildJsonObject { put("query", query) }.toString(),
                    output = sliceOutput("searches", idx),
                )
            }
        }

        "memory_tool" -> {
            val ops = (argsObj["operations"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.takeIf { it.isNotEmpty() }
                ?: return listOf(this)
            ops.mapIndexed { idx, opObj ->
                copy(
                    toolCallId = "${toolCallId}#mem_$idx",
                    input = opObj.toString(),
                    output = sliceOutput("results", idx),
                )
            }
        }

        else -> listOf(this)
    }
}

/**
 * Splits an assistant message's parts into:
 * - [processParts]: everything up to and including the last [UIMessagePart.Reasoning] or
 *   [UIMessagePart.Tool] part (all reasoning steps, tool calls, and intermediate progress
 *   report [UIMessagePart.Text] parts emitted before the final answer).
 * - [finalParts]: trailing parts after the last process step (the final reply).
 *
 * When a message has no Reasoning or Tool parts at all (e.g. a plain text reply),
 * [processParts] is empty and [finalParts] is the original list.
 */
data class SplitAssistantProcess(
    val processParts: List<UIMessagePart>,
    val finalParts: List<UIMessagePart>,
)

fun List<UIMessagePart>.splitAssistantProcess(): SplitAssistantProcess {
    val lastProcessIndex = indexOfLast { it is UIMessagePart.Reasoning || it is UIMessagePart.Tool }
    if (lastProcessIndex < 0) {
        return SplitAssistantProcess(processParts = emptyList(), finalParts = this)
    }
    return SplitAssistantProcess(
        processParts = subList(0, lastProcessIndex + 1),
        finalParts = if (lastProcessIndex + 1 < size) subList(lastProcessIndex + 1, size) else emptyList(),
    )
}

/**
 * Computes total processing duration in milliseconds for a completed assistant message.
 * Uses `finishedAt - createdAt` when available; falls back to summing finished reasoning
 * durations for legacy messages without `finishedAt`.
 */
internal fun computeProcessedDurationMillis(message: UIMessage): Long? {
    val finished = message.finishedAt
    if (finished != null) {
        val ms = Duration.between(
            message.createdAt.toJavaLocalDateTime(),
            finished.toJavaLocalDateTime(),
        ).toMillis()
        if (ms > 0L) return ms
    }
    val reasoningMs = message.parts
        .filterIsInstance<UIMessagePart.Reasoning>()
        .sumOf { r ->
            val end = r.finishedAt ?: return@sumOf 0L
            (end - r.createdAt).inWholeMilliseconds.coerceAtLeast(0L)
        }
    return reasoningMs.takeIf { it > 0L }
}

/**
 * Formats a processing duration compactly, e.g. `0.5s`, `12.4s`, `1m 23s`.
 */
internal fun formatProcessedDuration(durationMs: Long): String {
    val totalSeconds = durationMs / 1000.0
    return when {
        totalSeconds < 1.0 -> String.format(Locale.US, "%.1fs", totalSeconds.coerceAtLeast(0.1))
        totalSeconds < 60.0 -> String.format(Locale.US, "%.1fs", totalSeconds)
        else -> {
            val mins = durationMs / 60_000L
            val secs = (durationMs % 60_000L) / 1000L
            if (secs == 0L) "${mins}m" else "${mins}m ${secs}s"
        }
    }
}
