package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.board.CompanionActivity
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionReport
import me.rerere.rikkihub.data.board.CompanionReport.ReferenceResult
import me.rerere.rikkihub.data.board.CompanionReport.Severity
import me.rerere.rikkihub.data.board.CompanionRevision
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.message.tools.SpecialistRunSheet
import me.rerere.rikkihub.ui.components.message.tools.subagentStatusColor
import me.rerere.rikkihub.ui.components.message.tools.subagentStatusLabel
import me.rerere.rikkihub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun CompanionReviews(
    conversationId: Uuid,
    hasPendingApproval: Boolean,
    lastSelectedMessageId: Uuid?,
    node: MessageNode,
    replyMessageId: Uuid?,
    reports: List<CompanionReport>,
    loading: Boolean,
    acceptsReport: ((String) -> Boolean)?,
    onOpen: (() -> Unit)?,
    engine: CompanionEngine,
    activity: CompanionActivity?,
) {
    RevisionBadge(conversationId, hasPendingApproval, node, replyMessageId.takeIf { loading }, loading)
    if (activity != null) {
        val scope = koinInject<AppScope>()
        val taskId = activity.taskId
        var stopping by remember(activity.startedAt, taskId, activity.synchronous) { mutableStateOf(false) }
        val role = activity.name ?: stringResource(R.string.board_steward_title)
        val label = when {
            activity.background -> stringResource(R.string.companion_in_background, role)
            activity.synchronous -> stringResource(R.string.specialist_working, role)
            else -> stringResource(R.string.review_running, role)
        }
        val work = activity.active.joinToString(" · ")
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.weight(1f).then(
                    if (onOpen != null) Modifier.clickable(
                        role = Role.Button, onClickLabel = stringResource(R.string.review_open), onClick = onOpen,
                    ) else Modifier
                ).heightIn(min = 44.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    when {
                        work.isEmpty() -> label
                        activity.background -> "$label · $work"
                        activity.synchronous -> stringResource(R.string.specialist_delegating, role, work)
                        else -> work
                    },
                    Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary,
                )
                if (activity.queued > 0) Text(
                    stringResource(R.string.review_waiting, activity.queued), style = MaterialTheme.typography.labelSmall,
                )
            }
            if (activity.ownerReplyId != null) {
                val elapsed by produceState(0L, activity.startedAt) {
                    while (true) {
                        value = ((System.currentTimeMillis() - activity.startedAt) / 1000L).coerceAtLeast(0L)
                        delay(1000)
                    }
                }
                Text("${elapsed}s", style = MaterialTheme.typography.labelSmall)
            }
            TextButton(
                enabled = !stopping,
                onClick = {
                    stopping = true
                    scope.launch {
                        try {
                            if (activity.synchronous) {
                                engine.stopQuestion(conversationId, activity.startedAt, taskId = taskId)
                            } else {
                                engine.stopActivity(conversationId, activity.startedAt, activity.anchor, taskId = taskId)
                            }
                        } finally {
                            stopping = false
                        }
                    }
                },
            ) { Text(stringResource(if (stopping) R.string.review_stopping else R.string.review_stop)) }
        }
    }
    reports.forEach { report ->
        androidx.compose.runtime.key(report.id) {
            ReviewCard(report, conversationId, lastSelectedMessageId, loading, acceptsReport, onOpen, engine)
        }
    }
}

private data class RevisionPair(
    val source: UIMessage,
    val result: UIMessage,
    val revision: CompanionRevision,
    val number: Int,
)

@Composable
private fun revisionLabel(revision: CompanionRevision, reply: UIMessage, generatingId: Uuid?): String {
    val title = if (revision.automatic) stringResource(R.string.revision_automatic, revision.round, revision.limit)
        else stringResource(R.string.revision_manual)
    if (revision.complete) return title
    val status = when {
        reply.getTools().any { it.isPending } -> R.string.revision_pending
        reply.id == generatingId -> R.string.revision_running
        else -> R.string.revision_incomplete
    }
    return title + " · " + stringResource(status)
}

