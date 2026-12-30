package me.rerere.rikkihub.ui.pages.chat

import android.app.Application
import android.util.AtomicFile
import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ai.MediaFileInputRow
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.ui.context.LocalASRState
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.pages.notes.NotePaste
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.HistoryRef
import me.rerere.rikkihub.service.HistoryChoice
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.service.agyFileUrl
import me.rerere.rikkihub.service.agyBodyParts
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.pages.chat.ChatDraft.PendingSend.Unconfirmed
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.routes.sendPhase
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import kotlin.uuid.Uuid

internal suspend fun FilesManager.maintainDraftLeases(attachments: () -> List<String>) =
    holdDraftAttachments(snapshotFlow(attachments))

internal val Conversation.draftOwner get() = ChatDraft.Owner(id, assistantId, generation, replyPathKey)

internal class ChatDraft(scope: CoroutineScope, owner: Owner) {
    @Serializable
    data class Owner(val id: Uuid, val assistant: Uuid, val generation: Long, val branch: String? = null) {
        val chat get() = if (branch == null) this else copy(branch = null)
    }

    @Serializable
    data class BranchDraft(val input: ChatInputState.Draft?, val edit: Edit?)

    @Serializable
    data class HeldEdit(val branch: String, val paused: Boolean = false)

    @Serializable
    data class Saved(
        val owner: Owner,
        val input: ChatInputState.Draft?,
        val blank: Conversation?,
        val companions: Map<String, ChatInputState.Draft> = emptyMap(),
        val material: ChatInputState.Draft? = null,
        val instructions: String = "",
        val skipped: List<String> = emptyList(),
        val recipient: MaterialRecipient? = null,
        val edit: Edit? = null,
        val anchors: Map<String, Pair<Int, Int>> = emptyMap(),
        val otherBranches: Map<String, BranchDraft> = emptyMap(),
        val withdrawn: Map<Uuid, ChatInputState.Draft> = emptyMap(),
        val blankGenericSubagentEnabled: Boolean? = null,
        val heldEdit: HeldEdit? = null,
        val pendingBindingSend: List<PendingSend> = emptyList(),
        val nextHistory: Pair<WorkspaceTarget, HistoryChoice>? = null,
        val pendingFork: Fork? = null,
        val deletions: Map<Uuid, Deletion> = emptyMap(),
        val positions: Map<String, Position> = emptyMap(),
        val pendingCancellations: Set<Uuid> = emptySet(),
    )

    @Serializable
    data class Fork(val operation: Uuid, val message: Uuid, val path: List<HistoryRef>, val prefix: String)

    @Serializable
    data class Deletion(val expires: Long, val attachment: Boolean)

    @Serializable
    data class Position(
        val node: Uuid,
        val message: Uuid,
        val offset: Int,
        val atBottom: Boolean,
        val text: TextAnchor? = null,
        val pinAnchorNodeId: Uuid? = null,
        val pinAnchorMessageId: Uuid? = null,
    )

    @Serializable
    data class TextAnchor(
        val part: Int,
        val paragraph: Int,
        val sourceHash: Int,
        val textHash: Int,
        val length: Int,
        val lineStart: Int,
        val fraction: Float,
        val viewportWidth: Int,
        val width: Int,
        val height: Int,
        val fontScale: Float,
        val density: Float,
    )

    var pendingFork by mutableStateOf<Fork?>(null)
    var forking by mutableStateOf(false)
    val deletions = mutableStateMapOf<Uuid, Deletion>()
    val positions = mutableStateMapOf<String, Position>()

    @Serializable
    data class PendingSend(
        val id: Uuid,
        val input: ChatInputState.Draft,
        val answer: Boolean,
        val target: WorkspaceTarget,
        val bindingOperation: Uuid?,
        val workspaceId: Uuid?,
        val pathKey: String = target.branch,
    ) {
        var submitting by mutableStateOf(false)
        var cancelling by mutableStateOf(false)
        enum class Unconfirmed { SUBMISSION, CANCELLATION }
        var unconfirmed by mutableStateOf<Unconfirmed?>(null)
        var checking by mutableStateOf(false)
        var historyDecision by mutableStateOf<CompletableDeferred<HistoryChoice?>?>(null)
        @kotlinx.serialization.Transient
        var resolved: WorkspaceTarget? = null
    }

    val pending = mutableStateListOf<PendingSend>()
    var submissionTail: Job? = null
    var targetChanged by mutableStateOf(false)
    var nextHistory by mutableStateOf<Pair<WorkspaceTarget, HistoryChoice>?>(null)

    fun recover(send: PendingSend) {
        val original = branches.getOrPut(send.pathKey) { Branch() }.main
        if (original.draftValue() == null && !original.savingSketch) original.restoreDraft(send.input)
        else withdrawn[send.id] = send.input
    }

