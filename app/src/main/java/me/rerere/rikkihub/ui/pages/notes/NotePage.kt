package me.rerere.rikkihub.ui.pages.notes

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.assistive.AssistiveNotePasteMode
import me.rerere.rikkihub.data.db.entity.NoteEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.NoteRepository
import me.rerere.rikkihub.data.repository.NoteTitle
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.joinedNoteText
import androidx.compose.foundation.text.input.TextFieldState
import me.rerere.rikkihub.data.repository.noteTextExceedsLimit
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorFlushController
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceFormatKind
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceMarkdownEditor
import me.rerere.rikkihub.ui.pages.extensions.workspace.book.lockAwareMessage
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.utils.base64Encode
import me.rerere.rikkihub.utils.navigateToChatPage
import me.rerere.rikkihub.utils.writeClipboardText
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal class NoteEditorState(note: NoteEntity) {
    val id = note.id
    val textState = TextFieldState(note.content)
    val flushController = WorkspaceEditorFlushController()
    val content: String
        get() {
            flushController.flushNow()
            return textState.text.toString()
        }
    var actionsOpen by mutableStateOf(false)
    var appendOpen by mutableStateOf(false)
    var confirmDelete by mutableStateOf(false)

    fun flush() {
        flushController.flushNow()
    }

    fun dismissAction(): Boolean {
        flushController.flushNow()
        when {
            appendOpen -> appendOpen = false
            confirmDelete -> confirmDelete = false
            actionsOpen -> actionsOpen = false
            else -> return false
        }
        return true
    }
}

internal sealed interface NotePaste {
    data class Text(val text: String) : NotePaste
    data class Files(val notes: List<NoteEntity>) : NotePaste
}

@Composable
internal fun NotePage(repository: NoteRepository = koinInject()) {
    val nav = LocalNavController.current
    var editor by remember { mutableStateOf<NoteEditorState?>(null) }
    BackHandler(editor != null) {
        if (editor?.dismissAction() != true) {
            editor?.flush()
            editor = null
        }
    }
    Scaffold { padding ->
        NotePanel(
            repository = repository,
            editor = editor,
            onEdit = { editor = it },
            onClose = { nav.popBackStack() },
            onSendToAi = { navigateToChatPage(nav, Uuid.random(), initText = it.base64Encode()) },
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
        )
    }
}

