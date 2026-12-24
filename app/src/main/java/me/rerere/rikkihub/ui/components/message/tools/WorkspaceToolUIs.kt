package me.rerere.rikkihub.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlin.time.Clock
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import org.koin.compose.koinInject
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.highlight.CodeHighlightText
import androidx.compose.ui.res.stringResource
import me.rerere.hugeicons.HugeIcons
import androidx.compose.foundation.layout.size
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.FileAdd
import me.rerere.hugeicons.stroke.FileEdit
import me.rerere.hugeicons.stroke.FileView
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.richtext.DiffAddedColor
import me.rerere.rikkihub.ui.components.richtext.DiffRemovedColor
import me.rerere.rikkihub.ui.components.richtext.DiffView
import me.rerere.rikkihub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkihub.ui.components.richtext.parseDiffStats
import me.rerere.rikkihub.ui.modifier.shimmer
import me.rerere.rikkihub.utils.generateUnifiedDiff
import me.rerere.rikkihub.utils.jsonPrimitiveOrNull

/**
 * 工作空间编辑文件: 摘要显示增删统计与精简 diff, 详情为完整 diff view
 */
object EditFileToolUI : ToolUIRenderer {
    private const val SUMMARY_MAX_LINES = 10

    override val toolName: String = "workspace_edit_file"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.FileEdit

    @Composable
    override fun title(context: ToolUIContext): String {
        val path = context.arguments.getStringContent("path")
        return if (path != null) stringResource(R.string.tool_ui_edit_file, path) else stringResource(R.string.tool_ui_edit_file_default)
    }

    /**
     * 执行后读取输出部件 metadata 中的全文件 diff;
     * 未执行 (如等待审批) 时基于入参的 old_text/new_text 片段生成预览 diff
     */
    private fun diffOf(context: ToolUIContext): String? {
        if (context.tool.isExecuted) {
            return context.tool.output.firstOrNull()?.metadataAs<DiffMetadata>()?.diff
        }
        val review = context.tool.reviewInfo()
        if (review != null) return review.diff
        val path = context.arguments.getStringContent("path") ?: return null
        val oldText = context.arguments.getStringContent("old_text") ?: return null
        val newText = context.arguments.getStringContent("new_text") ?: return null
        return generateUnifiedDiff(oldText, newText, path)
    }

    override fun hasSummary(context: ToolUIContext): Boolean = diffOf(context) != null || lockedByBook(context)

