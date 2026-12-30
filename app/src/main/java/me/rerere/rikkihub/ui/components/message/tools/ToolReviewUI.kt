package me.rerere.rikkihub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.review
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ToolChangeRequest
import me.rerere.rikkihub.service.ToolChangeResult
import me.rerere.rikkihub.ui.components.richtext.DiffAddedColor
import me.rerere.rikkihub.ui.components.richtext.DiffRemovedColor
import me.rerere.rikkihub.ui.components.richtext.DiffView
import me.rerere.rikkihub.ui.components.richtext.parseDiffStats
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal data class ToolReviewInfo(
    val operation: String,
    val recipient: String?,
    val tool: String?,
    val path: String?,
    val scope: String?,
    val count: Int?,
    val diff: String?,
    val excerpt: Boolean,
    val refreshed: Boolean,
    val verified: Boolean,
    val changeId: String?,
    val runInBackground: Boolean = false,
) {
    val writing: Boolean get() = operation in setOf("write", "create", "edit", "append")
    val isCommand: Boolean get() = operation == "command"
    val fileName: String? get() = path?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { path }
}

internal fun UIMessagePart.Tool.reviewInfo(): ToolReviewInfo? {
    val obj = review ?: return null
    val operation = obj.str("operation") ?: return null
    return ToolReviewInfo(
        operation = operation,
        recipient = obj.str("recipient")?.takeIf { it.isNotBlank() },
        tool = obj.str("tool")?.takeIf { it.isNotBlank() },
        path = obj.str("path")?.takeIf { it.isNotBlank() },
        scope = obj.str("scope")?.takeIf { it.isNotBlank() },
        count = (obj["count"] as? JsonPrimitive)?.intOrNull,
        diff = obj.str("diff")?.takeIf { it.isNotBlank() },
        excerpt = (obj["excerpt"] as? JsonPrimitive)?.booleanOrNull == true,
        refreshed = (obj["refreshed"] as? JsonPrimitive)?.booleanOrNull == true,
        verified = (obj["verified"] as? JsonPrimitive)?.booleanOrNull == true,
        changeId = obj.str("changeId")?.takeIf { it.isNotBlank() },
        runInBackground = (obj["runInBackground"] as? JsonPrimitive)?.booleanOrNull == true,
    )
}

@Composable
internal fun ToolReviewInfo.localizedTitle(): String? {
    val name = fileName
    return when (operation) {
        "edit" -> when {
            name == null -> null
            count != null && count > 0 -> stringResource(R.string.agy_approval_title_edit_count, name, count)
            else -> stringResource(R.string.agy_approval_title_edit_search, name)
        }
        "create" -> name?.let { stringResource(R.string.agy_approval_title_create, it) }
        "write" -> name?.let { stringResource(R.string.agy_approval_title_write, it) }
        "append" -> name?.let { stringResource(R.string.agy_approval_title_append, it) }
        "read" -> name?.let { stringResource(R.string.agy_approval_title_read, it) }
        "mcp" -> tool?.let { stringResource(R.string.agy_approval_title_mcp, it) }
        else -> null
    }
}