    @Serializable
    data class Edit(
        val message: Uuid, val parts: List<UIMessagePart>,
        val node: Uuid? = null, val session: String? = null, val summary: String? = null,
        val selections: List<Pair<Int, Int>> = emptyList(), val field: Int = 0,
        val textSlots: List<Int>? = null,
        val removedAttachments: List<Int> = emptyList(),
        val hasAttachments: Boolean = false,
        val reasoningSelection: Pair<Int, Int>? = null,
    )

    var saved: Saved? = null
    var saving: Deferred<Boolean>? = null
    var writeError by mutableStateOf<Int?>(null)
    var deleted = false
    var owner by mutableStateOf(owner)
        private set

    class HistoryEdit(
        val nodeId: Uuid,
        sessionId: String? = null,
        messageId: Uuid,
        text: String = "",
        fragments: List<String> = emptyList(),
        val originalSummary: String? = null,
        parts: List<UIMessagePart>? = null,
        val textSlots: List<Int>? = null,
        removedAttachments: List<Int> = emptyList(),
        hasAttachments: Boolean = false,
    ) {
        var removed by mutableStateOf(removedAttachments)
        // Decoupled from acpSessionId: session changes must never invalidate an active edit draft.
        val sessionId: String? = null
        val input = ChatInputState(
            agyHistoryLabel = when {
                hasAttachments -> R.string.history_edit_mixed
                sessionId != null -> R.string.history_edit_body
                else -> R.string.history_edit_local
            },
        ).apply {
            historyHasAttachments = hasAttachments
            editingMessage = messageId
            val initialParts = when {
                parts != null -> parts
                fragments.size > 1 -> fragments.map { UIMessagePart.Text(it) }
                else -> listOf(UIMessagePart.Text(text))
            }
            setContents(initialParts)
        }
    }

    private class Branch {
        val main = ChatInputState()
        val ordinaryEdit = ChatInputState()
        var editor by mutableStateOf<HistoryEdit?>(null)
        val history get() = editor?.takeIf { it.input.isEditing() }
        val active get() = history?.input ?: ordinaryEdit.takeIf { it.isEditing() } ?: main

        val snapshot by derivedStateOf {
            val editing = active
            val history = history
            val edit = editing.editingMessage?.let {
                Edit(it, editing.getContents(), history?.nodeId, null, history?.originalSummary,
                    editing.historyFields.map { field -> field.selection.run { start to end } }, editing.historyIndex,
                    textSlots = history?.textSlots, removedAttachments = history?.removed.orEmpty(),
                    hasAttachments = editing.historyHasAttachments,
                    reasoningSelection = editing.editingReasoning?.selection?.run { start to end })
            }
            val input = main.draftValue()
            if (input == null && edit == null) null else BranchDraft(input, edit)
        }

        fun restore(value: BranchDraft) {
            value.input?.let(main::restoreDraft)
            val edit = value.edit ?: return
            if (edit.node == null) {
                ordinaryEdit.editingMessage = edit.message
                ordinaryEdit.setContents(edit.parts)
            } else {
                editor = HistoryEdit(
                    nodeId = edit.node,
                    messageId = edit.message,
                    originalSummary = edit.summary,
                    textSlots = edit.textSlots,
                    removedAttachments = edit.removedAttachments,
                    hasAttachments = edit.hasAttachments,
                    parts = edit.parts,
                )
            }
            active.historyFields.zip(edit.selections).forEach { (field, range) ->
                field.edit { selection = androidx.compose.ui.text.TextRange(range.first.coerceIn(0, length), range.second.coerceIn(0, length)) }
            }
            active.historyIndex = edit.field.coerceIn(active.historyFields.indices)
            edit.reasoningSelection?.let { range ->
                active.editingReasoning?.edit {
                    selection = androidx.compose.ui.text.TextRange(range.first.coerceIn(0, length), range.second.coerceIn(0, length))
                }
            }
        }
    }

    private val branches = mutableStateMapOf(owner.branch.orEmpty() to Branch())
    private val branch get() = branches.getValue(owner.branch.orEmpty())
    private var held by mutableStateOf<HeldEdit?>(null)
    private val heldEdit get() = held?.takeIf { branches[it.branch]?.active?.isEditing() == true }
    val pausedEdit get() = heldEdit?.paused == true
    val editBranch get() = heldEdit?.takeUnless { it.paused }?.branch ?: owner.branch.orEmpty()
    private val editing get() = branches.getValue(editBranch)
    val main get() = branch.main
    val ordinaryEdit get() = branch.ordinaryEdit
    val historyEdit get() = editing.history?.takeIf { it.input === activeInput }
    val activeInput get() = if (pausedEdit && heldEdit?.branch == owner.branch) main else editing.active

    // A remote selection changes the active timeline but must not replace a live editor.
    fun holdEdit() {
        if (heldEdit == null && activeInput.isEditing()) held = owner.branch?.let { HeldEdit(it) }
    }

    fun pauseEdit() {
        held = HeldEdit(editBranch, paused = true)
    }

    fun resumeEdit() {
        held = heldEdit?.copy(paused = false)
    }

    var displayed: Conversation? = null
    private var movedAnchor: Pair<String, String>? = null

