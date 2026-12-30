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
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_ROUTED_PARAM
import me.rerere.rikkihub.data.ai.tools.extractWorkspaceDisplayNameFromLabel
import me.rerere.rikkihub.data.ai.tools.isRoutedWorkspaceLabel
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceLabel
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import me.rerere.rikkihub.service.BackgroundShellManager
import me.rerere.rikkihub.service.BackgroundTaskStatus
import me.rerere.rikkihub.ui.components.ai.BackgroundTaskLog
import me.rerere.rikkihub.ui.components.ai.statusText
import me.rerere.rikkihub.ui.components.richtext.DiffAddedColor
import me.rerere.rikkihub.ui.components.richtext.DiffRemovedColor
import me.rerere.rikkihub.ui.components.richtext.DiffView
import me.rerere.rikkihub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkihub.ui.components.richtext.parseDiffStats
import me.rerere.rikkihub.ui.modifier.shimmer
import me.rerere.rikkihub.utils.generateUnifiedDiff
import me.rerere.rikkihub.utils.jsonPrimitiveOrNull

private val WORKSPACE_AND_SUBAGENT_TOOL_NAMES = setOf(
    BuiltinToolIds.WORKSPACE_LIST_FILES,
    BuiltinToolIds.WORKSPACE_SEARCH,
    BuiltinToolIds.WORKSPACE_READ_FILE,
    BuiltinToolIds.WORKSPACE_WRITE_FILE,
    BuiltinToolIds.WORKSPACE_EDIT_FILE,
    BuiltinToolIds.WORKSPACE_SHELL,
    BuiltinToolIds.WORKSPACE_SHELL_OUTPUT,
    BuiltinToolIds.WORKSPACE_SHELL_KILL,
    BuiltinToolIds.BASH,
    BuiltinToolIds.CODEMODE,
    BuiltinToolIds.SUBAGENT,
)

/**
 * 多工作区调用的工作区展示名：优先读签发的 `workspaceToolLabel`；无签发标签时，仅当属于工作区/子代理工具
 * 且入参 `workspace` 符合 `#<hex>` 路由标签形态才回退提取，避免误伤带 `workspace` 参数的 MCP/第三方工具。
 */
internal fun ToolUIContext.multiWorkspaceName(): String? {
    val metaLabel = tool.issuedWorkspaceLabel
    if (metaLabel != null) {
        return extractWorkspaceDisplayNameFromLabel(metaLabel).takeIf { it.isNotBlank() }
    }
    val isWorkspaceOrSubagent = tool.issuedWorkspaceIdentity != null ||
        tool.toolName in WORKSPACE_AND_SUBAGENT_TOOL_NAMES
    if (!isWorkspaceOrSubagent) return null
    val argLabel = arguments.getStringContent(WORKSPACE_ROUTED_PARAM)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return null
    if (!isRoutedWorkspaceLabel(argLabel)) return null
    return extractWorkspaceDisplayNameFromLabel(argLabel).takeIf { it.isNotBlank() }
}

