package me.rerere.rikkihub.ui.pages.notes

import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.components.ui.AppBarAction
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.lazy.LazyListState
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.pages.setting.SettingSearchField
import me.rerere.hugeicons.stroke.Cancel01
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
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.assistive.AssistiveNotePasteMode
import me.rerere.rikkihub.data.db.entity.NoteEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.FilesManager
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

internal class NoteEditorState(private val repository: NoteRepository, note: NoteEntity? = null) {
    val id = note?.id ?: Uuid.random().toString()
    val textState = TextFieldState(note?.content.orEmpty())
    val flushController = WorkspaceEditorFlushController()
    private var savedText = note?.content
    val storedId get() = id.takeIf { savedText != null }

    fun save(text: String) {
        if (text == savedText || savedText == null && text.isBlank()) return
        val first = savedText == null
        repository.save(id, text, insert = first)
        savedText = text
        if (first) repository.editorOpened(this, id)
    }

    val content: String
        get() {
            flush()
            return textState.text.toString()
        }

    var actionsOpen by mutableStateOf(false)
    var appendOpen by mutableStateOf(false)
    var confirmDelete by mutableStateOf(false)

    fun flush() {
        flushController.flushNow()
        // 快速退出时最后一次输入可能还没传到编辑器的 snapshotFlow。
        save(textState.text.toString())
    }

    fun dismissAction(): Boolean {
        flush()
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
    data class Files(val documents: List<UIMessagePart.Document>) : NotePaste
}

@Composable
internal fun NotePage(repository: NoteRepository = koinInject()) {
    val nav = LocalNavController.current
    val list = remember { NoteListState() }
    var editor by remember { mutableStateOf<NoteEditorState?>(null) }
    val back = {
        val current = editor
        if (current != null) {
            if (!current.dismissAction()) editor = null
        } else if (!list.dismissAction()) {
            nav.popBackStack()
        }
    }
    BackHandler(editor != null || list.searching || list.confirmFile, onBack = back)
    Scaffold(
        topBar = {
            AppTopBar(
                navigationIcon = { IconButton(onClick = back) { TitleGlyph(Glyphs.Back) } },
                title = { NoteTitleField(editor, list) },
                actions = { NoteActions(editor, list) { editor = NoteEditorState(repository) } },
            )
        },
        containerColor = LocalFinishes.current.paper,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                .imePadding().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            NoteContents(
                repository = repository,
                editor = editor,
                list = list,
                onEdit = { editor = it },
                onSendToAi = { navigateToChatPage(nav, Uuid.random(), initText = it.base64Encode()) },
                onPaste = null,
            )
        }
    }
}

@Composable
private fun NoteTitleField(editor: NoteEditorState?, list: NoteListState, modifier: Modifier = Modifier) {
    if (editor == null && list.searching) {
        Box(modifier) {
            SettingSearchField(list.search, { list.search = it }, stringResource(R.string.note_search), autoFocus = list.focusSearch)
        }
        return
    }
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
    list: NoteListState,
    onEdit: (NoteEditorState?) -> Unit,
    onClose: () -> Unit,
    onSendToAi: (String) -> Unit,
    onPaste: (suspend (NotePaste) -> Boolean)?,
) {
    val face = LocalFinishes.current
    Column(Modifier.background(face.paper)) {
        CompositionLocalProvider(LocalContentColor provides face.barInk) {
            Row(
                Modifier.fillMaxWidth().finish(face.bar, grain = face.grain, light = face.light),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = {
                    if (editor != null) {
                        if (!editor.dismissAction()) onEdit(null)
                    } else if (!list.dismissAction()) onClose()
                }) { TitleGlyph(Glyphs.Back) }
                NoteTitleField(editor, list, Modifier.weight(1f))
                NoteActions(editor, list) { onEdit(NoteEditorState(repository)) }
            }
        }
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            NoteContents(repository, editor, list, onEdit, onSendToAi, onPaste)
        }
    }
}

