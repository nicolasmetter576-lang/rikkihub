@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)

package me.rerere.rikkihub.ui.pages.chat

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.vault.VaultEntry
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.vault.documentsByVersion
import me.rerere.rikkihub.ui.pages.vault.matchingFile
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.activity.compose.BackHandler
import me.rerere.rikkihub.ui.context.TabletState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.data.board.WorkAttempt
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkOperation
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.ui.components.message.tools.SubagentLogState
import me.rerere.rikkihub.ui.components.message.tools.SubagentTimelineItem
import me.rerere.rikkihub.ui.components.message.tools.readSubagentLogState
import me.rerere.rikkihub.ui.components.message.tools.subagentTimelineItems
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.ui.pages.vault.VaultCheck
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.SearchableText
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceMarkdownEditor
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.ui.pages.work.workChatTitle
import me.rerere.rikkihub.utils.toLocalDateTime
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import java.time.Instant
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorTypographySheet
import me.rerere.rikkihub.ui.pages.extensions.workspace.readingSample
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.TextFont
import androidx.compose.material3.IconButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.ui.unit.IntSize

@Composable
internal fun SaveWorkDialog(conversationId: String, text: String, onDismiss: () -> Unit) {
    val work = koinInject<ChatService>().work ?: return
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val vault = koinInject<WorkVault>()
    val nav = LocalNavController.current
    val state = vault.state.collectAsStateWithLifecycle().value
    var collect by rememberSaveable { mutableStateOf(true) }
    val default = stringResource(R.string.work_result)
    var label by rememberSaveable { mutableStateOf(text.lineSequence().firstOrNull { it.isNotBlank() }?.take(48) ?: default) }
    var busy by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<WorkVersion?>(null) }
    var pending by remember { mutableStateOf<VaultEntry?>(null) }
    val candidates = remember(label, state, collect) {
        val name = WorkVault.documentName(label.trim())
        state.entries.filter { !it.folder && collect && it.name == name && state.ancestors(it.parentId).none { p -> p.trashed } }
    }
    fun open(workId: String, file: String? = null) {
        nav.navigate(Screen.Work("vault", conversationId, if (file == null) "ledger" else "entry", file ?: workId))
    }
    fun save(target: VaultEntry?) {
        if (busy) return
        busy = true
        pending = target
        scope.launch {
            try {
                val version = saved ?: vault.saveChat(conversationId, label.trim(), text, target).also { saved = it }
                val file = if (collect) vault.collectDocument(version.id, state, target) else null
                val message = if (file == null) context.getString(R.string.vault_chat_saved)
                else context.getString(R.string.vault_added) + " · " + file.name
                toaster.show(message, ToastType.Success, action = ToastAction(context.getString(R.string.book_branch_open)) {
                    open(version.id, file?.id)
                })
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (saved == null) toaster.show(context.getString(R.string.work_error), ToastType.Error)
            } finally {
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.work_save)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val failed = saved
                if (collect) {
                    Hint(state.chatPath(stringResource(R.string.vault_legacy)))
                    if (state.chatFolder?.let { state.scopeAt(it.id).isNotEmpty() } == true) {
                        Hint(stringResource(R.string.vault_chat_shared), warning = true)
                    }
                }
                if (failed != null) {
                    if (!busy) {
                        Hint(stringResource(R.string.vault_collect_failed), warning = true)
                        TextButton(onClick = { onDismiss(); open(failed.id) }) { Text(stringResource(R.string.book_branch_open)) }
                        if (pending != null) {
                            TextButton(onClick = { save(null) }) { Text(stringResource(R.string.vault_save_copy)) }
                        }
                    }
                } else {
                    OutlinedTextField(
                        label = { Text(stringResource(R.string.work_rename)) }, value = label, singleLine = true,
                        onValueChange = { label = it }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    )
                    VaultCheck(stringResource(R.string.vault_collect), collect) { if (!busy) collect = it }
                    candidates.forEach { entry ->
                        Text(state.path(entry.id), style = MaterialTheme.typography.bodyMedium)
                        if (state.scopeAt(entry.id).isNotEmpty()) Hint(stringResource(R.string.vault_chat_shared), warning = true)
                        TextButton(enabled = !busy, onClick = { save(entry) }) {
                            Text(stringResource(if (entry.trashed) R.string.vault_restore_save else R.string.vault_save_version))
                        }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(enabled = label.isNotBlank() && !busy, onClick = { save(pending.takeIf { saved != null }) },
                modifier = Modifier.testTag("work_save")) {
                Text(stringResource(when {
                    saved != null -> R.string.book_lock_retry
                    candidates.isNotEmpty() -> R.string.vault_save_copy
                    else -> R.string.common_save
                }))
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

// Recovery snapshots also carry execution metadata. Only render the public text and tool names.
internal fun readableWorkHistory(raw: String, anchor: String?, user: String, assistant: String, tool: String): String = buildString {
    for (message in JsonInstant.decodeFromString<List<UIMessage>>(raw)) {
        val role = when (message.role) {
            // isSynthetic is transient. A USER container can also carry an internal delivery.
            MessageRole.USER -> if (message.id.toString() == anchor) user else continue
            MessageRole.ASSISTANT -> assistant
            MessageRole.TOOL, MessageRole.SYSTEM -> continue
        }
        for (part in message.parts) {
            when (part) {
                is UIMessagePart.Text -> {
                    appendLine(role)
                    appendLine(part.text)
                }
                is UIMessagePart.Tool -> appendLine("$tool · ${part.toolName}")
                is UIMessagePart.ServerTool -> appendLine("$tool · ${part.toolName}")
                else -> continue
            }
            appendLine()
        }
    }
}

@Composable
internal fun WorkDocument(
    work: WorkCoordinator,
    versionId: String,
    conversationId: String,
    tablet: TabletState? = null,
    digest: String? = null,
    onSource: ((String?) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val ledger = work.ledger
    val vault = koinInject<WorkVault>()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var version by remember(versionId) { mutableStateOf<WorkVersion?>(null) }
    var body by remember(versionId) { mutableStateOf<String?>(null) }
    var failed by remember(versionId) { mutableStateOf(false) }
    var query by remember(versionId) { mutableStateOf("") }
    var edit by remember(versionId) { mutableStateOf<TextFieldState?>(null) }
    var discard by remember { mutableStateOf(false) }
    var transfer by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val library = vault.state.collectAsStateWithLifecycle().value
    val index = remember(library) { library.documentsByVersion() }
    val observed = if (tablet == null) null else remember(ledger, versionId) {
        ledger.observeDocument(versionId)
    }.collectAsStateWithLifecycle(null).value
    val revoked = observed != null && observed.none {
        it.conversationId == conversationId && it.sha256 == digest && (it.kind != "VAULT" || it.matchingFile(index) != null)
    }
    if (revoked) SideEffect { onSource?.invoke(null) }
    LaunchedEffect(versionId) {
        try {
            val selected = checkNotNull(ledger.version(versionId))
            if (tablet != null) check(selected.kind in setOf("DOCUMENT", "VAULT") && selected.conversationId == conversationId && selected.sha256 == digest)
            version = selected
            body = if (selected.kind == "HISTORY") withContext(Dispatchers.Default) {
                val anchor = selected.taskId?.let { ledger.get(it) }?.takeIf { it.role == "main" }?.anchor
                readableWorkHistory(
                    ledger.text(versionId), anchor, context.getString(R.string.work_user),
                    context.getString(R.string.prompt_layout_role_assistant),
                    context.getString(R.string.chat_message_tool_call_title),
                ).ifBlank { context.getString(R.string.work_empty) }
            } else ledger.text(versionId)
            onSource?.invoke(selected.sha256)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    fun save(block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                if (tablet != null) {
                    val latest = checkNotNull(ledger.version(versionId))
                    check(!revoked && latest.conversationId == conversationId && latest.sha256 == digest)
                }
                block()
                toaster.show(context.getString(R.string.work_saved), ToastType.Success)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toaster.show(context.getString(R.string.work_error), ToastType.Error)
            } finally {
                busy = false
            }
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val selected = version
        if (uri != null && selected != null && selected.kind != "HISTORY") save {
            withContext(Dispatchers.IO) {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { ledger.copyTo(selected.id, it) }
            }
        }
    }
    fun back() {
        when {
            busy -> Unit
            transfer -> transfer = false
            edit != null -> if (edit?.text?.toString() == body) edit = null else discard = true
            else -> onDismiss()
        }
    }
    val panel: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 12.dp).testTag("work_document")) {
            val current = version
            val original = body
            val editor = edit
            var typographyOpen by remember(editor) { mutableStateOf(false) }
            var readingViewport by remember(editor) { mutableStateOf(IntSize.Zero) }
            if (typographyOpen && editor != null && !revoked) WorkspaceEditorTypographySheet(
                scene = ReadingScene.EDIT,
                sample = editor.readingSample(),
                viewport = if (tablet?.rightVisible == false) IntSize.Zero else readingViewport,
                onDismiss = { typographyOpen = false },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(current?.let { "${it.label} · v${it.version}" }.orEmpty(), Modifier.weight(1f),
                    maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.compactSheetTitle)
                if (editor != null && !revoked) IconButton(onClick = { typographyOpen = true }) {
                    Icon(HugeIcons.TextFont, contentDescription = stringResource(R.string.editor_typography_title))
                }
                TextButton(onClick = ::back, enabled = !busy) { Text(stringResource(R.string.back)) }
            }
            when {
                revoked -> {
                    Hint(stringResource(R.string.tablet_missing), warning = true)
                    if (editor != null && editor.text.toString() != original) {
                        TextButton(onClick = { context.writeClipboardText(editor.text.toString()) }) {
                            Text(stringResource(R.string.copy))
                        }
                        WorkspaceMarkdownEditor(editor, markdown = false, scene = ReadingScene.EDIT, modifier = Modifier.weight(1f), readOnly = true)
                    }
                }
                failed -> Hint(stringResource(R.string.work_error), warning = true)
                current == null || original == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                current.kind == "HISTORY" -> SearchableText(original, query, { query = it }, "work_history")
                transfer -> TransferDocument(work, stringResource(R.string.vault_version, current.version),
                    resolve = { checkNotNull(ledger.version(current.id)).also {
                        check(it.conversationId == current.conversationId && it.sha256 == current.sha256)
                    } },
                    onDone = { transfer = false },
                )
                editor != null -> {
                    val destination = current.matchingFile(index)?.first
                    val exposure = library.scopeAt(destination?.id)
                    val stale = destination != null && destination.version().workId != current.id
                    if (destination != null) {
                        Hint(library.path(destination.id))
                        if (stale) Hint(stringResource(R.string.work_conflict), warning = true)
                        if (exposure.isNotEmpty()) Hint(stringResource(R.string.vault_chat_shared), warning = true)
                    }
                    if (stale) TextButton(onClick = { context.writeClipboardText(editor.text.toString()) }) {
                        Text(stringResource(R.string.copy))
                    }
                    TextButton(enabled = !stale && !busy && editor.text.toString() != original, onClick = {
                        val next = editor.text.toString()
                        save {
                            val result = if (vault.ledger === ledger) vault.editDocument(current, next, library)
                            else ledger.save(current.conversationId, current.label, next, previousId = current.id, requireCurrent = true)
                            edit = null
                            if (tablet == null) {
                                version = result
                                body = next
                            } else {
                                tablet.session.visit(me.rerere.rikkihub.ui.context.MaterialPage.Document(
                                    result.id, result.conversationId, result.sha256,
                                ))
                            }
                        }
                    }, modifier = Modifier.testTag("work_save_version")) { Text(stringResource(R.string.vault_save_version)) }
                    WorkspaceMarkdownEditor(
                        editor, markdown = false, scene = ReadingScene.EDIT, modifier = Modifier.weight(1f),
                        readOnly = busy, onQuote = tablet?.boundQuote(), onViewport = { readingViewport = it },
                    )
                }
                else -> {
                    Hint(Instant.ofEpochMilli(current.createdAt).toLocalDateTime() + " · ${current.bytes} B")
                    SelectionContainer { Hint("SHA-256 · ${current.sha256}") }
                    FlowRow {
                        TextButton(onClick = { context.writeClipboardText(original) }) { Text(stringResource(R.string.copy)) }
                        TextButton(enabled = !busy, onClick = { exporter.launch("${current.label}-v${current.version}.txt") }) {
                            Text(stringResource(R.string.common_export))
                        }
                        if (current.matchingFile(index) == null) {
                            if (library.chatFolder?.let { library.scopeAt(it.id).isNotEmpty() } == true) {
                                Hint(stringResource(R.string.vault_chat_shared), warning = true)
                            }
                            TextButton(enabled = !busy, onClick = {
                                save { vault.collectDocument(current.id, library, source = ledger) }
                            }) {
                                Text(stringResource(R.string.vault_collect) + " · " + library.chatPath(stringResource(R.string.vault_legacy)))
                            }
                        }
                        if (current.kind == "DOCUMENT" || current.kind == "VAULT") {
                            TextButton(enabled = !busy, onClick = { edit = TextFieldState(original) }) { Text(stringResource(R.string.edit)) }
                            TextButton(enabled = !busy, onClick = { transfer = true }) { Text(stringResource(R.string.work_transfer)) }
                        } else {
                            TextButton(enabled = !busy, onClick = {
                                save {
                                    version = ledger.save(conversationId, current.label.ifBlank { context.getString(R.string.work_result) }, original)
                                }
                            }) { Text(stringResource(R.string.work_save)) }
                        }
                    }
                    SearchableText(original, query, { query = it }, "work_document",
                        onQuote = tablet?.boundQuote(), scene = ReadingScene.PREVIEW)
                }
            }
        }
    }
    if (tablet == null) {
        ModalBottomSheet(
            modifier = Modifier.semantics { testTagsAsResourceId = true },
            onDismissRequest = ::back,
            sheetGesturesEnabled = false,
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        ) {
            panel()
        }
    } else {
        BackHandler(tablet.rightBack && (busy || edit != null || transfer), onBack = ::back)
        DisposableEffect(tablet) {
            tablet.validateLeave = {
                if (edit != null && edit?.text?.toString() != body) discard = true
                !busy && !discard
            }
            onDispose { tablet.validateLeave = null }
        }
        panel()
    }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.work_unsaved)) },
        confirmButton = { TextButton(onClick = { edit = null; discard = false }) { Text(stringResource(R.string.common_confirm)) } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun ColumnScope.TransferDocument(
    work: WorkCoordinator,
    version: String,
    resolve: (suspend () -> WorkVersion)? = null,
    redirect: WorkTask? = null,
    file: VaultEntry? = null,
    open: ((Screen.Work) -> Unit)? = null,
    onDone: () -> Unit,
) {
    val settings = LocalSettings.current
    val repository = koinInject<ConversationRepository>()
    val chatService = koinInject<ChatService>()
    val vault = koinInject<WorkVault>()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val assistants = settings.assistants.filter { it.enabled }
    var assistant by remember { mutableStateOf(assistants.find { it.id == settings.assistantId }?.id ?: assistants.firstOrNull()?.id) }
    val selectedAssistant = assistant ?: return Hint(stringResource(R.string.work_empty))
    val chats by remember(assistant) { repository.getConversationsOfAssistant(selectedAssistant) }.collectAsStateWithLifecycle(emptyList())
    var filter by rememberSaveable { mutableStateOf("") }
    var target by rememberSaveable(selectedAssistant.toString()) { mutableStateOf<String?>(null) }
    var recipientKey by rememberSaveable(selectedAssistant.toString()) { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var error by remember(target) { mutableStateOf<Int?>(null) }
    val id = target
    if (id == null) {
        if (assistants.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                for (choice in assistants) {
                    TextButton(onClick = { assistant = choice.id }, enabled = assistant != choice.id) {
                        Text(choice.name.ifBlank { stringResource(assistantNameFallback(choice.id)) })
                    }
                }
            }
        }
        OutlinedTextField(value = filter, onValueChange = { filter = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.workspace_find_hint)) })
        LazyColumn(Modifier.fillMaxWidth().weight(1f).heightIn(min = 125.dp)) {
            item { TextButton(onClick = { target = "new" }) { Text(stringResource(R.string.work_new_chat)) } }
            items(chats.filter { context.workChatTitle(it.title, it.createAt).contains(filter, ignoreCase = true) }, key = { it.id.toString() }) { chat ->
                Text(context.workChatTitle(chat.title, chat.createAt),
                    Modifier.fillMaxWidth().clickable {
                        recipientKey = JsonInstant.encodeToString(WorkLedger.Recipient(chat))
                        target = chat.id.toString()
                    }.padding(vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        return
    }
    val fresh = id == "new"
    val chat = chats.find { it.id.toString() == id }
    val name = if (fresh) stringResource(R.string.work_new_chat) else chat?.let { context.workChatTitle(it.title, it.createAt) }.orEmpty()
    val mode by produceState<CollaborationMode?>(null, chat?.id, chat?.revision, settings) {
        value = if (chat == null) assistants.find { it.id == assistant }?.collaboration?.mode
        else chatService.boardSteward?.route(chat, settings)?.mode
    }
    val allowed by produceState(true, file, id) {
        value = fresh || file == null || vault.readable(id, file.id)
    }
    val anchors by produceState<Map<String, String>>(emptyMap(), id, chat?.revision, redirect?.id) {
        value = if (redirect != null && !fresh) work.anchors(id) else emptyMap()
    }
    var anchor by rememberSaveable(id, chat?.revision) { mutableStateOf<String?>(null) }
    var choosing by remember(id) { mutableStateOf(false) }
    val operation = rememberSaveable(id, anchor) { Uuid.random().toString() }
    val newId = rememberSaveable(id) { Uuid.random().toString() }
    fun send(companion: Boolean?) {
        if (sending) return
        sending = true
        error = null
        scope.launch {
            try {
                val doc = resolve?.invoke()
                val receiver = if (fresh) {
                    val next = Uuid.parse(newId)
                    chatService.materializeConversation(next, preferredAssistantId = selectedAssistant)
                    chatService.getConversationIfLoaded(next)
                } else chat
                check(receiver != null && receiver.assistantId == selectedAssistant)
                val recipient = WorkLedger.Recipient(receiver)
                val key = receiver.id.toString()
                val ok = when {
                    redirect != null -> work.redirect(redirect, key, recipient, companion == true, operation, anchor)
                    companion == null -> work.ledger.reference(key, checkNotNull(doc).id, recipient)
                    else -> work.transfer(checkNotNull(doc).id, key, recipient, companion, operation)
                }
                if (!ok) {
                    error = R.string.work_conflict
                    return@launch
                }
                val queued = companion != null
                val receipt = if (queued) context.getString(R.string.work_queued)
                    else context.getString(R.string.vault_link_saved, version, name)
                val action = open?.let { navigate ->
                    ToastAction(context.getString(if (queued) R.string.vault_progress else R.string.book_branch_open)) {
                        navigate(if (queued) Screen.Work("runs", key, "local") else Screen.Work("vault", key, "local"))
                    }
                }
                onDone()
                toaster.show(receipt, ToastType.Success, action = action)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.work_error
            } finally {
                sending = false
            }
        }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        TextButton(enabled = !sending, onClick = { target = null }) { Text(stringResource(R.string.vault_recipient)) }
        Text("$name · $version", style = MaterialTheme.typography.titleMedium)
        if (!fresh && (chat == null || JsonInstant.encodeToString(WorkLedger.Recipient(chat)) != recipientKey)) {
            Hint(stringResource(R.string.work_conflict), warning = true)
            return@Column
        }
        Hint(stringResource(R.string.work_transfer_note))
        if (anchors.size > 1) {
            val selected = anchor ?: anchors.keys.first()
            TextButton(enabled = !sending, onClick = { choosing = !choosing }) {
                Text(stringResource(R.string.work_anchor) + " · " + anchors[selected].orEmpty().ifBlank { selected.take(8) },
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (choosing) anchors.forEach { (key, text) ->
                TextButton(enabled = !sending, onClick = { anchor = key; choosing = false }) {
                    Text(text.ifBlank { key.take(8) }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (!allowed && open != null && file != null) {
            Hint(stringResource(R.string.vault_no_read))
            TextButton(enabled = !sending, onClick = { open(Screen.Work("vault", id, "permissions", file.id)) }) {
                Text(stringResource(R.string.vault_permissions))
            }
        }
        error?.let { Hint(stringResource(it), warning = true) }
        if (sending) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (redirect == null) TextButton(enabled = !sending, onClick = { send(null) }) { Text(stringResource(R.string.work_attach)) }
        TextButton(enabled = !sending, onClick = { send(false) }) { Text(stringResource(R.string.vault_send_main)) }
        if (mode != null && mode != CollaborationMode.SOLO) {
            TextButton(enabled = !sending, onClick = { send(true) }) { Text(stringResource(R.string.vault_send_companion)) }
        }
    }
}

@Composable
internal fun ConfirmChatRemoval(
    targets: List<me.rerere.rikkihub.data.model.Conversation>,
    alwaysConfirm: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Boolean) -> Unit,
) {
    val chatService = koinInject<ChatService>()
    val work = chatService.work
    val backgroundShellManager = koinInject<me.rerere.rikkihub.service.BackgroundShellManager>()
    val owners = remember(targets) { targets.mapTo(hashSetOf()) { it.id.toString() } }
    val activeBgCount = remember(targets, chatService) {
        targets.sumOf { chatService.activeBackgroundTaskCount(it.id) }
    }
    val hasUnconfirmedBg = remember(targets, backgroundShellManager) {
        targets.any { backgroundShellManager.hasUnconfirmedTasksForConversation(it.id) }
    }
    var hasDocuments by remember(targets) { mutableStateOf<Boolean?>(null) }
    var remove by remember(targets) { mutableStateOf(false) }
    LaunchedEffect(owners, work, activeBgCount, hasUnconfirmedBg) {
        val found = work?.ledger?.versions()?.any { it.conversationId in owners } == true
        if (!found && !alwaysConfirm && activeBgCount == 0 && !hasUnconfirmedBg) {
            onConfirm(false)
        } else {
            hasDocuments = found
        }
    }
    if (hasDocuments == null) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_page_delete)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.chat_batch_delete_confirm, targets.size))
                if (activeBgCount > 0) {
                    Text(
                        text = stringResource(R.string.background_tasks_confirm_delete_chat, activeBgCount),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (hasUnconfirmedBg) {
                    Text(
                        text = stringResource(R.string.background_shell_unconfirmed_exit_blocked, activeBgCount.coerceAtLeast(1)),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (hasDocuments == true) {
                    me.rerere.rikkihub.ui.components.ui.FormSwitch(stringResource(R.string.work_remove), remove) { remove = it }
                    if (remove) Hint(stringResource(R.string.work_remove_warning), true)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(remove) }, enabled = targets.isNotEmpty() && !hasUnconfirmedBg) {
                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

internal fun WorkAttempt.linkedRecords(operations: List<WorkOperation>): List<WorkOperation> = operations.filter {
    it.taskId == taskId && it.attempt == attempt && it.stage == WorkStage.PROCESSED &&
        (it.name == "CONTEXT" || it.name == "SUBAGENT_LOG") && Uuid.parseOrNull(it.scope) != null
}.distinctBy { it.name to it.scope }

private data class AttemptEntry(val kind: Int, val label: String, val body: String)

private val privateFields = listOf(
    "authorization", "api_key", "apikey", "api-key", "password", "bearer ", "access_token", "refresh_token",
    "credential", "secret", "signature", "rk_collaboration_grant", "rikkihub.work.", "internal_task_event",
    "_rk_", "__rk", "rikkihub://", "headers", "\"_meta\"", "\"metadata\"", "\"jsonrpc\"", "\"accepted\":",
)

private fun MutableList<AttemptEntry>.addVisible(kind: Int, label: String, content: String?) {
    if (content.isNullOrBlank() || privateFields.any { content.contains(it, true) || label.contains(it, true) }) return
    add(AttemptEntry(kind, label, content))
}

private suspend fun loadAttemptEntries(
    files: java.io.File,
    task: WorkTask,
    links: List<WorkOperation>,
): List<AttemptEntry> = withContext(Dispatchers.IO) {
    val chat = Uuid.parse(task.conversationId)
    val entries = mutableListOf<AttemptEntry>()
    for (link in links) {
        if (link.name == "SUBAGENT_LOG") {
            val state = readSubagentLogState(files, "/${FileFolders.SUBAGENT_RUNS}/${link.scope}.json")
            val log = (state as? SubagentLogState.Parsed)?.log?.takeIf { it.runId == link.scope } ?: continue
            for (item in subagentTimelineItems(log)) {
                when (item) {
                    is SubagentTimelineItem.AssistantText -> entries.addVisible(R.string.prompt_layout_role_assistant, "", item.text)
                    is SubagentTimelineItem.ToolCall -> {
                        entries.addVisible(R.string.ctx_call, item.name, item.input)
                        entries.addVisible(R.string.ctx_result, item.name, item.output)
                    }
                    is SubagentTimelineItem.Media, is SubagentTimelineItem.NoteBlock, is SubagentTimelineItem.ReasoningBlock -> Unit
                }
            }
            continue
        }
        val page = ContextJournal.page(chat, runId = link.scope)
        if (!page.preferences.enabled || page.preferences.optedOut) continue
        val role = when (task.role) {
            "subagent" -> "expert:${Uuid.NIL}"
            "board" -> "expert:${SubagentPresetRepository.boardMaintainerId}"
            else -> task.role
        }
        val record = page.records.singleOrNull { it.id == link.scope && it.role == role } ?: continue
        val policy = ContextJournal.policy(chat, record.role)
        var native = UIMessage.assistant("")
        val requests = mutableMapOf<String, String>()
        for (entry in record.entries) {
            if (entry.failed || entry.kind !in setOf("prompt", "message", "tool_input", "tool_result", "tool")) continue
            if (entry.title in policy.disabledTools) continue
            val text = ContextJournal.read(chat, entry.sequence) ?: continue
            if (CliPrompts.hash(text) != entry.digest) continue
            when {
                entry.kind == "message" && entry.source == task.anchor ->
                    entries.addVisible(R.string.work_input, "", text)
                entry.kind == "prompt" -> entries.addVisible(R.string.assistant_page_system_prompt, entry.title, text)
                entry.kind == "tool_input" -> entries.addVisible(R.string.ctx_call, entry.title, text)
                entry.kind == "tool_result" -> entries.addVisible(R.string.ctx_result, entry.title, text)
                entry.source == "tool_call" || entry.source == "tool_call_update" -> {
                    val update = runCatching { JsonInstant.parseToJsonElement(text) as JsonObject }.getOrNull() ?: continue
                    native = AcpParts.fold(native, update)
                }
                entry.source == "tools/call" -> {
                    val item = runCatching { JsonInstant.parseToJsonElement(text) as JsonObject }.getOrNull() ?: continue
                    val id = (item["id"] as? JsonPrimitive)?.content ?: continue
                    val name = (item["name"] as? JsonPrimitive)?.content
                    if (name != null) {
                        if (name in policy.disabledTools) continue
                        requests[id] = name
                        val args = item["arguments"] as? JsonObject ?: continue
                        entries.addVisible(R.string.ctx_call, name, JsonObject(args - "_rk_op").toString())
                    } else {
                        val tool = requests.remove(id) ?: continue
                        val result = item["result"] as? JsonObject ?: continue
                        val parts = result["content"] as? JsonArray ?: continue
                        for (part in parts) {
                            entries.addVisible(R.string.ctx_result, tool, ((part as? JsonObject)?.get("text") as? JsonPrimitive)?.content)
                        }
                    }
                }
                entry.kind == "tool" && (entry.source == "RikkiHub" || entry.source.startsWith("Antigravity · RikkiHub")) ->
                    entries.addVisible(R.string.ctx_tools, entry.title, text)
            }
        }
        for (part in native.getTools()) {
            val name = part.toolName.removePrefix(AcpParts.TOOL_PREFIX)
            if (name == "call_mcp_tool" || name in policy.disabledTools || "agy:$name" in policy.disabledTools) continue
            entries.addVisible(R.string.ctx_call, name, part.input)
            if (!AcpParts.hasPlaceholderOutput(part)) for (item in part.output.filterIsInstance<UIMessagePart.Text>()) {
                entries.addVisible(R.string.ctx_result, name, item.text)
            }
        }
    }
    entries
}

@Composable
internal fun WorkAttemptSheet(work: WorkCoordinator, task: WorkTask, number: Int, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val repo = koinInject<ConversationRepository>()
    var entries by remember(task.id, number) { mutableStateOf<List<AttemptEntry>?>(null) }
    var selected by remember { mutableStateOf<AttemptEntry?>(null) }
    var query by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf(0) }
    val ledger = work.ledger
    LaunchedEffect(task.id, number, refresh) {
        combine(ledger.observeChanges(), ContextJournal.changes) { _, revision -> revision }.conflate().collect {
            try {
                val attempt = ledger.attempts(task.id).firstOrNull { it.attempt == number }
                val links = attempt?.linkedRecords(ledger.operations(task.id)).orEmpty()
                val current = if (links.isEmpty() || repo.isSoftDeleted(Uuid.parse(task.conversationId))) emptyList()
                    else loadAttemptEntries(context.filesDir, task, links)
                if (selected != null && current.none { it == selected }) selected = null
                entries = current
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                entries = emptyList()
                selected = null
            }
        }
    }
    fun back() {
        if (selected == null) onDismiss() else selected = null
    }
    ModalBottomSheet(
        onDismissRequest = ::back, sheetGesturesEnabled = false,
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${task.label} · ${task.id.take(8)} · #$number", Modifier.weight(1f),
                    maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.compactSheetTitle)
                if (selected == null) TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.cli_agy_refresh)) }
                TextButton(onClick = ::back) { Text(stringResource(R.string.back)) }
            }
            val detail = selected
            val rows = entries
            when {
                rows == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                rows.isEmpty() -> Hint(stringResource(R.string.work_segment_gap))
                detail != null -> {
                    Text(stringResource(detail.kind) + " " + detail.label, style = MaterialTheme.typography.titleSmall)
                    SearchableText(detail.body, query, { query = it }, "work_attempt_body")
                }
                else -> {
                    Hint(stringResource(R.string.work_segment_note))
                    LazyColumn(Modifier.weight(1f, fill = false).testTag("work_attempt_entries")) {
                        itemsIndexed(rows) { index, row ->
                            Column(Modifier.fillMaxWidth().clickable {
                                query = ""
                                selected = row
                            }.testTag("work_attempt_item_$index").padding(vertical = 8.dp)) {
                                Text(stringResource(row.kind) + " " + row.label,
                                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                Text(row.body.take(220), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}
