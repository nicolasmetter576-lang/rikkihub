package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.ui.context.LocalASRState
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.pages.notes.NotePaste
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.extractUploadRelativePath
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.ui.hooks.ChatInputState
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

internal val Conversation.draftOwner get() = ChatDraft.Owner(id, assistantId, generation)

internal class ChatDraft(scope: CoroutineScope, val owner: Owner) {
    data class Owner(val id: Uuid, val assistant: Uuid, val generation: Long)
    var deleted = false
    val main = ChatInputState()

    class HistoryEdit(
        val nodeId: Uuid, val sessionId: String?, messageId: Uuid, text: String,
        fragments: List<String> = emptyList(),
        val originalSummary: String? = null,
    ) {
        val input = ChatInputState(
            agyHistoryLabel = if (sessionId == null) R.string.history_edit_local else R.string.history_edit_body,
        ).apply {
            editingMessage = messageId
            if (fragments.size > 1) {
                historyFields = fragments.map { androidx.compose.foundation.text.input.TextFieldState(it) }
            } else setContents(listOf(UIMessagePart.Text(text)))
        }
    }

    private var editor by mutableStateOf<HistoryEdit?>(null)
    val historyEdit get() = editor?.takeIf { it.input.isEditing() }
    val activeInput get() = historyEdit?.input ?: main

    fun editHistory(edit: HistoryEdit) {
        check(historyEdit == null)
        editor = edit
    }

    val material = CompanionMaterialDraft(scope)
    private val companions = mutableMapOf<Pair<CollaborationMode, String?>, ChatInputState>()
    var stewardIndex = 0
    var stewardOffset = 0
    var owners = 0
    var blank: Conversation? = null

    fun companion(mode: CollaborationMode, specialistId: String?) =
        companions.getOrPut(mode to specialistId) { ChatInputState() }

    fun hasContent(): Boolean = historyEdit != null || main.isEditing() || main.textContent.text.isNotEmpty() ||
        main.messageContent.isNotEmpty() || companions.values.any { it.textContent.text.isNotEmpty() } ||
        material.hasContent() || material.busy || material.pickingDocuments

    fun summary(): String = main.textContent.text.takeIf { it.isNotBlank() }?.take(64)?.toString()
        ?: companions.values.firstOrNull { it.textContent.text.isNotBlank() }?.textContent?.text?.take(64)?.toString()
        ?: material.instructions.take(64)
}

// One per Activity. No ChatVM, Activity, saved-state Bundle, or live conversation subscription is retained here.
internal class ChatDraftStore(
    private val files: FilesManager,
    repository: ConversationRepository,
) : ViewModel() {
    private val open = mutableStateMapOf<ChatDraft.Owner, ChatDraft>()
    private val kept = mutableStateMapOf<ChatDraft.Owner, ChatDraft>()
    private val role = mutableSetOf<ChatDraft.Owner>()
    var retain = false
    var requestedAssistant: Pair<Uuid, Uuid>? = null

    init {
        viewModelScope.launch {
            repository.deletedConversationIds.collect { id ->
                kept.keys.removeAll { it.id == id }
                role.removeAll { it.id == id }
                open.values.filter { it.owner.id == id }.forEach { it.deleted = true }
            }
        }
        viewModelScope.launch {
            files.maintainDraftLeases {
                (open.values + kept.values).flatMap { draft ->
                    draft.main.draftAttachmentFileUrls() + draft.historyEdit?.input?.draftAttachmentFileUrls().orEmpty() +
                        draft.material.input.draftAttachmentFileUrls()
                }.distinct()
            }
        }
    }

    fun unsent(id: Uuid): Conversation? = kept.values.firstNotNullOfOrNull { it.blank?.takeIf { chat -> chat.id == id } }

    fun acquire(chat: Conversation): ChatDraft {
        val key = chat.draftOwner
        return open.getOrPut(key) { kept.remove(key) ?: ChatDraft(viewModelScope, key) }.also {
            it.owners++
            it.blank = null
        }
    }

    fun release(chat: Conversation, draft: ChatDraft, companion: Boolean) {
        val key = draft.owner
        if (--draft.owners > 0) return
        open.remove(key)
        if ((!retain && draft.historyEdit == null) || draft.deleted || key.generation != chat.generation) return
        if (companion) role.add(key) else role.remove(key)
        if (!draft.hasContent()) return
        draft.blank = chat.takeIf { it.newConversation && it.revision == 0L && it.draftOwner == key }
        draft.material.documentRequest = null
        draft.material.addition = null
        draft.material.prepared = null
        kept[key] = draft
    }

    fun showingCompanion(chat: Conversation) = chat.draftOwner in role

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
                text = stringResource(R.string.ctx_draft) + " · " + title.ifBlank { stringResource(R.string.chat_page_new_chat) },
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
    val assistant = conversation.assistantId
    val generation = conversation.generation
    val ready = vm.inputState.importedArguments != null && (!companion || recipient != null)
    val role = remember(active, activeInput, assistant, generation, recipient?.key, ready) { Any() }
    val mounted = remember(role) { mutableStateOf(true) }
    DisposableEffect(role) { onDispose { mounted.value = false } }
    val inMaterial = material.visible
    val destination = material.destination?.key
    fun available(): Boolean = mounted.value && active && ready && !blocked &&
        (host == null || host.activeChatId == id && !host.leaving) &&
        vm.conversation.value.let { it.assistantId == assistant && it.generation == generation && it.deletedAt == null }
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