    fun savePosition(key: String, index: Int, position: Position) {
        val target = movedAnchor?.takeIf { it.first == key }?.second ?: key
        if (position.atBottom) {
            anchors.remove(target)
            positions[target] = position
        } else {
            anchors[target] = index to position.offset
            positions[target] = position
        }
    }

    private fun persistedPositions(): Map<String, Position> =
        positions.filterNot { (key, value) -> key == "main/" && value.atBottom }

    private fun moveBranch(previous: String, next: String) {
        if (previous == next || next in branches) return
        val source = branches.remove(previous) ?: return
        branches[next] = source
        if (held?.branch == previous) held = held?.copy(branch = next)
        movedAnchor = "main/$previous" to "main/$next"
        anchors.remove("main/$previous")?.let { anchors["main/$next"] = it }
        positions.remove("main/$previous")?.let { positions["main/$next"] = it }
    }

    fun select(chat: Conversation) {
        val next = chat.draftOwner
        if (next == owner) return
        nextHistory = null
        movedAnchor = null
        // A new fork adds the old selection to the path key, even for version zero.
        displayed?.takeIf { it.draftOwner == owner && it.replyAnchorIds != chat.replyAnchorIds }?.let { previous ->
            val original = previous.copy(replyAnchorIds = previous.replyAnchorIds + chat.replyAnchorIds)
            moveBranch(previous.replyPathKey, original.replyPathKey)
        }
        // Earlier versions stored one unbound draft. Adopt it once on the restored
        // selection, or on the recorded message version when an edit identifies it.
        if (owner.branch == null) {
            val legacy = branch
            val message = legacy.active.editingMessage
            val edited = message?.let(chat::getMessageNodeByMessageId)
            val key = if (edited != null && edited.currentMessage.id != message) {
                chat.copy(messageNodes = chat.messageNodes.map { node ->
                    if (node.id == edited.id) node.copy(selectIndex = node.messages.indexOfFirst { it.id == message }) else node
                }).replyPathKey
            } else chat.replyPathKey
            if (key.isNotEmpty()) {
                branches.remove("")
                branches[key] = legacy
            }
        }
        val path = chat.replyPathKey
        // Adopt a pre-fork draft only when its original selection is visible again.
        if (path != chat.selectedBranch) moveBranch(chat.selectedBranch, path)
        branches.getOrPut(path) { Branch() }
        if (heldEdit?.branch == path) held = null
        owner = next
    }

    // A successful local edit appends one version and selects it. This is the one
    // branch change that should return the unsent main draft to the composer.
    fun followEdit(before: Conversation, after: Conversation, message: Uuid, expectedCurrent: Uuid = message) {
        if (before.draftOwner != owner || after.draftOwner.chat != owner.chat ||
            before.replyPathKey == after.replyPathKey || branches[after.replyPathKey]?.snapshot != null
        ) return
        val node = before.getMessageNodeByMessageId(message) ?: return
        val updated = after.getMessageNodeByMessageId(message) ?: return
        if (node.currentMessage.id != expectedCurrent || updated.id != node.id || updated.selectIndex != node.messages.size ||
            updated.messages.size != node.messages.size + 1 ||
            updated.messages.dropLast(1).map { it.id } != node.messages.map { it.id }
        ) return
        val expected = before.copy(messageNodes = before.messageNodes.map { if (it.id == node.id) updated else it })
        if (expected.replyPathKey != after.replyPathKey) return
        nextHistory = null
        branches[after.replyPathKey] = branches.remove(editBranch)!!
        held = null
        owner = after.draftOwner
    }

    fun editHistory(edit: HistoryEdit) {
        check(historyEdit == null)
        branch.editor = edit
    }

    val withdrawn = mutableStateMapOf<Uuid, ChatInputState.Draft>()

    fun attachmentUrls() = pending.flatMap { it.input.attachments.localFileUrls() } +
        withdrawn.values.flatMap { it.attachments.localFileUrls() } + branches.values.flatMap {
            it.main.draftAttachmentFileUrls() + it.ordinaryEdit.draftAttachmentFileUrls() +
                it.history?.input?.draftAttachmentFileUrls().orEmpty()
        } + companions.values.flatMap { it.draftAttachmentFileUrls() } + material.input.draftAttachmentFileUrls()

    val material = CompanionMaterialDraft(scope)
    private val companions = mutableStateMapOf<String, ChatInputState>()
    val anchors = mutableStateMapOf<String, Pair<Int, Int>>()
    var owners = 0
    var blank: Conversation? = null

    fun companion(mode: CollaborationMode, specialistId: String?) =
        companions.getOrPut("$mode/$specialistId") { ChatInputState() }