@Stable
internal class ToolChangeController(
    private val service: ChatService,
    private val conversationId: Uuid,
    private val changeId: String,
    private val scope: CoroutineScope,
) {
    var result by mutableStateOf<ToolChangeResult?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var attempted by mutableStateOf(false)
        private set
    var showExternalDiff by mutableStateOf(false)

    suspend fun inspect() {
        val checked = runCatching {
            service.toolChanges.review(conversationId, ToolChangeRequest(changeId, "inspect"))
        }.getOrNull() ?: return
        result = checked
    }

    fun undo() {
        if (busy) return
        busy = true
        attempted = true
        scope.launch {
            try {
                val next = runCatching {
                    service.toolChanges.review(conversationId, ToolChangeRequest(changeId, "undo"))
                }.getOrElse { ToolChangeResult("unknown") }
                result = next
                if (next.status == "changed") showExternalDiff = true
            } finally {
                busy = false
            }
        }
    }

    fun saveCopy() {
        if (busy) return
        busy = true
        attempted = true
        scope.launch {
            try {
                val next = runCatching {
                    service.toolChanges.review(conversationId, ToolChangeRequest(changeId, "copy"))
                }.getOrElse { ToolChangeResult("unknown") }
                result = next
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun rememberToolChangeController(
    conversationId: Uuid?,
    tool: UIMessagePart.Tool,
    review: ToolReviewInfo?,
): ToolChangeController? {
    val changeId = review?.takeIf { it.writing && it.verified }?.changeId ?: return null
    if (conversationId == null || !tool.isExecuted || tool.approvalState is ToolApprovalState.Denied) return null
    val isAcp = AcpParts.isAcpTool(tool)
    val ready = !isAcp || (AcpParts.status(tool) == "completed" && AcpParts.unifiedDiffOf(tool) != null)
    val service = koinInject<ChatService>()
    val scope = rememberCoroutineScope()
    val controller = remember(service, conversationId, changeId) {
        ToolChangeController(service, conversationId, changeId, scope)
    }
    LaunchedEffect(controller, ready) {
        if (ready) controller.inspect()
    }
    return controller
}

@Composable
internal fun ToolReviewMetaBlock(
    review: ToolReviewInfo,
    isPending: Boolean,
    showPath: Boolean = !review.isCommand,
) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (isPending && review.refreshed) {
                Text(
                    text = stringResource(R.string.agy_approval_target_changed),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (review.runInBackground) {
                Text(
                    text = stringResource(R.string.background_tasks_approval_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else if (review.operation == "stop_background") {
                Text(
                    text = stringResource(R.string.background_tasks_approval_stop),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            review.recipient?.let { recipient ->
                Text(
                    text = stringResource(R.string.agy_approval_recipient, recipient),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (showPath && review.path != null) {
                Text(
                    text = stringResource(R.string.agy_approval_path, review.path),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            review.scope?.let { dirScope ->
                Text(
                    text = stringResource(R.string.agy_approval_scope_dir, dirScope),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isPending) {
                Text(
                    text = stringResource(R.string.agy_approval_scope_once),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
internal fun ToolReviewDiffBlock(
    diff: String,
    excerpt: Boolean,
    maxLines: Int,
) {
    val stats = remember(diff) { parseDiffStats(diff) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
            if (excerpt) {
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
            maxLines = maxLines,
            showFileHeader = false,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ToolReviewApprovalButtons(
    onDeny: () -> Unit,
    onApprove: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedButton(
            onClick = onDeny,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            modifier = Modifier.heightIn(min = 36.dp),
        ) {
            Text(stringResource(R.string.chat_message_tool_deny))
        }
        FilledTonalButton(
            onClick = onApprove,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            modifier = Modifier
                .heightIn(min = 36.dp)
                .testTag("pending_tool_approve"),
        ) {
            Text(stringResource(R.string.agy_approval_allow_once))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ToolReviewChangeSection(
    tool: UIMessagePart.Tool,
    review: ToolReviewInfo,
    controller: ToolChangeController?,
    full: Boolean,
) {
    if (!review.writing || !tool.isExecuted || tool.approvalState is ToolApprovalState.Denied) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(
                if (review.verified) R.string.agy_approval_verified else R.string.agy_approval_unverified,
            ),
            style = MaterialTheme.typography.labelSmall,
            color = if (review.verified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val result = controller?.result ?: return
        when (result.status) {
            "ready" -> {
                OutlinedButton(
                    enabled = !controller.busy,
                    onClick = controller::undo,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 34.dp),
                ) {
                    Text(stringResource(R.string.agy_approval_undo))
                }
            }
            "changed" -> {
                Text(
                    text = stringResource(R.string.agy_approval_external_changed),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (!result.diff.isNullOrBlank()) {
                        TextButton(
                            onClick = { controller.showExternalDiff = !controller.showExternalDiff },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 34.dp),
                        ) {
                            Text(
                                stringResource(
                                    if (controller.showExternalDiff) R.string.agy_approval_hide_diff
                                    else R.string.agy_approval_view_diff,
                                ),
                            )
                        }
                    }
                    OutlinedButton(
                        enabled = !controller.busy,
                        onClick = controller::saveCopy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 34.dp),
                    ) {
                        Text(stringResource(R.string.agy_approval_save_copy))
                    }
                }
                if (controller.showExternalDiff && !result.diff.isNullOrBlank()) {
                    DiffView(
                        diff = result.diff,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = if (full) Int.MAX_VALUE else 12,
                        showFileHeader = false,
                    )
                }
            }
            "undone" -> {
                Text(
                    text = stringResource(R.string.agy_approval_undone),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            "copied" -> {
                Text(
                    text = stringResource(R.string.agy_approval_copied, result.path.orEmpty()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            "unknown" -> {
                Text(
                    text = stringResource(R.string.agy_approval_change_unknown),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            "unavailable" -> {
                if (controller.attempted) {
                    Text(
                        text = stringResource(R.string.agy_approval_undo_unavailable),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
