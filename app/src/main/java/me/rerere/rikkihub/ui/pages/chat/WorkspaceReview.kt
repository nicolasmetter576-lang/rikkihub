package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.service.AgyHistoryEdit
import me.rerere.rikkihub.service.AttachedSendState
import me.rerere.rikkihub.service.ChatRequestRecovery
import me.rerere.rikkihub.service.HistoryChoice
import me.rerere.rikkihub.service.HistoryPreview
import me.rerere.rikkihub.service.HistoryRef
import me.rerere.rikkihub.service.QueuedMessage
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.ui.components.ai.ChunkedSelectableText
import me.rerere.rikkihub.ui.components.ai.MediaFileInputRow
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.workspaceErrorResource
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.hooks.WorkspaceSelection
import me.rerere.rikkihub.ui.pages.chat.ChatDraft.PendingSend.Unconfirmed
import kotlin.uuid.Uuid

internal sealed interface WorkspaceReview {
    data object Next : WorkspaceReview
    class Pending(val send: ChatDraft.PendingSend) : WorkspaceReview
    class Queued(val message: QueuedMessage) : WorkspaceReview
    class Attached(val state: AttachedSendState, val recovery: ChatRequestRecovery?) : WorkspaceReview
}

@Composable
private fun workspaceName(id: Uuid?, workspaces: List<WorkspaceEntity>): String =
    if (id == null) stringResource(R.string.workspace_not_linked)
    else workspaces.firstOrNull { it.id == id.toString() }?.name ?: stringResource(R.string.workspace_binding_updating)

@Composable
private fun WorkspaceTarget.description(workspaces: List<WorkspaceEntity>): String {
    val name = workspaceName(workspaceId, workspaces)
    val base = if (workspaceId != null && extraWorkspaceIds.isNotEmpty()) {
        stringResource(R.string.workspace_bound_more, name, extraWorkspaceIds.size)
    } else name
    if (workspaceId == null) {
        return if (locked) stringResource(R.string.workspace_chat_unbound) else base
    }
    val access = stringResource(if (workspaceCwdScoped) R.string.workspace_cwd_scoped else R.string.workspace_entire)
    return "$base · ${workspaceCwd ?: "/workspace"} · $access"
}