@Composable
private fun NoteContents(
    repository: NoteRepository,
    editor: NoteEditorState?,
    list: NoteListState,
    onEdit: (NoteEditorState?) -> Unit,
    onSendToAi: (String) -> Unit,
    onPaste: (suspend (NotePaste) -> Boolean)?,
) {
    val notes by remember(repository) { repository.observeAll() }.collectAsStateWithLifecycle(initialValue = null)
    if (editor != null) {
        NoteEditor(repository, editor, onClose = { onEdit(null) }, onSendToAi = onSendToAi)
    } else notes?.let { available ->
        key(list) {
            val scope = rememberCoroutineScope()
            NoteRows(
                repository = repository,
                list = list,
                notes = available,
                onOpen = { id ->
                    scope.launch {
                        repository.getById(id)?.let {
                            list.focusSearch = false
                            onEdit(NoteEditorState(repository, it))
                        }
                    }
                },
                onPaste = onPaste,
            )
        }
    }
}

internal class NoteListState {
    var searching by mutableStateOf(false)
    var focusSearch = false
    var search by mutableStateOf("")
    val selected = mutableStateListOf<String>()
    val scroll = LazyListState()
    var confirmFile by mutableStateOf(false)

    fun dismissAction(): Boolean {
        when {
            confirmFile -> confirmFile = false
            searching -> {
                search = ""
                searching = false
            }
            else -> return false
        }
        return true
    }
}

@Composable
private fun NoteActions(editor: NoteEditorState?, list: NoteListState, onNew: (() -> Unit)? = null) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    if (editor == null) {
        if (list.searching) {
            IconButton(onClick = { list.dismissAction() }) {
                Icon(HugeIcons.Cancel01, stringResource(R.string.setting_page_search_clear))
            }
        } else {
            IconButton(onClick = {
                list.focusSearch = true
                list.searching = true
            }) {
                TitleGlyph(Glyphs.Find, stringResource(R.string.note_search))
            }
        }
        if (onNew != null) IconButton(onClick = {
            list.focusSearch = false
            onNew()
        }) { Icon(HugeIcons.Add01, stringResource(R.string.note_new)) }
    } else if (!editor.appendOpen) {
        AppBarAction(onClick = {
            editor.flush()
            focus.clearFocus()
            keyboard?.hide()
            editor.actionsOpen = true
        }) { Text(stringResource(R.string.note_actions)) }
    }
}

@Composable
internal fun NoteList(repository: NoteRepository, onPaste: suspend (NotePaste) -> Boolean) {
    val notes by remember(repository) { repository.observeAll() }.collectAsStateWithLifecycle(initialValue = null)
    val list = remember { NoteListState() }
    BackHandler(list.searching || list.confirmFile) { list.dismissAction() }
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            NoteTitleField(null, list, Modifier.weight(1f))
            NoteActions(null, list)
        }
        notes?.let { NoteRows(repository, list, it, onOpen = null, onPaste = onPaste) }
    }
}