internal fun String.withWorkspacePrefix(workspaceName: String?): String =
    if (workspaceName.isNullOrBlank()) this else "$workspaceName · $this"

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
                    text = (context.arguments.getStringContent("path") ?: toolName)
                        .withWorkspacePrefix(context.multiWorkspaceName()),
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
        FileContentPreview(
            path = context.arguments.getStringContent("path")?.withWorkspacePrefix(context.multiWorkspaceName()),
            code = text,
        )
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
        FileContentPreview(
            path = context.arguments.getStringContent("path")?.withWorkspacePrefix(context.multiWorkspaceName()),
            code = text,
        )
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
            context.multiWorkspaceName(),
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
            if (workspace?.isSandbox == true) {
                val sandboxService = koinInject<me.rerere.rikkihub.data.workspace.WorkspaceSandboxService>()
                val status by remember(id) { sandboxService.observeStatus(id) }.collectAsStateWithLifecycle(null)
                val config = status?.config ?: return stringResource(R.string.cli_status_checking)
                val presetLabel = stringResource(
                    when (config.resolvedPreset()) {
                        me.rerere.rikkihub.data.db.entity.SandboxServicePreset.E2B -> R.string.workspace_sandbox_preset_e2b
                        me.rerere.rikkihub.data.db.entity.SandboxServicePreset.QWEN -> R.string.workspace_sandbox_preset_qwen
                        me.rerere.rikkihub.data.db.entity.SandboxServicePreset.CUSTOM -> R.string.workspace_sandbox_preset_custom
                    },
                )
                val baseDir = config.normalizedWorkspaceDir().trimEnd('/')
                val fullDir = if (relative.isBlank()) baseDir.ifEmpty { "/" } else "$baseDir/$relative"
                return "${stringResource(R.string.workspace_sandbox_badge, presetLabel)} · $fullDir"
            }
            if (workspace?.isSsh == true) {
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
 * 工作空间执行 Shell: 有 description 时标题用它, 命令放进摘要; 摘要显示退出状态与输出首部, 详情为命令 + stdout/stderr
 */
object ShellToolUI : ToolUIRenderer {
    private const val TITLE_MAX_CHARS = 40
    private const val SUMMARY_MAX_LINES = 8
    private const val SUMMARY_COMMAND_MAX_LINES = 3

    private val LINE_BREAK_REGEX = Regex("[\\r\\n]+")

    private fun descriptionOf(context: ToolUIContext): String? =
        context.arguments.getStringContent("description")?.replace(LINE_BREAK_REGEX, " ")?.trim()?.takeIf { it.isNotEmpty() }

    private fun commandSummaryOf(context: ToolUIContext): String? =
        context.arguments.getStringContent("command")?.trim()
            .takeIf { descriptionOf(context) != null && !it.isNullOrEmpty() }

    override val toolName: String = "workspace_shell"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    @Composable
    override fun title(context: ToolUIContext): String {
        descriptionOf(context)?.let { return it }
        val command = context.arguments.getStringContent("command") ?: return stringResource(R.string.tool_ui_shell_default)
        val preview = command.replace(LINE_BREAK_REGEX, " ").trim()
        val truncated = if (preview.length > TITLE_MAX_CHARS) preview.take(TITLE_MAX_CHARS) + "…" else preview
        return stringResource(R.string.tool_ui_shell, truncated)
    }

    // 标题换成 description 后命令要在摘要里露出来, 等待审批时用户才看得到目标端点与真实命令
    override fun hasSummary(context: ToolUIContext): Boolean =
        context.content?.jsonObjectOrNull != null ||
            commandSummaryOf(context) != null ||
            (context.tool.isPending && context.tool.reviewInfo() != null)

    @Composable
    override fun Summary(context: ToolUIContext) {
        val content = context.content?.jsonObjectOrNull
        val review = remember(context.tool.metadata) { context.tool.reviewInfo() }
        val pending = context.tool.isPending
        val bgTaskId = content?.getStringContent("taskId")?.takeIf { it.isNotBlank() }
        val isBackgroundLaunch = bgTaskId != null || context.arguments.boolean("run_in_background") == true
        val command = if (pending) {
            context.arguments.getStringContent("command")?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            commandSummaryOf(context)
        }
        if (content == null && command == null && (!pending || review == null)) return
        val combined = remember(content) {
            if (content == null) "" else {
                listOf(content.getStringContent("stdout"), content.getStringContent("stderr"), content.getStringContent("error"))
                    .filterNot { it.isNullOrBlank() }
                    .joinToString("\n")
                    .trim()
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (pending && review != null) {
                ToolReviewMetaBlock(review = review, isPending = true, showPath = true)
            }
            if (command != null) {
                Text(
                    text = command,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    maxLines = if (pending) Int.MAX_VALUE else SUMMARY_COMMAND_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (bgTaskId != null && context.conversationId != null) {
                InlineBackgroundTaskCard(
                    conversationId = context.conversationId,
                    taskId = bgTaskId,
                    compact = true,
                )
            } else if (content != null) {
                if (!isBackgroundLaunch) {
                    ShellExitStatus(content, MaterialTheme.typography.labelSmall)
                }
                content.boolean("book_locks_restored")?.let { restored ->
                    BookLockBadge(stringResource(if (restored) R.string.tool_ui_book_restored else R.string.tool_ui_book_not_restored))
                }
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
        val bgTaskId = content.getStringContent("taskId")?.takeIf { it.isNotBlank() }
        val command = context.arguments.getStringContent("command").orEmpty()
        val cwd = context.arguments.getStringContent("cwd")
        if (bgTaskId != null && context.conversationId != null) {
            Column(
                modifier = Modifier
                    .fillMaxHeight(0.82f)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = (descriptionOf(context) ?: stringResource(R.string.tool_ui_shell_default))
                        .withWorkspacePrefix(context.multiWorkspaceName()),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp)
                        .clip(MaterialTheme.shapes.large)
                        .verticalScroll(rememberScrollState()),
                ) {
                    HighlightCodeBlock(
                        code = if (cwd.isNullOrBlank()) command else "# cwd: $cwd\n$command",
                        language = "bash",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                InlineBackgroundTaskCard(
                    conversationId = context.conversationId,
                    taskId = bgTaskId,
                    compact = false,
                    modifier = Modifier.weight(1f),
                )
            }
            return
        }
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
                    text = (descriptionOf(context) ?: stringResource(R.string.tool_ui_shell_default))
                        .withWorkspacePrefix(context.multiWorkspaceName()),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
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

@Composable
private fun InlineBackgroundTaskCard(
    conversationId: kotlin.uuid.Uuid,
    taskId: String,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val manager = koinInject<BackgroundShellManager>()
    val tasks by remember(manager, conversationId) { manager.observeTasks(conversationId) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val task = remember(tasks, taskId) { tasks.firstOrNull { it.taskId == taskId } }
    val scope = rememberCoroutineScope()
    var stopping by remember(taskId) { mutableStateOf(false) }
    var stopNotice by remember(taskId) { mutableStateOf<String?>(null) }
    val unconfirmedFallback = stringResource(R.string.background_shell_unconfirmed_exit_blocked, 1)
    val isActive = task?.isActive == true
    val now by produceState(System.currentTimeMillis(), isActive) {
        if (!isActive) return@produceState
        while (true) {
            delay(1_000L)
            value = System.currentTimeMillis()
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val statusColor = when {
                task == null -> MaterialTheme.colorScheme.onSurfaceVariant
                task.isActive -> MaterialTheme.colorScheme.primary
                task.status == BackgroundTaskStatus.EXITED && task.exitCode == 0 -> DiffAddedColor
                task.status == BackgroundTaskStatus.KILLED -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> MaterialTheme.colorScheme.error
            }
            Text(
                text = task?.statusText(now) ?: taskId,
                style = MaterialTheme.typography.labelSmall,
                color = statusColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (task != null && (task.isActive || task.isUnconfirmed)) {
                TextButton(
                    enabled = !stopping,
                    onClick = {
                        stopping = true
                        stopNotice = null
                        scope.launch {
                            try {
                                val res = manager.stopByUser(conversationId, taskId)
                                if (!res.confirmed) {
                                    stopNotice = unconfirmedFallback
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                stopNotice = e.message?.takeIf { it.isNotBlank() } ?: unconfirmedFallback
                            } finally {
                                stopping = false
                            }
                        }
                    },
                ) {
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
        stopNotice?.let { notice ->
            Text(
                text = notice,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (task != null) {
            BackgroundTaskLog(
                conversationId = conversationId,
                task = task,
                modifier = if (compact) {
                    Modifier.fillMaxWidth().heightIn(max = 160.dp)
                } else {
                    Modifier.fillMaxWidth().weight(1f)
                },
            )
        }
    }
}

object ShellOutputToolUI : ToolUIRenderer {
    private const val SUMMARY_MAX_LINES = 8

    override val toolName: String = BuiltinToolIds.WORKSPACE_SHELL_OUTPUT

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    @Composable
    override fun title(context: ToolUIContext): String {
        val taskId = context.arguments.getStringContent("task_id")?.trim()?.takeIf { it.isNotEmpty() }
        return if (taskId != null) {
            stringResource(R.string.tool_ui_shell_output, taskId)
        } else {
            stringResource(R.string.tool_ui_shell_output_default)
        }
    }

    override fun hasSummary(context: ToolUIContext): Boolean = context.content?.jsonObjectOrNull != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val content = context.content?.jsonObjectOrNull ?: return
        val output = content.getStringContent("output").orEmpty().trim()
        val error = content.getStringContent("error").orEmpty().trim()
        val status = content.getStringContent("status")
        val exitCode = content.int("exitCode")
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (status != null || exitCode != null) {
                val statusLabel = buildString {
                    if (status != null) append(status)
                    if (exitCode != null) {
                        if (isNotEmpty()) append(" · ")
                        append("exit $exitCode")
                    }
                }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (error.isNotEmpty() || (exitCode != null && exitCode != 0)) {
                        MaterialTheme.colorScheme.error
                    } else if (exitCode == 0) {
                        DiffAddedColor
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            val snippet = error.ifEmpty { output }
            if (snippet.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = snippet.lineSequence().take(SUMMARY_MAX_LINES).joinToString("\n"),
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
}

object ShellKillToolUI : ToolUIRenderer {
    override val toolName: String = BuiltinToolIds.WORKSPACE_SHELL_KILL

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    @Composable
    override fun title(context: ToolUIContext): String {
        val taskId = context.arguments.getStringContent("task_id")?.trim()?.takeIf { it.isNotEmpty() }
        return if (taskId != null) {
            stringResource(R.string.tool_ui_shell_kill, taskId)
        } else {
            stringResource(R.string.tool_ui_shell_kill_default)
        }
    }

    override fun hasSummary(context: ToolUIContext): Boolean = context.content?.jsonObjectOrNull != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val content = context.content?.jsonObjectOrNull ?: return
        val confirmed = content.boolean("confirmed")
        val status = content.getStringContent("status")
        val exitCode = content.int("exitCode")
        val warning = content.getStringContent("warning") ?: content.getStringContent("error")
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val label = buildString {
                if (status != null) append(status)
                if (exitCode != null) {
                    if (isNotEmpty()) append(" · ")
                    append("exit $exitCode")
                }
            }
            if (label.isNotEmpty()) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (confirmed == false || warning != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (!warning.isNullOrBlank()) {
                Text(
                    text = warning,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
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