@Composable
private fun NoteHeaderTitle(editor: NoteEditorState?, modifier: Modifier = Modifier) {
    val text = if (editor == null) {
        stringResource(R.string.notes)
    } else {
        val rawTitle by remember(editor) {
            derivedStateOf { NoteTitle.display(editor.textState.text) }
        }
        rawTitle.ifBlank { stringResource(R.string.note_untitled) }
    }
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.titleMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun NotePanel(
    repository: NoteRepository,
    editor: NoteEditorState?,
    onEdit: (NoteEditorState?) -> Unit,
    onClose: () -> Unit,
    onSendToAi: (String) -> Unit,
    modifier: Modifier = Modifier,
    onPaste: ((NotePaste) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    Column(modifier.padding(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = {
                if (editor == null) onClose()
                else if (!editor.dismissAction()) {
                    editor.flush()
                    onEdit(null)
                }
            }) { Icon(HugeIcons.ArrowLeft01, stringResource(R.string.back)) }
            NoteHeaderTitle(editor, Modifier.weight(1f))
            if (editor == null) {
                val newNote = stringResource(R.string.note_new)
                IconButton(onClick = { scope.launch { onEdit(NoteEditorState(repository.create())) } }) {
                    Icon(HugeIcons.Add01, newNote)
                }
            } else if (!editor.appendOpen) {
                TextButton(onClick = {
                    editor.flush()
                    focus.clearFocus()
                    keyboard?.hide()
                    editor.actionsOpen = true
                }) { Text(stringResource(R.string.note_actions)) }
            }
        }
        if (editor == null) {
            NoteList(
                repository = repository,
                onOpen = { id -> scope.launch { repository.getById(id)?.let { onEdit(NoteEditorState(it)) } } },
                onPaste = onPaste,
            )
        } else {
            NoteEditor(repository, editor, onClose = { onEdit(null) }, onSendToAi = onSendToAi)
        }
    }
}

private enum class PastePrompt { MODE, TOO_LONG }

@Composable
internal fun NoteList(
    repository: NoteRepository,
    onOpen: ((String) -> Unit)? = null,
    onPaste: ((NotePaste) -> Unit)? = null,
) {
    val notes by remember(repository) { repository.observeAll() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val settings = LocalSettings.current
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var search by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptyList<String>()) }
    var pasteNotes by remember { mutableStateOf(emptyList<NoteEntity>()) }
    var prompt by remember { mutableStateOf<PastePrompt?>(null) }
    var preparing by remember { mutableStateOf(false) }
    val visibleNotes = remember(notes, search) {
        val query = search.trim()
        if (query.isEmpty()) notes else notes.filter { it.content.contains(query, ignoreCase = true) }
    }

    fun paste(paste: NotePaste) {
        prompt = null
        selected = emptyList()
        onPaste?.invoke(paste)
    }

    fun pasteText() {
        val text = joinedNoteText(pasteNotes)
        if (noteTextExceedsLimit(text, settings.displaySetting.pasteLongTextThreshold)) {
            prompt = PastePrompt.TOO_LONG
        } else paste(NotePaste.Text(text))
    }

    Box(Modifier.fillMaxSize()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                label = { Text(stringResource(R.string.note_search)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                if (visibleNotes.isEmpty()) {
                    item { Text(stringResource(R.string.note_empty), Modifier.padding(vertical = 12.dp)) }
                }
                items(visibleNotes, key = { it.id }) { note ->
                    val checked = note.id in selected
                    fun toggle() {
                        selected = if (checked) selected - note.id else selected + note.id
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                            if (onOpen != null) onOpen(note.id) else toggle()
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onPaste != null) Checkbox(checked, onCheckedChange = { toggle() })
                        Text(
                            noteTitle(note.content), Modifier.weight(1f).padding(vertical = 8.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        if (onOpen != null) {
                            TextButton(onClick = { scope.launch { repository.setPinned(note.id, !note.pinned) } }) {
                                Text(stringResource(if (note.pinned) R.string.note_unpin else R.string.note_pin))
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
            if (onPaste != null) {
                Button(
                    enabled = !preparing && selected.isNotEmpty(),
                    modifier = Modifier.align(Alignment.End),
                    onClick = {
                        val ids = selected
                        focus.clearFocus()
                        keyboard?.hide()
                        preparing = true
                        scope.launch {
                            try {
                                pasteNotes = ids.mapNotNull { repository.getById(it) }
                                if (pasteNotes.isEmpty()) return@launch
                                when (settings.assistiveBall.notePasteMode) {
                                    AssistiveNotePasteMode.ASK_EVERY_TIME -> prompt = PastePrompt.MODE
                                    AssistiveNotePasteMode.AS_TEXT -> pasteText()
                                    AssistiveNotePasteMode.AS_FILE -> paste(NotePaste.Files(pasteNotes))
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                val message = context.getString(R.string.note_paste_failed)
                                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                            } finally {
                                preparing = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.note_paste)) }
            }
        }
        when (prompt) {
            PastePrompt.MODE -> NotePrompt(stringResource(R.string.note_paste_mode), onDismiss = { prompt = null }) {
                TextButton(onClick = ::pasteText) { Text(stringResource(R.string.note_paste_text)) }
                Button(onClick = { paste(NotePaste.Files(pasteNotes)) }) { Text(stringResource(R.string.note_paste_file)) }
            }
            PastePrompt.TOO_LONG -> NotePrompt(stringResource(R.string.note_paste_too_long)) {
                TextButton(onClick = { prompt = null }) { Text(stringResource(R.string.note_paste_discard)) }
                Button(onClick = { paste(NotePaste.Files(pasteNotes)) }) { Text(stringResource(R.string.note_paste_convert)) }
            }
            null -> Unit
        }
    }
}

@Composable
private fun NoteEditor(
    repository: NoteRepository,
    state: NoteEditorState,
    onClose: () -> Unit,
    onSendToAi: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner = remember(state.id) { Any() }
    DisposableEffect(repository, state, owner) {
        repository.editorOpened(owner, state.id)
        onDispose {
            state.flush()
            repository.editorClosed(owner)
        }
    }
    if (state.appendOpen) {
        NoteAppendPicker(state.content, onClose = { state.appendOpen = false })
        return
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            WorkspaceMarkdownEditor(
                state = state.textState,
                markdown = true,
                showToolbar = false,
                formatKind = WorkspaceFormatKind.MARKDOWN,
                placeholder = { Text(stringResource(R.string.note_markdown)) },
                onSourceChange = { repository.save(state.id, it) },
                flushController = state.flushController,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
        if (state.actionsOpen) {
            NotePrompt(stringResource(R.string.note_actions), onDismiss = { state.actionsOpen = false }) {
                Column(Modifier.fillMaxWidth()) {
                    TextButton(onClick = {
                        val text = state.content
                        state.actionsOpen = false
                        context.writeClipboardText(text)
                        Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
                    }) { Text(stringResource(R.string.copy)) }
                    TextButton(onClick = {
                        val text = state.content
                        state.actionsOpen = false
                        scope.launch {
                            repository.flush(state.id)
                            onSendToAi(text)
                        }
                    }) { Text(stringResource(R.string.note_send_ai)) }
                    TextButton(onClick = {
                        state.flush()
                        state.actionsOpen = false
                        state.appendOpen = true
                    }) { Text(stringResource(R.string.note_append)) }
                    TextButton(onClick = {
                        state.flush()
                        state.actionsOpen = false
                        state.confirmDelete = true
                    }) { Text(stringResource(R.string.delete)) }
                }
            }
        }
        if (state.confirmDelete) {
            NotePrompt(stringResource(R.string.note_delete_confirm), onDismiss = { state.confirmDelete = false }) {
                TextButton(onClick = { state.confirmDelete = false }) { Text(stringResource(R.string.common_cancel)) }
                Button(onClick = {
                    state.flush()
                    state.confirmDelete = false
                    scope.launch {
                        repository.delete(state.id)
                        onClose()
                    }
                }) { Text(stringResource(R.string.delete)) }
            }
        }
    }
}

@Composable
private fun noteTitle(content: String): String =
    NoteTitle.display(content).ifBlank { stringResource(R.string.note_untitled) }

@Composable
private fun NotePrompt(
    title: String,
    onDismiss: (() -> Unit)? = null,
    buttons: @Composable () -> Unit,
) {
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.35f))
            .clickable(interactionSource = null, indication = null) { onDismiss?.invoke() },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            onClick = {},
            modifier = Modifier.fillMaxWidth(0.9f).amoledOutline(MaterialTheme.shapes.large),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) { buttons() }
            }
        }
    }
}

@Composable
private fun NoteAppendPicker(
    content: String,
    onClose: () -> Unit,
    repository: WorkspaceRepository = koinInject(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val workspaces by remember(repository) { repository.listFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    var workspace by remember { mutableStateOf<WorkspaceEntity?>(null) }
    var dir by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf(emptyList<WorkspaceFileEntry>()) }
    var target by remember { mutableStateOf<WorkspaceFileEntry?>(null) }
    var name by remember { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }

    LaunchedEffect(workspace, dir, refresh) {
        entries = emptyList()
        val id = workspace?.id ?: return@LaunchedEffect
        try {
            entries = repository.listNoteDestinations(id, dir)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = lockAwareMessage(context, failure)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.note_append), style = MaterialTheme.typography.titleSmall)
        val currentWorkspace = workspace
        if (currentWorkspace != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(enabled = !busy, onClick = {
                    error = null
                    target = null
                    creating = false
                    if (dir.isEmpty()) workspace = null else dir = dir.substringBeforeLast('/', "")
                }) { Icon(HugeIcons.ArrowLeft01, stringResource(R.string.back)) }
                Text(currentWorkspace.name + if (dir.isEmpty()) "" else " / $dir")
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            if (currentWorkspace == null) {
                items(workspaces, key = { it.id }) { item ->
                    TextButton(onClick = {
                        error = null
                        workspace = item
                    }) { Text(item.name) }
                }
            } else {
                items(entries, key = { it.path }) { entry ->
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            error = null
                            if (entry.isDirectory) {
                                target = null
                                creating = false
                                dir = entry.path
                            } else {
                                creating = false
                                target = entry
                            }
                        },
                    ) { Text(entry.name + if (entry.isDirectory) "/" else "") }
                }
            }
        }
        if (currentWorkspace != null) {
            if (creating) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.book_chapter_file_name)) },
                    enabled = !busy,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (target != null) {
                Text(target!!.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(enabled = !busy, onClick = {
                    creating = true
                    target = null
                    error = null
                }) { Text(stringResource(R.string.workspace_new_file_create_file)) }
                Button(
                    enabled = !busy && (target != null || creating && name.isNotBlank()),
                    onClick = {
                        val path = if (creating) {
                            if (name.contains('/') || name.contains('\\')) {
                                error = context.getString(R.string.workspace_new_file_invalid_path)
                                return@Button
                            }
                            if (dir.isEmpty()) name else "$dir/$name"
                        } else checkNotNull(target).path
                        val create = creating
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                repository.appendNoteToFile(currentWorkspace.id, path, content, create)
                                Toast.makeText(context, R.string.note_appended, Toast.LENGTH_SHORT).show()
                                onClose()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: WorkspaceFileRevisionConflictException) {
                                error = context.getString(R.string.note_append_conflict)
                                target = null
                                refresh++
                            } catch (failure: WorkspaceFileOperationException) {
                                error = when (failure.code) {
                                    WorkspaceFileOperationException.INVALID_PATH -> context.getString(R.string.workspace_new_file_invalid_path)
                                    WorkspaceFileOperationException.INVALID_FILE_NAME -> context.getString(R.string.workspace_new_file_invalid_name)
                                    WorkspaceFileOperationException.FILE_ALREADY_EXISTS -> context.getString(R.string.workspace_new_file_exists)
                                    else -> lockAwareMessage(context, failure)
                                }
                            } catch (failure: Exception) {
                                error = lockAwareMessage(context, failure)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.note_append_confirm)) }
            }
        }
        TextButton(onClick = onClose, enabled = !busy) { Text(stringResource(R.string.common_cancel)) }
    }
}
