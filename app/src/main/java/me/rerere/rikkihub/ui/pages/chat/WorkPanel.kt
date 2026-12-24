@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)

package me.rerere.rikkihub.ui.pages.chat

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.service.WorkDeliveryItem
import me.rerere.rikkihub.service.WorkDeliveryProjection
import me.rerere.rikkihub.service.WorkSupplementDestination
import me.rerere.rikkihub.ui.hooks.DraftInsertUndo
import me.rerere.rikkihub.ui.hooks.DraftInsertion
import me.rerere.rikkihub.ui.pages.vault.VaultDocuments
import me.rerere.rikkihub.ui.pages.work.LocalWorkActive
import me.rerere.rikkihub.ui.pages.work.WorkHeading
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.androidx.compose.koinViewModel
import java.text.NumberFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.MaterialPage
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.ui.pages.work.HubRow
import me.rerere.rikkihub.ui.theme.Glyphs
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkKind
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import me.rerere.rikkihub.data.board.WorkAttempt
import me.rerere.rikkihub.data.board.WorkCoverage
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkDiagnosis
import me.rerere.rikkihub.data.board.diagnose
import me.rerere.rikkihub.data.board.isReview
import me.rerere.rikkihub.data.board.internalRecord
import me.rerere.rikkihub.data.board.workErrorCode
import me.rerere.rikkihub.data.board.WorkOperation
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.board.actions
import me.rerere.rikkihub.data.board.awaitingApproval
import me.rerere.rikkihub.data.board.controlTree
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.compose.koinInject
import java.time.Instant
import kotlin.uuid.Uuid

private val WorkStatus.title: Int
    get() = when (this) {
        WorkStatus.QUEUED -> R.string.work_queue
        WorkStatus.RUNNING -> R.string.collab_running
        WorkStatus.SLEEPING -> R.string.work_wait
        WorkStatus.PAUSED -> R.string.auto_translate_paused_generic
        WorkStatus.STOPPING -> R.string.review_stopping
        WorkStatus.STOPPED -> R.string.board_steward_status_stopped
        WorkStatus.COMPLETED -> R.string.tool_ui_subagent_state_ok
        WorkStatus.FAILED -> R.string.tool_ui_subagent_state_error
        WorkStatus.INTERRUPTED -> R.string.tool_ui_subagent_state_interrupted
        WorkStatus.UNKNOWN -> R.string.work_uncertain
    }

private val WorkStage.title: Int
    get() = when (this) {
        WorkStage.PENDING -> R.string.work_pending
        WorkStage.CLAIMED -> R.string.work_claimed
        WorkStage.SENT -> R.string.work_sent
        WorkStage.RECEIVED -> R.string.work_received
        WorkStage.AWAKE -> R.string.work_awake
        WorkStage.PROCESSED -> R.string.work_processed
        WorkStage.FAILED -> R.string.tool_ui_subagent_state_error
        WorkStage.UNKNOWN -> R.string.work_uncertain
        WorkStage.DISCARDED -> R.string.work_discarded
    }

@Composable
internal fun WorkTask.name(): String {
    val roleName = when (role) {
        "main" -> stringResource(R.string.journal_main)
        "companion" -> stringResource(R.string.work_recipient)
        "board" -> stringResource(R.string.ctx_worker)
        else -> stringResource(R.string.tool_ui_subagent_default)
    }
    return label.takeIf { it.isNotBlank() && it != role } ?: roleName
}

@Composable
internal fun WorkTask.stateLabel(tasks: List<WorkTask>): String {
    val state = when {
        awaitingApproval || error == "WAITING_TOOL" -> R.string.revision_pending
        pauseRequested -> R.string.work_pausing
        status != WorkStatus.SLEEPING -> status.title
        questionId != null -> R.string.work_answer
        waitIds.isEmpty() -> R.string.work_wait
        !autoWake && (if (waitAny) waitIds.any { id -> tasks.any { it.id == id && it.resultId != null } }
            else waitIds.all { id -> tasks.any { it.id == id && it.status.terminal } }) -> R.string.work_manual_wait
        waitAny -> R.string.work_any
        else -> R.string.work_all_results
    }
    val parts = mutableListOf(stringResource(state))
    if (controlParentId == null && parentId != null) parts.add(stringResource(R.string.work_detached))
    if (status == WorkStatus.SLEEPING || status == WorkStatus.INTERRUPTED) {
        for (id in waitIds) {
            val child = tasks.find { it.id == id }
            if (child != null) parts.add(child.name())
        }
    }
    return parts.joinToString(" · ")
}

private val WorkTask.recoveryKey: String get() = "$id:$attempt:$revision"

