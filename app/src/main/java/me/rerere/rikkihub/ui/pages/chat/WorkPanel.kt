@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)

package me.rerere.rikkihub.ui.pages.chat

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import me.rerere.rikkihub.ui.pages.vault.VaultDocuments
import me.rerere.rikkihub.ui.pages.work.LocalWorkActive
import me.rerere.rikkihub.ui.pages.work.WorkHeading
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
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
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkAttempt
import me.rerere.rikkihub.data.board.WorkCoverage
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkDiagnosis
import me.rerere.rikkihub.data.board.diagnose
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
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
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
        awaitingApproval -> R.string.revision_pending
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
            parts.add(child?.name() ?: id.take(8))
        }
    }
    return parts.joinToString(" · ")
}

private val WorkTask.recoveryKey: String get() = "$id:$attempt:$revision"

@Composable
internal fun WorkRecoveryDialog(work: WorkCoordinator) {
    val recovery by remember(work) { work.ledger.observeRecovery() }.collectAsStateWithLifecycle(emptyList())
    var deferred by remember { mutableStateOf(emptySet<String>()) }
    val pending = recovery.filter { it.recoveryKey !in deferred && it.resumeStatus != WorkStatus.STOPPING }
    if (pending.isEmpty()) return
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var busy by remember { mutableStateOf(false) }
    fun later() {
        if (!busy) deferred = deferred + pending.map { it.recoveryKey }
    }
    AlertDialog(
        onDismissRequest = ::later,
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("work_recovery"),
        title = { Text(stringResource(R.string.work_recover)) },
        text = {
            Column {
                Hint(stringResource(R.string.work_consent))
                LazyColumn(Modifier.heightIn(max = 390.dp)) {
                    items(pending, key = { it.id }) { item ->
                        val resumable = !busy && item.status == WorkStatus.INTERRUPTED
                        val checked = item.recoveryKey in selected
                        Row(
                            Modifier.fillMaxWidth().toggleable(checked, resumable, Role.Checkbox) {
                                selected = if (it) selected + item.recoveryKey else selected - item.recoveryKey
                            }.padding(vertical = 6.dp).testTag("work_recover_${item.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, null, Modifier.size(28.dp), enabled = resumable)
                            Column(Modifier.weight(1f).padding(start = 6.dp)) {
                                Text(item.name() + " · " + item.id.take(8), style = MaterialTheme.typography.titleSmall)
                                Hint(item.stateLabel(recovery))
                                Hint(Instant.ofEpochMilli(item.updatedAt).toLocalDateTime())
                                val progress by produceState("", item.id, item.draftId) {
                                    val draft = item.draftId?.let { work.ledger.version(it) }
                                    val uncertain = work.ledger.operations(item.id).filter { it.stage == WorkStage.UNKNOWN }
                                    value = listOfNotNull(
                                        draft?.let { "${it.bytes} B" },
                                        uncertain.takeIf { it.isNotEmpty() }?.joinToString { it.name },
                                    ).joinToString(" · ")
                                }
                                if (progress.isNotEmpty()) Hint(stringResource(R.string.work_progress) + " · " + progress)
                                if (item.status == WorkStatus.UNKNOWN) Hint(stringResource(R.string.work_check), true)
                                val saved by produceState(emptyList<String>(), item.id, item.waitIds) {
                                    value = item.waitIds.mapNotNull { work.ledger.get(it)?.takeIf { t -> t.resultId != null }?.label }
                                }
                                if (saved.isNotEmpty()) Hint(stringResource(R.string.work_saved) + " · " + saved.joinToString())
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && pending.any { it.recoveryKey in selected && it.status == WorkStatus.INTERRUPTED }, onClick = {
                val items = pending.filter { it.recoveryKey in selected && it.status == WorkStatus.INTERRUPTED }
                busy = true
                scope.launch {
                    try {
                        for (task in items) {
                            if (!work.control(task, Uuid.random().toString(), WorkAction.RESUME)) {
                                toaster.show(context.getString(R.string.work_conflict), ToastType.Warning)
                                return@launch
                            }
                        }
                        deferred = deferred + pending.map { it.recoveryKey }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        toaster.show(context.getString(R.string.work_error), ToastType.Error)
                    } finally {
                        busy = false
                    }
                }
            }, modifier = Modifier.testTag("work_recover_confirm")) { Text(stringResource(R.string.work_recover_selected)) }
        },
        dismissButton = { TextButton(onClick = ::later, enabled = !busy, modifier = Modifier.testTag("work_recover_later")) { Text(stringResource(R.string.work_later)) } },
    )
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
                    if (refresh != 0 || current?.revision != root.revision) Hint(stringResource(R.string.work_scope_changed), true)
                    Hint(stringResource(R.string.work_tree_note))
                    for (task in targets) {
                        Text(task.name() + " · " + task.id.take(8) + " · " + task.stateLabel(preview),
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 5.dp))
                    }
                }
            }
        },
        confirmButton = {
            if (canStop && current != null) TextButton(enabled = !submitting, onClick = {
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
    tasks.firstOrNull { it.role == "main" && it.status == WorkStatus.SLEEPING }
        ?: tasks.firstOrNull { !it.status.terminal && (it.parentId != null || it.status != WorkStatus.RUNNING) }

@Composable
internal fun WorkStrip(
    tasks: List<WorkTask>,
    conversationId: String,
    onOpen: () -> Unit,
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
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (focus != null) {
            Text(
                "${focus.name()} · ${focus.stateLabel(tasks)}" + if (active.size > 1) " · ${active.size}" else "",
                Modifier.weight(1f).clickable(role = Role.Button, onClick = onOpen).testTag("work_overview")
                    .padding(vertical = 8.dp),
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
    Text(
        stringResource(R.string.stop),
        Modifier.testTag("work_stop_${task.id}").combinedClickable(
            role = Role.Button, onClick = { onStop(task) },
            onLongClickLabel = if (children) stringResource(R.string.work_stop_tree) else null,
            onLongClick = { onTree(task) },
        ).padding(vertical = 9.dp, horizontal = 10.dp),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge,
    )
}

@Composable
internal fun WorkPanel(
    work: WorkCoordinator,
    conversationId: String,
    global: Boolean,
    onInspect: ((String) -> Unit)?,
    openDocuments: ((String?) -> Unit)? = null,
    initialTask: WorkTask? = null,
    onDismiss: () -> Unit,
) {
    val ledger = work.ledger
    val tablet = LocalTablet.current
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
                details.removeState(checkNotNull(selectedId))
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
        documents -> R.string.work_documents
        else -> R.string.hub_runs
    }
    @Composable fun scopeButton() {
        if (selected == null && conversationId.isNotEmpty()) TextButton(onClick = { allChats = !allChats }) {
            Text(stringResource(if (allChats) R.string.work_all else R.string.work_local))
        }
    }
    @Composable fun content() {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("work_panel")) {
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
                        onSegment = { segment = it },
                        onInspect = if (selected.conversationId == conversationId) onInspect else null,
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
                    ) { Text(stringResource(R.string.wp_files)) }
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

private data class WorkTrace(
    val deliveries: List<WorkDelivery>,
    val attempts: List<WorkAttempt>,
    val operations: List<WorkOperation>,
    val files: List<WorkVersion>,
    val diagnosis: WorkDiagnosis?,
)

@Composable
private fun ColumnScope.WorkDetails(
    work: WorkCoordinator,
    task: WorkTask,
    tasks: List<WorkTask>,
    onTree: (WorkTask) -> Unit,
    onVersion: (String) -> Unit,
    onSegment: (Int) -> Unit,
    onInspect: ((String) -> Unit)?,
) {
    val scope = koinInject<AppScope>()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val trace by produceState(WorkTrace(emptyList(), emptyList(), emptyList(), emptyList(), null), task.id, task.revision) {
        work.ledger.observeChanges().collectLatest {
            val deliveries = work.ledger.deliveries(task.id)
            val operations = work.ledger.operations(task.id)
            value = WorkTrace(
                deliveries, work.ledger.attempts(task.id), operations, work.ledger.files(task.id),
                task.diagnose(deliveries, operations),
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
    var writing by rememberSaveable { mutableStateOf(false) }
    var note by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun act(block: suspend () -> Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (!block()) toaster.show(context.getString(R.string.work_conflict), ToastType.Warning)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.work_error), ToastType.Error)
            } finally {
                busy = false
            }
        }
    }
    val continuation = trace.operations.lastOrNull { it.name == "CONTINUATION" }
    val piece = if (continuation == null) trace.files.lastOrNull { it.label == "未合并的续写片段" }?.id
        else continuation.scope.takeIf { continuation.attempt == task.attempt }
    val draftId = task.draftId
    var joining by remember(task.id, task.revision, piece) { mutableStateOf(false) }
    val canJoin = draftId != null && piece != null && task.backend.startsWith("AGY") && task.role == "main" &&
        task.status in setOf(WorkStatus.FAILED, WorkStatus.INTERRUPTED, WorkStatus.STOPPED, WorkStatus.UNKNOWN)
    if (joining && canJoin && piece != null && draftId != null) {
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
        it == WorkAction.RETRY && (diagnosis == null || diagnosis.next == WorkDiagnosis.Next.VERIFY)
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
    val instruction = stringResource(if (task.questionId == null) R.string.work_request else R.string.work_reply)
    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        item {
            Text(task.name() + " · " + task.stateLabel(tasks), style = MaterialTheme.typography.titleSmall)
            val source = tasks.find { it.id == task.parentId }?.name() ?: task.parentId?.take(8) ?: stringResource(R.string.work_user)
            Hint(stringResource(R.string.work_source, source) + " · " + (model ?: task.backend))
            Hint(task.id)
            diagnosis?.let { FailureDetails(it) }
        }
        item {
            FlowRow(verticalArrangement = Arrangement.spacedBy(2.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { onVersion(task.inputId) }) { Text(stringResource(R.string.work_input)) }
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
                if (!task.status.terminal && task.status != WorkStatus.STOPPING && task.status != WorkStatus.UNKNOWN) {
                    TextButton(onClick = { writing = !writing }) { Text(instruction) }
                }
                for (action in actions) {
                    val label = when (action) {
                        WorkAction.DETACH -> R.string.work_detach
                        WorkAction.WAKE -> R.string.work_wake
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
                            else act { work.control(task, Uuid.random().toString(), action) }
                        }) { Text(stringResource(label)) }
                    }
                }
            }
            if (writing) {
                OutlinedTextField(value = note, onValueChange = { note = it }, maxLines = 6,
                    label = { Text(instruction) }, modifier = Modifier.fillMaxWidth().testTag("work_note"))
                TextButton(enabled = note.isNotBlank() && !busy, onClick = {
                    act {
                        val accepted = work.instruct(task, note, Uuid.random().toString())
                        if (accepted) {
                            writing = false
                            note = ""
                            toaster.show(context.getString(R.string.work_queued), ToastType.Success)
                        }
                        accepted
                    }
                }) { Text(stringResource(R.string.send)) }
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
                Column(Modifier.fillMaxWidth().clickable(enabled = event.versionId != null) {
                    event.versionId?.let(onVersion)
                }.padding(vertical = 5.dp)) {
                    Text("$origin → $target · " + stringResource(event.stage.title), style = MaterialTheme.typography.bodyMedium)
                    val coverage = when (event.coverage) {
                        WorkCoverage.FULL -> R.string.work_full
                        WorkCoverage.PARTIAL -> R.string.work_partial
                        WorkCoverage.REFERENCE -> R.string.work_reference
                        WorkCoverage.UNAVAILABLE -> R.string.work_unavailable
                        WorkCoverage.UNKNOWN -> null
                    }
                    if (coverage != null) Hint(stringResource(coverage) + (event.sentBytes?.let { " · $it B" } ?: ""))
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
        items(trace.operations.filterNot { it.name == "CONTEXT" || it.name == "SUBAGENT_LOG" }) { operation ->
            SelectionContainer {
                Column {
                    Text("#${operation.attempt} · ${operation.name} · " + stringResource(operation.stage.title),
                        style = MaterialTheme.typography.bodyMedium)
                    Hint(Instant.ofEpochMilli(operation.updatedAt).toLocalDateTime())
                    operation.error.workErrorCode()?.let { Hint(it, true) }
                }
            }
        }
    }
}
