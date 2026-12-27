package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.ui.rememberLiveNowMillis
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.bot.displayLabel
import me.rerere.rikkahub.ui.pages.bot.formatContextUsage
import me.rerere.rikkahub.ui.pages.bot.formatDurationMs
import me.rerere.rikkahub.ui.pages.bot.rememberTaskContextUsage
import me.rerere.rikkahub.ui.pages.bot.taskStatusColor
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/**
 * Live inline card renderer for `task_dispatch` calls inside the Main Bot chat timeline.
 * Binds to [TaskSessionRepository], [ChatService.getProcessingStatusFlow], and
 * [TaskArtifactRepository] so the user sees live progress & can jump straight to TaskDetail.
 */
object TaskDispatchToolUI : ToolUIRenderer {
    override val toolName: String = "task_dispatch"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Robot01

    @Composable
    override fun title(context: ToolUIContext): String {
        val dispatchedTitle = context.content.getStringContent("title")
            ?: context.arguments.getStringContent("title")
        val prefix = stringResource(R.string.tool_display_task_dispatch)
        return if (!dispatchedTitle.isNullOrBlank()) "$prefix · $dispatchedTitle" else prefix
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        !context.content.getStringContent("task_id").isNullOrBlank()

    @Composable
    override fun Summary(context: ToolUIContext) {
        val rawTaskId = context.content.getStringContent("task_id") ?: return
        val taskId = remember(rawTaskId) { runCatching { Uuid.parse(rawTaskId) }.getOrNull() } ?: return
        val fallbackTitle = context.content.getStringContent("title")
            ?: context.arguments.getStringContent("title")
            ?: stringResource(R.string.bot_background_task)

        TaskLiveTrackingCard(
            taskId = taskId,
            fallbackTitle = fallbackTitle,
        )
    }
}

/**
 * Shared live task-tracking card used by [TaskDispatchToolUI] and [TaskSteerToolUI] so
 * dispatched, steered, and resumed tasks display real-time status, context usage, artifacts,
 * and deep-link navigation to [Screen.TaskDetail].
 */
@Composable
private fun TaskLiveTrackingCard(
    taskId: Uuid?,
    fallbackTitle: String,
    subtitlePreview: String? = null,
    errorText: String? = null,
) {
    val navController = LocalNavController.current
    val taskSessionRepo = koinInject<TaskSessionRepository>()
    val taskArtifactRepo = koinInject<TaskArtifactRepository>()
    val chatService = koinInject<ChatService>()

    val liveSession by remember(taskId, taskSessionRepo) {
        if (taskId != null) taskSessionRepo.observeById(taskId) else MutableStateFlow(null)
    }.collectAsStateWithLifecycle(initialValue = null)
    val liveArtifacts by remember(taskId, taskArtifactRepo) {
        if (taskId != null) taskArtifactRepo.observeForTask(taskId) else MutableStateFlow(emptyList())
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val isActive = liveSession?.status?.isActive == true
    val liveStatusText by remember(taskId, isActive, chatService) {
        if (taskId != null && isActive) chatService.getProcessingStatusFlow(taskId) else MutableStateFlow(null)
    }.collectAsStateWithLifecycle()

    val nowMs = rememberLiveNowMillis(active = isActive)

    val session = liveSession
    val hasError = !errorText.isNullOrBlank()
    val hasErrorWithoutSession = hasError && session == null
    val canOpenDetail = taskId != null && !hasErrorWithoutSession
    val status = session?.status ?: TaskSessionStatus.RUNNING
    val statusColor = taskStatusColor(status)
    val durationMs = session?.let { ((it.finishedAtMs ?: nowMs) - it.createdAtMs).coerceAtLeast(0L) }
    val contextUsage = session?.let { rememberTaskContextUsage(it) }
    val displayTitle = session?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle

    val cardShape = RoundedCornerShape(12.dp)
    val cardBorder = BorderStroke(
        width = 1.dp,
        color = when {
            hasError -> MaterialTheme.colorScheme.error.copy(alpha = 0.55f)
            !hasErrorWithoutSession && status.isAwaiting -> statusColor.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        },
    )
    val cardModifier = Modifier
        .fillMaxWidth()
        .padding(top = 4.dp)

    val cardContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            if (hasErrorWithoutSession) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error),
                )
            } else if (status == TaskSessionStatus.RUNNING || status == TaskSessionStatus.QUEUED) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = statusColor,
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitlePreview.isNullOrBlank()) {
                    Text(
                        text = subtitlePreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!hasErrorWithoutSession) {
                    val meta = buildString {
                        append(status.displayLabel())
                        if (contextUsage != null && contextUsage.first > 0L) {
                            append(" · ")
                            append(formatContextUsage(contextUsage.first, contextUsage.second))
                        }
                        if (!liveStatusText.isNullOrBlank() && isActive) {
                            append(" · ")
                            append(liveStatusText)
                        } else if (durationMs != null) {
                            append(" · ")
                            append(formatDurationMs(durationMs))
                        }
                    }
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = if (status.isActive) statusColor else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (!hasErrorWithoutSession && liveArtifacts.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Sparkles,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = liveArtifacts.size.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }

            if (canOpenDetail) {
                Icon(
                    imageVector = HugeIcons.ArrowRight01,
                    contentDescription = stringResource(R.string.task_inline_card_open),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }

    if (canOpenDetail && taskId != null) {
        Surface(
            onClick = { navController.navigate(Screen.TaskDetail(taskId.toString())) },
            shape = cardShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = cardBorder,
            modifier = cardModifier,
            content = cardContent,
        )
    } else {
        Surface(
            shape = cardShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = cardBorder,
            modifier = cardModifier,
            content = cardContent,
        )
    }
}

private const val TASK_WAIT_TITLE_MAX_NAMES = 3

private fun normalizeTaskWaitId(raw: String): String {
    val trimmed = raw.trim()
    return runCatching { Uuid.parse(trimmed).toString() }.getOrElse { trimmed.lowercase() }
}

internal fun extractTaskWaitIds(arguments: JsonElement): List<String> {
    val obj = arguments.jsonObjectOrNull ?: return emptyList()
    return buildList {
        (obj["task_ids"] as? JsonArray)?.forEach { elem ->
            elem.jsonPrimitiveOrNull?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        obj["task_id"]?.jsonPrimitiveOrNull?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    }.map(::normalizeTaskWaitId).distinct()
}

internal fun extractTaskWaitContentTitles(content: JsonElement?): Pair<Map<String, String>, List<String>> {
    val tasks = (content?.jsonObjectOrNull?.get("tasks") as? JsonArray)
        ?: return emptyMap<String, String>() to emptyList()
    val byId = linkedMapOf<String, String>()
    val ordered = mutableListOf<String>()
    tasks.forEach { elem ->
        val obj = elem as? JsonObject ?: return@forEach
        val title = obj["title"]?.jsonPrimitiveOrNull?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@forEach
        ordered += title
        val id = obj["task_id"]?.jsonPrimitiveOrNull?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (id != null) {
            byId[normalizeTaskWaitId(id)] = title
        }
    }
    return byId to ordered.distinct()
}

internal fun formatTaskWaitTitle(
    prefix: String,
    taskIds: List<String>,
    contentTitlesById: Map<String, String>,
    liveTitlesById: Map<String, String>,
    contentFallbackTitles: List<String> = emptyList(),
): String {
    val resolvedTitles = if (taskIds.isNotEmpty()) {
        taskIds.mapNotNull { id ->
            val key = normalizeTaskWaitId(id)
            contentTitlesById[key]?.takeIf { it.isNotBlank() }
                ?: liveTitlesById[key]?.takeIf { it.isNotBlank() }
        }.distinct()
    } else {
        contentFallbackTitles.filter { it.isNotBlank() }.distinct()
    }
    val names = resolvedTitles.ifEmpty {
        contentFallbackTitles.filter { it.isNotBlank() }.distinct()
    }
    if (names.isEmpty()) return prefix
    val shown = names.take(TASK_WAIT_TITLE_MAX_NAMES)
    val overflow = names.size - shown.size
    val summary = if (overflow > 0) {
        "${shown.joinToString(", ")} +$overflow"
    } else {
        shown.joinToString(", ")
    }
    return "$prefix · $summary"
}

object TaskWaitToolUI : ToolUIRenderer {
    override val toolName: String = "task_wait"
    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Clock02

    @Composable
    override fun title(context: ToolUIContext): String {
        val prefix = stringResource(R.string.tool_display_task_wait)
        val taskIds = remember(context.arguments) { extractTaskWaitIds(context.arguments) }
        val (contentTitlesById, contentFallbackTitles) = remember(context.content) {
            extractTaskWaitContentTitles(context.content)
        }
        val missingUuids = remember(taskIds, contentTitlesById) {
            taskIds.mapNotNull { key ->
                if (key in contentTitlesById) {
                    null
                } else {
                    runCatching { Uuid.parse(key) }.getOrNull()?.let { key to it }
                }
            }
        }
        val liveTitlesById = if (missingUuids.isEmpty()) {
            emptyMap()
        } else {
            val taskSessionRepo = koinInject<TaskSessionRepository>()
            val flow = remember(missingUuids, taskSessionRepo) {
                combine(
                    missingUuids.map { (key, uuid) ->
                        taskSessionRepo.observeById(uuid).map { session -> key to session?.title }
                    }
                ) { pairs ->
                    buildMap {
                        pairs.forEach { (key, title) ->
                            if (!title.isNullOrBlank()) put(key, title.trim())
                        }
                    }
                }
            }
            flow.collectAsStateWithLifecycle(initialValue = emptyMap()).value
        }
        return formatTaskWaitTitle(
            prefix = prefix,
            taskIds = taskIds,
            contentTitlesById = contentTitlesById,
            liveTitlesById = liveTitlesById,
            contentFallbackTitles = contentFallbackTitles,
        )
    }
}

private const val TASK_STEER_TITLE_SNIPPET_MAX_CHARS = 48

internal data class TaskSteerError(
    val code: String,
    val detail: String?,
) {
    val displayMessage: String
        get() = detail ?: code
}

internal fun extractTaskSteerTaskId(
    content: JsonElement?,
    arguments: JsonElement,
): String? {
    val candidates = listOfNotNull(
        content.getStringContent("task_id")?.trim()?.takeIf { it.isNotEmpty() },
        arguments.getStringContent("task_id")?.trim()?.takeIf { it.isNotEmpty() },
    )
    for (candidate in candidates) {
        val parsed = runCatching { Uuid.parse(candidate) }.getOrNull()
        if (parsed != null) return parsed.toString()
    }
    return null
}

internal fun extractTaskSteerMessage(arguments: JsonElement): String? =
    arguments.getStringContent("message")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

internal fun extractTaskSteerError(content: JsonElement?): TaskSteerError? {
    val code = content.getStringContent("error")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return null
    val detail = content.getStringContent("detail")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    return TaskSteerError(code = code, detail = detail)
}

internal fun formatTaskSteerTitle(
    prefix: String,
    liveTitle: String?,
    message: String?,
): String {
    val resolvedTitle = liveTitle?.trim()?.takeIf { it.isNotEmpty() }
    if (resolvedTitle != null) return "$prefix · $resolvedTitle"

    val compactMessage = message
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return prefix
    val snippet = if (compactMessage.length > TASK_STEER_TITLE_SNIPPET_MAX_CHARS) {
        compactMessage.take(TASK_STEER_TITLE_SNIPPET_MAX_CHARS) + "…"
    } else {
        compactMessage
    }
    return "$prefix · $snippet"
}

/**
 * Live inline card renderer for `task_steer` calls inside the Main Bot chat timeline.
 * Shares [TaskLiveTrackingCard] with [TaskDispatchToolUI] so steered/resumed tasks show
 * real-time progress, the steered instruction snippet, error states, and TaskDetail navigation.
 */
object TaskSteerToolUI : ToolUIRenderer {
    override val toolName: String = "task_steer"
    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.PencilEdit01

    @Composable
    override fun title(context: ToolUIContext): String {
        val prefix = stringResource(R.string.tool_display_task_steer)
        val taskIdStr = remember(context.content, context.arguments) {
            extractTaskSteerTaskId(context.content, context.arguments)
        }
        val taskId = remember(taskIdStr) {
            taskIdStr?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        }
        val message = remember(context.arguments) { extractTaskSteerMessage(context.arguments) }
        val liveSession = if (taskId != null) {
            val taskSessionRepo = koinInject<TaskSessionRepository>()
            remember(taskId, taskSessionRepo) {
                taskSessionRepo.observeById(taskId)
            }.collectAsStateWithLifecycle(initialValue = null).value
        } else {
            null
        }
        return formatTaskSteerTitle(
            prefix = prefix,
            liveTitle = liveSession?.title,
            message = message,
        )
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        extractTaskSteerTaskId(context.content, context.arguments) != null ||
            extractTaskSteerError(context.content) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val taskIdStr = remember(context.content, context.arguments) {
            extractTaskSteerTaskId(context.content, context.arguments)
        }
        val taskId = remember(taskIdStr) {
            taskIdStr?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        }
        val messagePreview = remember(context.arguments) {
            extractTaskSteerMessage(context.arguments)
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
        val error = remember(context.content) { extractTaskSteerError(context.content) }
        if (taskId == null && error == null) return

        val fallbackTitle = if (taskId != null && error == null) {
            stringResource(R.string.bot_background_task)
        } else {
            stringResource(R.string.tool_display_task_steer)
        }

        TaskLiveTrackingCard(
            taskId = taskId,
            fallbackTitle = fallbackTitle,
            subtitlePreview = messagePreview,
            errorText = error?.displayMessage,
        )
    }
}

object TaskCancelToolUI : ToolUIRenderer {
    override val toolName: String = "task_cancel"
    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.StopCircle
}

object TaskListToolUI : ToolUIRenderer {
    override val toolName: String = "task_list"
    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Robot01
}

object TaskInspectToolUI : ToolUIRenderer {
    override val toolName: String = "task_inspect"
    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Robot01
}
