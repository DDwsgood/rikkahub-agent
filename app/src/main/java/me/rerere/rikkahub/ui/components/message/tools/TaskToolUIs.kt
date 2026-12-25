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
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.bot.displayLabel
import me.rerere.rikkahub.ui.pages.bot.formatContextUsage
import me.rerere.rikkahub.ui.pages.bot.formatDurationMs
import me.rerere.rikkahub.ui.pages.bot.rememberTaskContextUsage
import me.rerere.rikkahub.ui.pages.bot.taskStatusColor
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

        val navController = LocalNavController.current
        val taskSessionRepo = koinInject<TaskSessionRepository>()
        val taskArtifactRepo = koinInject<TaskArtifactRepository>()
        val chatService = koinInject<ChatService>()

        val liveSession by remember(taskId) { taskSessionRepo.observeById(taskId) }
            .collectAsStateWithLifecycle(initialValue = null)
        val liveArtifacts by remember(taskId) { taskArtifactRepo.observeForTask(taskId) }
            .collectAsStateWithLifecycle(initialValue = emptyList())
        val isActive = liveSession?.status?.isActive == true
        val liveStatusText by remember(taskId, isActive) {
            if (isActive) chatService.getProcessingStatusFlow(taskId) else MutableStateFlow(null)
        }.collectAsStateWithLifecycle()

        var nowMs by remember(taskId) { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(taskId, isActive) {
            if (isActive) {
                while (true) {
                    nowMs = System.currentTimeMillis()
                    delay(1_000L)
                }
            }
        }

        val session = liveSession
        val status = session?.status ?: TaskSessionStatus.RUNNING
        val statusColor = taskStatusColor(status)
        val durationMs = session?.let { ((it.finishedAtMs ?: nowMs) - it.createdAtMs).coerceAtLeast(0L) }
        val contextUsage = session?.let { rememberTaskContextUsage(it) }
        val displayTitle = session?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle

        Surface(
            onClick = { navController.navigate(Screen.TaskDetail(taskId.toString())) },
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(
                width = 1.dp,
                color = if (status.isAwaiting) {
                    statusColor.copy(alpha = 0.55f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                },
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (status == TaskSessionStatus.RUNNING || status == TaskSessionStatus.QUEUED) {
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

                if (liveArtifacts.isNotEmpty()) {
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

                Icon(
                    imageVector = HugeIcons.ArrowRight01,
                    contentDescription = stringResource(R.string.task_inline_card_open),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

object TaskWaitToolUI : ToolUIRenderer {
    override val toolName: String = "task_wait"
    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Clock02
}

object TaskSteerToolUI : ToolUIRenderer {
    override val toolName: String = "task_steer"
    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.PencilEdit01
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