@Composable
internal fun WorkRecoveryDialog(work: WorkCoordinator) {
    var reload by remember(work) { mutableStateOf(0) }
    val snapshots = remember(work, reload) {
        work.ledger.observeChanges().map {
            val deferred = work.ledger.deferred()
            work.ledger.pendingRecovery().filter { it.id !in deferred && it.resumeStatus != WorkStatus.STOPPING }
                .associateWith { work.recovery(it) }
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(emptyMap()).value
    val pending = snapshots.keys.toList()
    fun consent(task: WorkTask) = task.recoveryKey + "/" + snapshots.getValue(task).key
    fun direct(task: WorkTask) = snapshots.getValue(task).canResume(task)
    var focus by remember { mutableStateOf<WorkTask?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val listing = rememberLazyListState()
    focus?.takeIf { current -> pending.any { it.id == current.id } }?.let { item ->
        WorkPanel(work, item.conversationId, global = false, onInspect = null, initialTask = item, onDismiss = { focus = null })
        return
    }
    if (pending.isEmpty()) return
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun run(resume: Boolean) {
        if (busy) return
        val chosen = pending.filter { !resume || direct(it) && consent(it) in selected }
        busy = true
        scope.launch {
            try {
                for (task in chosen) {
                    try {
                        val evidence = snapshots.getValue(task).key
                        val accepted = if (resume) work.control(task, Uuid.random().toString(), WorkAction.RESUME, evidence = evidence)
                            else work.ledger.defer(task, evidence)
                        if (!accepted) {
                            reload++
                            toaster.show(context.getString(R.string.work_conflict), ToastType.Warning)
                        }
                        selected -= consent(task)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        toaster.show(context.getString(R.string.work_error), ToastType.Error)
                    }
                }
            } finally {
                busy = false
            }
        }
    }
    val hasDirect = pending.any(::direct)
    ModalBottomSheet(
        onDismissRequest = { run(false) },
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("work_recovery"),
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Expanded, SheetValue.Hidden),
        ),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text(stringResource(R.string.work_recover), style = MaterialTheme.typography.compactSheetTitle)
            Hint(stringResource(if (hasDirect) R.string.work_consent else R.string.work_review_note))
            LazyColumn(Modifier.weight(1f, fill = false), state = listing) {
                    items(pending, key = { it.id }) { item ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (direct(item)) {
                                val checked = consent(item) in selected
                                Checkbox(checked, {
                                    selected = if (it) selected + consent(item) else selected - consent(item)
                                }, Modifier.size(36.dp).testTag("work_recover_${item.id}"), enabled = !busy)
                            }
                            Column(Modifier.weight(1f).testTag("work_open_${item.id}")
                                .clickable(enabled = !busy) { focus = item }.padding(vertical = 7.dp)) {
                                val request by produceState("", item.inputId) { value = work.ledger.excerpt(item.inputId, assignment = item.parentId != null).orEmpty() }
                                Text(request.ifBlank { item.name() }, style = MaterialTheme.typography.titleSmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Hint(item.name() + " · " + item.stateLabel(pending))
                                if (item.draftId != null) Hint(stringResource(R.string.work_progress))
                                snapshots.getValue(item).let { evidence ->
                                    if (evidence.issues.isNotEmpty()) Hint(stringResource(R.string.work_review_pending, evidence.issues.size))
                                    for (saved in evidence.saved) Hint(stringResource(R.string.work_result_by, saved.label))
                                }
                                Text(stringResource(if (item.questionId != null) R.string.work_review_question else R.string.work_details),
                                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { run(false) }, enabled = !busy, modifier = Modifier.testTag("work_recover_later")) {
                    Text(stringResource(R.string.work_later))
                }
                if (hasDirect) {
                    val count = pending.count { consent(it) in selected && direct(it) }
                    TextButton(
                        enabled = !busy && count > 0,
                        onClick = { run(true) }, modifier = Modifier.testTag("work_recover_confirm"),
                    ) { Text(stringResource(R.string.work_recover_selected) + " ($count)") }
                }
            }
        }
    }
}

@Composable
internal fun WorkTreeConfirmation(work: WorkCoordinator, root: WorkTask, onDismiss: () -> Unit) {
    val scope = koinInject<AppScope>()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var refresh by remember(root) { mutableStateOf(0) }
    var submitting by remember(root) { mutableStateOf(false) }
    val tree by produceState<List<WorkTask>?>(null, work, root, refresh) {
        value = null
        value = work.ledger.previewTree(root.id)
        submitting = false
    }
    val preview = tree ?: return
    val current = preview.firstOrNull()
    val targets = preview.filter { !it.status.terminal && it.status != WorkStatus.STOPPING }
    val conflict = current == null || current.attempt != root.attempt
    val canStop = !conflict && targets.any { it.id != root.id }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("work_tree_preview"),
        title = { Text(stringResource(if (canStop) R.string.work_tree_confirm else R.string.work_stop_tree, targets.size)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (conflict) Hint(stringResource(R.string.work_conflict), true)
                else if (!canStop) Hint(stringResource(R.string.work_no_children))
                else {
                    Text(root.name() + " · " + root.id.take(8), style = MaterialTheme.typography.titleSmall)
                    if (refresh != 0) Hint(stringResource(R.string.work_scope_changed), true)
                    Hint(stringResource(R.string.work_tree_note))
                    for (task in targets) {
                        Text(task.name() + " · " + task.id.take(8) + " · " + task.stateLabel(preview),
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 5.dp))
                    }
                }
            }
        },
        confirmButton = {
            if (canStop) TextButton(enabled = !submitting, onClick = {
                submitting = true
                scope.launch {
                    try {
                        val accepted = work.control(current, Uuid.random().toString(), WorkAction.STOP_TREE, preview.associate { it.id to it.revision })
                        if (accepted) onDismiss() else refresh++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        submitting = false
                        toaster.show(context.getString(R.string.work_error), ToastType.Error)
                    }
                }
            }, modifier = Modifier.testTag("work_tree_confirm")) {
                Text(stringResource(R.string.work_stop_tree), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("work_tree_cancel")) { Text(stringResource(R.string.cancel)) }
        },
    )
}

internal fun workStripFocus(tasks: List<WorkTask>): WorkTask? =
    tasks.firstOrNull { !it.status.terminal && it.questionId != null }
        ?: tasks.firstOrNull { !it.status.terminal && (it.awaitingApproval || it.error == "WAITING_TOOL") }
        ?: tasks.firstOrNull { it.role == "main" && it.status == WorkStatus.SLEEPING }
        ?: tasks.firstOrNull { !it.status.terminal && (it.parentId != null || it.status != WorkStatus.RUNNING) }

@Composable
internal fun WorkStrip(
    tasks: List<WorkTask>,
    conversationId: String,
    ledger: WorkLedger?,
    onOpen: (WorkTask?) -> Unit,
    onStop: (WorkTask) -> Unit,
    onTree: (WorkTask) -> Unit,
    onPost: (String) -> Unit,
) {
    val store = koinInject<ProjectStore>()
    val pending by remember(store, conversationId) {
        store.state.map { state ->
            val member = state.member(conversationId) ?: return@map emptyList()
            state.board(member.taskId).filter { post ->
                post.mentions.any { it.memberId == member.id && it.needsApproval }
            }
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(emptyList())
    val active = tasks.filter { !it.status.terminal }
    val focus = workStripFocus(active)
    if (focus == null && pending.isEmpty()) return
    var choosing by remember(conversationId) { mutableStateOf(false) }
    val waiting = stringResource(R.string.hub_decisions, pending.size)
    val questions = active.filter { it.questionId != null }
    var chooseQuestion by remember(conversationId) { mutableStateOf(false) }
    if (chooseQuestion && questions.isNotEmpty()) ModalBottomSheet(onDismissRequest = { chooseQuestion = false }) {
        LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
            items(questions, key = { it.id }) { member ->
                val body by produceState("", member.questionId) {
                    val letter = member.questionId?.let { ledger?.delivery(it) }
                    value = letter?.versionId?.let { ledger?.excerpt(it)?.take(180) }.orEmpty()
                }
                HubRow(Glyphs.Prompt, member.name(), body) {
                    chooseQuestion = false
                    onOpen(member)
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (focus != null) {
            val question = focus.questionId
            val target by produceState(focus.parentId, question) {
                if (question != null) value = ledger?.delivery(question)?.targetId ?: focus.parentId
            }
            val recipient = tasks.firstOrNull { it.id == target }
            val status = when {
                questions.size > 1 -> stringResource(R.string.work_question_count, questions.size)
                question == null -> focus.name() + " · " + focus.stateLabel(tasks)
                recipient == null || recipient.status.terminal || recipient.status == WorkStatus.STOPPING ->
                    focus.name() + " · " + stringResource(R.string.work_review_missing)
                else -> focus.name() + " · " + stringResource(R.string.work_waiting_for, recipient.name())
            }
            Text(
                status + if (active.size > 1) " · " + stringResource(R.string.work_task_count, active.size) else "",
                Modifier.weight(1f).clickable(role = Role.Button) {
                    if (questions.size > 1) chooseQuestion = true
                    else onOpen(focus)
                }.testTag("work_overview").padding(vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        if (pending.isNotEmpty()) {
            val single = pending.singleOrNull()
            val label = if (single != null && focus == null) single.title + " · " + waiting else waiting
            Text(
                label,
                (if (focus == null) Modifier.weight(1f) else Modifier).clickable(role = Role.Button) {
                    if (single != null) onPost(single.id) else choosing = true
                }.padding(horizontal = 6.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        if (focus != null && focus.status != WorkStatus.STOPPING) WorkStop(focus, tasks, onStop, onTree)
    }
    if (choosing && pending.isNotEmpty()) ModalBottomSheet(onDismissRequest = { choosing = false }) {
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
            items(pending, key = { it.id }) { post ->
                HubRow(Glyphs.Prompt, post.title, post.body) {
                    choosing = false
                    onPost(post.id)
                }
            }
        }
    }
}

@Composable
private fun WorkStop(task: WorkTask, tasks: List<WorkTask>, onStop: (WorkTask) -> Unit, onTree: (WorkTask) -> Unit) {
    val children = task.controlTree(tasks).size > 1
    key(task.id, task.attempt) {
        Text(
            stringResource(R.string.work_stop_named, task.name()),
            Modifier.widthIn(max = 116.dp).testTag("work_stop_${task.id}").combinedClickable(
                role = Role.Button, onClick = { onStop(task) },
                onLongClickLabel = if (children) stringResource(R.string.work_stop_tree) else null,
                onLongClick = if (children) ({ onTree(task) }) else null,
            ).padding(vertical = 9.dp, horizontal = 6.dp),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
internal fun WorkPanel(
    work: WorkCoordinator,
    conversationId: String,
    global: Boolean,
    onInspect: ((String) -> Unit)?,
    openDocuments: ((String?) -> Unit)? = null,
    initialTask: WorkTask? = null,
    onInsertMainDraft: (suspend (conversationId: String, text: String) -> Boolean)? = null,
    onOpenOriginal: ((Uuid, Uuid, Uuid) -> Unit)? = null,
    onUndoMainDraft: (suspend (conversationId: String) -> Boolean)? = null,
    onDismiss: () -> Unit,
) {
    val ledger = work.ledger
    val tablet = LocalTablet.current
    val activity = LocalContext.current as? ComponentActivity
    val fallbackDrafts = if (onInsertMainDraft == null && activity != null) {
        koinViewModel<ChatDraftStore>(viewModelStoreOwner = activity)
    } else null
    val insertMain: suspend (String, String) -> Boolean = onInsertMainDraft ?: { targetId, text ->
        val uuid = Uuid.parseOrNull(targetId)
        if (uuid != null && fallbackDrafts != null) fallbackDrafts.insertIntoMainDraft(uuid, text) else false
    }
    val undoMain: suspend (String) -> Boolean = onUndoMainDraft ?: { targetId ->
        val uuid = Uuid.parseOrNull(targetId)
        if (uuid != null && fallbackDrafts != null) fallbackDrafts.undoMainDraftInsert(uuid) else false
    }
    var allChats by rememberSaveable { mutableStateOf(global) }
    var tab by rememberSaveable { mutableStateOf(0) }
    var documents by rememberSaveable { mutableStateOf(false) }
    var selectedId by rememberSaveable { mutableStateOf(initialTask?.id) }
    val detail by produceState(initialTask, selectedId) {
        value = selectedId?.let { id -> ledger.get(id) }
    }
    val listing = rememberLazyListState()
    val details = rememberSaveableStateHolder()
    var version by rememberSaveable { mutableStateOf<String?>(null) }
    var tree by remember { mutableStateOf<WorkTask?>(null) }
    var segment by remember { mutableStateOf<Int?>(null) }
    val loadId = detail?.conversationId ?: conversationId
    val tasks by remember(loadId, ledger) { ledger.observe(loadId) }.collectAsStateWithLifecycle(emptyList())
    val across by remember(ledger, allChats, documents, detail) {
        if (allChats && !documents && detail == null) ledger.observeOverview() else flowOf(emptyList())
    }.collectAsStateWithLifecycle(emptyList())
    val repository = koinInject<ConversationRepository>()
    val conversationIds = remember(across) { across.map { it.conversationId }.distinct() }
    val chatNames by produceState(emptyMap<String, String>(), conversationIds) {
        value = repository.getActiveConversationSummaries(conversationIds).mapValues { it.value.title }
    }
    val selected = detail?.let { entry -> tasks.find { it.id == entry.id } ?: entry }
    fun back() {
        when {
            version != null -> version = null
            selectedId != null && initialTask == null -> {
                selectedId = null
            }
            documents -> documents = false
            else -> onDismiss()
        }
    }
    if (selected != null && segment != null) {
        WorkAttemptSheet(work, selected, checkNotNull(segment)) { segment = null }
        return
    }
    if (version != null) {
        WorkDocument(work, checkNotNull(version), loadId) { version = null }
        return
    }
    val title = when {
        selected != null -> R.string.work_details
        documents -> R.string.vault_legacy
        else -> R.string.hub_runs
    }
    @Composable fun scopeButton() {
        if (selected == null && conversationId.isNotEmpty()) TextButton(onClick = { allChats = !allChats }) {
            Text(stringResource(if (allChats) R.string.work_all else R.string.work_local))
        }
    }
    @Composable fun content() {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 12.dp).testTag("work_panel")) {
            if (openDocuments == null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.compactSheetTitle)
                scopeButton()
                TextButton(onClick = ::back, modifier = Modifier.testTag("work_back")) {
                    Text(stringResource(if (selected != null || documents) R.string.back else R.string.collab_done))
                }
            }
            if (documents) {
                VaultDocuments(ledger, if (allChats) null else conversationId) { document ->
                    if (tablet?.enabled == true && tablet.activeChatId != null) {
                        tablet.open(MaterialPage.Document(document.id, document.conversationId, document.sha256))
                        onDismiss()
                    } else version = document.id
                }
            } else if (selected != null) {
                details.SaveableStateProvider(selected.id) {
                    WorkDetails(
                        work, selected, tasks, onTree = { tree = it }, onVersion = { version = it },
                        onTask = { selectedId = it.id },
                        onSegment = { segment = it },
                        onInspect = if (selected.conversationId == conversationId) onInspect else null,
                        onOpenOriginal = onOpenOriginal,
                        onInsertMainDraft = insertMain,
                        onUndoMainDraft = undoMain,
                    )
                }
            } else {
                val rows = if (allChats) across else tasks
                val sections = if (rows.distinctBy { it.role to it.label }.size > 1)
                    listOf(R.string.work_overview, R.string.work_model) else emptyList()
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    sections.forEachIndexed { index, title ->
                        TextButton(onClick = { tab = index }, contentPadding = PaddingValues(horizontal = 8.dp),
                            modifier = Modifier.testTag("work_tab_$index")) {
                            Text(stringResource(title), fontWeight = if (tab == index) FontWeight.Bold else FontWeight.Normal,
                                color = if (tab == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    TextButton(
                        onClick = {
                            if (openDocuments == null) documents = true
                            else openDocuments(if (allChats) null else conversationId)
                        },
                        modifier = Modifier.testTag("work_tab_2"),
                    ) { Text(stringResource(R.string.vault_legacy)) }
                }
                val byRole = tab == 1 && sections.isNotEmpty()
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(bottom = 12.dp), state = listing) {
                    if (rows.isEmpty()) item { Hint(stringResource(R.string.work_empty)) }
                    val groups = if (byRole) rows.groupBy { it.role to it.label }
                        else rows.groupBy { it.conversationId to it.anchor }
                    for (group in groups.values.sortedByDescending { members -> members.maxOf { it.updatedAt } }) {
                        if (byRole) item {
                            Text(group.first().name(), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        items(group, key = { it.id }) { task ->
                            val parent = rows.find { it.id == task.parentId }
                            Column(
                                Modifier.fillMaxWidth().clickable { selectedId = task.id }.testTag("work_item_${task.id}")
                                    .padding(start = if (!byRole && parent != null) 12.dp else 0.dp, top = 7.dp, bottom = 7.dp),
                            ) {
                                if (allChats && task.parentId == null) {
                                    Text(chatNames[task.conversationId]?.ifBlank { null } ?: stringResource(R.string.hub_chats),
                                        style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                val source = if (parent != null) parent.name() + " → " else ""
                                Text(source + task.name(), style = MaterialTheme.typography.titleSmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Hint(task.stateLabel(rows) + " · " + Instant.ofEpochMilli(task.updatedAt).toLocalDateTime())
                            }
                        }
                    }
                }
            }
        }
    }
    if (openDocuments == null) {
        ModalBottomSheet(
            modifier = Modifier.semantics { testTagsAsResourceId = true },
            onDismissRequest = ::back,
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Expanded, SheetValue.Hidden),
            ),
            sheetGesturesEnabled = false,
        ) { content() }
    } else {
        WorkHeading(stringResource(title), selected?.name(), onBack = ::back, search = false) { scopeButton() }
        BackHandler(LocalWorkActive.current && selected != null, ::back)
        content()
    }
    tree?.let { WorkTreeConfirmation(work, it) { tree = null } }
}

private val WorkDiagnosis.Fact.label: Int
    get() = when (this) {
        WorkDiagnosis.Fact.EXECUTION -> R.string.work_diag_fact_execution
        WorkDiagnosis.Fact.SAVE -> R.string.work_diag_fact_save
        WorkDiagnosis.Fact.FILE -> R.string.work_diag_fact_file
        WorkDiagnosis.Fact.UNSENT -> R.string.work_diag_fact_unsent
        WorkDiagnosis.Fact.RECEIPT -> R.string.work_diag_fact_receipt
        WorkDiagnosis.Fact.WAKE -> R.string.work_diag_fact_wake
        WorkDiagnosis.Fact.PROCESSING -> R.string.work_diag_fact_processing
        WorkDiagnosis.Fact.INTERRUPTED -> R.string.work_diag_fact_interrupted
        WorkDiagnosis.Fact.UNCONFIRMED -> R.string.work_diag_fact_unconfirmed
        WorkDiagnosis.Fact.OPERATION -> R.string.work_diag_fact_operation
    }

private val WorkDiagnosis.Cause.label: Int
    get() = when (this) {
        WorkDiagnosis.Cause.TARGET -> R.string.work_diag_cause_target
        WorkDiagnosis.Cause.ACCESS -> R.string.work_diag_cause_access
        WorkDiagnosis.Cause.INPUT -> R.string.work_diag_cause_input
        WorkDiagnosis.Cause.LIMIT -> R.string.work_diag_cause_limit
        WorkDiagnosis.Cause.STORAGE -> R.string.work_diag_cause_storage
        WorkDiagnosis.Cause.CONNECTIVITY -> R.string.work_diag_cause_connectivity
        WorkDiagnosis.Cause.SERVER -> R.string.work_diag_cause_server
        WorkDiagnosis.Cause.RATE -> R.string.work_diag_cause_rate
        WorkDiagnosis.Cause.PROCESS -> R.string.work_diag_cause_process
        WorkDiagnosis.Cause.TIMEOUT -> R.string.work_diag_cause_timeout
        WorkDiagnosis.Cause.HANDOFF -> R.string.work_diag_cause_handoff
        WorkDiagnosis.Cause.UNKNOWN -> R.string.work_diag_cause_unknown
    }

private val WorkDiagnosis.Next.label: Int
    get() = when (this) {
        WorkDiagnosis.Next.PUBLISH -> R.string.work_diag_next_publish
        WorkDiagnosis.Next.KEEP -> R.string.work_diag_next_keep
        WorkDiagnosis.Next.REDIRECT -> R.string.work_redirect_hint
        WorkDiagnosis.Next.DELIVER -> R.string.work_diag_next_deliver
        WorkDiagnosis.Next.CONTINUE -> R.string.work_diag_next_continue
        WorkDiagnosis.Next.RESTART -> R.string.work_diag_next_restart
        WorkDiagnosis.Next.VERIFY -> R.string.work_diag_next_verify
        WorkDiagnosis.Next.APPROVAL -> R.string.work_diag_next_approval
        WorkDiagnosis.Next.WAIT -> R.string.work_diag_next_wait
        WorkDiagnosis.Next.RESUME -> R.string.work_diag_next_resume
    }

@Composable
private fun FailureDetails(diagnosis: WorkDiagnosis) {
    var expanded by remember(diagnosis) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag("work_diagnosis").clickable { expanded = !expanded }.padding(vertical = 6.dp)) {
        Text(stringResource(diagnosis.fact.label), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        Text(stringResource(if (expanded) R.string.chat_message_collapse_long_text else R.string.work_diag_title),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
    }
    if (expanded) {
        Hint(listOfNotNull(Instant.ofEpochMilli(diagnosis.evidenceAt).toLocalDateTime(), diagnosis.code).joinToString(" · "))
        Text(stringResource(R.string.work_diag_cause), style = MaterialTheme.typography.labelLarge)
        Hint(stringResource(diagnosis.cause.label))
        Text(stringResource(R.string.work_diag_next), style = MaterialTheme.typography.labelLarge)
        Text(stringResource(diagnosis.next.label), Modifier.testTag("work_diagnosis_next"), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun WorkReview(
    task: WorkTask,
    review: WorkLedger.Review,
    busy: Boolean,
    onVersion: (String) -> Unit,
    onResolve: (WorkLedger.Decision) -> Unit,
) {
    val onlyMain = review.recipients.keys.singleOrNull()?.takeIf {
        task.role == "main" && review.newTask && it.startsWith("main/")
    }
    var selected by rememberSaveable(review.key, onlyMain) {
        mutableStateOf(review.saved.singleOrNull()?.id?.takeIf { onlyMain != null })
    }
    var picked by rememberSaveable(review.key) { mutableStateOf<String?>(null) }
    val recipient = onlyMain ?: picked
    var choices by remember(review.key) { mutableStateOf(emptyMap<String, WorkLedger.Resolution>()) }
    var editing by rememberSaveable(review.key) { mutableStateOf(review.recordOnly) }
    val operation = remember(review.key, selected, recipient, choices) { Uuid.random().toString() }
    val canResolve = review.recordOnly || task.questionId == null && task.resumeStatus !in setOf(WorkStatus.PAUSED, WorkStatus.STOPPING) &&
        (task.status == WorkStatus.UNKNOWN || review.saved.isNotEmpty() || review.newTask || review.issues.isNotEmpty())
    if (!review.recordOnly) {
        Column(Modifier.fillMaxWidth().clickable { onVersion(task.inputId) }.padding(vertical = 6.dp)) {
            Text(stringResource(R.string.work_input), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary)
            review.request?.let {
                Text(it, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    for (result in review.saved) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).testTag("work_view_result_${result.id}")
                .clickable { onVersion(result.id) }.padding(vertical = 8.dp)) {
                Text(stringResource(R.string.work_result_by, result.label),
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                review.excerpts[result.id]?.let { preview ->
                    Text(preview, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (canResolve && !review.recordOnly) TextButton(
                onClick = { selected = if (selected == result.id) null else result.id },
                modifier = Modifier.testTag("work_choose_result_${result.id}"),
            ) { Text((if (selected == result.id) "✓ " else "") + stringResource(R.string.work_review_use)) }
        }
    }
    val issueLabels = review.issues.map { issue ->
        val source = issue.target ?: stringResource(R.string.work_user)
        when {
            issue.kind == WorkKind.RESULT -> stringResource(
                if (issue.received) R.string.work_processing_pending else R.string.work_receipt_pending, source, task.name(),
            )
            issue.kind != null -> source + " → " + task.name() + " · " + stringResource(when (issue.kind) {
                WorkKind.QUESTION -> R.string.work_contact_ask
                WorkKind.REPLY -> R.string.work_contact_reply
                WorkKind.WAKE -> R.string.work_contact_wake
                WorkKind.INSTRUCTION -> R.string.work_request
                WorkKind.MESSAGE -> R.string.work_contact_message
                WorkKind.RESULT -> R.string.work_result
            })
            issue.contact -> listOfNotNull(issue.target, stringResource(when (issue.name) {
                "ask" -> R.string.work_contact_ask
                "reply" -> R.string.work_contact_reply
                "wait" -> R.string.work_contact_wait
                "wake" -> R.string.work_contact_wake
                "status" -> R.string.work_contact_status
                else -> R.string.work_contact_message
            }), stringResource(R.string.work_review_contact)).joinToString(" · ")
            else -> {
                val action = when (issue.stableId) {
                    BuiltinToolIds.WORKSPACE_EDIT_FILE, "edit_file" -> stringResource(R.string.workspace_detail_tool_edit_file)
                    BuiltinToolIds.WORKSPACE_WRITE_FILE, "write_file" -> stringResource(R.string.workspace_detail_tool_write_file)
                    BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH, "run_command" -> stringResource(R.string.specialist_command)
                    else -> null
                }
                listOfNotNull(action, issue.target, stringResource(R.string.work_diag_fact_unconfirmed)).joinToString(" · ")
            }
        }
    }
    if (review.recordOnly) Hint(stringResource(R.string.work_hold_notice))
    issueLabels.firstOrNull()?.let { Hint(it) }
    if (issueLabels.size > 1) Hint(stringResource(R.string.work_review_pending, issueLabels.size - 1))
    review.reason?.let { reason ->
        Hint(stringResource(when (reason) {
            WorkLedger.RecoveryReason.CHAT -> R.string.work_change_chat
            WorkLedger.RecoveryReason.BRANCH -> R.string.work_change_branch
            WorkLedger.RecoveryReason.ROLE -> R.string.work_change_role
            WorkLedger.RecoveryReason.DIRECTORY -> R.string.work_change_directory
            WorkLedger.RecoveryReason.MODEL -> R.string.work_change_model
            WorkLedger.RecoveryReason.GRANT -> R.string.work_change_grant
            WorkLedger.RecoveryReason.HISTORY -> R.string.work_change_history
            WorkLedger.RecoveryReason.LEGACY -> R.string.work_change_legacy
        }))
    }
    if (!canResolve) return
    if (review.newTask && onlyMain == null && review.recipients.isNotEmpty()) {
        Hint(stringResource(R.string.work_review_new))
        FlowRow {
            for ((id, name) in review.recipients) {
                TextButton(onClick = { picked = id }) {
                    val role = stringResource(if (id.startsWith("main/")) R.string.journal_main else R.string.work_recipient)
                    Text((if (recipient == id) "✓ " else "") + if (name == role || name == "主聊") name else "$role · $name")
                }
            }
        }
    }
    if (review.issues.isNotEmpty()) {
        if (!review.recordOnly) TextButton(onClick = { editing = !editing }) {
            Text(stringResource(R.string.work_review_options))
        }
        if (editing) {
            Hint(stringResource(R.string.work_review_note))
            for ((index, issue) in review.issues.withIndex()) {
                SelectionContainer {
                    Text(listOfNotNull(issueLabels[index], issue.preview).joinToString("\n"),
                        style = MaterialTheme.typography.bodyMedium)
                }
                if (issue.missingRequest) Hint(stringResource(R.string.work_request_missing), true)
                FlowRow {
                    for (option in WorkLedger.Resolution.entries) {
                        if (option == WorkLedger.Resolution.REPEAT && !issue.canRepeat) continue
                        val action = when (option) {
                            WorkLedger.Resolution.HOLD -> R.string.work_review_hold
                            WorkLedger.Resolution.SKIP -> R.string.work_review_skip
                            WorkLedger.Resolution.ALREADY_DONE -> R.string.work_review_done
                            WorkLedger.Resolution.REPEAT -> R.string.work_review_repeat
                        }
                        TextButton(onClick = { choices = choices + (issue.id to option) },
                            modifier = Modifier.testTag("work_review_${option.name}_${issue.id}")) {
                            Text((if ((choices[issue.id] ?: WorkLedger.Resolution.HOLD) == option) "✓ " else "") + stringResource(action))
                        }
                    }
                }
            }
        }
    }
    if (onlyMain != null) {
        val name = review.recipients.getValue(onlyMain)
        val role = stringResource(R.string.journal_main)
        if (name != role && name != "主聊") Hint("$role · $name")
    }
    if (!review.newTask || review.recipients.isNotEmpty()) key(review.key, recipient, selected) {
        androidx.compose.material3.Button(
            enabled = !busy && (!review.newTask || recipient in review.recipients.keys) &&
                (!review.requireVersion || selected != null) &&
                (!review.recordOnly || choices.values.any { it != WorkLedger.Resolution.HOLD }),
            modifier = Modifier.testTag("work_review_submit"),
            onClick = { onResolve(WorkLedger.Decision(operation, review.key, choices, selected, review.newTask, recipient)) },
        ) {
            Text(stringResource(when {
                review.recordOnly -> R.string.work_review_save
                onlyMain != null && selected != null -> R.string.work_resume_main
                onlyMain != null -> R.string.work_resume_request
                selected == null -> R.string.work_review_open
                else -> R.string.work_review_result
            }))
        }
    }
}

private data class WorkTrace(
    val deliveries: List<WorkDelivery>,
    val attempts: List<WorkAttempt>,
    val operations: List<WorkOperation>,
    val files: List<WorkVersion>,
    val diagnosis: WorkDiagnosis?,
    val review: WorkLedger.Review? = null,
    val deliveryItems: List<WorkDeliveryItem> = emptyList(),
    val supplement: WorkSupplementDestination? = null,
)

@Composable
private fun ColumnScope.WorkDetails(
    work: WorkCoordinator,
    task: WorkTask,
    tasks: List<WorkTask>,
    onTree: (WorkTask) -> Unit,
    onVersion: (String) -> Unit,
    onTask: (WorkTask) -> Unit,
    onSegment: (Int) -> Unit,
    onInspect: ((String) -> Unit)?,
    onOpenOriginal: ((Uuid, Uuid, Uuid) -> Unit)?,
    onInsertMainDraft: suspend (String, String) -> Boolean,
    onUndoMainDraft: suspend (String) -> Boolean,
) {
    val scope = koinInject<AppScope>()
    val uiScope = rememberCoroutineScope()
    val repository = koinInject<ConversationRepository>()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var reload by remember(task.id) { mutableStateOf(0) }
    val trace by produceState(WorkTrace(emptyList(), emptyList(), emptyList(), emptyList(), null), task.id, task.revision, task.status, task.attempt, reload) {
        work.ledger.observeChanges().collectLatest {
            val deliveries = work.ledger.deliveries(task.id)
            val operations = work.ledger.operations(task.id)
            val attempts = work.ledger.attempts(task.id)
            val evidence = work.ledger.deliveryEvidence(task)
            val diagnosis = task.diagnose(deliveries, operations)
            val review = if (task.status in setOf(WorkStatus.UNKNOWN, WorkStatus.INTERRUPTED) || operations.any { it.isReview })
                work.review(task).takeIf { !it.recordOnly || it.issues.isNotEmpty() } else null
            val isAgy = task.backend.startsWith("AGY") ||
                operations.any(WorkDeliveryProjection::isInternalDeliveryRecord)
            val deliveryItems = WorkDeliveryProjection.projectItems(task, deliveries, evidence, attempts, isAgy) {
                work.ledger.version(it)
            }
            val activeChat = repository.getActiveConversationSummaries(listOf(task.conversationId))[task.conversationId]
            val supplement = WorkDeliveryProjection.projectSupplementDestination(
                task, operations, diagnosis, review, activeChat?.title,
            )
            value = WorkTrace(
                deliveries, attempts, operations, work.ledger.files(task.id),
                diagnosis, review, deliveryItems, supplement,
            )
        }
    }
    val diagnosis = trace.diagnosis?.takeIf { it.attempt == task.attempt && it.revision == task.revision }
    var retry by remember(task.id, task.attempt, task.revision) { mutableStateOf(false) }
    var redirect by remember(task.id, task.attempt, task.revision) { mutableStateOf(false) }
    if (redirect) {
        TextButton(onClick = { redirect = false }) { Text(stringResource(R.string.cancel)) }
        TransferDocument(work, task.name(), redirect = task, onDone = { redirect = false })
        return
    }
    val drafts = remember(context) { context.getSharedPreferences("work_replies", android.content.Context.MODE_PRIVATE) }
    val draftKey = "${task.conversationId}/${task.id}"
    var note by remember(task.id) {
        val text = drafts.getString(draftKey, "").orEmpty()
        mutableStateOf(TextFieldValue(text, TextRange(
            drafts.getInt("$draftKey/start", text.length), drafts.getInt("$draftKey/end", text.length),
        )))
    }
    var target by remember(task.id) { mutableStateOf(drafts.getString("$draftKey/question", null)) }
    var operation by remember(task.id) { mutableStateOf(drafts.getString("$draftKey/id", null) ?: Uuid.random().toString()) }
    var writing by rememberSaveable { mutableStateOf(false) }
    var noteUndos by remember(task.id, task.attempt) { mutableStateOf<List<DraftInsertUndo>>(emptyList()) }
    var mainUndoConversationId by remember(task.id, task.attempt) { mutableStateOf<String?>(null) }
    val original = if (note.text.isEmpty()) task.questionId else target
    val conflict = note.text.isNotEmpty() && target != task.questionId
    fun persistNote(value: TextFieldValue, question: String?) {
        if (value.text != note.text || question != target) operation = Uuid.random().toString()
        target = question
        note = value
        val change = drafts.edit()
        if (value.text.isEmpty()) {
            for (suffix in listOf("", "/id", "/question", "/start", "/end")) change.remove(draftKey + suffix)
        } else {
            change.putString(draftKey, value.text).putString("$draftKey/id", operation).putString("$draftKey/question", question)
                .putInt("$draftKey/start", value.selection.start).putInt("$draftKey/end", value.selection.end)
        }
        change.apply()
    }
    fun edit(value: TextFieldValue, question: String?) {
        if (value.text != note.text) {
            noteUndos = if (value.text.isEmpty()) emptyList() else DraftInsertion.trackManualEdit(note.text, value.text, noteUndos)
        }
        persistNote(value, question)
    }
    val canSend = !task.status.terminal && task.status != WorkStatus.STOPPING &&
        (task.questionId != null || task.status !in setOf(WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN))
    LaunchedEffect(trace.supplement) {
        if (trace.supplement !is WorkSupplementDestination.TaskDraft) noteUndos = emptyList()
        if (trace.supplement !is WorkSupplementDestination.MainChatDraft) mainUndoConversationId = null
    }
    fun insertIntoTaskDraft(entry: String): Boolean {
        if (!canSend || conflict || entry.isEmpty()) return false
        val res = DraftInsertion.insertAtCursor(note.text, note.selection.start, note.selection.end, entry, noteUndos)
        noteUndos = res.undos
        writing = true
        persistNote(TextFieldValue(res.text, TextRange(res.caret)), original)
        toaster.show(context.getString(R.string.draft_inserted_unsent), ToastType.Info)
        return true
    }
    fun undoTaskDraftInsert(): Boolean {
        val res = DraftInsertion.undoLastInsert(note.text, note.selection.end, noteUndos) ?: return false
        noteUndos = res.undos
        persistNote(TextFieldValue(res.text, TextRange(res.start, res.end)), original)
        toaster.show(context.getString(R.string.draft_insert_undone), ToastType.Info)
        return true
    }
    val question = trace.deliveries.singleOrNull { it.id == original && it.kind == WorkKind.QUESTION }
    val body by key(question?.versionId) {
        produceState("") { value = question?.versionId?.let { work.ledger.text(it) }.orEmpty() }
    }
    var busy by remember { mutableStateOf(false) }
    fun act(block: suspend () -> Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (!block()) {
                    reload++
                    toaster.show(context.getString(R.string.work_conflict), ToastType.Warning)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.work_error), ToastType.Error)
            } finally {
                busy = false
            }
        }
    }
    val continuation = trace.operations.lastOrNull { it.internalRecord && it.name == "CONTINUATION" }
    val piece = if (continuation == null) trace.files.lastOrNull { it.label == "未合并的续写片段" }?.id
        else continuation.scope.takeIf { continuation.attempt == task.attempt }
    val draftId = task.draftId
    var joining by remember(task.id, task.revision, piece) { mutableStateOf(false) }
    val canJoin = draftId != null && piece != null && task.backend.startsWith("AGY") && task.role == "main" &&
        task.status in setOf(WorkStatus.FAILED, WorkStatus.INTERRUPTED, WorkStatus.STOPPED, WorkStatus.UNKNOWN)
    if (joining && canJoin) {
        val pieces by produceState<Pair<String, String>?>(null, draftId, piece) {
            value = work.ledger.text(draftId) to work.ledger.text(piece)
        }
        val original = pieces?.first.orEmpty()
        var tail by remember(pieces) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(pieces?.second.orEmpty())) }
        AlertDialog(
            onDismissRequest = { joining = false },
            title = { Text(stringResource(R.string.work_join_fragment)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Hint(stringResource(R.string.work_join_point))
                    androidx.compose.material3.OutlinedTextField(
                        value = tail, onValueChange = { tail = it }, readOnly = true, maxLines = 7,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(original.takeLast(160) + tail.text.drop(tail.selection.min).take(160))
                }
            },
            confirmButton = {
                TextButton(enabled = pieces != null && !busy, onClick = {
                    val offset = tail.selection.min
                    act { work.ledger.resumeText(task, draftId, piece, offset, Uuid.random().toString()) }
                }) { Text(stringResource(R.string.work_join_continue)) }
            },
            dismissButton = { TextButton(onClick = { joining = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    val settings = LocalSettings.current
    val model = Uuid.parseOrNull(task.backend)?.let { settings.findModelById(it)?.displayName }
    val actions = task.actions(hasChildren = task.controlTree(tasks).size > 1).filterNot {
        it == WorkAction.RETRY && (diagnosis == null || diagnosis.next == WorkDiagnosis.Next.VERIFY) ||
            it == WorkAction.RESUME && task.status == WorkStatus.INTERRUPTED && trace.review?.canResume(task) != true
    }
    if (retry && diagnosis != null && WorkAction.RETRY in actions) AlertDialog(
        onDismissRequest = { retry = false },
        title = { Text(stringResource(R.string.work_diag_confirm)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Hint(stringResource(diagnosis.fact.label))
                Hint(stringResource(diagnosis.cause.label))
                Text(stringResource(diagnosis.next.label))
            }
        },
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                retry = false
                act { work.control(task, Uuid.random().toString(), WorkAction.RETRY, redirect = diagnosis.next == WorkDiagnosis.Next.REDIRECT) }
            }) { Text(stringResource(R.string.common_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = { retry = false }, modifier = Modifier.testTag("work_retry_cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
    val instruction = stringResource(if (original == null) R.string.work_request else R.string.work_reply)
    val recovery = task.status == WorkStatus.INTERRUPTED || task.status == WorkStatus.UNKNOWN
    var evidence by rememberSaveable(task.id, recovery) { mutableStateOf(!recovery) }
    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        item {
            val origin = Uuid.parseOrNull(task.anchor)
            val chat = Uuid.parseOrNull(task.conversationId)
            if (onOpenOriginal != null && chat != null && origin != null && origin != chat) {
                val node by produceState<Uuid?>(null, chat, origin) {
                    value = withContext(Dispatchers.IO) { repository.originalNodeId(chat, origin) }
                }
                node?.let { id ->
                    ReplyResult(chat, id, origin, open = { onOpenOriginal(chat, id, origin) }) {}
                }
            }
            Text(task.name() + " · " + task.stateLabel(tasks), style = MaterialTheme.typography.titleSmall)
        }
        if (question != null) item(key = "reply/${question.id}") {
            val recipient = tasks.firstOrNull { it.id == question.targetId }
            if (question.id == task.questionId && canSend) {
                Hint(if (recipient == null || recipient.status.terminal || recipient.status == WorkStatus.STOPPING)
                    stringResource(R.string.work_review_missing)
                    else stringResource(R.string.work_review_recipient) + " · " + recipient.name() + " · " + stringResource(question.stage.title))
            }
            SelectionContainer {
                Text(body, modifier = Modifier.testTag("work_question").heightIn(max = 126.dp)
                    .verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (conflict) item(key = "conflict") {
            Hint(stringResource(R.string.work_review_unsent))
            val next = trace.deliveries.firstOrNull { it.id == task.questionId }?.versionId
            if (next != null) key(next) {
                val preview by produceState("") { value = work.ledger.excerpt(next).orEmpty() }
                Text(preview, Modifier.clickable { onVersion(next) }, maxLines = 3,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
            if (canSend) TextButton(onClick = { edit(note, task.questionId) },
                enabled = task.questionId == null || next != null) {
                Text(stringResource(if (task.questionId != null) R.string.work_review_as_question else R.string.work_review_as_note))
            }
        }
        if (!recovery) item {
            val source = tasks.find { it.id == task.parentId }?.name() ?: stringResource(R.string.work_user)
            Hint(stringResource(R.string.work_source, source) + " · " + (model ?: task.backend))
            diagnosis?.let { FailureDetails(it) }
        }
        if (task.error == "WAITING_TOOL") item(key = "pending-approval") {
            SpecialistMemoryReviews(task.conversationId, task.id)
        }
        items(tasks.filter { source -> source.questionId != null && trace.deliveries.any {
            it.id == source.questionId && it.targetId == task.id
        } }, key = { "answer/${it.id}" }) { source ->
            TextButton(onClick = { onTask(source) }) {
                Text(source.name() + " · " + stringResource(R.string.work_review_question))
            }
        }
        trace.review?.let { review ->
            item(key = "review") {
                WorkReview(task, review, busy, onVersion) { decision ->
                    act { work.resolve(task, decision) }
                }
            }
        }
        item {
            FlowRow(verticalArrangement = Arrangement.spacedBy(2.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                if (!recovery) TextButton(onClick = { onVersion(task.inputId) }) { Text(stringResource(R.string.work_input)) }
                if (canJoin) TextButton(enabled = !busy, onClick = { joining = true }) { Text(stringResource(R.string.work_join_fragment)) }
                if (diagnosis?.next == WorkDiagnosis.Next.REDIRECT) {
                    TextButton(enabled = !busy, onClick = { redirect = true }) { Text(stringResource(R.string.work_transfer)) }
                }
                task.draftId?.let { id ->
                    TextButton(onClick = { onVersion(id) }) { Text(stringResource(R.string.work_progress)) }
                }
                task.resultId?.let { id ->
                    TextButton(onClick = { onVersion(id) }) { Text(stringResource(R.string.work_result)) }
                }
                if (onInspect != null && (task.role == "main" || task.role == "companion" || task.role.startsWith("expert:"))) {
                    TextButton(onClick = { onInspect(task.role) }) { Text(stringResource(R.string.work_current_context)) }
                }
                if (canSend && note.text.isEmpty() && task.questionId == null) {
                    TextButton(onClick = { writing = !writing }) { Text(instruction) }
                }
                for (action in actions) {
                    val label = when (action) {
                        WorkAction.DETACH -> R.string.work_detach
                        WorkAction.WAKE -> R.string.work_review_wake
                        WorkAction.PAUSE -> if (task.status == WorkStatus.RUNNING) R.string.work_pause else R.string.auto_translate_pause
                        WorkAction.RESUME -> R.string.auto_translate_resume
                        WorkAction.RETRY -> when (diagnosis?.next) {
                            WorkDiagnosis.Next.PUBLISH -> R.string.work_retry_save
                            WorkDiagnosis.Next.REDIRECT -> R.string.work_redirect
                            WorkDiagnosis.Next.DELIVER -> R.string.work_retry_delivery
                            WorkDiagnosis.Next.CONTINUE -> R.string.work_retry_after
                            else -> R.string.collab_retry
                        }
                        WorkAction.STOP_TREE -> R.string.work_stop_tree
                        WorkAction.STOP -> R.string.stop
                    }
                    when {
                        action == WorkAction.STOP -> WorkStop(task, tasks,
                            onStop = { act { work.control(task, Uuid.random().toString(), WorkAction.STOP) } }, onTree = onTree)
                        action == WorkAction.STOP_TREE && WorkAction.STOP in actions -> Unit
                        action == WorkAction.RETRY -> TextButton(
                            enabled = !busy, onClick = { retry = true }, modifier = Modifier.testTag("work_retry"),
                        ) { Text(stringResource(label)) }
                        else -> TextButton(enabled = !busy, onClick = {
                            if (action == WorkAction.STOP_TREE) onTree(task)
                            else act {
                                val evidence = trace.review?.key?.takeIf { action == WorkAction.RESUME && task.status == WorkStatus.INTERRUPTED }
                                work.control(task, Uuid.random().toString(), action, evidence = evidence)
                            }
                        }) { Text(stringResource(label)) }
                    }
                }
            }
        }
        if (recovery) item {
            TextButton(onClick = { evidence = !evidence }, modifier = Modifier.testTag("work_evidence")) {
                Text(stringResource(R.string.work_details_copy))
            }
            if (evidence) {
                SelectionContainer {
                    Text(buildString {
                        appendLine(task.id)
                        appendLine(model ?: task.backend)
                        appendLine(Instant.ofEpochMilli(task.updatedAt).toLocalDateTime())
                        trace.review?.draftBytes?.let { appendLine("$it B · ${task.draftId}") }
                        for (issue in trace.review?.issues.orEmpty()) {
                            appendLine("#${issue.attempt} · ${issue.name} · ${issue.id} · ${Instant.ofEpochMilli(issue.at).toLocalDateTime()}")
                            issue.preview?.let { appendLine(it) }
                        }
                        for (saved in trace.review?.saved.orEmpty()) {
                            appendLine("${saved.label} · v${saved.version} · ${saved.bytes} B · ${saved.id}")
                        }
                    }, style = MaterialTheme.typography.bodySmall)
                }
                diagnosis?.let { FailureDetails(it) }
            }
        }
        if (!evidence) return@LazyColumn
        if (trace.deliveryItems.isNotEmpty()) {
            item(key = "delivery-breakdown") {
                WorkDeliveryBreakdown(
                    task = task,
                    tasks = tasks,
                    items = trace.deliveryItems,
                    destination = trace.supplement,
                    loadText = { versionId -> withContext(Dispatchers.IO) { work.ledger.text(versionId) } },
                    onVersion = onVersion,
                    onInsertTaskDraft = { entry -> insertIntoTaskDraft(entry) },
                    onInsertMainDraft = { conversationId, entry ->
                        uiScope.launch {
                            val freshTask = work.ledger.get(task.id)
                            val allowed = if (freshTask != null) {
                                val freshOps = work.ledger.operations(freshTask.id)
                                val freshDeliveries = work.ledger.deliveries(freshTask.id)
                                val freshDiag = freshTask.diagnose(freshDeliveries, freshOps)
                                val freshReview = if (freshTask.status in setOf(WorkStatus.UNKNOWN, WorkStatus.INTERRUPTED) ||
                                    freshOps.any { it.isReview }
                                ) work.review(freshTask).takeIf { !it.recordOnly || it.issues.isNotEmpty() } else null
                                val freshChat = repository.getActiveConversationSummaries(listOf(freshTask.conversationId))[freshTask.conversationId]
                                val freshDest = WorkDeliveryProjection.projectSupplementDestination(
                                    freshTask, freshOps, freshDiag, freshReview, freshChat?.title,
                                )
                                freshDest is WorkSupplementDestination.MainChatDraft &&
                                    freshDest.conversationId == conversationId
                            } else false
                            val ok = allowed && onInsertMainDraft(conversationId, entry)
                            if (ok) {
                                mainUndoConversationId = conversationId
                                toaster.show(context.getString(R.string.draft_inserted_unsent), ToastType.Info)
                            } else {
                                toaster.show(context.getString(R.string.work_supplement_unavailable), ToastType.Warning)
                            }
                        }
                    },
                    canUndoMainDraft = mainUndoConversationId != null &&
                        trace.supplement is WorkSupplementDestination.MainChatDraft &&
                        (trace.supplement as WorkSupplementDestination.MainChatDraft).conversationId == mainUndoConversationId,
                    onUndoMainDraft = {
                        val targetChat = mainUndoConversationId ?: return@WorkDeliveryBreakdown
                        uiScope.launch {
                            if (onUndoMainDraft(targetChat)) {
                                mainUndoConversationId = null
                                toaster.show(context.getString(R.string.draft_insert_undone), ToastType.Info)
                            }
                        }
                    },
                )
            }
        }
        if (trace.files.isNotEmpty()) {
            item { Text(stringResource(R.string.tool_ui_subagent_paths), style = MaterialTheme.typography.titleSmall) }
            items(trace.files, key = { it.id }) { file ->
                Column(Modifier.fillMaxWidth().clickable { onVersion(file.id) }.testTag("work_file_${file.id}").padding(vertical = 6.dp)) {
                    Text(file.label, style = MaterialTheme.typography.bodyMedium)
                    Hint("${file.bytes} B · SHA-256 ${file.sha256.take(12)} · " + Instant.ofEpochMilli(file.createdAt).toLocalDateTime())
                }
            }
        }
        if (trace.deliveries.isNotEmpty()) {
            item {
                Text(stringResource(R.string.work_delivery), style = MaterialTheme.typography.titleSmall)
                Hint(stringResource(R.string.work_receipt))
            }
            items(trace.deliveries, key = { it.id }) { event ->
                val origin = tasks.find { it.id == event.senderId }?.name() ?: event.senderId?.take(8) ?: stringResource(R.string.work_user)
                val target = tasks.find { it.id == event.targetId }?.name() ?: event.targetId.take(8)
                val hasEvidence = trace.deliveryItems.any { it.eventId == event.id && it.hasEvidence }
                Column(Modifier.fillMaxWidth().clickable(enabled = event.versionId != null) {
                    event.versionId?.let(onVersion)
                }.padding(vertical = 5.dp)) {
                    Text("$origin → $target · " + stringResource(event.stage.title), style = MaterialTheme.typography.bodyMedium)
                    val coverage = when {
                        !hasEvidence && event.coverage == WorkCoverage.FULL -> R.string.work_legacy_submitted_only
                        event.coverage == WorkCoverage.FULL -> R.string.work_full
                        event.coverage == WorkCoverage.PARTIAL && event.sentBytes == 0L -> R.string.work_unavailable
                        event.coverage == WorkCoverage.PARTIAL -> R.string.work_partial
                        event.coverage == WorkCoverage.REFERENCE -> R.string.work_reference
                        event.coverage == WorkCoverage.UNAVAILABLE -> R.string.work_unavailable
                        else -> null
                    }
                    if (coverage != null) {
                        val bytesText = event.sentBytes?.takeIf { hasEvidence || event.coverage == WorkCoverage.PARTIAL }
                            ?.let { " · $it B" } ?: ""
                        Hint(stringResource(coverage) + bytesText)
                    }
                    Hint(Instant.ofEpochMilli(event.updatedAt).toLocalDateTime())
                    event.error.workErrorCode()?.let { Hint(it, true) }
                }
            }
        }
        item {
            Text(stringResource(R.string.work_history), style = MaterialTheme.typography.titleSmall)
            Hint(stringResource(R.string.work_unknown_usage))
        }
        items(trace.attempts) { attempt ->
            val end = attempt.finishedAt
            val duration = if (end != null) stringResource(R.string.tool_ui_subagent_elapsed, (end - attempt.startedAt) / 1000) else ""
            Column(Modifier.fillMaxWidth().clickable { onSegment(attempt.attempt) }
                .testTag("work_segment_${attempt.attempt}").padding(vertical = 6.dp)) {
                Text("#${attempt.attempt} · " + stringResource(attempt.status.title) + " · " +
                    stringResource(R.string.tool_ui_subagent_steps, attempt.steps) + " " + duration,
                    style = MaterialTheme.typography.bodyMedium)
                Hint(Instant.ofEpochMilli(attempt.startedAt).toLocalDateTime())
                if (attempt.tokens != null || attempt.cost != null) {
                    Hint(listOfNotNull(attempt.tokens?.let { "$it tokens" }, attempt.cost?.let { "$it USD" }).joinToString(" · "))
                }
                if (attempt.error == "AWAITING_APPROVAL") Hint(stringResource(R.string.revision_pending))
                else attempt.error.workErrorCode()?.let { Hint(it, true) }
                Text(stringResource(R.string.work_segment), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
            }
            attempt.historyId?.let { id ->
                TextButton(onClick = { onVersion(id) }) { Text(stringResource(R.string.ctx_history)) }
            }
        }
        items(trace.operations.filterNot {
            it.internalRecord && (it.name == "CONTEXT" || it.name == "SUBAGENT_LOG" || it.name == "AGY_DELIVERY")
        }) { operation ->
            SelectionContainer {
                Column {
                    Text("#${operation.attempt} · ${operation.name} · " + stringResource(operation.stage.title),
                        style = MaterialTheme.typography.bodyMedium)
                    Hint(Instant.ofEpochMilli(operation.updatedAt).toLocalDateTime())
                    if (operation.error == "APPROVAL_EXPIRED") Hint(stringResource(R.string.specialist_memory_expired), true)
                    else operation.error.workErrorCode()?.let { Hint(it, true) }
                }
            }
        }
    }
    if (writing || note.text.isNotEmpty() || task.questionId != null && canSend) {
        if (noteUndos.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = { undoTaskDraftInsert() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.heightIn(min = 30.dp).testTag("work_note_undo_insert"),
                ) { Text(stringResource(R.string.draft_undo_insert), style = MaterialTheme.typography.labelMedium) }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.OutlinedTextField(
                value = note, onValueChange = { edit(it, original) }, maxLines = 2,
                label = { Text(instruction, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                modifier = Modifier.weight(1f).testTag("work_note"),
            )
            if (canSend && !conflict) TextButton(
                modifier = Modifier.testTag("work_send"),
                enabled = note.text.isNotBlank() && !busy,
                onClick = {
                    val sent = operation
                    val message = note.text
                    act {
                        val accepted = work.instruct(task, message, sent, original)
                        if (accepted) {
                            if (operation == sent && drafts.getString("$draftKey/id", null) == sent) {
                                writing = false
                                noteUndos = emptyList()
                                persistNote(TextFieldValue(), null)
                            }
                            toaster.show(context.getString(R.string.work_queued), ToastType.Success)
                        }
                        accepted
                    }
                },
            ) { Text(stringResource(R.string.send)) }
        }
    }
}

private fun formatWorkBytes(bytes: Long): String = "${NumberFormat.getIntegerInstance().format(bytes)} B"

private fun workSubmittedRes(submitted: String): Int = when (submitted) {
    "submitted" -> R.string.work_submitted_yes
    "reference" -> R.string.work_reference
    "pending" -> R.string.work_pending
    "failed" -> R.string.work_submitted_failed
    "discarded" -> R.string.work_discarded
    else -> R.string.work_delivery_unknown
}

private fun workDeliveredRes(delivered: String): Int = when (delivered) {
    "full" -> R.string.cli_delivery_state_full
    "partial" -> R.string.cli_delivery_state_partial
    "missing" -> R.string.cli_delivery_state_missing
    "reference" -> R.string.cli_delivery_state_reference
    else -> R.string.work_delivery_unknown
}

private fun workExecutedRes(executed: String): Int = when (executed) {
    "processed" -> R.string.work_processed
    "running" -> R.string.work_awake
    "received" -> R.string.work_received
    "sent" -> R.string.work_sent
    "pending" -> R.string.work_pending
    "failed" -> R.string.tool_ui_subagent_state_error
    "stopped" -> R.string.board_steward_status_stopped
    "discarded" -> R.string.work_discarded
    else -> R.string.work_uncertain
}

@Composable
private fun WorkDeliveryBreakdown(
    task: WorkTask,
    tasks: List<WorkTask>,
    items: List<WorkDeliveryItem>,
    destination: WorkSupplementDestination?,
    loadText: suspend (String) -> String,
    onVersion: (String) -> Unit,
    onInsertTaskDraft: (String) -> Boolean,
    onInsertMainDraft: (String, String) -> Unit,
    canUndoMainDraft: Boolean,
    onUndoMainDraft: () -> Unit,
) {
    val summary = remember(items) { WorkDeliveryProjection.summarize(items) }
    val supplementItems = remember(items) { items.filter { it.needsSupplement } }
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val colorScheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()

    var expanded by rememberSaveable(task.id, summary.hasGaps) { mutableStateOf(summary.hasGaps) }
    var showBatchMissing by remember(task.id, items) { mutableStateOf(false) }
    var batchMissingText by remember(task.id, items) { mutableStateOf<String?>(null) }
    var batchLoading by remember(task.id, items) { mutableStateOf(false) }
    var openItemKey by remember(task.id) { mutableStateOf<String?>(null) }
    var openItemText by remember(task.id, openItemKey) { mutableStateOf<String?>(null) }
    var loadingItemKey by remember(task.id) { mutableStateOf<String?>(null) }

    suspend fun extractForItem(item: WorkDeliveryItem): String {
        val raw = runCatching { loadText(item.versionId) }.getOrDefault("")
        return WorkDeliveryProjection.extractMissingClip(item, raw)?.text.orEmpty()
    }

    suspend fun loadCombinedMissing(): String {
        if (supplementItems.size == 1) return extractForItem(supplementItems.first())
        return supplementItems.mapNotNull { item ->
            val part = extractForItem(item)
            if (part.isEmpty()) null else "${item.label}\n$part"
        }.joinToString("\n\n")
    }

    val summaryText = when {
        summary.partial > 0 && summary.missing > 0 ->
            stringResource(R.string.work_delivery_summary_partial_missing, summary.partial, summary.missing)
        summary.partial > 0 ->
            stringResource(R.string.work_delivery_summary_partial, summary.partial)
        summary.missing > 0 ->
            stringResource(R.string.work_delivery_summary_missing, summary.missing)
        summary.unknown > 0 && summary.full == 0 ->
            stringResource(R.string.work_delivery_summary_unverified, summary.total)
        else ->
            stringResource(R.string.work_delivery_summary_items, summary.total)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("work_delivery_breakdown")
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = summaryText,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                color = if (summary.hasGaps) colorScheme.error else colorScheme.primary,
            )
            GlyphIcon(
                Glyphs.Forward,
                contentDescription = null,
                size = 14.dp,
                tint = if (summary.hasGaps) colorScheme.error else colorScheme.primary,
                modifier = Modifier.rotate(if (expanded) 90f else 0f),
            )
        }

        if (expanded) {
            HorizontalDivider(color = colorScheme.outlineVariant.copy(alpha = 0.65f))
            items.forEachIndexed { index, item ->
                val deliveredColor = when (item.delivered) {
                    "full" -> colorScheme.primary
                    "partial", "missing" -> colorScheme.error
                    else -> colorScheme.onSurfaceVariant
                }
                val deliveredLabel = buildString {
                    append(stringResource(workDeliveredRes(item.delivered)))
                    if (item.delivered == "partial" && item.retainedBytes != null && item.totalBytes > 0L) {
                        append(" · ").append(
                            stringResource(
                                R.string.cli_delivery_bytes_ratio,
                                formatWorkBytes(item.retainedBytes),
                                formatWorkBytes(item.totalBytes),
                            ),
                        )
                    } else if (!item.hasEvidence && item.delivered == "unknown") {
                        append(" · ").append(stringResource(R.string.work_legacy_tag))
                    }
                }
                val direction = if (!item.incoming) {
                    val destName = tasks.find { it.id == item.targetId }?.name() ?: item.targetId.take(8)
                    " → $destName"
                } else ""

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${index + 1}  ${item.label}$direction",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = deliveredLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = deliveredColor,
                        )
                    }
                    // Strictly separate Submitted / Actual Delivery / Execution
                    Text(
                        text = listOf(
                            stringResource(R.string.work_col_submitted, stringResource(workSubmittedRes(item.submitted))),
                            stringResource(R.string.work_col_delivered, deliveredLabel),
                            stringResource(R.string.work_col_executed, stringResource(workExecutedRes(item.executed))),
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        val isClipOpen = openItemKey == item.key
                        TextButton(
                            onClick = {
                                if (isClipOpen) {
                                    openItemKey = null
                                } else {
                                    openItemKey = item.key
                                    openItemText = null
                                    loadingItemKey = item.key
                                    scope.launch {
                                        val loaded = extractForItem(item)
                                        if (openItemKey == item.key) openItemText = loaded
                                        if (loadingItemKey == item.key) loadingItemKey = null
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 30.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    when {
                                        isClipOpen -> R.string.cli_delivery_hide_original
                                        item.delivered == "partial" && (item.missingRanges.isNotEmpty() || item.missingStartBytes != null) ->
                                            R.string.cli_delivery_view_missing
                                        else -> R.string.cli_delivery_view_original
                                    },
                                ),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        TextButton(
                            onClick = { onVersion(item.versionId) },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 30.dp),
                        ) {
                            Text(stringResource(R.string.work_open_full_version), style = MaterialTheme.typography.labelSmall)
                        }
                        if (item.needsSupplement && destination is WorkSupplementDestination.TaskDraft) {
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        val text = extractForItem(item)
                                        if (text.isNotEmpty()) onInsertTaskDraft(text)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                modifier = Modifier.heightIn(min = 30.dp),
                            ) {
                                Text(stringResource(R.string.work_insert_task_draft), style = MaterialTheme.typography.labelSmall)
                            }
                        } else if (item.needsSupplement && destination is WorkSupplementDestination.MainChatDraft) {
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        val text = extractForItem(item)
                                        if (text.isNotEmpty()) onInsertMainDraft(destination.conversationId, text)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                modifier = Modifier.heightIn(min = 30.dp),
                            ) {
                                Text(stringResource(R.string.work_insert_main_draft), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    if (openItemKey == item.key) {
                        val text = openItemText
                        if (loadingItemKey == item.key && text == null) {
                            Hint(stringResource(R.string.cli_loading_options))
                        } else if (!text.isNullOrEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                SelectionContainer {
                                    Text(
                                        text = text,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(colorScheme.surfaceContainerHighest.copy(alpha = 0.55f))
                                            .heightIn(max = 140.dp)
                                            .verticalScroll(rememberScrollState())
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        context.writeClipboardText(text)
                                        toaster.show(context.getString(R.string.copied), ToastType.Success)
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    modifier = Modifier.heightIn(min = 30.dp),
                                ) { Text(stringResource(R.string.copy), style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                }
            }

            if (supplementItems.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            if (showBatchMissing) {
                                showBatchMissing = false
                            } else {
                                showBatchMissing = true
                                if (batchMissingText == null) {
                                    batchLoading = true
                                    scope.launch {
                                        batchMissingText = loadCombinedMissing()
                                        batchLoading = false
                                    }
                                }
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 36.dp).testTag("work_view_missing"),
                    ) {
                        val exactBatchMissing = supplementItems.all {
                            it.delivered == "missing" || it.missingRanges.isNotEmpty() || it.missingStartBytes != null
                        }
                        Text(
                            stringResource(
                                when {
                                    showBatchMissing -> R.string.cli_delivery_hide_original
                                    exactBatchMissing -> R.string.cli_delivery_view_missing
                                    else -> R.string.cli_delivery_view_original
                                },
                            ),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }

                    when (destination) {
                        is WorkSupplementDestination.TaskDraft -> {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val combined = batchMissingText ?: loadCombinedMissing().also { batchMissingText = it }
                                        if (combined.isNotEmpty()) onInsertTaskDraft(combined)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 36.dp).testTag("work_insert_missing"),
                            ) {
                                Text(stringResource(R.string.work_insert_task_draft), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        is WorkSupplementDestination.MainChatDraft -> {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val combined = batchMissingText ?: loadCombinedMissing().also { batchMissingText = it }
                                        if (combined.isNotEmpty()) onInsertMainDraft(destination.conversationId, combined)
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 36.dp).testTag("work_insert_missing"),
                            ) {
                                Text(stringResource(R.string.work_insert_main_draft), style = MaterialTheme.typography.labelMedium)
                            }
                            if (canUndoMainDraft) {
                                TextButton(
                                    onClick = onUndoMainDraft,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    modifier = Modifier.heightIn(min = 36.dp).testTag("work_undo_main_insert"),
                                ) {
                                    Text(stringResource(R.string.draft_undo_insert), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        else -> Unit
                    }
                }

                if (showBatchMissing) {
                    val combined = batchMissingText
                    if (batchLoading && combined == null) {
                        Hint(stringResource(R.string.cli_loading_options))
                    } else if (!combined.isNullOrEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SelectionContainer {
                                Text(
                                    text = combined,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(colorScheme.surfaceContainerHighest.copy(alpha = 0.55f))
                                        .heightIn(max = 160.dp)
                                        .verticalScroll(rememberScrollState())
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                        .testTag("work_missing_clip"),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                )
                            }
                            TextButton(
                                onClick = {
                                    context.writeClipboardText(combined)
                                    toaster.show(context.getString(R.string.copied), ToastType.Success)
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                modifier = Modifier.heightIn(min = 30.dp),
                            ) { Text(stringResource(R.string.copy), style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                }

                when (destination) {
                    is WorkSupplementDestination.TaskDraft ->
                        Hint(stringResource(R.string.work_supplement_task_hint))
                    is WorkSupplementDestination.MainChatDraft -> {
                        val chatTitle = destination.conversationTitle.ifBlank {
                            stringResource(R.string.favorite_page_untitled_conversation)
                        }
                        Hint(stringResource(R.string.work_supplement_main_hint, chatTitle))
                    }
                    WorkSupplementDestination.BlockedRedirected ->
                        Hint(stringResource(R.string.work_supplement_redirected), warning = true)
                    WorkSupplementDestination.BlockedRevoked ->
                        Hint(stringResource(R.string.work_supplement_revoked), warning = true)
                    WorkSupplementDestination.BlockedTargetMissing ->
                        Hint(stringResource(R.string.work_supplement_target_missing), warning = true)
                    WorkSupplementDestination.BlockedUnconfirmed ->
                        Hint(stringResource(R.string.work_supplement_unconfirmed), warning = true)
                    null -> Unit
                }
            }
            HorizontalDivider(color = colorScheme.outlineVariant.copy(alpha = 0.65f))
        }
    }
}