@Composable
private fun RevisionBadge(
    conversationId: Uuid,
    hasPendingApproval: Boolean,
    node: MessageNode,
    generatingId: Uuid?,
    loading: Boolean,
) {
    val current = node.currentMessage
    val record = remember(current) { CompanionRevision.of(current) }
    if (record == null && node.messages.size < 2) return
    val pairs = remember(node) {
        node.messages.mapIndexedNotNull { index, candidate ->
            val revision = CompanionRevision.of(candidate) ?: return@mapIndexedNotNull null
            val original = revision.originalId ?: return@mapIndexedNotNull null
            if (candidate.role != MessageRole.ASSISTANT || original == candidate.id.toString()) return@mapIndexedNotNull null
            val source = node.messages.singleOrNull { it.id.toString() == original } ?: return@mapIndexedNotNull null
            if (source.role != MessageRole.ASSISTANT || source.toText().isBlank() ||
                node.messages.count { it.id == candidate.id } != 1
            ) return@mapIndexedNotNull null
            RevisionPair(source, candidate, revision, index + 1)
        }.asReversed()
    }
    val latest = pairs.firstOrNull { it.source.id == current.id }
    val primary = latest?.takeUnless { it.revision.complete }
        ?: pairs.firstOrNull { it.result.id == current.id } ?: latest
    if (primary == null) {
        if (record != null) Text(
            revisionLabel(record, current, generatingId), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium,
        )
        return
    }
    var selected by remember(conversationId, node.id, current.id) { mutableStateOf<Uuid?>(null) }
    val mainLabel = revisionLabel(primary.revision, primary.result, generatingId)
    val detail = stringResource(if (primary.result.id == current.id) R.string.revision_preserved else R.string.revision_viewing_original)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(
            Modifier.clickable(role = Role.Button) { selected = primary.result.id }.heightIn(min = 40.dp)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("$mainLabel · $detail", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            Text(stringResource(R.string.revision_compare), style = MaterialTheme.typography.labelLarge)
        }
    }
    val pair = pairs.singleOrNull { it.result.id == selected } ?: return
    val service = koinInject<ChatService>()
    val approvals by service.specialistApprovals.pending.collectAsStateWithLifecycle()
    val pending = hasPendingApproval || pair.source.getTools().any { it.isPending } ||
        pair.result.getTools().any { it.isPending } || approvals.any { it.conversationId == conversationId.toString() }
    val scope = rememberCoroutineScope()
    var switching by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = { selected = null },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.revision_compare), style = MaterialTheme.typography.titleMedium)
            if (pairs.size > 1) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pairs.forEach { choice ->
                        FilterChip(
                            selected = choice == pair,
                            enabled = !switching,
                            onClick = { selected = choice.result.id },
                            label = { Text("${choice.number} · " + revisionLabel(choice.revision, choice.result, generatingId)) },
                        )
                    }
                }
            } else Text(revisionLabel(pair.revision, pair.result, generatingId), style = MaterialTheme.typography.labelMedium)
            androidx.compose.runtime.key(pair.result.id) {
                var result by remember { mutableStateOf(pair.source.id == current.id) }
                var failed by remember { mutableStateOf(false) }
                val target = if (result) pair.result else pair.source
                val streaming = target.id == generatingId
                val beforeScroll = rememberScrollState()
                val afterScroll = rememberScrollState()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!result, { result = false }, enabled = !switching, label = { Text(stringResource(R.string.revision_before)) })
                    FilterChip(result, { result = true }, enabled = !switching, label = { Text(stringResource(R.string.revision_after)) })
                }
                val text = remember(target, streaming) {
                    target.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n\n") { target.displayTextOf(it, streaming) }
                }
                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(if (result) afterScroll else beforeScroll),
                ) {
                    if (text.isBlank()) Text(stringResource(R.string.revision_empty), style = MaterialTheme.typography.bodyMedium)
                    else if (streaming) MarkdownBlock(text, isStreaming = true)
                    else SelectionContainer { MarkdownBlock(text) }
                }
                Row(
                    Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val status = when {
                        failed -> R.string.review_unavailable
                        pending -> R.string.revision_pending
                        loading -> R.string.review_busy
                        target.id == current.id -> R.string.revision_current
                        else -> R.string.revision_preview
                    }
                    Text(stringResource(status), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    FilledTonalButton(
                        enabled = !loading && !pending && !switching && target.id != current.id && text.isNotBlank(),
                        onClick = {
                            if (switching) return@FilledTonalButton
                            switching = true
                            scope.launch {
                                try {
                                    service.selectMessageNode(
                                        conversationId, node.id, node.messages.indexOfFirst { it.id == target.id },
                                        expectedCurrentId = current.id, expectedTargetId = target.id,
                                    )
                                    selected = null
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    failed = true
                                } finally {
                                    switching = false
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.revision_use)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewCard(
    report: CompanionReport,
    conversationId: Uuid,
    lastSelectedMessageId: Uuid?,
    loading: Boolean,
    acceptsReport: ((String) -> Boolean)?,
    onOpen: (() -> Unit)?,
    engine: CompanionEngine,
) {
    val scope = rememberCoroutineScope()
    val chat = koinInject<ChatService>()
    val colors = MaterialTheme.colorScheme
    val role = report.specialistName ?: stringResource(R.string.board_steward_title)
    val incomplete = remember(report) { report.findings.firstOrNull { !it.usable } }
    val prominent = remember(report) {
        if (report.severity == Severity.INFO && incomplete != null) incomplete
        else report.findings.first { it.severity == report.severity }
    }
    val accent = if (report.severity == Severity.CRITICAL) colors.error else colors.primary
    var expanded by rememberSaveable(report.id) { mutableStateOf(false) }
    var selected by remember(report) {
        val actionable = report.findings.indices.filterTo(mutableSetOf()) {
            report.findings[it].usable && report.findings[it].severity != Severity.INFO
        }
        mutableStateOf<Set<Int>>(actionable.ifEmpty { report.findings.indices.filterTo(mutableSetOf()) { report.findings[it].usable } })
    }
    var log by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<Int?>(null) }

    fun act(action: suspend () -> Int?) {
        if (busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                feedback = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                feedback = R.string.review_unavailable
            } finally {
                busy = false
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
        shape = MaterialTheme.shapes.medium, color = colors.surfaceContainer,
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
                    .heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (!prominent.usable) stringResource(R.string.review_incomplete) else severityText(report.severity),
                    style = MaterialTheme.typography.labelMedium, color = if (!prominent.usable) colors.error else accent,
                )
                Text(
                    "$role · ${prominent.summary}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (report.findings.size > 1) Text(report.findings.size.toString(), style = MaterialTheme.typography.labelMedium)
                if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                else Icon(
                    if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    stringResource(if (expanded) R.string.review_collapse else R.string.review_expand),
                    modifier = Modifier.size(16.dp),
                )
            }
            if (expanded) {
                // Rendering a whole book to compare branch fingerprints must stay off the UI thread.
                val matches by produceState<Boolean?>(null, acceptsReport, report.target, loading) {
                    value = null
                    if (acceptsReport != null && !loading) {
                        value = withContext(Dispatchers.Default) { acceptsReport(report.target) }
                    }
                }
                val editable = !loading && acceptsReport != null && matches == true && report.findings.any { it.usable }
                val current = lastSelectedMessageId?.toString() == report.anchor
                val notice = when (report.autoReference) {
                    CompanionReport.AutoReference.SUMMARIES -> R.string.review_auto_summaries
                    CompanionReport.AutoReference.FULL -> R.string.review_auto_full
                    null -> null
                }
                if (notice != null) Text(
                    stringResource(notice), Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                )
                report.findings.forEachIndexed { index, finding ->
                    val checked = index in selected
                    Row(
                        Modifier.fillMaxWidth().then(if (editable && finding.usable) Modifier.toggleable(
                            value = checked, enabled = !busy, role = Role.Checkbox,
                        ) {
                            selected = if (it) selected + index else selected - index
                            feedback = null
                        } else Modifier).heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (editable && finding.usable) Checkbox(checked, null, modifier = Modifier.size(22.dp), enabled = !busy)
                        Column(Modifier.weight(1f)) {
                            Text(
                                listOfNotNull(
                                    finding.specialist?.takeUnless { it == finding.summary },
                                    finding.runStatus?.let { subagentStatusLabel(it) } ?: severityText(finding.severity),
                                ).joinToString(" · "),
                                color = finding.runStatus?.let { subagentStatusColor(it) }
                                    ?: if (finding.severity == Severity.CRITICAL) colors.error else colors.primary,
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Text(finding.summary, style = MaterialTheme.typography.bodyMedium)
                            if (finding.detail.isNotBlank()) {
                                Text(finding.detail, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                            finding.logPath?.let { path ->
                                TextButton(onClick = { log = path }) { Text(stringResource(R.string.review_log)) }
                            }
                        }
                    }
                }
                val status = feedback ?: when {
                    incomplete != null -> R.string.review_incomplete_hint
                    acceptsReport == null -> R.string.review_private
                    loading -> R.string.review_busy
                    matches == false -> R.string.review_wrong_target
                    !current -> R.string.review_history
                    else -> R.string.review_keep_draft
                }
                Text(
                    stringResource(status), Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = when (status) {
                        R.string.review_unavailable, R.string.review_reference_full, R.string.review_reference_too_long -> colors.error
                        else -> colors.onSurfaceVariant
                    },
                )
                FlowRow(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (editable) {
                        if (current) FilledTonalButton(
                            onClick = { act {
                                if (chat.reviseFromReport(conversationId, report.id, selected)) null else R.string.review_unavailable
                            } },
                            enabled = !busy && selected.isNotEmpty(),
                        ) { Text(stringResource(R.string.review_revise)) }
                        TextButton(
                            onClick = { act {
                                when (engine.referenceReport(conversationId, report.id, selected)) {
                                    ReferenceResult.QUEUED -> R.string.review_queued
                                    ReferenceResult.UNAVAILABLE -> R.string.review_unavailable
                                    ReferenceResult.FULL -> R.string.review_reference_full
                                    ReferenceResult.TOO_LONG -> R.string.review_reference_too_long
                                }
                            } },
                            enabled = !busy && selected.isNotEmpty(),
                        ) { Text(stringResource(R.string.review_next)) }
                    }
                    if (onOpen != null) TextButton(onClick = onOpen) { Text(stringResource(R.string.review_open)) }
                    TextButton(enabled = !busy, onClick = {
                        act {
                            engine.dismissReport(conversationId, report.id)
                            null
                        }
                    }) { Text(stringResource(R.string.review_ignore)) }
                }
            }
        }
    }
    log?.let { SpecialistRunSheet(it) { log = null } }
}

@Composable
private fun severityText(severity: Severity): String = stringResource(when (severity) {
    Severity.INFO -> R.string.review_info
    Severity.SUGGESTION -> R.string.review_suggestion
    Severity.CRITICAL -> R.string.review_critical
})