    fun snapshot(blank: Conversation?): Saved? {
        val active = branch.snapshot
        val others = branches.mapNotNull { (key, state) ->
            if (key == owner.branch.orEmpty()) null else state.snapshot?.let { key to it }
        }.toMap()
        val chats = companions.mapNotNull { (key, value) -> value.draftValue()?.let { key to it } }.toMap()
        val direct = material.input.draftValue()
        val savedPositions = persistedPositions()
        if (active == null && others.isEmpty() && chats.isEmpty() && direct == null &&
            material.instructions.isBlank() && material.skipped.isEmpty() && withdrawn.isEmpty() &&
            pending.isEmpty() && nextHistory == null && pendingFork == null && deletions.isEmpty() && savedPositions.isEmpty()
        ) return null
        return Saved(owner, active?.input, blank, chats, direct, material.instructions, material.skipped,
            material.destination, active?.edit, anchors.toMap(), others, withdrawn.toMap(),
            blankGenericSubagentEnabled = blank?.subagents?.genericToolEnabled, heldEdit = heldEdit,
            pendingBindingSend = pending.toList(), nextHistory = nextHistory,
            pendingFork = pendingFork, deletions = deletions.toMap(), positions = savedPositions,
            pendingCancellations = pending.filter { it.cancelling || it.unconfirmed == Unconfirmed.CANCELLATION }
                .mapTo(mutableSetOf()) { it.id },
        )
    }

    fun restore(entry: Saved) {
        owner = entry.owner
        pendingFork = entry.pendingFork
        deletions.putAll(entry.deletions.filterValues { it.expires > System.currentTimeMillis() })
        positions.putAll(entry.positions)
        held = entry.heldEdit
        entry.otherBranches.forEach { (key, state) -> branches[key] = Branch().apply { restore(state) } }
        branches.getOrPut(owner.branch.orEmpty()) { Branch() }.restore(BranchDraft(entry.input, entry.edit))
        entry.companions.forEach { (key, input) -> companions[key] = ChatInputState().apply { restoreDraft(input) } }
        entry.material?.let(material.input::restoreDraft)
        material.instructions = entry.instructions
        material.skipped = entry.skipped
        material.destination = entry.recipient
        anchors.putAll(entry.anchors)
        withdrawn.putAll(entry.withdrawn)
        nextHistory = entry.nextHistory
    }

    fun hasContent(): Boolean = nextHistory != null || pending.isNotEmpty() || withdrawn.isNotEmpty() ||
        pendingFork != null || deletions.isNotEmpty() || persistedPositions().isNotEmpty() ||
        branches.values.any { it.snapshot != null || it.main.savingSketch } ||
        companions.values.any { it.draftValue() != null } || material.hasContent() || material.busy || material.pickingDocuments

    fun summary(): String = main.textContent.text.takeIf { it.isNotBlank() }?.take(64)?.toString()
        ?: companions.values.firstOrNull { it.textContent.text.isNotBlank() }?.textContent?.text?.take(64)?.toString()
        ?: pending.firstOrNull()?.input?.text?.take(64)
        ?: withdrawn.values.firstOrNull()?.text?.take(64)
        ?: material.instructions.take(64)
}

