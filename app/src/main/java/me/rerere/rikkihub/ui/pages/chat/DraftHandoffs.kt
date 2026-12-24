package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.placeCursorAtEnd
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.decodeFromJsonElement
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.DraftHandoff
import me.rerere.rikkihub.data.repository.DraftHandoffStore
import me.rerere.rikkihub.data.repository.DraftHandoffStore.Target
import me.rerere.rikkihub.service.DRAFT_QUOTE_PREFIX
import me.rerere.rikkihub.service.agyFileUrl
import me.rerere.rikkihub.ui.components.ai.MediaFileInputRow
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.hooks.DraftInsertUndo
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.WebServerManager
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** 把正在写的内容或正在改的旧消息整理成一份草稿。改过思考的编辑网页接不了，返回 null。 */
private fun ChatDraft.toHandoff(chat: Conversation): DraftHandoff? {
    val input = activeInput
    val message = input.editingMessage
    if (message == null) {
        val parts = input.getContents()
        val text = parts.firstOrNull() as? UIMessagePart.Text
        val quotes = text?.metadata?.get(UIMessage.StoppedQuote.KEY)
            ?.let { JsonInstant.decodeFromJsonElement<List<UIMessage.StoppedQuote>>(it) }
        return DraftHandoff(text?.text.orEmpty(), quotes.orEmpty(), parts.filter { it !is UIMessagePart.Text })
    }
    val original = chat.getMessageNodeByMessageId(message)?.messages?.find { it.id == message }?.parts.orEmpty()
    val reasoning = input.editingReasoning?.text?.toString()
    if (reasoning != null && original.none { it is UIMessagePart.Reasoning && it.reasoning == reasoning }) return null
    val texts = input.historyFields.map { it.text.toString() }
    val urls = original.mapNotNull { it.agyFileUrl }.toSet()
    val history = historyEdit
    val kept = when {
        history == null -> input.messageContent.mapNotNull { it.agyFileUrl }.filter { it in urls }
        input.historyHasAttachments -> original.filterIndexed { index, _ -> index !in history.removed }.mapNotNull { it.agyFileUrl }
        else -> null
    }
    return DraftHandoff(
        text = texts.joinToString("\n\n"),
        attachments = input.messageContent.filter { it.agyFileUrl !in urls },
        edit = DraftHandoff.Edit(message, texts, kept),
    )
}

/** 接在输入框末尾，可以撤销。[replace] 时原来那份收进「找回上一稿」。 */
private fun ChatDraft.receive(handoff: DraftHandoff, replace: Boolean) {
    if (replace) main.draftValue()?.let {
        withdrawn[Uuid.random()] = it
        main.clearInput()
        main.notes = emptyList()
    }
    val length = handoff.text.length
    main.textContent.edit { placeCursorAtEnd() }
    main.recoverWithdrawn(
        ChatInputState.Draft(
            text = handoff.text,
            selectionStart = length,
            selectionEnd = length,
            quoted = DRAFT_QUOTE_PREFIX in handoff.text,
            attachments = handoff.attachments,
            targets = emptyMap(),
            insertUndos = if (length == 0) emptyList() else listOf(DraftInsertUndo("", 0, 0, listOf(0 to length), handoff.quotes)),
        ),
    )
}

/** 打开那条旧消息接着改。打不开时返回 false。 */
private fun ChatVM.continueEdit(handoff: DraftHandoff): Boolean {
    val edit = handoff.edit ?: return false
    val message = conversation.value.getMessageNodeByMessageId(edit.message)?.currentMessage ?: return false
    if (message.id != edit.message || draft.activeInput.isEditing() || draft.pausedEdit) return false
    startMessageEdit(message)
    val input = draft.activeInput
    if (input.editingMessage != edit.message) return false
    // 网页只改最后一段，从末尾对齐
    val texts = edit.texts.takeLast(input.historyFields.size)
    input.historyFields.takeLast(texts.size).zip(texts) { field, text -> field.setTextAndPlaceCursorAtEnd(text) }
    val history = draft.historyEdit
    if (history == null) {
        input.messageContent = input.messageContent.filter { edit.kept == null || it.agyFileUrl in edit.kept } + handoff.attachments
    } else if (edit.kept != null) {
        history.removed = message.parts.indices.filter { index -> message.parts[index].agyFileUrl.let { it != null && it !in edit.kept } }
    }
    return true
}

