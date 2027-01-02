package me.rerere.rikkihub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import me.rerere.rikkihub.data.board.WorkContact
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.workContact
import me.rerere.rikkihub.ui.pages.chat.WorkPanel
import me.rerere.rikkihub.ui.pages.chat.name
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.FilledTonalIconButton
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.hugeicons.stroke.BubbleChatQuestion
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkihub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkihub.ui.pages.chat.LocalChatWait
import me.rerere.rikkihub.R
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.board.isSynchronousCompanionRequest
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.service.ChatService
import org.koin.compose.koinInject
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.resolveBuiltinToolId
import me.rerere.rikkihub.ui.components.message.tools.AcpToolUI
import me.rerere.rikkihub.ui.components.message.tools.CommandToolUI
import me.rerere.rikkihub.ui.components.message.tools.EditFileToolUI
import me.rerere.rikkihub.ui.components.message.tools.multiWorkspaceName
import me.rerere.rikkihub.ui.components.message.tools.withWorkspacePrefix
import me.rerere.rikkihub.ui.components.message.tools.ToolReviewApprovalButtons
import me.rerere.rikkihub.ui.components.message.tools.ToolReviewChangeSection
import me.rerere.rikkihub.ui.components.message.tools.ToolReviewDiffBlock
import me.rerere.rikkihub.ui.components.message.tools.ToolReviewMetaBlock
import me.rerere.rikkihub.ui.components.message.tools.commandStatus
import me.rerere.rikkihub.ui.components.message.tools.localizedTitle
import me.rerere.rikkihub.ui.components.message.tools.rememberToolChangeController
import me.rerere.rikkihub.ui.components.message.tools.reviewInfo
import me.rerere.rikkihub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkihub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkihub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkihub.ui.components.ui.DotLoading
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText
import me.rerere.rikkihub.ui.components.ui.stepIconTint
import me.rerere.rikkihub.ui.components.ui.stepLabelColor
import me.rerere.rikkihub.ui.components.ui.stepLabelMaxLines
import me.rerere.rikkihub.ui.components.ui.stepLabelTextStyle
import me.rerere.rikkihub.ui.modifier.shimmer
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit

private const val ASK_USER_TOOL_NAME = BuiltinToolIds.ASK_USER

private fun isToolOutputFailed(outputJson: JsonElement?): Boolean {
    val obj = outputJson as? JsonObject ?: return false
    val hasError = when (val error = obj["error"]) {
        null, is JsonNull -> false
        is JsonPrimitive -> when {
            error.isString -> error.content.isNotBlank()
            error.booleanOrNull != null -> error.booleanOrNull == true
            error.intOrNull != null -> error.intOrNull != 0
            else -> true
        }
        is JsonObject -> error.isNotEmpty()
        is JsonArray -> error.isNotEmpty()
    }
    if (hasError) return true
    if ((obj["timedOut"] as? JsonPrimitive)?.booleanOrNull == true) return true
    val exitCode = ((obj["exitCode"] ?: obj["exit_code"]) as? JsonPrimitive)?.intOrNull
    return exitCode != null && exitCode != 0
}