@Composable
internal fun EditRecovery(
    draft: ChatDraft,
    conversation: Conversation,
    onCopy: (String) -> Unit,
    onDelete: (me.rerere.ai.ui.UIMessage) -> Unit,
    saveVersion: (Uuid) -> Unit,
) {
    val input = draft.activeInput
    fun draftText() = input.historyFields.joinToString("\n") { it.text }
    val failure = input.editSaveError ?: draft.writeError?.let { stringResource(it) }
    if (failure != null) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(failure, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { onCopy(draftText()) }) { Text(stringResource(R.string.copy)) }
        }
    }
    if (draft.pausedEdit && !input.isEditing()) {
        TextButton(onClick = draft::resumeEdit) { Text(stringResource(R.string.agy_edit_resume)) }
    }
    val message = input.editingMessage ?: return
    val node = conversation.getMessageNodeByMessageId(message) ?: return
    val current = node.currentMessage
    val editor = draft.historyEdit
    if (editor != null && input.historyHasAttachments) {
        val original = node.messages.first { it.id == message }
        val attachments = remember(original) { original.parts.indices.filter { original.parts[it].agyFileUrl != null } }
        LazyRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            items(attachments, key = { it }) { index ->
                val onlyItem = attachments.size == 1 && original.parts.all {
                    it.agyFileUrl != null || it is UIMessagePart.Text && it.text.isBlank()
                } && input.historyFields.all { it.text.isBlank() } && message == current.id
                val removed = index in editor.removed
                val name = when (val part = original.parts[index]) {
                    is UIMessagePart.Document -> part.fileName
                    is UIMessagePart.Audio -> stringResource(R.string.audio)
                    is UIMessagePart.Video -> stringResource(R.string.video)
                    else -> stringResource(R.string.photo)
                }
                TextButton(enabled = !input.savingHistoryEdit, onClick = {
                    if (onlyItem) {
                        onDelete(original)
                        return@TextButton
                    }
                    editor.removed = if (removed) editor.removed - index else (editor.removed + index).sorted()
                    input.editSaveError = null
                }) {
                    val action = stringResource(when {
                        onlyItem && node.messages.size == 1 -> R.string.history_delete_message
                        onlyItem -> R.string.media_creation_page_delete_version
                        removed -> R.string.history_page_undo
                        else -> R.string.material_remove
                    })
                    Text("${index + 1} · $name", modifier = Modifier.widthIn(max = 152.dp),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(" · $action")
                }
            }
        }
    }
    val summary = draft.historyEdit?.originalSummary
    if (message == current.id && (summary == null || current.toRawText() == summary)) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.agy_edit_conflict), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { input.compareEdit = true }) { Text(stringResource(R.string.agy_edit_compare)) }
    }
    if (!input.compareEdit) return
    val mine = draftText()
    val other = current.agyBodyParts().joinToString("\n")
    val difference = remember(mine, other) {
        var index = 0
        while (index < mine.length && index < other.length && mine[index] == other[index]) index++
        index
    }
    AlertDialog(
        onDismissRequest = { input.compareEdit = false },
        title = { Text(stringResource(R.string.agy_edit_conflict)) },
        text = {
            Column {
                for ((label, text) in listOf(R.string.agy_edit_mine to mine, R.string.agy_edit_other to other)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        TextButton(onClick = { onCopy(text) }) { Text(stringResource(R.string.copy)) }
                    }
                    key(label, current.id, difference) {
                        val chunk = 128
                        val count = (text.length + chunk - 1) / chunk
                        val scroll = rememberLazyListState((difference / chunk).coerceAtMost((count - 1).coerceAtLeast(0)))
                        fun boundary(index: Int) = if (index in 1 until text.length && text[index].isLowSurrogate()) index - 1 else index
                        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 152.dp), state = scroll) {
                            items(count) { index ->
                                val start = boundary(index * chunk)
                                val end = boundary(minOf((index + 1) * chunk, text.length))
                                SelectionContainer { Text(text.substring(start, end), style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!current.isContextCheckpoint) TextButton(
                enabled = !input.savingHistoryEdit,
                onClick = {
                    input.compareEdit = false
                    saveVersion(current.id)
                },
            ) { Text(stringResource(R.string.agy_edit_new_version)) }
        },
        dismissButton = {
            TextButton(onClick = {
                input.compareEdit = false
                draft.pauseEdit()
            }) { Text(stringResource(R.string.agy_edit_keep_other)) }
        },
    )
}

@Composable
internal fun WithdrawnDrafts(draft: ChatDraft, save: () -> Unit) {
    if (draft.withdrawn.isEmpty()) return
    var open by remember(draft) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        Text(stringResource(R.string.tavern_recover_draft) + " · " + draft.withdrawn.size)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.tavern_recover_withdrawn)) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                items(draft.withdrawn.entries.toList(), key = { it.key.toString() }) { (id, previous) ->
                    Column(Modifier.padding(vertical = 6.dp)) {
                        if (previous.text.isNotEmpty()) SelectionContainer { Text(previous.text) }
                        if (previous.attachments.isNotEmpty()) {
                            val preview = remember(previous) { ChatInputState().apply { restoreDraft(previous) } }
                            MediaFileInputRow(preview, busy = true)
                        }
                        Row {
                            TextButton(onClick = {
                                draft.main.recoverWithdrawn(previous)
                                draft.withdrawn.remove(id)
                                save()
                                open = false
                            }) {
                                Text(stringResource(if (draft.main.draftValue() == null) R.string.tavern_recover_insert else R.string.tavern_recover_merge))
                            }
                            TextButton(onClick = { draft.withdrawn.remove(id); save() }) { Text(stringResource(R.string.chat_delete_draft)) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

internal class ChatDraftStore(
    private val files: FilesManager,
    private val repository: ConversationRepository,
    application: Application,
    internal val appScope: AppScope,
) : ViewModel() {
    private companion object {
        // A new Activity can open the same chat while the last one is still flushing its draft.
        val disk = Dispatchers.IO.limitedParallelism(1)
    }

    private val directory = application.noBackupFilesDir.resolve("chat-drafts")
    private val open = mutableStateMapOf<ChatDraft.Owner, ChatDraft>()
    private val kept = mutableStateMapOf<ChatDraft.Owner, ChatDraft>()
    private val role = mutableSetOf<ChatDraft.Owner>()
    var requestedAssistant: Pair<Uuid, Uuid>? = null

    private fun file(owner: ChatDraft.Owner): File =
        directory.resolve("${owner.id}/${owner.assistant}.${owner.generation}.json")

    private val restored = viewModelScope.async {
        val saved = withContext(disk) {
            directory.listFiles().orEmpty().flatMap { chat ->
                chat.listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull { source ->
                    try {
                        val bytes = AtomicFile(source).readFully()
                        JsonInstant.decodeFromString<ChatDraft.Saved>(bytes.decodeToString())
                            .takeIf { file(it.owner) == source }
                    } catch (e: Exception) {
                        Log.w("ChatDraft", "Could not read a draft: ${e.javaClass.simpleName}")
                        null
                    }
                }
            }
        }
        if (saved.isEmpty()) return@async
        val rows = repository.getActiveConversationSummaries(saved.map { it.owner.id.toString() })
        for (entry in saved) {
            val key = entry.owner.chat
            val row = rows[key.id.toString()]
            if (row == null && (entry.blank == null || repository.isSoftDeleted(key.id))) continue
            if (row != null && row.generation != key.generation) continue
            if (key in open || key in kept) continue
            kept[key] = ChatDraft(viewModelScope, key).apply {
                restore(entry)
                // Only the service queue can resume after process death. Unaccepted clicks become editable drafts.
                for (send in entry.pendingBindingSend) {
                    val cancellation = send.id in entry.pendingCancellations
                    try {
                        val phase = repository.sendPhase(key.id, send.id)
                        when {
                            phase == null || phase == "CANCELLED" -> recover(send)
                            !cancellation || phase in setOf("WRITING", "APPLIED", "UNCONFIRMED") -> Unit
                            else -> {
                                send.submitting = true
                                send.unconfirmed = Unconfirmed.CANCELLATION
                                pending += send
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        send.submitting = true
                        send.unconfirmed = if (cancellation) Unconfirmed.CANCELLATION else Unconfirmed.SUBMISSION
                        pending += send
                    }
                }
                if (row == null) blank = entry.blank?.copy(
                    newConversation = true, generation = key.generation,
                    subagents = SubagentPolicy(genericToolEnabled = entry.blankGenericSubagentEnabled),
                )
                this.saved = entry
            }
        }
    }

    init {
        viewModelScope.launch {
            repository.deletedConversationIds.collect { id ->
                (open.values + kept.values).filter { it.owner.id == id }.forEach { draft ->
                    draft.deleted = true
                    draft.pending.forEach { it.historyDecision?.complete(null) }
                }
                kept.keys.removeAll { it.id == id }
                role.removeAll { it.id == id }
                appScope.launch(disk) { WorkspaceSafeDelete.deleteTreeNoFollow(directory.resolve(id.toString())) }
            }
        }
        viewModelScope.launch {
            files.maintainDraftLeases {
                (open.values + kept.values).flatMap(ChatDraft::attachmentUrls).distinct()
            }
        }
    }

    suspend fun prepare(id: Uuid): Conversation? {
        restored.await()
        return unsent(id)
    }

    fun unsent(id: Uuid): Conversation? = kept.values.firstNotNullOfOrNull { it.blank?.takeIf { chat -> chat.id == id } }

    fun acquire(chat: Conversation): ChatDraft {
        val key = chat.draftOwner.chat
        return open.getOrPut(key) { kept.remove(key) ?: ChatDraft(viewModelScope, chat.draftOwner) }.also { draft ->
            draft.owners++
            draft.blank = null
            if (draft.owner != chat.draftOwner) draft.holdEdit()
            select(chat, draft)
        }
    }

    fun select(chat: Conversation, draft: ChatDraft) {
        draft.select(chat)
        draft.main.onDraftCleared = { save(chat, draft) }
    }

    fun release(chat: Conversation, draft: ChatDraft, companion: Boolean) {
        val key = draft.owner.chat
        if (--draft.owners > 0) return
        open.remove(key)
        draft.displayed = null
        if (draft.deleted || key.generation != chat.generation) return
        save(chat, draft)
        if (companion) role.add(key) else role.remove(key)
        if (!draft.hasContent()) return
        draft.blank = chat.takeIf { it.newConversation && it.revision == 0L && it.draftOwner.chat == key }
        draft.material.documentRequest = null
        draft.material.addition = null
        draft.material.prepared = null
        kept[key] = draft
    }

    fun save(chat: Conversation, draft: ChatDraft): Deferred<Boolean>? {
        if (draft.main.isEditing() || draft.owner.generation != chat.generation || chat.deletedAt != null || draft.deleted) return null
        val owner = draft.owner
        if (draft.owners == 0 && kept[owner.chat] === draft) {
            if (!draft.hasContent()) kept.remove(owner.chat)
            else if (!chat.newConversation || chat.revision > 0) draft.blank = null
        }
        val blank = chat.takeIf { it.newConversation && it.revision == 0L && it.draftOwner == owner }
        return persistSnapshot(draft, blank)
    }

    private fun persistSnapshot(draft: ChatDraft, blank: Conversation? = null): Deferred<Boolean>? {
        val owner = draft.owner
        val next = draft.snapshot(blank)
        if (draft.saved == next) return draft.saving
        val previous = draft.saved
        draft.saved = next
        return appScope.async(disk) {
            val target = AtomicFile(file(owner))
            try {
                if (next == null) {
                    target.delete()
                    target.baseFile.parentFile?.delete()
                } else {
                    val bytes = JsonInstant.encodeToString(next).encodeToByteArray()
                    val output = target.startWrite()
                    try {
                        output.write(bytes)
                        target.finishWrite(output)
                    } catch (e: Exception) {
                        target.failWrite(output)
                        throw e
                    }
                }
                withContext(Dispatchers.Main.immediate) {
                    if (draft.saved === next) draft.writeError = null
                }
                true
            } catch (e: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    if (draft.saved === next) {
                        draft.saved = previous
                        draft.writeError = if (generateSequence<Throwable>(e) { it.cause }.any {
                            it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC ||
                                it.message?.contains("ENOSPC") == true
                        }) R.string.agy_edit_full else R.string.agy_edit_draft_failed
                    }
                }
                Log.w("ChatDraft", "Could not save a draft: ${e.javaClass.simpleName}")
                false
            }
        }.also { draft.saving = it }
    }

    fun showingCompanion(chat: Conversation) = chat.draftOwner.chat in role

    data class UnsentDraft(
        val owner: ChatDraft.Owner,
        val summary: String,
        val hasAttachments: Boolean,
    )

    private val discardingOwners = mutableSetOf<ChatDraft.Owner>()

    fun unsentAll(): List<UnsentDraft> = kept.mapNotNull { (key, draft) ->
        val blank = draft.blank ?: return@mapNotNull null
        if (blank.id != key.id || blank.assistantId != key.assistant || !blank.newConversation || blank.revision != 0L) {
            return@mapNotNull null
        }
        UnsentDraft(
            owner = key,
            summary = draft.summary(),
            hasAttachments = draft.attachmentUrls().isNotEmpty(),
        )
    }

    fun unsentFor(assistantId: Uuid): List<Pair<Uuid, String>> = unsentAll().mapNotNull { entry ->
        if (entry.owner.assistant != assistantId) null else entry.owner.id to entry.summary
    }

    suspend fun discardUnsent(owner: ChatDraft.Owner): Boolean {
        restored.await()
        val key = owner.chat
        val candidate = withContext(Dispatchers.Main.immediate) {
            if (key in discardingOwners) return@withContext null
            if (open.keys.any { it.id == key.id }) return@withContext null
            val draft = kept[key] ?: return@withContext null
            val blank = draft.blank ?: return@withContext null
            if (blank.id != key.id || blank.assistantId != key.assistant || !blank.newConversation || blank.revision != 0L) {
                return@withContext null
            }
            if (draft.pending.isNotEmpty() || draft.submissionTail?.isActive == true) return@withContext null
            discardingOwners.add(key)
            draft
        } ?: return false
        try {
            candidate.saving?.join()
            val stillEligible = withContext(Dispatchers.Main.immediate) {
                kept[key] === candidate &&
                    open.keys.none { it.id == key.id } &&
                    candidate.blank?.let { it.id == key.id && it.assistantId == key.assistant && it.newConversation && it.revision == 0L } == true &&
                    candidate.pending.isEmpty() &&
                    candidate.submissionTail?.isActive != true
            }
            if (!stillEligible || repository.existsConversationById(key.id)) return false
            val deleted = withContext(disk) {
                try {
                    val target = file(key)
                    if (target.exists() && !target.delete()) return@withContext false
                    target.parentFile?.let { dir ->
                        if (dir.isDirectory && dir.listFiles().isNullOrEmpty()) dir.delete()
                    }
                    true
                } catch (e: Exception) {
                    Log.w("ChatDraft", "Could not delete unsent draft: ${e.javaClass.simpleName}")
                    false
                }
            }
            if (!deleted) return false
            return withContext(Dispatchers.Main.immediate) {
                val reopened = open[key]
                if (reopened != null) {
                    persistSnapshot(reopened, reopened.blank)
                    return@withContext false
                }
                if (kept[key] !== candidate || candidate.pending.isNotEmpty() || candidate.submissionTail?.isActive == true) {
                    return@withContext false
                }
                kept.remove(key)
                role.remove(key)
                candidate.blank = null
                candidate.saved = null
                true
            }
        } finally {
            withContext(Dispatchers.Main.immediate) {
                discardingOwners.remove(key)
            }
        }
    }

    suspend fun insertIntoMainDraft(conversationId: Uuid, text: String): Boolean {
        if (text.isEmpty()) return false
        restored.await()
        if (repository.isSoftDeleted(conversationId)) return false
        val summary = repository.getActiveConversationSummaries(listOf(conversationId.toString()))[conversationId.toString()]
            ?: return false
        val assistantId = Uuid.parseOrNull(summary.assistantId) ?: return false
        return withContext(Dispatchers.Main.immediate) {
            val active = open.entries.firstOrNull { it.key.id == conversationId }?.value
                ?.takeUnless { it.deleted || it.owner.generation != summary.generation }
            if (active != null) {
                if (active.main.isEditing()) return@withContext false
                val ok = active.main.insertIntoDraftAtCursor(text)
                if (ok) persistSnapshot(active)
                return@withContext ok
            }
            val key = ChatDraft.Owner(conversationId, assistantId, summary.generation)
            val target = kept.getOrPut(key) { ChatDraft(viewModelScope, key) }
            if (target.deleted || target.main.isEditing()) return@withContext false
            val ok = target.main.insertIntoDraftAtCursor(text)
            if (ok) persistSnapshot(target, target.blank)
            ok
        }
    }

    suspend fun undoMainDraftInsert(conversationId: Uuid): Boolean {
        restored.await()
        return withContext(Dispatchers.Main.immediate) {
            val target = open.entries.firstOrNull { it.key.id == conversationId }?.value
                ?: kept.entries.firstOrNull { it.key.id == conversationId }?.value
                ?: return@withContext false
            if (target.deleted || target.main.isEditing()) return@withContext false
            val ok = target.main.undoLastDraftInsert()
            if (ok) persistSnapshot(target, target.blank)
            ok
        }
    }
}

@Composable
internal fun UnsentChatRows(vm: ChatVM, assistantId: Uuid, onOpen: (Uuid) -> Unit) {
    val drafts = vm.drafts.unsentFor(assistantId)
    if (drafts.isEmpty()) return
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 94.dp)) {
        items(drafts, key = { it.first.toString() }) { (id, title) ->
            Text(
                text = stringResource(R.string.ctx_draft) + " · " + title.ifBlank { stringResource(R.string.favorite_page_untitled_conversation) },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clickable { onOpen(id) }.padding(12.dp),
            )
        }
    }
}

internal typealias ChatNoteReceiver = suspend (NotePaste, () -> Boolean) -> Boolean

@Composable
internal fun BindChatDraft(
    vm: ChatVM,
    conversation: Conversation,
    companion: Boolean,
    activeInput: ChatInputState,
    recipient: MaterialRecipient?,
    title: String,
    sending: Boolean,
): ChatNoteReceiver {
    val activity = LocalContext.current as? RouteActivity
    val host = LocalTablet.current
    val id = conversation.id
    val active = host == null || host.activeChatId == id
    val material = vm.materialDraft
    val asr = LocalASRState.current.state
    val recording by remember(asr) { asr.map { it.isRecording }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = asr.value.isRecording)
    val voice by remember(vm) { vm.voiceSession.state.map { it.isActive }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(initialValue = vm.voiceSession.state.value.isActive)
    val polish by vm.promptPolisher.state.collectAsStateWithLifecycle()
    val busy = sending || material.busy || material.pickingDocuments || material.input.savingSketch || vm.inputState.savingSketch ||
        recording || voice || polish is PromptPolishState.Running
    val blocked by rememberUpdatedState(busy)
    val ready = vm.inputState.importedArguments != null && (!companion || recipient != null)
    val role = remember(active, activeInput, conversation.draftOwner, recipient?.key, ready) { Any() }
    val mounted = remember(role) { mutableStateOf(true) }
    DisposableEffect(role) { onDispose { mounted.value = false } }
    val inMaterial = material.visible
    val destination = material.destination?.key
    fun available(): Boolean = mounted.value && active && ready && !blocked &&
        (host == null || host.activeChatId == id && !host.leaving) &&
        vm.conversation.value.let { it.draftOwner == conversation.draftOwner && it.deletedAt == null }
    val receiver: ChatNoteReceiver = remember(role, inMaterial, destination) {
        receive@{ paste, current ->
            if (!available() || !current() || material.visible != inMaterial || material.pickingDocuments) {
                return@receive false
            }
            if (inMaterial) {
                if (destination == null || recipient?.key != destination || material.destination?.key != destination ||
                    material.addition != null
                ) return@receive false
                when (paste) {
                    is NotePaste.Text -> material.input.appendText(paste.text)
                    is NotePaste.Files -> material.input.addFiles(paste.documents)
                }
                material.problem = null
                true
            } else when (paste) {
                is NotePaste.Text -> {
                    activeInput.insertTextAtSelection(paste.text)
                    true
                }
                is NotePaste.Files -> if (companion) {
                    material.pasteNotes(recipient, paste) { available() && current() }
                } else {
                    activeInput.addFiles(paste.documents)
                    true
                }
            }
        }
    }
    if (active && ready && activity != null && (host == null || host.chatVisible)) {
        DisposableEffect(activity, receiver) {
            activity.noteInputs[id] = receiver
            onDispose { activity.noteInputs.remove(id, receiver) }
        }
    }
    if (host != null && active) {
        val target = title.ifBlank { stringResource(R.string.collab_main) }
        SideEffect {
            host.chatBusy = busy
            host.recipientName = if (inMaterial) material.destination?.title.orEmpty() else target
        }
        val cli = conversation.cliSession != null
        DisposableEffect(host, receiver, cli) {
            val paste: suspend (NotePaste) -> Boolean = { receiver(it) { host.activeChatId == id } }
            host.pasteNote = paste
            host.quote = { text ->
                available() && !material.visible && activeInput.insertQuote(text, cli)
            }
            onDispose {
                if (host.pasteNote === paste) {
                    host.pasteNote = null
                    host.quote = null
                    host.chatBusy = false
                    host.recipientName = ""
                }
            }
        }
    }
    return receiver
}
