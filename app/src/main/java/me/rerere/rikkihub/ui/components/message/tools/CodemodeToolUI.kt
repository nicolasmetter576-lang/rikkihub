package me.rerere.rikkihub.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Code
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogCallEntry
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogDocument
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.ui.components.richtext.DiffAddedColor
import me.rerere.rikkihub.ui.components.richtext.DiffRemovedColor
import me.rerere.rikkihub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkihub.ui.components.richtext.ZoomableAsyncImage
import java.util.Locale
import kotlin.time.Clock

/**
 * Codemode 脚本编排工具卡片与 85% 详情抽屉：
 * - 自带完整待审批操作区（隐藏外层 28dp 快捷勾叉以防盲批）与自带耗时展示（不重复）；
 * - 主聊天卡片默认展示紧凑摘要、行为徽章、最近 3 步或待审批代码预览 + 内联拒绝原因；
 * - 详情抽屉 85% 高度，含吸底待审批操作条与 3 标签（步骤+按需加载红绿 Diff / 脚本源码 / 输出+图片）。
 */
object CodemodeToolUI : ToolUIRenderer {
    override val toolName: String = BuiltinToolIds.CODEMODE
    override val rendersOwnDuration: Boolean = true
    override val rendersOwnPendingActions: Boolean = true

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Code

    @Composable
    override fun title(context: ToolUIContext): String {
        val meta = remember(context.tool.metadata) { context.tool.metadataAs<CodemodeMetadata>() }
        val stepCount = meta?.totalCallCount ?: meta?.calls?.size ?: 0
        val wallSeconds = rememberCodemodeElapsedSeconds(context.tool, meta, context.loading)
        val statusSuffix = when {
            context.tool.isPending -> stringResource(R.string.codemode_card_pending)
            context.loading && !context.tool.isExecuted -> stringResource(R.string.codemode_card_running)
            meta?.codemodeStatus == "failed" -> stringResource(R.string.codemode_card_status_failed)
            meta?.codemodeStatus == "timed_out" -> stringResource(R.string.codemode_card_status_timed_out)
            meta?.codemodeStatus == "aborted" -> stringResource(R.string.codemode_card_status_aborted)
            meta?.codemodeStatus == "cancelled" -> stringResource(R.string.codemode_card_status_cancelled)
            meta?.codemodeStatus == "interrupted" -> stringResource(R.string.codemode_card_status_interrupted)
            else -> null
        }
        return when {
            statusSuffix != null && stepCount > 0 ->
                "${stringResource(R.string.codemode_card_title)} · $stepCount · $statusSuffix"
            statusSuffix != null ->
                "${stringResource(R.string.codemode_card_title)} · $statusSuffix"
            stepCount > 0 || wallSeconds != null ->
                stringResource(
                    R.string.codemode_card_title_steps,
                    stepCount,
                    wallSeconds ?: "0.0s",
                )
            else -> stringResource(R.string.codemode_card_title)
        }
    }

    override fun hasSummary(context: ToolUIContext): Boolean = true

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Summary(context: ToolUIContext) {
        val meta = remember(context.tool.metadata) { context.tool.metadataAs<CodemodeMetadata>() }
        val scriptCode = remember(context.tool.input, context.arguments) {
            extractCodemodeScriptCode(context.tool, context.arguments)
        }
        val isPending = context.tool.isPending

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // 行为徽章行（含写入 / 含命令 / 含联网 / 动态查表）
            val badges = buildList {
                if (meta?.hasFileWrites == true) add(stringResource(R.string.codemode_badge_file_writes))
                if (meta?.hasShellCalls == true) add(stringResource(R.string.codemode_badge_shell))
                if (meta?.hasExternalNetwork == true) add(stringResource(R.string.codemode_badge_network))
                if (meta?.hasDynamicToolAccess == true || meta?.pendingSnapshot?.displayedDynamicAccess == true) {
                    add(stringResource(R.string.codemode_badge_dynamic))
                }
            }
            if (badges.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    badges.forEach { badge ->
                        CodemodePill(text = badge)
                    }
                }
            }