    @Composable
    override fun Summary(context: ToolUIContext) {
        if (lockedByBook(context)) {
            BookLockBadge(stringResource(R.string.tool_ui_book_locked))
            return
        }
        val diff = remember(context) { diffOf(context) } ?: return
        val stats = remember(diff) { parseDiffStats(diff) }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "+${stats.additions}",
                style = MaterialTheme.typography.labelSmall,
                color = DiffAddedColor,
            )
            Text(
                text = "-${stats.deletions}",
                style = MaterialTheme.typography.labelSmall,
                color = DiffRemovedColor,
            )
            if (!context.tool.isExecuted && context.tool.reviewInfo()?.excerpt == true) {
                Text(
                    text = stringResource(R.string.agy_approval_diff_excerpt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DiffView(
            diff = diff,
            modifier = Modifier.fillMaxWidth(),
            maxLines = SUMMARY_MAX_LINES,
            showFileHeader = false,
        )
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val diff = remember(context) { diffOf(context) }
        if (diff == null) {
            DefaultToolPreview(context = context)
            return
        }
        val stats = remember(diff) { parseDiffStats(diff) }
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = context.arguments.getStringContent("path") ?: toolName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "+${stats.additions}",
                    style = MaterialTheme.typography.labelMedium,
                    color = DiffAddedColor,
                )
                Text(
                    text = "-${stats.deletions}",
                    style = MaterialTheme.typography.labelMedium,
                    color = DiffRemovedColor,
                )
            }
            DiffView(
                diff = diff,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * 工作空间读取文件: 摘要显示内容首部预览, 详情为带语法高亮的完整内容
 */
object ReadFileToolUI : ToolUIRenderer {
    override val toolName: String = "workspace_read_file"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.FileView

    @Composable
    override fun title(context: ToolUIContext): String {
        val path = context.arguments.getStringContent("path")
        return if (path != null) stringResource(R.string.tool_ui_read_file, path) else stringResource(R.string.tool_ui_read_file_default)
    }

    /** 已执行时从输出 JSON 读取文件内容 */
    private fun textOf(context: ToolUIContext): String? =
        context.content.getStringContent("text")

    override fun hasSummary(context: ToolUIContext): Boolean = textOf(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val text = remember(context) { textOf(context) } ?: return
        FileContentSummary(
            text = text,
            path = context.arguments.getStringContent("path"),
            loading = context.loading,
        )
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val text = remember(context) { textOf(context) }
        if (shouldFallbackReadFilePreview(context) || text == null) {
            DefaultToolPreview(context = context)
            return
        }
        FileContentPreview(path = context.arguments.getStringContent("path"), code = text)
    }
}

/**
 * 工作空间写入文件: 内容取自入参 (未执行也可预览), 摘要为内容首部, 详情为完整内容
 */
object WriteFileToolUI : ToolUIRenderer {
    override val toolName: String = "workspace_write_file"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.FileAdd

    @Composable
    override fun title(context: ToolUIContext): String {
        val path = context.arguments.getStringContent("path")
        return if (path != null) stringResource(R.string.tool_ui_write_file, path) else stringResource(R.string.tool_ui_write_file_default)
    }

    private fun textOf(context: ToolUIContext): String? =
        context.arguments.getStringContent("text")

    override fun hasSummary(context: ToolUIContext): Boolean =
        textOf(context) != null && !(context.tool.reviewInfo()?.diff != null && !context.tool.isExecuted)

    @Composable
    override fun Summary(context: ToolUIContext) {
        if (lockedByBook(context)) BookLockBadge(stringResource(R.string.tool_ui_book_locked))
        if (context.tool.reviewInfo()?.diff != null && !context.tool.isExecuted) return
        val text = remember(context) { textOf(context) } ?: return
        FileContentSummary(
            text = text,
            path = context.arguments.getStringContent("path"),
            loading = context.loading,
            // While the model is still writing the arguments, show the newest lines and a running count.
            streaming = context.loading && !context.tool.isExecuted,
        )
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val text = remember(context) { textOf(context) }
        if (shouldFallbackWriteFilePreview(context) || text == null) {
            DefaultToolPreview(context = context)
            return
        }
        FileContentPreview(path = context.arguments.getStringContent("path"), code = text)
    }
}

internal fun shouldFallbackReadFilePreview(context: ToolUIContext): Boolean =
    context.content.getStringContent("text") == null

internal fun shouldFallbackWriteFilePreview(context: ToolUIContext): Boolean {
    val text = context.arguments.getStringContent("text")
    return text == null || (
        context.tool.isExecuted &&
            (context.content?.jsonObjectOrNull == null || context.content.getStringContent("error") != null)
        )
}

/** 内联摘要: 按扩展名语法高亮展示文件内容首部若干行 */
@Composable
private fun FileContentSummary(text: String, path: String?, loading: Boolean, streaming: Boolean = false) {
    val preview = remember(text, streaming) {
        if (streaming) {
            text.lineSequence().toList().takeLast(FILE_SUMMARY_MAX_LINES).joinToString("\n")
        } else {
            text.lineSequence().take(FILE_SUMMARY_MAX_LINES).joinToString("\n")
        }
    }
    if (streaming) {
        Text(
            text = stringResource(R.string.tool_ui_streaming_chars, text.length),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .shimmer(isLoading = loading),
    ) {
        CodeHighlightText(
            code = preview,
            language = languageOf(path),
            fontSize = 11.sp,
            lineHeight = 14.sp,
            maxLines = FILE_SUMMARY_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** BottomSheet 详情: 文件路径 + 按扩展名语法高亮的完整内容 */
@Composable
private fun FileContentPreview(path: String?, code: String) {
    Column(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = path ?: stringResource(R.string.tool_ui_file),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        HighlightCodeBlock(
            code = code,
            language = languageOf(path),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

internal fun ToolUIContext.commandStatus(): Int {
    val status = AcpParts.status(tool) ?: content.getStringContent("status")
    return when {
        status == "interrupted_unconfirmed" || status == "outcome_unknown" -> R.string.freehand_command_unknown
        tool.approvalState is ToolApprovalState.Denied || status == "denied" -> R.string.freehand_command_denied
        tool.isPending || status == "pending" -> R.string.freehand_command_pending
        status == "background" -> R.string.freehand_command_background
        status == "in_progress" || status == "running" -> R.string.tool_ui_subagent_state_running
        status == "timeout" -> R.string.freehand_command_timeout
        status == "unavailable" || status == "invalid_arguments" -> R.string.tool_ui_shell_not_run
        status == "cancelled" -> R.string.tool_ui_shell_cancelled
        status == "failed" || status == "exited" && content.int("exit_code") != 0 -> R.string.tool_ui_shell_failed
        status == "completed" || status == "exited" -> R.string.freehand_command_done
        tool.startedAt != null && !tool.isExecuted ->
            if (loading) R.string.tool_ui_subagent_state_running else R.string.freehand_command_unknown
        !tool.isExecuted && loading -> R.string.freehand_command_waiting
        else -> R.string.tool_ui_shell_outcome_unknown
    }
}

internal object CommandToolUI : ToolUIRenderer {
    override val toolName = "acp_run_command"
    override val rendersOwnPendingActions = true
    override val rendersOwnDuration = true
    override fun icon(context: ToolUIContext) = HugeIcons.ComputerTerminal01

    @Composable
    override fun title(context: ToolUIContext): String {
        val status = context.commandStatus()
        val acp = context.tool.acpMetadata
        val started = context.tool.startedAt
        val duration = if (status == R.string.tool_ui_subagent_state_running && started != null) {
            val seconds by produceState(0L, started) {
                while (true) {
                    value = (Clock.System.now() - started).inWholeSeconds.coerceAtLeast(0)
                    delay(1000)
                }
            }
            stringResource(R.string.freehand_seconds, seconds)
        } else null
        val code = acp.int("exitCode") ?: context.content.int("exit_code")
        return listOfNotNull(
            if (acp == null) "Bash" else "Antigravity",
            stringResource(status),
            duration,
            acp.getStringContent("backgroundTaskId").takeIf { status == R.string.freehand_command_background },
            code?.let { stringResource(R.string.freehand_exit_code, it) },
            if (acp.boolean("previewOnly") == true) stringResource(R.string.freehand_preview_only) else null,
        ).joinToString(" · ")
    }

    override fun hasSummary(context: ToolUIContext) = true

    @Composable
    override fun Summary(context: ToolUIContext) = CommandDetails(context, full = false)

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        Column(Modifier.fillMaxHeight(0.8f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title(context), style = MaterialTheme.typography.titleMedium)
            CommandDetails(context, full = true)
        }
    }

    @Composable
    private fun CommandDetails(context: ToolUIContext, full: Boolean) {
        val tool = context.tool
        val command = context.arguments.getStringContent("CommandLine")
            ?: context.arguments.getStringContent("command") ?: tool.input
        val cwd = context.arguments.getStringContent("Cwd") ?: context.arguments.getStringContent("cwd")
        val denied = tool.approvalState as? ToolApprovalState.Denied
        val pending = tool.isPending
        val review = remember(tool.metadata) { tool.reviewInfo() }
        val output = when {
            denied != null -> denied.reason
            AcpParts.hasPlaceholderOutput(tool) -> ""
            tool.acpMetadata != null || context.content == null ->
                tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            else -> listOf("stdout", "stderr", "error").mapNotNull { context.content.getStringContent(it) }
                .filter(String::isNotBlank).joinToString("\n")
        }
        if (review != null) {
            ToolReviewMetaBlock(review = review, isPending = pending, showPath = false)
        }
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (pending || cwd != null) {
                    val directory = cwd ?: review?.path ?: pendingDirectory(context)
                    Text(stringResource(R.string.freehand_directory, directory), style = MaterialTheme.typography.labelMedium)
                }
                Text(
                    command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                    maxLines = if (pending || full) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                )
                if (output.isNotBlank()) {
                    Text(output, style = MaterialTheme.typography.bodySmall, maxLines = if (full) Int.MAX_VALUE else 6,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (pending && context.onToolApproval != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton(onClick = { context.onToolApproval(false, "") }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.chat_message_tool_deny))
                }
                TextButton(onClick = { context.onToolApproval(true, "") }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.freehand_allow_once))
                }
            }
        }
    }

    @Composable
    private fun pendingDirectory(context: ToolUIContext): String {
        val relative = context.workspaceCwd.orEmpty().removePrefix("/workspace").trim('/')
        val id = context.tool.issuedWorkspaceIdentity?.workspaceId
        if (id != null) {
            val repository = koinInject<WorkspaceRepository>()
            val workspace by remember(id) { repository.getByIdFlow(id) }.collectAsStateWithLifecycle(null)
            if (workspace == null) return stringResource(R.string.cli_status_checking)
            if (workspace?.remoteEnabled == true) {
                val remote = koinInject<WorkspaceRemoteService>()
                val status by remember(id) { remote.observeStatus(id) }.collectAsStateWithLifecycle(null)
                val config = status?.config ?: return stringResource(R.string.cli_status_checking)
                return "SSH · ${config.host} · " + listOf(config.remotePath.trimEnd('/'), relative).joinToString("/")
            }
        }
        return if (relative.isBlank()) "/workspace" else "/workspace/$relative"
    }
}

object PersistentBashToolUI : ToolUIRenderer {
    private const val TITLE_MAX_CHARS = 40
    private const val SUMMARY_MAX_LINES = 8

    override val toolName: String = "bash"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    @Composable
    override fun title(context: ToolUIContext): String {
        val command = context.arguments.getStringContent("command") ?: return stringResource(R.string.tool_ui_bash_default)
        val preview = command.replace("\n", " ").trim()
        val truncated = if (preview.length > TITLE_MAX_CHARS) preview.take(TITLE_MAX_CHARS) + "…" else preview
        return stringResource(R.string.tool_ui_bash, truncated)
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        context.tool.output.filterIsInstance<UIMessagePart.Text>().any { it.text.isNotBlank() }

    @Composable
    override fun Summary(context: ToolUIContext) {
        val text = context.tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        if (text.isBlank()) return
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .shimmer(isLoading = context.loading),
        ) {
            Text(
                text = text.lineSequence().take(SUMMARY_MAX_LINES).joinToString("\n"),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = SUMMARY_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

object StrReplaceEditorToolUI : ToolUIRenderer {
    override val toolName: String = "str_replace_editor"

    override fun icon(context: ToolUIContext): ImageVector {
        return when (context.arguments.getStringContent("command")) {
            "view" -> HugeIcons.FileView
            "create" -> HugeIcons.FileAdd
            else -> HugeIcons.FileEdit
        }
    }

    @Composable
    override fun title(context: ToolUIContext): String {
        val command = context.arguments.getStringContent("command") ?: "str_replace_editor"
        val path = context.arguments.getStringContent("path")
        return if (path != null) {
            stringResource(R.string.tool_ui_str_replace_editor, command, path)
        } else {
            stringResource(R.string.tool_ui_str_replace_editor_default)
        }
    }
}

/**
 * 工作空间执行 Shell: 摘要显示退出状态与输出首部, 详情为命令 + stdout/stderr
 */
object ShellToolUI : ToolUIRenderer {
    private const val TITLE_MAX_CHARS = 40
    private const val SUMMARY_MAX_LINES = 8

    override val toolName: String = "workspace_shell"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    @Composable
    override fun title(context: ToolUIContext): String {
        val command = context.arguments.getStringContent("command") ?: return stringResource(R.string.tool_ui_shell_default)
        val preview = command.replace("\n", " ").trim()
        val truncated = if (preview.length > TITLE_MAX_CHARS) preview.take(TITLE_MAX_CHARS) + "…" else preview
        return stringResource(R.string.tool_ui_shell, truncated)
    }

    override fun hasSummary(context: ToolUIContext): Boolean = context.content?.jsonObjectOrNull != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val content = context.content?.jsonObjectOrNull ?: return
        val combined = remember(content) {
            listOf(content.getStringContent("stdout"), content.getStringContent("stderr"), content.getStringContent("error"))
                .filterNot { it.isNullOrBlank() }
                .joinToString("\n")
                .trim()
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ShellExitStatus(content, MaterialTheme.typography.labelSmall)
            content.boolean("book_locks_restored")?.let { restored ->
                BookLockBadge(stringResource(if (restored) R.string.tool_ui_book_restored else R.string.tool_ui_book_not_restored))
            }
            if (combined.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .shimmer(isLoading = context.loading),
                ) {
                    Text(
                        text = combined.lineSequence().take(SUMMARY_MAX_LINES).joinToString("\n"),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = SUMMARY_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val content = context.content?.jsonObjectOrNull
        if (shouldFallbackShellPreview(context) || content == null) {
            DefaultToolPreview(context = context)
            return
        }
        val command = context.arguments.getStringContent("command").orEmpty()
        val cwd = context.arguments.getStringContent("cwd")
        val stdout = content.getStringContent("stdout").orEmpty()
        val stderr = content.getStringContent("stderr").orEmpty()
        val error = content.getStringContent("error").orEmpty()
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.tool_ui_shell_default),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                ShellExitStatus(content, MaterialTheme.typography.labelMedium)
            }
            HighlightCodeBlock(
                code = if (cwd.isNullOrBlank()) command else "# cwd: $cwd\n$command",
                language = "bash",
                modifier = Modifier.fillMaxWidth(),
            )
            if (stdout.isNotEmpty()) {
                Text(text = "stdout", style = MaterialTheme.typography.labelMedium)
                HighlightCodeBlock(
                    code = stdout,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (stderr.isNotEmpty()) {
                Text(
                    text = "stderr",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                HighlightCodeBlock(
                    code = stderr,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (error.isNotEmpty()) {
                Text(
                    text = "error",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                HighlightCodeBlock(
                    code = error,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** 写、改文件被定稿锁拒绝（工具结果里 `locked: true`）。 */
private fun lockedByBook(context: ToolUIContext): Boolean = context.tool.isExecuted && context.content.boolean("locked") == true

/** 工具卡片上的一行定稿锁说明。 */
@Composable
private fun BookLockBadge(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(HugeIcons.Lock, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.primary)
        Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
    }
}

internal fun shouldFallbackShellPreview(context: ToolUIContext): Boolean =
    context.content?.jsonObjectOrNull == null

/**
 * Shell 退出状态文本: exit code 为 0 显示绿色, 超时或非零显示错误色。
 * 没有 exit code 说明命令没产出 shell 结果 (取消、未执行、执行中被打断、工具报错), 按 status 显示。
 */
@Composable
private fun ShellExitStatus(content: JsonElement, style: androidx.compose.ui.text.TextStyle) {
    val exitCode = content.int("exitCode")
    val timedOut = content.boolean("timedOut") ?: false
    val ok = !timedOut && exitCode == 0
    Text(
        text = when {
            timedOut -> stringResource(R.string.tool_ui_shell_timeout)
            exitCode != null -> stringResource(R.string.tool_ui_shell_exit, exitCode.toString())
            else -> when (content.getStringContent("status")) {
                "cancelled" -> stringResource(R.string.tool_ui_shell_cancelled)
                "unavailable" -> stringResource(R.string.tool_ui_shell_not_run)
                "outcome_unknown" -> stringResource(R.string.tool_ui_shell_outcome_unknown)
                else -> stringResource(R.string.tool_ui_shell_failed)
            }
        },
        style = style,
        color = if (ok) DiffAddedColor else MaterialTheme.colorScheme.error,
    )
}

/** 从工具输出 JSON 读取布尔字段 */
private fun JsonElement?.boolean(key: String): Boolean? =
    this?.jsonObjectOrNull?.get(key)?.jsonPrimitiveOrNull?.booleanOrNull

/** 从工具输出 JSON 读取整型字段 */
private fun JsonElement?.int(key: String): Int? =
    this?.jsonObjectOrNull?.get(key)?.jsonPrimitiveOrNull?.intOrNull

private const val FILE_SUMMARY_MAX_LINES = 10

/** 由文件扩展名推断语法高亮语言 */
private fun languageOf(path: String?): String = when (
    path?.substringAfterLast('.', "")?.lowercase().orEmpty()
) {
    "kt", "kts" -> "kotlin"
    "java" -> "java"
    "js", "mjs", "cjs" -> "javascript"
    "ts" -> "typescript"
    "tsx" -> "tsx"
    "jsx" -> "jsx"
    "py" -> "python"
    "rb" -> "ruby"
    "go" -> "go"
    "rs" -> "rust"
    "c", "h" -> "c"
    "cpp", "cc", "cxx", "hpp", "hxx" -> "cpp"
    "cs" -> "csharp"
    "swift" -> "swift"
    "php" -> "php"
    "sh", "bash", "zsh" -> "bash"
    "json" -> "json"
    "xml" -> "xml"
    "html", "htm" -> "html"
    "css" -> "css"
    "scss" -> "scss"
    "yaml", "yml" -> "yaml"
    "toml" -> "toml"
    "md", "markdown" -> "markdown"
    "sql" -> "sql"
    "gradle" -> "groovy"
    else -> "plaintext"
}