@Composable
internal fun WorkspaceDraftStatus(vm: ChatVM, draft: ChatDraft, target: WorkspaceTarget?, workspaces: List<WorkspaceEntity>) {
    if (draft.targetChanged) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    target == null -> stringResource(R.string.workspace_send_changed)
                    target.workspaceId == null -> stringResource(
                        if (target.locked) R.string.workspace_chat_unbound else R.string.workspace_currently_none
                    )
                    else -> {
                        val primaryName = workspaceName(target.workspaceId, workspaces)
                        val label = if (target.extraWorkspaceIds.isNotEmpty()) {
                            stringResource(R.string.workspace_bound_more, primaryName, target.extraWorkspaceIds.size)
                        } else primaryName
                        stringResource(R.string.workspace_send_now, label)
                    }
                },
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = { draft.targetChanged = false }) { Text(stringResource(R.string.workspace_terminal_close)) }
        }
    }
    draft.nextHistory?.let {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = vm::openHistoryReview, modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(if (target == it.first) R.string.workspace_history_next else R.string.workspace_send_changed),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            TextButton(onClick = {
                draft.nextHistory = null
                vm.drafts.save(vm.conversation.value, draft)
            }) { Text(stringResource(R.string.assistant_page_remove)) }
        }
    }
    val waiting = draft.pending.filter { !it.submitting || it.bindingOperation != null || it.unconfirmed != null }
    if (waiting.isEmpty()) return
    val context = LocalContext.current
    val toaster = LocalToaster.current
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 144.dp).padding(horizontal = 12.dp)) {
        items(waiting, key = { it.id.toString() }) { send ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("binding_waiting_${send.id}")) {
                Column(Modifier.weight(1f)) {
                    if (!send.answer) Text(stringResource(R.string.workspace_send_material), style = MaterialTheme.typography.labelMedium)
                    if (send.historyDecision != null) {
                        TextButton(onClick = { vm.review = WorkspaceReview.Pending(send) }) {
                            Text(stringResource(R.string.workspace_history_choose))
                        }
                    } else {
                        val label = when {
                            send.unconfirmed == Unconfirmed.SUBMISSION -> stringResource(R.string.workspace_submit_unknown)
                            send.unconfirmed == Unconfirmed.CANCELLATION -> stringResource(R.string.workspace_send_check)
                            send.submitting -> stringResource(R.string.workspace_submitting)
                            send.bindingOperation != null &&
                                WorkspaceSelection.pendingFor(send.target, vm.conversation.value.id)?.operation == send.bindingOperation ->
                                if (send.workspaceId == null) stringResource(R.string.workspace_unbinding_wait)
                                else stringResource(R.string.workspace_binding_wait, workspaceName(send.workspaceId, workspaces))
                            else -> stringResource(R.string.media_creation_status_queued)
                        }
                        Text(label, style = MaterialTheme.typography.labelMedium)
                    }
                    Text(
                        send.input.text.ifBlank { stringResource(R.string.chat_page_context_breakdown_attachments, send.input.attachments.size) },
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    if (send.unconfirmed != null) TextButton(
                        onClick = { vm.checkPendingReceipt(send) { toaster.show(context.getString(it)) } },
                        enabled = !send.checking && !send.cancelling,
                        modifier = Modifier.testTag("check_send_receipt_${send.id}"),
                    ) { Text(stringResource(R.string.workspace_check_receipt)) }
                    TextButton(onClick = { vm.cancelPending(send) }, enabled = !send.cancelling && !send.checking) {
                        Text(stringResource(R.string.agy_attached_send_cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewOriginal(parts: List<UIMessagePart>) {
    val text = remember(parts) {
        parts.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                is UIMessagePart.Tool -> part.toolName + "\n" + part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                is UIMessagePart.ServerTool -> part.toolName + "\n" + part.output?.toString().orEmpty()
                else -> null
            }
        }.joinToString("\n")
    }
    if (text.isNotEmpty()) {
        var expanded by rememberSaveable { mutableStateOf(false) }
        var clipped by remember(text) { mutableStateOf(false) }
        if (expanded) {
            SelectionContainer { ChunkedSelectableText(text) }
        } else {
            Text(
                text.take(512), maxLines = 3, overflow = TextOverflow.Ellipsis,
                onTextLayout = { clipped = it.hasVisualOverflow }, style = MaterialTheme.typography.bodySmall,
            )
        }
        if (clipped || text.length > 512 || expanded) {
            TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text(stringResource(if (expanded) R.string.chat_message_collapse_long_text else R.string.tablet_original_text))
            }
        }
    }
    val media = remember(parts) {
        parts.filter { it is UIMessagePart.Image || it is UIMessagePart.Document || it is UIMessagePart.Audio || it is UIMessagePart.Video }
            .takeIf { it.isNotEmpty() }?.let { files -> ChatInputState().apply { messageContent = files } }
    }
    if (media != null) MediaFileInputRow(media, busy = true)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceReviewSheet(
    vm: ChatVM,
    review: WorkspaceReview,
    chat: Conversation,
    target: WorkspaceTarget?,
    workspaces: List<WorkspaceEntity>,
    attachedId: Uuid?,
) {
    val context = LocalContext.current
    val binding = WorkspaceSelection.pendingFor(chat)
    val previous = when (review) {
        is WorkspaceReview.Queued -> review.message.workspace
        is WorkspaceReview.Attached -> review.state.workspace
        is WorkspaceReview.Pending -> review.send.resolved
        WorkspaceReview.Next -> null
    }
    val original = when (review) {
        is WorkspaceReview.Queued -> review.message.parts
        is WorkspaceReview.Attached -> chat.getMessageNodeByMessageId(review.state.messageId)?.currentMessage?.parts
        is WorkspaceReview.Pending -> remember(review) { ChatInputState().apply { restoreDraft(review.send.input) }.getContents() }
        WorkspaceReview.Next -> null
    }
    var choose by remember(review) {
        mutableStateOf(when (review) {
            is WorkspaceReview.Queued -> review.message.answer && review.message.holdReason == "HISTORY_CHOICE"
            is WorkspaceReview.Attached -> review.state.holdReason == "HISTORY_CHOICE"
            is WorkspaceReview.Pending, WorkspaceReview.Next -> true
        })
    }
    val manual = review == WorkspaceReview.Next
    val newWorkspace = previous != null && target?.workspaceId != null && previous.workspaceId != target.workspaceId
    val material = when (review) {
        is WorkspaceReview.Queued -> !review.message.answer
        is WorkspaceReview.Pending -> !review.send.answer
        is WorkspaceReview.Attached, WorkspaceReview.Next -> false
    }
    var checked by remember(review) {
        mutableStateOf(if (manual) vm.draft.nextHistory?.second?.selected.orEmpty().toSet() else emptySet())
    }
    var rows by remember(review) { mutableStateOf<List<MessageNode>>(emptyList()) }
    var preview by remember(review, target, checked) { mutableStateOf<HistoryPreview?>(null) }
    var error by remember(review) { mutableStateOf<String?>(null) }
    fun failure(e: Exception) = workspaceErrorResource(e.message)?.let { context.getString(it) }
        ?: e.message ?: context.getString(R.string.context_preview_stale)
    var refresh by remember(review) { mutableIntStateOf(0) }
    var busy by remember(review) { mutableStateOf(false) }
    val waiting = binding != null || target == null
    LaunchedEffect(review, choose, checked, target, chat.revision, attachedId, binding, refresh) {
        preview = null
        error = null
        if (!choose || target == null || binding != null) return@LaunchedEffect
        try {
            val view = vm.inspectContext("main", emptyList(), target, historySelection = checked.toList())
            rows = withContext(Dispatchers.Default) {
                val selection = AgyHistoryEdit.select(chat, view.policy, attachedId, 0)
                val ids = selection.history.mapTo(hashSetOf()) { it.id }
                selection.projected.messageNodes.filter { it.currentMessage.id in ids && !it.currentMessage.isClearContextCheckpoint }
            }
            preview = view.historyPreview?.takeIf { it.target == target }
            if (preview == null) error = context.getString(R.string.context_preview_stale)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = failure(e)
        }
    }

    fun confirm(choice: HistoryChoice?) {
        if (busy || target == null || binding != null) return
        busy = true
        vm.drafts.appScope.launch {
            try {
                vm.confirmReview(review, target, choice)
                if (vm.review === review) vm.review = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                when {
                    !vm.isReviewCurrent(review) -> error = context.getString(R.string.workspace_review_changed)
                    e.message == "HISTORY_CHOICE" -> choose = true
                    else -> error = failure(e)
                }
            } finally {
                busy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) vm.review = null },
        sheetGesturesEnabled = !busy,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier.fillMaxWidth().then(if (choose) Modifier.fillMaxHeight(0.89f) else Modifier)
                    .imePadding().padding(horizontal = 12.dp, vertical = 6.dp).testTag("workspace_send_review"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    stringResource(when {
                        manual -> R.string.workspace_history_reconnect
                        choose -> R.string.workspace_history_missing
                        else -> R.string.workspace_review_target
                    }),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (target != null && !waiting) {
                    val destination = target.description(workspaces)
                    SelectionContainer {
                        Text(
                            if (previous != null && previous != target) stringResource(
                                R.string.workspace_changed_to, previous.description(workspaces), destination,
                            ) else stringResource(R.string.workspace_destination, destination),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                if (material) Text(stringResource(R.string.workspace_send_material), style = MaterialTheme.typography.labelMedium)
                if (waiting || busy || choose && preview == null && error == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (choose && rows.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.history_page_selected_count, checked.size), Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        TextButton(enabled = !busy, onClick = {
                            checked = if (checked.size == rows.size) emptySet() else rows.mapTo(linkedSetOf()) {
                                HistoryRef(it.id, it.currentMessage.id)
                            }
                        }) {
                            Text(stringResource(if (checked.size == rows.size) R.string.media_creation_page_deselect_all else R.string.history_page_select_all))
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = choose),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (original != null) item { ReviewOriginal(original) }
                    if (choose && rows.isEmpty() && preview != null) {
                        item { Text(stringResource(R.string.workspace_history_empty)) }
                    }
                    if (review is WorkspaceReview.Attached && !choose) review.state.reason?.let { reason ->
                        item { Text(reason, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (choose) items(rows, key = { it.currentMessage.id.toString() }) { node ->
                        val message = node.currentMessage
                        val ref = HistoryRef(node.id, message.id)
                        val selected = ref in checked
                        val role = when {
                            message.isContextCheckpoint -> stringResource(R.string.search_detail_summary)
                            message.role == MessageRole.USER -> stringResource(R.string.placeholder_user)
                            else -> stringResource(R.string.setting_page_assistant)
                        }
                        Column(Modifier.fillMaxWidth().toggleable(
                            value = selected, enabled = !busy, role = Role.Checkbox,
                            onValueChange = { checked = if (it) checked + ref else checked - ref },
                        ).padding(vertical = 4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Checkbox(checked = selected, onCheckedChange = null)
                                val version = if (node.messages.size == 1) "" else " · ${node.selectIndex + 1}/${node.messages.size}"
                                Text(role + version, style = MaterialTheme.typography.labelMedium)
                                message.checkpointMeta?.summarizedCount?.let { count ->
                                    Text(stringResource(R.string.workspace_summary_covers, count), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            ReviewOriginal(message.parts)
                        }
                    }
                }
                if (choose && !manual && !material) {
                    Text(stringResource(R.string.workspace_pending_material), style = MaterialTheme.typography.bodySmall)
                }
                if (preview?.mayRepeat == true) {
                    Text(stringResource(R.string.workspace_history_repeat), style = MaterialTheme.typography.bodySmall)
                }
                error?.let { reason ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(reason, Modifier.weight(1f), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = {
                            if (rows.isEmpty()) checked = emptySet()
                            refresh++
                        }) { Text(stringResource(R.string.cli_agy_refresh)) }
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                ) {
                    if (choose) {
                        val validated = preview?.takeIf { it.selected.isNotEmpty() && it.selected.toSet() == checked }
                        FilledTonalButton(
                            enabled = !busy && !waiting && error == null && validated != null,
                            onClick = { validated?.let { confirm(HistoryChoice("SELECTED", it.selected, it.selectionStamp)) } },
                        ) { Text(stringResource(if (manual) R.string.workspace_history_next else R.string.workspace_history_continue)) }
                        if (!manual) TextButton(
                            enabled = !busy && !waiting,
                            onClick = { confirm(HistoryChoice("CURRENT_ONLY")) },
                        ) { Text(stringResource(R.string.workspace_history_current)) }
                    } else {
                        FilledTonalButton(enabled = !busy && !waiting, onClick = { confirm(null) }) {
                            Text(stringResource(when {
                                material -> R.string.workspace_keep_material
                                newWorkspace -> R.string.workspace_continue_new
                                else -> R.string.agy_attached_send_confirm_action
                            }))
                        }
                    }
                    TextButton(enabled = !busy, onClick = {
                        when (review) {
                            WorkspaceReview.Next -> Unit
                            is WorkspaceReview.Pending -> vm.cancelPending(review.send)
                            is WorkspaceReview.Queued -> vm.removeQueuedMessage(review.message)
                            is WorkspaceReview.Attached -> vm.cancelAttachedSend(review.state)
                        }
                        vm.review = null
                    }) {
                        Text(stringResource(if (manual) R.string.cancel else R.string.agy_attached_send_cancel))
                    }
                }
            }
        }
    }
}