@Composable
fun ChainOfThoughtScope.ChatMessageServerToolStep(
    tool: UIMessagePart.ServerTool,
    loading: Boolean = false,
) {
    val isStepLoading = loading && !tool.isFinished
    val failed = tool.status == ServerToolStatus.FAILED
    ChainOfThoughtStep(
        icon = {
            if (isStepLoading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = if (failed && style == ChainOfThoughtStyle.TEXT) HugeIcons.AlertCircle else HugeIcons.Tools,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint(failed = failed),
                )
            }
        },
        label = {
            Text(
                text = stringResource(R.string.chat_message_tool_call_generic, tool.toolName),
                style = stepLabelTextStyle,
                color = stepLabelColor(failed = failed),
                modifier = Modifier.shimmer(isLoading = isStepLoading),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

@Composable
fun ChainOfThoughtScope.ChatMessageToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean = false,
    onToolApproval: ((approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((answer: String) -> Unit)? = null,
    memoryId: String? = null,
    conversationId: Uuid? = null,
    workspaceCwd: String? = null,
    messageId: Uuid? = null,
    partIndex: Int = -1,
    onInsertDraft: ((String) -> Boolean)? = null,
    outputOverride: String? = null,
) {
    val settings = LocalSettings.current
    val toolId = resolveBuiltinToolId(tool.toolName, settings.toolOverrides)
    // ask_user 是交互式问答流程, 不走注册式渲染框架
    if (toolId == ASK_USER_TOOL_NAME) {
        AskUserToolStep(tool = tool, loading = loading, onToolAnswer = onToolAnswer)
        return
    }

    val renderer = remember(tool, tool.metadata, settings.toolOverrides) {
        ToolUIRegistry.resolve(tool, settings.toolOverrides)
    }
    val outputJson = remember(tool) {
        if (tool.isExecuted) {
            runCatching {
                JsonInstant.parseToJsonElement(
                    tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                )
            }.getOrNull()
        } else {
            null
        }
    }
    var showResult by remember { mutableStateOf(false) }
    var showDenyDialog by remember { mutableStateOf(false) }
    var showOriginalOutput by remember(messageId, partIndex, outputOverride) { mutableStateOf(false) }
    val showingShortenedOutput = outputOverride != null && !showOriginalOutput
    // 文本样式下工具摘要默认收起，卡片样式保持默认展开
    var expanded by remember(style) { mutableStateOf(style == ChainOfThoughtStyle.CARD) }
    val context = remember(tool, tool.metadata, loading, memoryId, outputJson, onToolApproval, workspaceCwd, conversationId) {
        ToolUIContext(
            tool = tool,
            // Arguments still streaming in are a JSON prefix; execution always parses them strictly.
            arguments = if (loading && !tool.isExecuted) tool.inputAsPartialJson() else tool.inputAsJson(),
            content = outputJson,
            loading = loading,
            memoryId = memoryId,
            onToolApproval = onToolApproval,
            onOpenPreview = { showResult = true },
            workspaceCwd = workspaceCwd,
            conversationId = conversationId,
        )
    }
    val command = if (renderer === CommandToolUI) context.commandStatus() else null
    val running = command?.let { it == R.string.tool_ui_subagent_state_running } ?: loading
    val isPending = tool.isPending
    val isDenied = tool.approvalState is ToolApprovalState.Denied
    val isNormallyExecuted = tool.isExecuted && !isDenied
    val review = remember(tool.metadata) { tool.reviewInfo() }
    val nonCommandReview = review?.takeUnless { it.isCommand }
    val isAcp = AcpParts.isAcpTool(tool)
    val acpDiff = remember(tool.metadata) {
        if (isAcp) AcpParts.unifiedDiffOf(tool) else null
    }
    val reviewControlsAcpDiff = isAcp && !isNormallyExecuted && nonCommandReview != null &&
        (nonCommandReview.diff != null || nonCommandReview.refreshed)
    val effectiveAcpDiff = if (reviewControlsAcpDiff) null else acpDiff
    val suppressAcpRendererSummary = reviewControlsAcpDiff && renderer === AcpToolUI
    val changeController = rememberToolChangeController(conversationId, tool, review)
    val reviewProvidesPendingActions = isPending && review != null && !renderer.rendersOwnPendingActions
    val images = tool.output.filterIsInstance<UIMessagePart.Image>()
    // 渲染器自带耗时（如子代理、脚本编排）时，外层不再重复显示
    val waiting = remember(tool, loading, conversationId) {
        loading && conversationId != null && tool.isSynchronousCompanionRequest()
    }
    val duration = if (waiting || renderer.rendersOwnDuration) null else rememberToolDuration(tool, loading)

    // 摘要由注册的渲染器决定; 图片输出与拒绝原因为所有工具通用
    val contact = remember(tool) { tool.workContact() }
    val label = when (contact?.action) {
        "ask" -> R.string.work_contact_ask
        "reply" -> R.string.work_contact_reply
        "wait" -> R.string.work_contact_wait
        "status" -> R.string.work_contact_status
        "wake" -> R.string.work_contact_wake
        "message" -> R.string.work_contact_message
        else -> null
    }
    var selectedWork by remember { mutableStateOf<WorkTask?>(null) }
    val result = tool.metadata?.obj("tool_result")?.takeIf {
        it["v"] == JsonPrimitive(1) && isNormallyExecuted && messageId != null && conversationId != null
    }
    val receipt = result?.str("receiptId")?.let(Uuid::parseOrNull)
    val commandResult = receipt != null && result?.str("kind") == "command"
    val commandOutput = commandResult && result?.get("verified") == JsonPrimitive(true)
    val fileCoverage = receipt != null && result?.str("kind") in setOf("read", "write")
    val hasExtraContent = outputOverride != null || (!suppressAcpRendererSummary && renderer.hasSummary(context)) ||
        review != null || contact?.text != null || contact?.error != null ||
        isDenied || images.isNotEmpty() || commandOutput
    val failed = isDenied ||
        command == R.string.freehand_command_unknown ||
        AcpParts.status(tool) == "failed" ||
        contact?.error != null ||
        isToolOutputFailed(outputJson)
    // 文本样式下普通摘要收起，但待审批、被拒绝、有图片输出、协作同步等待、未知命令或已精简输出须保持可见
    val alwaysShowContent = isPending || isDenied || images.isNotEmpty() || waiting ||
        command == R.string.freehand_command_unknown || outputOverride != null

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        contentVisible = expanded || alwaysShowContent,
        icon = {
            if (running) {
                DotLoading(
                    size = 10.dp
                )
            } else {
                val showAlert = failed && style == ChainOfThoughtStyle.TEXT
                Icon(
                    imageVector = if (showAlert) HugeIcons.AlertCircle else renderer.icon(context),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint(failed = failed)
                )
            }
        },
        label = {
            if (waiting && conversationId != null) CompanionCallProgress(conversationId, tool)
            else {
                val rawBaseTitle = if (label != null) stringResource(label)
                    else review?.takeUnless { it.isCommand }?.localizedTitle() ?: renderer.title(context)
                val baseTitle = if (label == null && renderer !== CommandToolUI) {
                    rawBaseTitle.withWorkspacePrefix(context.multiWorkspaceName())
                } else {
                    rawBaseTitle
                }
                val wait = LocalChatWait.current?.state?.takeIf { loading && messageId != null && it.replyId == messageId }
                val waitLabel = when {
                    wait?.reason == "approval" && isPending -> R.string.cli_wait_approval
                    wait?.reason == "write" && !isPending && review?.operation in setOf("write", "edit") -> R.string.cli_wait_write
                    wait?.reason == "capacity" && tool.approvalState == ToolApprovalState.Approved -> R.string.cli_wait_resume
                    else -> null
                }
                val displayTitle = if (waitLabel != null) "${stringResource(waitLabel)} · $baseTitle"
                else if (label == null && review != null && !review.isCommand &&
                    AcpParts.status(tool) == "cancelled"
                ) "${stringResource(R.string.cli_tool_cancelled)} · $baseTitle" else baseTitle
                Text(
                    text = displayTitle,
                    style = stepLabelTextStyle,
                    color = if (command == R.string.freehand_command_unknown) MaterialTheme.colorScheme.error
                        else stepLabelColor(failed = failed),
                    modifier = Modifier.shimmer(isLoading = running),
                    // 子代理摘要包含模型与统计，允许换行，不能把末尾的耗时/token 隐藏。
                    maxLines = if (renderer.rendersOwnDuration) Int.MAX_VALUE else stepLabelMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        extra = if (isPending && onToolApproval != null && !renderer.rendersOwnPendingActions &&
            !(reviewProvidesPendingActions && (expanded || alwaysShowContent))
        ) {
            {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalIconButton(
                        onClick = { showDenyDialog = true },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.chat_message_tool_deny),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    FilledTonalIconButton(
                        onClick = { onToolApproval(true, "") },
                        modifier = Modifier.size(28.dp).testTag("pending_tool_approve"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = stringResource(R.string.chat_message_tool_approve),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        } else if (duration != null && duration >= TOOL_DURATION_MIN) {
            {
                Text(
                    text = duration.toString(DurationUnit.SECONDS, 1),
                    style = MaterialTheme.typography.labelSmall,
                    color = stepLabelColor(),
                    modifier = Modifier.shimmer(isLoading = loading),
                )
            }
        } else {
            null
        },
        onClick = { showResult = true },
        content = if (hasExtraContent) {
            {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (showingShortenedOutput) {
                        val shortened = outputOverride.orEmpty()
                        if (shortened.isNotBlank()) {
                            SelectionContainer {
                                Text(
                                    text = rememberLongLineText(shortened),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 10,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        me.rerere.rikkihub.ui.pages.chat.ContextShortenedTag(
                            showingOriginal = false,
                            onToggle = { showOriginalOutput = true },
                        )
                    } else {
                        if (nonCommandReview != null) {
                            ToolReviewMetaBlock(review = nonCommandReview, isPending = isPending)
                            val rendererShowsDiff = renderer === EditFileToolUI ||
                                (renderer === AcpToolUI && effectiveAcpDiff != null)
                            if (nonCommandReview.diff != null && !rendererShowsDiff) {
                                ToolReviewDiffBlock(diff = nonCommandReview.diff, excerpt = nonCommandReview.excerpt, maxLines = 10)
                            } else if (isPending && nonCommandReview.operation == "edit" &&
                                nonCommandReview.diff == null && effectiveAcpDiff == null
                            ) {
                                Text(
                                    text = stringResource(R.string.agy_approval_edit_unlocated),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (contact == null) {
                            if (!suppressAcpRendererSummary) renderer.Summary(context)
                        } else ContactSummary(contact, conversationId, detail = false) { selectedWork = it }
                        if (commandOutput) {
                            TextButton(onClick = { showResult = true }) {
                                Text(stringResource(if (result?.str("preview") == "ends") R.string.tool_result_ends
                                    else R.string.tool_result_output))
                            }
                        }
                        if (reviewProvidesPendingActions && onToolApproval != null) {
                            ToolReviewApprovalButtons(
                                onDeny = { showDenyDialog = true },
                                onApprove = { onToolApproval(true, "") },
                            )
                        }
                        if (review != null) {
                            ToolReviewChangeSection(
                                tool = tool,
                                review = review,
                                controller = changeController,
                                full = false,
                            )
                        }
                        if (images.isNotEmpty()) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.wrapContentWidth(),
                            ) {
                                items(images) { image ->
                                    ZoomableAsyncImage(
                                        model = image.url,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .height(64.dp)
                                            .wrapContentWidth(),
                                    )
                                }
                            }
                        }
                        if (isDenied && command == null) {
                            val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                            Text(
                                text = stringResource(R.string.chat_message_tool_denied) +
                                    if (reason.isNotBlank()) ": $reason" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (outputOverride != null) {
                            me.rerere.rikkihub.ui.pages.chat.ContextShortenedTag(
                                showingOriginal = true,
                                onToggle = { showOriginalOutput = false },
                            )
                        }
                    }
                }
            }
        } else {
            null
        },
    )

    if (showDenyDialog && onToolApproval != null) {
        ToolDenyReasonDialog(
            onDismiss = { showDenyDialog = false },
            onConfirm = { reason ->
                showDenyDialog = false
                onToolApproval(false, reason)
            }
        )
    }

    selectedWork?.let { member ->
        koinInject<ChatService>().work?.let {
            WorkPanel(it, member.conversationId, global = false, onInspect = null, initialTask = member,
                onDismiss = { selectedWork = null })
        }
    }
    if (showResult) {
        var raw by remember { mutableStateOf(false) }
        var originalOutput by remember(receipt) { mutableStateOf(commandOutput) }
        ModalBottomSheet(
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
            ),
            onDismissRequest = { showResult = false },
            content = {
                if (receipt != null && conversationId != null && messageId != null) {
                    if (fileCoverage || originalOutput) {
                        ToolResultDetail(conversationId, messageId, partIndex, tool.toolCallId, receipt,
                            commandOutput, onInsertDraft, preview = { originalOutput = false })
                    } else if (commandOutput) {
                        TextButton(onClick = { originalOutput = true }) { Text(stringResource(R.string.tool_result_output)) }
                    } else if (commandResult) {
                        Text(stringResource(R.string.tool_result_preview), Modifier.padding(horizontal = 12.dp),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (originalOutput) return@ModalBottomSheet
                if (contact != null && label != null && !raw) {
                    Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
                        ContactSummary(contact, conversationId, detail = true) {
                            showResult = false
                            selectedWork = it
                        }
                        TextButton(onClick = { raw = true }) { Text(stringResource(R.string.work_contact_raw)) }
                    }
                } else if (nonCommandReview != null &&
                    !(nonCommandReview.operation == "read" && isNormallyExecuted)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 560.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = (nonCommandReview.localizedTitle() ?: renderer.title(context))
                                .withWorkspacePrefix(context.multiWorkspaceName()),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        ToolReviewMetaBlock(review = nonCommandReview, isPending = isPending)
                        val executedDiff = if (isNormallyExecuted) tool.output.firstOrNull()?.metadataAs<DiffMetadata>()?.diff else null
                        val fullDiff = effectiveAcpDiff ?: executedDiff ?: nonCommandReview.diff
                        if (fullDiff != null) {
                            ToolReviewDiffBlock(
                                diff = fullDiff,
                                excerpt = effectiveAcpDiff == null && executedDiff == null && nonCommandReview.excerpt,
                                maxLines = Int.MAX_VALUE,
                            )
                        } else {
                            if (isPending && nonCommandReview.operation == "edit") {
                                Text(
                                    text = stringResource(R.string.agy_approval_edit_unlocated),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (tool.input.isNotBlank() && tool.input != "{}") {
                                SelectionContainer {
                                    Text(
                                        text = tool.input,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                        if (isPending && onToolApproval != null) {
                            ToolReviewApprovalButtons(
                                onDeny = {
                                    showResult = false
                                    showDenyDialog = true
                                },
                                onApprove = {
                                    showResult = false
                                    onToolApproval(true, "")
                                },
                            )
                        }
                        ToolReviewChangeSection(
                            tool = tool,
                            review = nonCommandReview,
                            controller = changeController,
                            full = true,
                        )
                        if (tool.isExecuted && !isDenied) {
                            val textOutput = tool.output.filterIsInstance<UIMessagePart.Text>()
                                .joinToString("\n") { it.text }
                                .trim()
                            if (textOutput.isNotBlank() && !AcpParts.hasPlaceholderOutput(tool)) {
                                SelectionContainer {
                                    Text(
                                        text = textOutput,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                } else renderer.Preview(
                    context = context,
                    onDismissRequest = { showResult = false },
                )
            },
        )
    }
}

@Composable
private fun ContactSummary(
    contact: WorkContact, conversationId: Uuid?, detail: Boolean, open: (WorkTask) -> Unit,
) {
    val eventId = contact.eventId
    val work = if (eventId != null && conversationId != null) koinInject<ChatService>().work else null
    val event by produceState<WorkDelivery?>(null, eventId, work) {
        if (work != null && eventId != null) value = work.ledger.delivery(eventId)
    }
    val tasks by remember(work, conversationId, eventId) {
        work?.ledger?.observe(conversationId.toString()) ?: kotlinx.coroutines.flow.flowOf(emptyList())
    }.collectAsStateWithLifecycle(emptyList())
    val asker = tasks.firstOrNull { it.id == event?.senderId }
    val recipient = tasks.firstOrNull { it.id == event?.targetId }
    if (contact.text != null) SelectionContainer {
        Text(rememberLongLineText(contact.text), maxLines = if (detail) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
            style = if (detail) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall)
    }
    if (contact.error != null) SelectionContainer {
        Text(contact.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    if (asker != null && eventId != null && asker.questionId == eventId) {
        val state = if (recipient == null || recipient.status.terminal || recipient.status == WorkStatus.STOPPING)
            stringResource(R.string.work_review_missing) else stringResource(R.string.work_waiting_for, recipient.name())
        TextButton(onClick = { open(asker) }) {
            Text(state + " · " + stringResource(R.string.work_review_question))
        }
    } else if (recipient != null && contact.action == "ask") {
        val answered by produceState(false, eventId, asker?.questionId) {
            value = work?.ledger?.deliveries(recipient.id)?.any {
                it.kind == WorkKind.REPLY && it.questionId == eventId
            } == true
        }
        if (answered) Text(stringResource(R.string.work_contact_answered), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun CompanionCallProgress(conversationId: Uuid, tool: UIMessagePart.Tool) {
    val service = koinInject<ChatService>()
    val engine = service.boardSteward ?: return
    val scope = koinInject<AppScope>()
    val activities by engine.activity.collectAsStateWithLifecycle()
    val key = conversationId.toString()
    val activity = activities[key]?.takeIf { it.synchronous }
    // A managed request spans multiple tool cards. Its controls stay with the parent reply.
    if (activity?.ownerReplyId != null) {
        Text(stringResource(R.string.setting_page_tools_companion_request), style = MaterialTheme.typography.titleSmall)
        return
    }
    val started = remember(key, tool.toolCallId) { tool.startedAt?.toEpochMilliseconds() ?: System.currentTimeMillis() }
    val elapsed by produceState(0L, started) {
        while (true) {
            value = ((System.currentTimeMillis() - started) / 1000L).coerceAtLeast(0L)
            delay(1000)
        }
    }
    val label = if (activity == null) stringResource(R.string.specialist_waiting) else {
        val role = activity.name ?: stringResource(if (activity.mode == CollaborationMode.FUSION)
            R.string.specialist_assistant else R.string.specialist_steward)
        val work = if (activity.active.isEmpty()) stringResource(R.string.specialist_working, role)
            else stringResource(R.string.specialist_delegating, role, activity.active.joinToString(" · "))
        if (activity.queued > 0) work + " · " + stringResource(R.string.specialist_queued, activity.queued) else work
    }
    var stopping by remember(key, tool.toolCallId) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("$label · ${elapsed}s", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.secondary)
        TextButton(enabled = !stopping, onClick = {
            stopping = true
            scope.launch {
                try {
                    val reply = service.getConversationIfLoaded(conversationId)?.currentMessages?.lastOrNull() ?: return@launch
                    if (!service.isGenerating(conversationId, reply.id) ||
                        reply.getTools().none { it.toolCallId == tool.toolCallId && it.isSynchronousCompanionRequest() }
                    ) return@launch
                    val current = engine.activity.value[key]
                    if (current?.ownerReplyId == reply.id.toString()) return@launch
                    val live = current?.takeIf { it.synchronous }
                    if (activity != null && activity.startedAt != live?.startedAt) return@launch
                    engine.stopQuestion(conversationId, live?.startedAt)
                } finally {
                    stopping = false
                }
            }
        }) { Text(stringResource(R.string.specialist_stop)) }
    }
}

/** 少于这个时长的工具调用不显示耗时，免得一闪而过的数字只是噪音。 */
private val TOOL_DURATION_MIN = 100.milliseconds

/**
 * 工具执行耗时；执行中随时间刷新。没有计时（拒绝、问答、旧消息）或没有跑完也不在执行了
 * （被中断的残留）时为 null。
 */
@Composable
private fun rememberToolDuration(tool: UIMessagePart.Tool, loading: Boolean): Duration? {
    val startedAt = tool.startedAt
    val finishedAt = tool.finishedAt
    val running = loading && startedAt != null && finishedAt == null
    val now by produceState(Clock.System.now(), running) {
        while (running) {
            value = Clock.System.now()
            delay(100)
        }
    }
    return when {
        startedAt == null -> null
        finishedAt != null -> finishedAt - startedAt
        running -> now - startedAt
        else -> null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChainOfThoughtScope.AskUserToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onToolAnswer: ((answer: String) -> Unit)?,
) {
    val isPending = tool.isPending
    val isAnswered = tool.approvalState is ToolApprovalState.Answered
    val arguments = tool.inputAsJson()

    // Parse questions from arguments
    val questions = remember(arguments) {
        runCatching {
            arguments.jsonObject["questions"]?.jsonArray?.map { q ->
                val obj = q.jsonObject
                AskUserQuestion(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "",
                    question = obj["question"]?.jsonPrimitive?.contentOrNull ?: "",
                    options = obj["options"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                    selectionType = obj["selection_type"]?.jsonPrimitive?.contentOrNull ?: "text"
                )
            } ?: emptyList()
        }.getOrElse { emptyList() }
    }

    // Track answers for text/single questions
    val answers = remember { mutableStateMapOf<String, String>() }
    // Track selected options for multi questions
    val multiAnswers = remember { mutableStateMapOf<String, Set<String>>() }

    val firstQuestion = questions.firstOrNull()?.question ?: "..."

    var expanded by remember(style) { mutableStateOf(style == ChainOfThoughtStyle.CARD || isPending) }

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        contentVisible = expanded || isPending,
        icon = {
            if (loading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = HugeIcons.BubbleChatQuestion,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = stepIconTint()
                )
            }
        },
        label = {
            Text(
                text = if (questions.size <= 1) firstQuestion else stringResource(
                    R.string.chat_message_tool_ask_questions,
                    questions.size
                ),
                style = stepLabelTextStyle,
                color = stepLabelColor(),
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = stepLabelMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                questions.forEach { q ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = q.question,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        if (isPending && onToolAnswer != null) {
                            if (q.options.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    q.options.forEach { option ->
                                        val selectedOptions = multiAnswers[q.id] ?: emptySet()
                                        FilterChip(
                                            selected = if (q.selectionType == "multi") {
                                                option in selectedOptions
                                            } else {
                                                answers[q.id] == option
                                            },
                                            onClick = {
                                                if (q.selectionType == "multi") {
                                                    multiAnswers[q.id] = if (option in selectedOptions) {
                                                        selectedOptions - option
                                                    } else {
                                                        selectedOptions + option
                                                    }
                                                } else {
                                                    answers[q.id] = option
                                                }
                                            },
                                            label = {
                                                Text(
                                                    text = option,
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            },
                                        )
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = answers[q.id] ?: "",
                                onValueChange = { answers[q.id] = it },
                                modifier = Modifier.fillMaxWidth().testTag("pending_tool_answer"),
                                textStyle = MaterialTheme.typography.bodySmall,
                                singleLine = false,
                                minLines = 1,
                                maxLines = 3,
                            )
                        } else if (isAnswered) {
                            // Show the user's answer
                            val answeredState = tool.approvalState as ToolApprovalState.Answered
                            val answerJson = runCatching {
                                JsonInstant.parseToJsonElement(answeredState.answer)
                            }.getOrNull()
                            val answerText = answerJson?.jsonObject?.get("answers")
                                ?.jsonObject?.get(q.id)?.jsonPrimitive?.contentOrNull
                                ?: answeredState.answer
                            Text(
                                text = answerText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                // Submit button
                if (isPending && onToolAnswer != null) {
                    FilledTonalButton(
                        onClick = {
                            val answerPayload = buildJsonObject {
                                put("answers", buildJsonObject {
                                    questions.forEach { q ->
                                        when (q.selectionType) {
                                            "multi" -> put(q.id, JsonPrimitive(
                                                (multiAnswers[q.id].orEmpty().toList() +
                                                    listOfNotNull(answers[q.id]?.takeIf { it.isNotBlank() }))
                                                    .joinToString(", ")
                                            ))
                                            else -> put(q.id, JsonPrimitive(answers[q.id] ?: ""))
                                        }
                                    }
                                })
                            }
                            onToolAnswer(answerPayload.toString())
                        },
                        enabled = questions.all { q ->
                            when (q.selectionType) {
                                "multi" -> !multiAnswers[q.id].isNullOrEmpty() || !answers[q.id].isNullOrBlank()
                                else -> !answers[q.id].isNullOrBlank()
                            }
                        },
                        modifier = Modifier.align(Alignment.End).testTag("pending_tool_submit")
                    ) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.chat_message_tool_submit),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }
        },
    )
}

private data class AskUserQuestion(
    val id: String,
    val question: String,
    val options: List<String>,
    val selectionType: String = "text", // "text" | "single" | "multi"
)

@Composable
private fun ToolDenyReasonDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var reason by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.chat_message_tool_deny_dialog_title))
        },
        text = {
            OutlinedTextField(
                value = reason,
                onValueChange = { reason = it },
                label = { Text(stringResource(R.string.chat_message_tool_deny_dialog_hint)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = false,
                minLines = 2,
                maxLines = 4
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(reason) }) {
                Text(stringResource(R.string.chat_message_tool_deny))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}
