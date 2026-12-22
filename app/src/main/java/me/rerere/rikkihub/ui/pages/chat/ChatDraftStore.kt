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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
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
import me.rerere.rikkihub.data.files.extractUploadRelativePath
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.localFileUrls
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceSafeDelete
import java.io.File
import kotlin.uuid.Uuid

internal suspend fun FilesManager.maintainDraftLeases(attachments: () -> List<String>) {
    val owner = "app:${Uuid.random()}"
    try {
        snapshotFlow(attachments).collectLatest { urls ->
            // Android may return a local attachment before its managed file row is committed.
            val paths = urls.mapNotNull(::extractUploadRelativePath).toSet()
            if (paths.isEmpty()) {
                attachmentLeases.releaseExcept(owner, emptySet())
                return@collectLatest
            }
            while (true) {
                attachmentLeases.withLeaseLock {
                    paths.forEach { attachmentLeases.renew(it, owner = owner) }
                    attachmentLeases.releaseExcept(owner, paths)
                }
                delay(3 * 60 * 1000L)
            }
        }
    } finally {
        attachmentLeases.releaseExcept(owner, emptySet())
    }
}

internal val Conversation.draftOwner get() = ChatDraft.Owner(id, assistantId, generation, selectedBranch)

internal class ChatDraft(scope: CoroutineScope, owner: Owner) {
    @Serializable
    data class Owner(val id: Uuid, val assistant: Uuid, val generation: Long, val branch: String? = null) {
        val chat get() = if (branch == null) this else copy(branch = null)
    }

