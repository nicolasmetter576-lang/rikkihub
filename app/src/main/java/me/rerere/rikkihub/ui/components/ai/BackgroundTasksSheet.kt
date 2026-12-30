package me.rerere.rikkihub.ui.components.ai

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.service.BackgroundKeepAliveState
import me.rerere.rikkihub.service.BackgroundShellManager
import me.rerere.rikkihub.service.BackgroundTaskKillResult
import me.rerere.rikkihub.service.BackgroundTaskLogView
import me.rerere.rikkihub.service.BackgroundTaskStatus
import me.rerere.rikkihub.service.BackgroundTaskSummary
import me.rerere.rikkihub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CardGroupIcon
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.utils.JsonInstant
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private const val TAG = "BackgroundTasksSheet"
private const val LOG_POLL_INTERVAL_MS = 1_000L

/**
 * Extracts `taskId -> command` and `toolCallId -> command` from original tool cards in the active
 * conversation messages so receipts never duplicate raw commands or secrets.
 */
internal fun extractBackgroundTaskCommands(conversation: Conversation): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (message in conversation.currentMessages) {
        for (part in message.parts) {
            if (part !is UIMessagePart.Tool) continue
            val args = part.inputAsJson() as? JsonObject ?: continue
            val command = (args["command"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            val outputObj = runCatching { JsonInstant.parseToJsonElement(outputText) as? JsonObject }.getOrNull()
            val taskId = (outputObj?.get("taskId") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            if (taskId != null) {
                result[taskId] = command
            }
            if (part.toolCallId.isNotBlank()) {
                result["call:${part.toolCallId}"] = command
            }
        }
    }
    return result
}

private fun BackgroundTaskSummary.resolveCommand(commandsByTaskId: Map<String, String>): String? =
    commandsByTaskId[taskId] ?: toolCallId?.let { commandsByTaskId["call:$it"] }

/**
 * Compact one-line status strip shown above the chat input dock (shared by phone and tablet)
 * whenever this conversation has background commands. Keeps running, failed, exited, and
 * unconfirmed states immediately visible without opening a sheet.
 */
@Composable
fun BackgroundTasksStrip(
    tasks: List<BackgroundTaskSummary>,
    keepAliveState: BackgroundKeepAliveState,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tasks.isEmpty()) return
    val runningCount = remember(tasks) { tasks.count { it.isActive } }
    val unconfirmedCount = remember(tasks) { tasks.count { it.isUnconfirmed } }
    val restricted = runningCount > 0 &&
        (keepAliveState is BackgroundKeepAliveState.Restricted || keepAliveState is BackgroundKeepAliveState.TimedOut)
    val latest = tasks.first()
    val activeTask = remember(tasks) { tasks.firstOrNull { it.isActive } }
    val hasFailure = unconfirmedCount > 0 ||
        (runningCount == 0 && (latest.status == BackgroundTaskStatus.INTERRUPTED ||
            (latest.status == BackgroundTaskStatus.EXITED && latest.exitCode != null && latest.exitCode != 0)))

    val containerColor = when {
        unconfirmedCount > 0 || hasFailure -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
        runningCount > 0 -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = when {
        unconfirmedCount > 0 || hasFailure -> MaterialTheme.colorScheme.onErrorContainer
        runningCount > 0 -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .testTag("background_tasks_strip")
            .clickable(onClick = onOpen),
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (unconfirmedCount > 0 || hasFailure || restricted) HugeIcons.Alert01 else HugeIcons.ComputerTerminal01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            val label = when {
                unconfirmedCount > 0 -> stringResource(R.string.background_shell_unconfirmed_exit_blocked, unconfirmedCount)
                runningCount > 0 -> buildString {
                    append(stringResource(R.string.background_tasks_title))
                    append(" · ")
                    append(stringResource(R.string.background_tasks_running_chip, runningCount))
                    val activeWorkspaceName = (activeTask ?: latest).workspaceName
                    if (activeWorkspaceName.isNotBlank()) {
                        append(" · ")
                        append(activeWorkspaceName)
                    }
                }
                else -> buildString {
                    append(stringResource(R.string.background_tasks_summary_chip, tasks.size))
                    if (latest.workspaceName.isNotBlank()) {
                        append(" · ")
                        append(latest.workspaceName)
                    }
                    when (latest.status) {
                        BackgroundTaskStatus.EXITED -> latest.exitCode?.let { append(" · exit $it") }
                        BackgroundTaskStatus.KILLED -> append(" · ").append(stringResource(R.string.tool_ui_shell_cancelled))
                        BackgroundTaskStatus.INTERRUPTED -> append(" · ").append(stringResource(R.string.tool_ui_shell_outcome_unknown))
                        else -> Unit
                    }
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (restricted) {
                Icon(
                    imageVector = HugeIcons.Alert01,
                    contentDescription = stringResource(R.string.background_shell_keep_alive_restricted),
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * Conversation background commands panel (shared across phone and tablet):
 * lists active/historical tasks with workspace attribution, keep-alive restriction banner,
 * independent bounded live tail log, and direct stop/recheck actions.
 */
@Composable
fun BackgroundTasksSheet(
    conversationId: Uuid,
    tasks: List<BackgroundTaskSummary>,
    keepAliveState: BackgroundKeepAliveState,
    commandsByTaskId: Map<String, String>,
    onStop: suspend (String) -> BackgroundTaskKillResult,
    onDismiss: () -> Unit,
    initialTaskId: String? = null,
) {
    val scope = rememberCoroutineScope()
    var selectedId by remember(conversationId, initialTaskId) { mutableStateOf(initialTaskId) }
    var stopping by remember(conversationId) { mutableStateOf(emptySet<String>()) }
    var stopNotice by remember(conversationId) { mutableStateOf<String?>(null) }
    val unconfirmedFallback = stringResource(R.string.background_shell_unconfirmed_exit_blocked, 1)

    val hasActive = remember(tasks) { tasks.any { it.isActive } }
    val now by produceState(System.currentTimeMillis(), hasActive) {
        if (!hasActive) return@produceState
        while (true) {
            delay(1_000L)
            value = System.currentTimeMillis()
        }
    }

    val stop: (String) -> Unit = { taskId ->
        stopping = stopping + taskId
        stopNotice = null
        scope.launch {
            try {
                val res = onStop(taskId)
                if (!res.confirmed) {
                    stopNotice = unconfirmedFallback
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Stop background task failed: $taskId", e)
                stopNotice = e.message ?: unconfirmedFallback
            } finally {
                stopping = stopping - taskId
            }
        }
    }

    val selected = tasks.find { it.taskId == selectedId }
    val keepAliveRestricted = tasks.any { it.isActive } &&
        (keepAliveState is BackgroundKeepAliveState.Restricted || keepAliveState is BackgroundKeepAliveState.TimedOut)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.82f)
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (keepAliveRestricted) {
                KeepAliveWarningBanner(text = stringResource(R.string.background_shell_keep_alive_restricted))
            }
            stopNotice?.let { notice ->
                KeepAliveWarningBanner(text = notice)
            }
            if (selected != null) {
                BackHandler { selectedId = null }
                TaskDetail(
                    conversationId = conversationId,
                    task = selected,
                    commandText = selected.resolveCommand(commandsByTaskId),
                    now = now,
                    stopping = selected.taskId in stopping,
                    onBack = { selectedId = null },
                    onStop = { stop(selected.taskId) },
                )
            } else {
                TaskList(
                    tasks = tasks,
                    commandsByTaskId = commandsByTaskId,
                    now = now,
                    stopping = stopping,
                    onSelect = { selectedId = it },
                    onStop = stop,
                )
            }
        }
    }
}

@Composable
private fun KeepAliveWarningBanner(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Alert01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun TaskList(
    tasks: List<BackgroundTaskSummary>,
    commandsByTaskId: Map<String, String>,
    now: Long,
    stopping: Set<String>,
    onSelect: (String) -> Unit,
    onStop: (String) -> Unit,
) {
    Text(
        text = stringResource(R.string.background_tasks_title),
        style = MaterialTheme.typography.titleMedium,
    )
    if (tasks.isEmpty()) {
        Text(
            text = stringResource(R.string.background_tasks_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
    ) {
        CardGroup {
            tasks.forEach { task ->
                val cmdPreview = task.resolveCommand(commandsByTaskId)
                    ?.replace('\n', ' ')
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: task.cwd.takeIf { it.isNotBlank() }
                    ?: task.taskId
                item(
                    onClick = { onSelect(task.taskId) },
                    leadingContent = { TaskStatusIcon(task) },
                    supportingContent = {
                        val statusLine = task.statusText(now)
                        val supporting = if (task.workspaceName.isNotBlank()) {
                            "${task.workspaceName} · $statusLine"
                        } else {
                            statusLine
                        }
                        Text(
                            text = supporting,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailingContent = if (task.isActive || task.isUnconfirmed) {
                        {
                            StopButton(
                                stopping = task.taskId in stopping,
                                onClick = { onStop(task.taskId) },
                            )
                        }
                    } else null,
                    headlineContent = {
                        Text(
                            text = cmdPreview,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.TaskDetail(
    conversationId: Uuid,
    task: BackgroundTaskSummary,
    commandText: String?,
    now: Long,
    stopping: Boolean,
    onBack: () -> Unit,
    onStop: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(onClick = onBack) {
            Icon(HugeIcons.ArrowLeft01, contentDescription = stringResource(R.string.back))
        }
        Column(modifier = Modifier.weight(1f)) {
            val header = if (task.workspaceName.isNotBlank()) {
                "${task.workspaceName} · ${task.taskId}"
            } else {
                task.taskId
            }
            Text(
                text = header,
                style = MaterialTheme.typography.titleSmall,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = task.statusText(now),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (task.isActive || task.isUnconfirmed) {
            FilledTonalButton(onClick = onStop, enabled = !stopping) {
                Text(
                    stringResource(
                        when {
                            stopping -> R.string.background_tasks_stopping
                            task.isUnconfirmed -> R.string.background_tasks_retry_stop
                            else -> R.string.stop
                        },
                    ),
                )
            }
        }
    }

    if (task.isUnconfirmed) {
        KeepAliveWarningBanner(text = stringResource(R.string.background_shell_unconfirmed_exit_blocked, 1))
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
    ) {
        // Cap long command preview height with independent scroll so the live log stays visible (8e2afbd3).
        val commandMaxHeight = maxHeight * 0.45f
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val codeToDisplay = buildString {
                if (task.cwd.isNotBlank()) appendLine("# cwd: ${task.cwd}")
                if (!commandText.isNullOrBlank()) append(commandText)
            }.trim()
            if (codeToDisplay.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = commandMaxHeight)
                        .clip(MaterialTheme.shapes.large)
                        .verticalScroll(rememberScrollState()),
                ) {
                    HighlightCodeBlock(
                        code = codeToDisplay,
                        language = "bash",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            BackgroundTaskLog(
                conversationId = conversationId,
                task = task,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
    }
}

@Composable
private fun TaskStatusIcon(task: BackgroundTaskSummary) {
    val colors = MaterialTheme.colorScheme
    val (icon, container, content) = when {
        task.isActive ->
            Triple(HugeIcons.ComputerTerminal01, colors.primaryContainer, colors.onPrimaryContainer)
        task.isUnconfirmed ->
            Triple(HugeIcons.Alert01, colors.errorContainer, colors.onErrorContainer)
        task.status == BackgroundTaskStatus.KILLED ->
            Triple(HugeIcons.Cancel01, colors.surfaceContainerHighest, colors.onSurfaceVariant)
        task.status == BackgroundTaskStatus.EXITED && task.exitCode == 0 ->
            Triple(HugeIcons.Tick01, colors.secondaryContainer, colors.onSecondaryContainer)
        else ->
            Triple(HugeIcons.Alert01, colors.errorContainer, colors.onErrorContainer)
    }
    CardGroupIcon(icon = icon, containerColor = container, contentColor = content)
}

@Composable
private fun StopButton(stopping: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = !stopping) {
        if (stopping) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            Icon(HugeIcons.StopCircle, contentDescription = stringResource(R.string.stop))
        }
    }
}

/**
 * Live bounded tail log view; refreshes periodically while the command is active without advancing
 * the model's incremental read cursor.
 */
@Composable
fun BackgroundTaskLog(
    conversationId: Uuid,
    task: BackgroundTaskSummary,
    modifier: Modifier = Modifier,
) {
    val manager = koinInject<BackgroundShellManager>()
    val active = task.isActive
    var log by remember(conversationId, task.taskId) { mutableStateOf<BackgroundTaskLogView?>(null) }

    LaunchedEffect(conversationId, task.taskId, active, task.status, task.finishedAt) {
        while (true) {
            try {
                log = manager.readTailPreview(conversationId, task.taskId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "readTailPreview failed: ${task.taskId}", e)
            }
            if (!active) break
            delay(LOG_POLL_INTERVAL_MS)
        }
    }

    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Box(
            modifier = Modifier
                .verticalScroll(rememberScrollState(), reverseScrolling = true)
                .padding(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val currentLog = log
                if (currentLog != null && (currentLog.logTruncated || task.logTruncated)) {
                    Text(
                        text = stringResource(R.string.background_tasks_log_size_truncated, task.logPath),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (currentLog != null && currentLog.skippedBytes > 0L) {
                    Text(
                        text = stringResource(R.string.background_tasks_log_truncated, task.logPath),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val text = currentLog?.output.orEmpty()
                if (text.isEmpty()) {
                    Text(
                        text = stringResource(
                            if (active) R.string.background_tasks_no_output_yet else R.string.background_tasks_no_output,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    SelectionContainer {
                        Text(
                            text = text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun BackgroundTaskSummary.statusText(now: Long): String {
    val duration = formatBackgroundDuration((finishedAt ?: now) - startedAt)
    return when (status) {
        BackgroundTaskStatus.STARTING -> stringResource(R.string.background_tasks_status_starting, duration)
        BackgroundTaskStatus.RUNNING -> stringResource(R.string.background_tasks_status_running, duration)
        BackgroundTaskStatus.STOPPING -> stringResource(R.string.background_tasks_status_stopping, duration)
        BackgroundTaskStatus.EXITED -> stringResource(R.string.background_tasks_status_exited, exitCode ?: -1, duration)
        BackgroundTaskStatus.KILLED -> stringResource(R.string.background_tasks_status_stopped, duration)
        BackgroundTaskStatus.INTERRUPTED -> stringResource(R.string.background_tasks_status_interrupted, duration)
        BackgroundTaskStatus.UNCONFIRMED -> {
            val pid = stillAlivePid
            if (pid != null) {
                stringResource(R.string.background_tasks_status_unconfirmed_pid, pid, duration)
            } else {
                stringResource(R.string.background_tasks_status_unconfirmed, duration)
            }
        }
    }
}

@Composable
private fun formatBackgroundDuration(millis: Long): String {
    val seconds = (millis / 1_000L).coerceAtLeast(0L).toInt()
    return when {
        seconds < 60 -> stringResource(R.string.background_tasks_duration_seconds, seconds)
        seconds < 3600 -> stringResource(R.string.background_tasks_duration_minutes, seconds / 60, seconds % 60)
        else -> stringResource(R.string.background_tasks_duration_hours, seconds / 3600, seconds % 3600 / 60)
    }
}