            if (isPending) {
                PendingCodemodeInlineCard(
                    meta = meta,
                    scriptCode = scriptCode,
                    onApproval = context.onToolApproval,
                    onOpenFullScript = context.onOpenPreview,
                )
            } else {
                val recentCalls = meta?.calls?.takeLast(3).orEmpty()
                if (recentCalls.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        recentCalls.forEach { call ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(statusDotColor(call.status)),
                                )
                                Text(
                                    text = buildString {
                                        append(call.name ?: call.stableId ?: "tool")
                                        call.subagentStepCount?.let { append(" ($it)") }
                                        if (call.status == "locked") append(" · ")
                                    } + if (call.status == "locked") stringResource(R.string.codemode_step_locked) else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (call.status == "locked" || call.status == "error") {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                call.durationMs?.let { ms ->
                                    Text(
                                        text = formatDurationMs(ms),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                    )
                                }
                            }
                        }
                    }
                } else if (context.loading && scriptCode.isNotBlank()) {
                    CodemodeCodePreviewBox(code = scriptCode, maxLines = 4)
                }
            }
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val appContext = LocalContext.current
        val meta = remember(context.tool.metadata) { context.tool.metadataAs<CodemodeMetadata>() }
        val scriptCode = remember(context.tool.input, context.arguments) {
            extractCodemodeScriptCode(context.tool, context.arguments)
        }
        val initialTab = if (context.tool.isPending) 1 else 0
        var selectedTab by remember(context.tool.toolCallId) { mutableIntStateOf(initialTab) }

        var runLog by remember(meta?.logPath) { mutableStateOf<CodemodeRunLogDocument?>(null) }
        var logLoaded by remember(meta?.logPath) { mutableStateOf(false) }
        var overflowText by remember(meta?.overflowOutputPath) { mutableStateOf<String?>(null) }

        LaunchedEffect(meta?.logPath, context.loading) {
            val path = meta?.logPath
            if (path != null) {
                runLog = withContext(Dispatchers.IO) {
                    CodemodeRunLogStore.readRunLog(appContext.filesDir, path)
                }
            }
            logLoaded = true
        }
        LaunchedEffect(meta?.overflowOutputPath) {
            val path = meta?.overflowOutputPath
            if (path != null) {
                overflowText = withContext(Dispatchers.IO) {
                    CodemodeRunLogStore.readOverflowOutput(appContext.filesDir, path)
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f),
        ) {
            Text(
                text = stringResource(R.string.codemode_sheet_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text(stringResource(R.string.codemode_tab_steps)) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text(stringResource(R.string.codemode_tab_script)) },
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = { Text(stringResource(R.string.codemode_tab_output)) },
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (selectedTab) {
                    0 -> CodemodeStepsTab(
                        meta = meta,
                        runLog = runLog,
                        logLoaded = logLoaded,
                    )
                    1 -> HighlightCodeBlock(
                        code = scriptCode.ifBlank { "// (empty)" },
                        language = "javascript",
                        style = TextStyle(fontSize = 11.sp, lineHeight = 16.sp),
                        forceShowLineNumbers = true,
                        forceExpanded = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    2 -> CodemodeOutputTab(
                        tool = context.tool,
                        overflowText = overflowText,
                    )
                }
            }

            if (context.tool.isPending && context.onToolApproval != null) {
                HorizontalDivider()
                PendingApprovalActionBar(
                    onApprove = {
                        context.onToolApproval.invoke(true, "")
                        onDismissRequest()
                    },
                    onDeny = { reason ->
                        context.onToolApproval.invoke(false, reason)
                        onDismissRequest()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PendingCodemodeInlineCard(
    meta: CodemodeMetadata?,
    scriptCode: String,
    onApproval: ((approved: Boolean, reason: String) -> Unit)?,
    onOpenFullScript: (() -> Unit)?,
) {
    val snap = meta?.pendingSnapshot
    val triggered = snap?.displayedGatedStableIds.orEmpty()
    val subagentTriggered = snap?.displayedSubagentGatedStableIds.orEmpty()
    val dynamicAccess = snap?.displayedDynamicAccess == true || meta?.hasDynamicToolAccess == true

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (triggered.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.codemode_pending_triggered_tools),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    triggered.forEach { id -> CodemodePill(text = id, emphasize = true) }
                }
            }
            if (subagentTriggered.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.codemode_pending_subagent_tools),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    subagentTriggered.forEach { id -> CodemodePill(text = id, emphasize = false) }
                }
            }
            if (dynamicAccess) {
                Text(
                    text = stringResource(R.string.codemode_pending_dynamic_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (scriptCode.isNotBlank()) {
                CodemodeCodePreviewBox(code = scriptCode, maxLines = 9)
            }
            if (onApproval != null) {
                PendingApprovalActionBar(
                    onApprove = { onApproval(true, "") },
                    onDeny = { reason -> onApproval(false, reason) },
                    onOpenFullScript = onOpenFullScript,
                )
            }
        }
    }
}

@Composable
private fun PendingApprovalActionBar(
    onApprove: () -> Unit,
    onDeny: (String) -> Unit,
    onOpenFullScript: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var showInlineDeny by remember { mutableStateOf(false) }
    var denyReason by remember { mutableStateOf("") }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showInlineDeny) {
            OutlinedTextField(
                value = denyReason,
                onValueChange = { denyReason = it },
                placeholder = { Text(stringResource(R.string.codemode_action_deny_reason_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = { showInlineDeny = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
                OutlinedButton(onClick = { onDeny(denyReason.trim()) }) {
                    Text(stringResource(R.string.codemode_action_deny))
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenFullScript != null) {
                    TextButton(
                        onClick = onOpenFullScript,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.codemode_action_view_script),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = { showInlineDeny = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.codemode_action_deny),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Button(
                    onClick = onApprove,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.codemode_action_approve),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun CodemodeStepsTab(
    meta: CodemodeMetadata?,
    runLog: CodemodeRunLogDocument?,
    logLoaded: Boolean,
) {
    val logMissing = logLoaded && meta?.logPath != null && runLog == null
    if (logMissing) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.codemode_log_missing),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(10.dp),
            )
        }
    }

    val entries: List<CodemodeRunLogCallEntry> = runLog?.calls ?: meta?.calls?.map { c ->
        CodemodeRunLogCallEntry(
            id = c.id.orEmpty(),
            name = c.name ?: c.stableId.orEmpty(),
            stableId = c.stableId.orEmpty(),
            argsPreview = c.argsPreview,
            status = c.status ?: "ok",
            durationMs = c.durationMs,
            errorPreview = c.errorPreview,
            subagentStepCount = c.subagentStepCount,
            subagentStatus = c.subagentStatus,
            subagentLogPath = c.subagentLogPath,
        )
    }.orEmpty()

    if (entries.isEmpty()) {
        Text(
            text = stringResource(R.string.codemode_steps_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }

    entries.forEachIndexed { idx, step ->
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusDotColor(step.status)),
                    )
                    Text(
                        text = "#${idx + 1}  ${step.name.ifBlank { step.stableId }}",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    step.durationMs?.let { ms ->
                        Text(
                            text = formatDurationMs(ms),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (!step.argsPreview.isNullOrBlank()) {
                    Text(
                        text = step.argsPreview,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (step.status == "locked") {
                    Text(
                        text = stringResource(R.string.codemode_step_locked),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (!step.errorPreview.isNullOrBlank()) {
                    Text(
                        text = step.errorPreview,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (!step.diffPreview.isNullOrBlank()) {
                    CodemodeDiffPreview(diff = step.diffPreview)
                }
            }
        }
    }
}

@Composable
private fun CodemodeDiffPreview(diff: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            diff.lineSequence().take(60).forEach { line ->
                val color = when {
                    line.startsWith("+") && !line.startsWith("+++") -> DiffAddedColor
                    line.startsWith("-") && !line.startsWith("---") -> DiffRemovedColor
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp, lineHeight = 14.sp),
                    fontFamily = FontFamily.Monospace,
                    color = color,
                )
            }
        }
    }
}

@Composable
private fun CodemodeOutputTab(
    tool: UIMessagePart.Tool,
    overflowText: String?,
) {
    val textOut = overflowText ?: tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val images = tool.output.filterIsInstance<UIMessagePart.Image>()
    if (textOut.isNotBlank()) {
        HighlightCodeBlock(
            code = textOut,
            language = "text",
            style = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
            forceExpanded = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    images.forEach { img ->
        ZoomableAsyncImage(
            model = img.url,
            contentDescription = null,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun CodemodeCodePreviewBox(code: String, maxLines: Int) {
    val preview = remember(code, maxLines) {
        code.lineSequence().take(maxLines).joinToString("\n")
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = preview,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 15.sp),
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(8.dp),
        )
    }
}

@Composable
private fun CodemodePill(text: String, emphasize: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (emphasize) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (emphasize) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            },
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun statusDotColor(status: String?): Color = when (status) {
    "ok" -> Color(0xFF2E7D32)
    "running" -> MaterialTheme.colorScheme.primary
    "error", "locked", "unavailable", "outcome_unknown" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun rememberCodemodeElapsedSeconds(
    tool: UIMessagePart.Tool,
    meta: CodemodeMetadata?,
    loading: Boolean,
): String? {
    meta?.wallTimeMs?.let { return formatDurationMs(it) }
    val startedAt = tool.startedAt
    val finishedAt = tool.finishedAt
    val running = loading && startedAt != null && finishedAt == null
    val now by produceState(Clock.System.now(), running) {
        while (running) {
            value = Clock.System.now()
            delay(150)
        }
    }
    val ms = when {
        startedAt != null && finishedAt != null -> (finishedAt - startedAt).inWholeMilliseconds
        running && startedAt != null -> (now - startedAt).inWholeMilliseconds
        else -> null
    } ?: return null
    return formatDurationMs(ms)
}

private fun formatDurationMs(ms: Long): String =
    if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.1fs", ms / 1000.0)

/** Extracts JS `code` from complete OR partially streamed JSON tool arguments. */
internal fun extractCodemodeScriptCode(tool: UIMessagePart.Tool, arguments: JsonElement): String {
    runCatching {
        arguments.jsonObject["code"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()?.let { return it }
    // Streaming partial JSON fallback: extract `"code":"..."` with JSON string unescaping
    val raw = tool.input
    val keyIdx = raw.indexOf("\"code\"")
    if (keyIdx < 0) return ""
    val colonIdx = raw.indexOf(':', keyIdx + 6)
    if (colonIdx < 0) return ""
    val quoteStart = raw.indexOf('"', colonIdx + 1)
    if (quoteStart < 0) return ""
    val sb = StringBuilder()
    var i = quoteStart + 1
    while (i < raw.length) {
        val c = raw[i]
        if (c == '"') break
        if (c == '\\' && i + 1 < raw.length) {
            i++
            when (val esc = raw[i]) {
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                '"' -> sb.append('"')
                '\\' -> sb.append('\\')
                '/' -> sb.append('/')
                'u' -> if (i + 4 < raw.length) {
                    val hex = raw.substring(i + 1, i + 5)
                    hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                    i += 4
                }
                else -> sb.append(esc)
            }
        } else {
            sb.append(c)
        }
        i++
    }
    return sb.toString()
}