    @Serializable
    data class BranchDraft(val input: ChatInputState.Draft?, val edit: Edit?)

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
    )

    @Serializable
    data class Edit(
        val message: Uuid, val parts: List<UIMessagePart>,
        val node: Uuid? = null, val session: String? = null, val summary: String? = null,
        val selections: List<Pair<Int, Int>> = emptyList(), val field: Int = 0,
        val reasoningSelection: Pair<Int, Int>? = null,
    )

    var saved: Saved? = null
    var saving: Job? = null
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
    ) {
        // Decoupled from acpSessionId: session changes must never invalidate an active edit draft.
        val sessionId: String? = null
        val input = ChatInputState(
            agyHistoryLabel = if (sessionId != null) R.string.history_edit_body else R.string.history_edit_local,
        ).apply {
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
                    editing.editingReasoning?.selection?.run { start to end })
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
    val main get() = branch.main
    val ordinaryEdit get() = branch.ordinaryEdit
    val historyEdit get() = branch.history
    val activeInput get() = branch.active

    fun select(chat: Conversation) {
        val next = chat.draftOwner
        if (next == owner) return
        // Earlier versions stored one unbound draft. Adopt it once on the restored
        // selection, or on the recorded message version when an edit identifies it.
        if (owner.branch == null) {
            val legacy = branch
            val message = legacy.active.editingMessage
            val edited = message?.let(chat::getMessageNodeByMessageId)
            val key = if (edited != null && edited.currentMessage.id != message) {
                chat.copy(messageNodes = chat.messageNodes.map { node ->
                    if (node.id == edited.id) node.copy(selectIndex = node.messages.indexOfFirst { it.id == message }) else node
                }).selectedBranch
            } else chat.selectedBranch
            if (key.isNotEmpty()) {
                branches.remove("")
                branches[key] = legacy
            }
        }
        branches.getOrPut(chat.selectedBranch) { Branch() }
        owner = next
    }

    // A successful local edit appends one version and selects it. This is the one
    // branch change that should return the unsent main draft to the composer.
    fun followEdit(before: Conversation, after: Conversation, message: Uuid) {
        if (before.draftOwner != owner || after.draftOwner.chat != owner.chat ||
            before.selectedBranch == after.selectedBranch || branches[after.selectedBranch]?.snapshot != null
        ) return
        val node = before.getMessageNodeByMessageId(message) ?: return
        val updated = after.getMessageNodeByMessageId(message) ?: return
        if (node.currentMessage.id != message || updated.id != node.id || updated.selectIndex != node.messages.size ||
            updated.messages.size != node.messages.size + 1 ||
            updated.messages.dropLast(1).map { it.id } != node.messages.map { it.id }
        ) return
        val expected = before.copy(messageNodes = before.messageNodes.map { if (it.id == node.id) updated else it })
        if (expected.selectedBranch != after.selectedBranch) return
        branches[after.selectedBranch] = branches.remove(before.selectedBranch)!!
        owner = after.draftOwner
    }

    fun editHistory(edit: HistoryEdit) {
        check(historyEdit == null)
        branch.editor = edit
    }

    val withdrawn = mutableStateMapOf<Uuid, ChatInputState.Draft>()

    fun attachmentUrls() = withdrawn.values.flatMap { it.attachments.localFileUrls() } + branches.values.flatMap {
        it.main.draftAttachmentFileUrls() + it.ordinaryEdit.draftAttachmentFileUrls() + it.history?.input?.draftAttachmentFileUrls().orEmpty()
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
        if (active == null && others.isEmpty() && chats.isEmpty() && direct == null &&
            material.instructions.isBlank() && material.skipped.isEmpty() && withdrawn.isEmpty()) return null
        return Saved(owner, active?.input, blank, chats, direct, material.instructions, material.skipped,
            material.destination, active?.edit, anchors.toMap(), others, withdrawn.toMap(),
            blankGenericSubagentEnabled = blank?.subagents?.genericToolEnabled)
    }

    fun restore(entry: Saved) {
        owner = entry.owner
        entry.otherBranches.forEach { (key, state) -> branches[key] = Branch().apply { restore(state) } }
        branches.getOrPut(owner.branch.orEmpty()) { Branch() }.restore(BranchDraft(entry.input, entry.edit))
        entry.companions.forEach { (key, input) -> companions[key] = ChatInputState().apply { restoreDraft(input) } }
        entry.material?.let(material.input::restoreDraft)
        material.instructions = entry.instructions
        material.skipped = entry.skipped
        material.destination = entry.recipient
        anchors.putAll(entry.anchors)
        withdrawn.putAll(entry.withdrawn)
    }

    fun hasContent(): Boolean = withdrawn.isNotEmpty() || branches.values.any { it.snapshot != null || it.main.savingSketch } ||
        companions.values.any { it.draftValue() != null } || material.hasContent() || material.busy || material.pickingDocuments

    fun summary(): String = main.textContent.text.takeIf { it.isNotBlank() }?.take(64)?.toString()
        ?: companions.values.firstOrNull { it.textContent.text.isNotBlank() }?.textContent?.text?.take(64)?.toString()
        ?: withdrawn.values.firstOrNull()?.text?.take(64)
        ?: material.instructions.take(64)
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
    repository: ConversationRepository,
    application: Application,
    private val appScope: AppScope,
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
                kept.keys.removeAll { it.id == id }
                role.removeAll { it.id == id }
                open.values.filter { it.owner.id == id }.forEach { it.deleted = true }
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

    fun save(chat: Conversation, draft: ChatDraft): Job? {
        if (draft.main.isEditing() || draft.owner.generation != chat.generation || chat.deletedAt != null || draft.deleted) return null
        val owner = draft.owner
        val blank = chat.takeIf { it.newConversation && it.revision == 0L && it.draftOwner == owner }
        val next = draft.snapshot(blank)
        if (draft.saved == next) return draft.saving
        val previous = draft.saved
        draft.saved = next
        return appScope.launch(disk) {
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
            } catch (e: Exception) {
                withContext(Dispatchers.Main.immediate) {
                    if (draft.saved === next) draft.saved = previous
                }
                Log.w("ChatDraft", "Could not save a draft: ${e.javaClass.simpleName}")
            }
        }.also { draft.saving = it }
    }

    fun showingCompanion(chat: Conversation) = chat.draftOwner.chat in role

    fun unsentFor(assistantId: Uuid): List<Pair<Uuid, String>> = kept.mapNotNull { (key, draft) ->
        if (key.assistant != assistantId || draft.blank == null) null else key.id to draft.summary()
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