@Composable
private fun NoteRows(
    repository: NoteRepository,
    list: NoteListState,
    notes: List<NoteEntity>,
    onOpen: ((String) -> Unit)?,
    onPaste: (suspend (NotePaste) -> Boolean)?,
) {
    val settings = LocalSettings.current
    val files = koinInject<FilesManager>()
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val search = list.search
    val selected = list.selected
    LaunchedEffect(notes) {
        if (selected.isNotEmpty()) {
            val ids = notes.mapTo(hashSetOf()) { it.id }
            selected.removeAll { it !in ids }
            if (selected.isEmpty()) list.confirmFile = false
        }
    }
    var preparing by remember { mutableStateOf(false) }
    val visibleNotes = remember(notes, search) {
        val query = search.trim()
        if (query.isEmpty()) notes else notes.filter { it.content.contains(query, ignoreCase = true) }
    }

    fun prepare(mode: AssistiveNotePasteMode) {
        val paste = onPaste ?: return
        if (preparing || selected.isEmpty()) return
        val ids = selected.toList()
        val converting = list.confirmFile
        focus.clearFocus()
        keyboard?.hide()
        preparing = true
        scope.launch {
            var attachments = emptyList<FilesManager.LocalAttachment>()
            var accepted = false
            try {
                val current = ids.mapNotNull { repository.getById(it) }
                if (current.isEmpty()) return@launch
                val payload = if (mode == AssistiveNotePasteMode.AS_TEXT) {
                    val text = joinedNoteText(current)
                    if (noteTextExceedsLimit(text, settings.displaySetting.pasteLongTextThreshold)) {
                        list.confirmFile = true
                        return@launch
                    }
                    NotePaste.Text(text)
                } else {
                    val contents = current.map { it.content }
                    attachments = files.createChatMarkdownAttachments(NoteTitle.attachmentNames(contents).zip(contents))
                    NotePaste.Files(attachments.map { it.part as UIMessagePart.Document })
                }
                currentCoroutineContext().ensureActive()
                if ((converting && !list.confirmFile) || selected.toList() != ids) return@launch
                accepted = paste(payload)
                if (!accepted) return@launch
                list.confirmFile = false
                selected.clear()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, R.string.note_paste_failed, Toast.LENGTH_SHORT).show()
            } finally {
                // Until the destination accepts the files, a dismissed picker still owns them.
                if (!accepted && attachments.isNotEmpty()) withContext(NonCancellable) {
                    for (attachment in attachments) {
                        runCatching { files.deleteManagedUpload(attachment.file.id) }
                    }
                }
                preparing = false
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list.scroll) {
                if (visibleNotes.isEmpty()) {
                    item {
                        Text(stringResource(R.string.note_empty), Modifier.fillMaxWidth().padding(8.dp),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                items(visibleNotes, key = { it.id }) { note ->
                    val checked = note.id in selected
                    fun toggle() {
                        if (!selected.remove(note.id)) selected.add(note.id)
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(enabled = !preparing) {
                            if (onOpen != null) onOpen(note.id) else toggle()
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onPaste != null) Checkbox(checked, onCheckedChange = { toggle() }, enabled = !preparing)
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
                    CardGroupDivider()
                }
            }
            if (onPaste != null && selected.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().composerSurface(MaterialTheme.shapes.medium).padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val mode = settings.assistiveBall.notePasteMode
                    if (mode != AssistiveNotePasteMode.AS_FILE) {
                        Button({ prepare(AssistiveNotePasteMode.AS_TEXT) }, Modifier.weight(1f),
                            enabled = !preparing, shape = MaterialTheme.shapes.small) { Text(stringResource(R.string.note_paste_text)) }
                    }
                    if (mode != AssistiveNotePasteMode.AS_TEXT) {
                        Button({ prepare(AssistiveNotePasteMode.AS_FILE) }, Modifier.weight(1f),
                            enabled = !preparing, shape = MaterialTheme.shapes.small) { Text(stringResource(R.string.note_paste_file)) }
                    }
                }
            }
        }
        if (list.confirmFile) NotePrompt(stringResource(R.string.note_paste_too_long), onDismiss = { list.confirmFile = false }) {
            TextButton(onClick = { list.confirmFile = false }) { Text(stringResource(R.string.note_paste_discard)) }
            Button(onClick = { prepare(AssistiveNotePasteMode.AS_FILE) }, enabled = !preparing) { Text(stringResource(R.string.note_paste_convert)) }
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
    DisposableEffect(repository, state) {
        repository.editorOpened(state, state.storedId)
        onDispose {
            state.flush()
            repository.editorClosed(state)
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
                onSourceChange = state::save,
                flushController = state.flushController,
                modifier = Modifier.fillMaxWidth().weight(1f).then(
                    if (LocalFinishes.current.control == null) Modifier.clip(MaterialTheme.shapes.medium)
                    else Modifier.inputSurface().padding(3.dp)
                ),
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
                        repository.flush(state.id)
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