/** 「传草稿到网页」。没有内容，或者对话还没保存、网页打不开它时为 null。 */
@Composable
internal fun rememberSendDraftToWeb(vm: ChatVM, draft: ChatDraft, conversation: Conversation): (() -> Unit)? {
    val store = koinInject<DraftHandoffStore>()
    val web = koinInject<WebServerManager>()
    val toaster = LocalToaster.current
    val navigator = LocalNavController.current
    val context = LocalContext.current
    if (conversation.newConversation && conversation.revision == 0L || draft.activeInput.isEmpty()) return null
    return {
        val handoff = draft.toHandoff(conversation)
        when {
            !web.state.value.isRunning -> toaster.show(
                context.getString(R.string.draft_handoff_web_off),
                type = ToastType.Info,
                duration = 8.seconds,
                action = ToastAction(context.getString(R.string.assistive_open_settings)) { navigator.navigate(Screen.SettingWeb) },
            )
            handoff == null -> toaster.show(context.getString(R.string.draft_handoff_reasoning), type = ToastType.Warning)
            else -> vm.drafts.appScope.launch(Dispatchers.Main.immediate) {
                try {
                    store.send(conversation.id, Target.WEB, handoff)
                    toaster.show(context.getString(R.string.draft_handoff_sent), type = ToastType.Success)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    toaster.show(context.getString(R.string.draft_handoff_failed), type = ToastType.Error)
                }
            }
        }
    }
}

/** 网页传来的草稿。输入框空着就直接接进来，不空时留一行等用户选。 */
@Composable
internal fun IncomingDrafts(vm: ChatVM, draft: ChatDraft, conversation: Conversation) {
    val store = koinInject<DraftHandoffStore>()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val incoming by remember(store, conversation.id) { store.pending(conversation.id, Target.PHONE) }
        .collectAsStateWithLifecycle(emptyList())
    val next = incoming.firstOrNull() ?: return
    val editing = draft.activeInput.isEditing() || draft.pausedEdit
    val editable = next.edit == null || conversation.getMessageNodeByMessageId(next.edit.message)?.currentMessage?.id == next.edit.message

    // 取走以后必须接完，不能跟着界面一起取消
    fun receive(replace: Boolean = false, edit: Boolean = false) = vm.drafts.appScope.launch(Dispatchers.Main.immediate) {
        val taken = store.take(conversation.id, next.id) ?: return@launch
        if (!edit || !vm.continueEdit(taken)) draft.receive(taken, replace)
        vm.drafts.save(vm.conversation.value, draft)
        toaster.show(context.getString(R.string.draft_handoff_received), type = ToastType.Success)
    }
    if (editable && !editing && draft.main.draftValue() == null) {
        LaunchedEffect(next.id) { receive(edit = next.edit != null) }
        return
    }

    var open by remember(next.id) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = Modifier.testTag("draft_handoff_waiting")) {
        Text(stringResource(R.string.draft_handoff_waiting))
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.draft_handoff_waiting)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val hint = when {
                    !editable -> R.string.draft_handoff_edit_gone
                    next.edit != null && editing -> R.string.history_edit_finish_first
                    next.edit != null -> R.string.draft_handoff_is_edit
                    else -> R.string.draft_handoff_choose
                }
                Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (next.text.isNotEmpty()) SelectionContainer(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    Text(next.text)
                }
                if (next.attachments.isNotEmpty()) {
                    val preview = remember(next) { ChatInputState().apply { messageContent = next.attachments } }
                    MediaFileInputRow(preview, busy = true)
                }
                FlowRow(Modifier.fillMaxWidth()) {
                    if (next.edit == null) {
                        TextButton(onClick = { receive() }) { Text(stringResource(R.string.draft_handoff_merge)) }
                        TextButton(onClick = { receive(replace = true) }) { Text(stringResource(R.string.draft_handoff_replace)) }
                    } else {
                        if (editable && !editing) TextButton(onClick = { receive(edit = true) }) { Text(stringResource(R.string.draft_handoff_edit)) }
                        TextButton(onClick = { receive() }) { Text(stringResource(R.string.draft_handoff_as_new)) }
                    }
                    TextButton(onClick = {
                        vm.drafts.appScope.launch(Dispatchers.Main.immediate) { store.discard(conversation.id, next.id) }
                    }) { Text(stringResource(R.string.chat_delete_draft)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.draft_handoff_later)) } },
    )
}
