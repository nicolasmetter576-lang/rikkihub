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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import me.rerere.rikkihub.ui.components.ui.keySurface
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.testTag
import me.rerere.rikkihub.ui.context.MaterialPage
import me.rerere.rikkihub.ui.context.TabletState
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.Unavailable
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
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
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorPosition
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceEditorDraftFingerprint
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceFormatKind
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceMarkdownEditor
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.utils.base64Encode
import me.rerere.rikkihub.utils.navigateToChatPage
import me.rerere.rikkihub.utils.writeClipboardText
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import org.koin.compose.koinInject
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.ReadingPanel
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.pages.extensions.workspace.readingSample
import androidx.compose.ui.unit.IntSize

internal class NoteEditorState(
    private val repository: NoteRepository,
    note: NoteEntity? = null,
    val id: String = note?.id ?: Uuid.random().toString(),
    val position: WorkspaceEditorPosition = WorkspaceEditorPosition(),
) {
    private val createdAt = note?.createdAt ?: System.currentTimeMillis()
    private val token = Uuid.random()
    val textState = note?.content.orEmpty().let { text ->
        if (position.revision != null && position.revision != workspaceEditorDraftFingerprint(text)) position.reset()
        TextFieldState(text, if (position.placed) position.selection else TextRange(text.length))
    }
    val flushController = WorkspaceEditorFlushController()
    private var savedText by mutableStateOf(note?.content)
    var conflict by mutableStateOf(false)
    private var mounted = true
    private val onConflict: () -> Unit = {
        conflict = true
        if (!mounted && !detached) repository.setConflict(token, textState.text.toString())
    }
    var detached = false
    var interactive = false
    var busy by mutableStateOf(false)
        private set
    private var finishing = false
    val storedId get() = id.takeIf { savedText != null }

    fun save(text: String) {
        if (detached || conflict || text == savedText || savedText == null && text.isBlank()) return
        val first = savedText == null
        repository.save(
            id, text, insert = first, expected = savedText, createdAt = createdAt,
            canApply = { !conflict && !detached }, conflict = onConflict,
        )
        savedText = text
        if (first && interactive) repository.editorOpened(this, id)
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

    fun attach() {
        mounted = true
        repository.setConflict(token, null)
    }

    fun release() {
        flush()
        mounted = false
        if (!detached && conflict) repository.setConflict(token, textState.text.toString())
    }

    suspend fun finish(): Boolean {
        if (detached) return true
        if (finishing || busy || conflict) return false
        finishing = true
        return try {
            do {
                flush()
                val submitted = textState.text.toString()
                repository.flush(id)
                if (conflict) return false
            } while (flushController.hasPendingEdits || !textState.text.contentEquals(submitted))
            position.revision = workspaceEditorDraftFingerprint(textState.text)
            true
        } finally {
            finishing = false
        }
    }

    suspend fun delete(): Boolean {
        val intended = textState.text.toString()
        if (!finish() || !textState.text.contentEquals(intended)) return false
        val submitted = savedText
        busy = true
        return try {
            if (submitted == null || repository.delete(id, submitted, createdAt)) {
                detached = true
                true
            } else {
                onConflict()
                false
            }
        } finally {
            busy = false
        }
    }

    suspend fun saveCopy(): Boolean {
        if (busy || detached) return false
        busy = true
        return try {
            repository.create(textState.text.toString())
            discard()
            true
        } finally {
            busy = false
        }
    }

    fun discard() {
        detached = true
        conflict = false
        repository.setConflict(token, null)
    }

    fun dismissAction(): Boolean {
        if (busy || conflict) return true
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
    val wide = LocalTablet.current?.wide == true
    val scope = rememberCoroutineScope()
    fun open(next: NoteEditorState?) {
        val prior = editor
        if (prior?.id == next?.id) return
        scope.launch {
            if (prior?.finish() != false && editor === prior) editor = next
        }
    }
    val back = {
        val current = editor
        if (current != null) {
            if (!current.dismissAction()) open(null)
        } else if (!list.dismissAction()) {
            nav.popBackStack()
        }
    }
    BackHandler(editor != null || list.searching || list.confirmFile, onBack = back)
    Scaffold(
        topBar = {
            AppTopBar(
                navigationIcon = { IconButton(onClick = back) { TitleGlyph(Glyphs.Back) } },
                title = { NoteTitleField(editor.takeUnless { wide }, list) },
                actions = { NoteActions(editor.takeUnless { wide }, list) { open(NoteEditorState(repository)) } },
            )
        },
        containerColor = LocalFinishes.current.paper,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                .imePadding().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(Modifier.fillMaxSize()) {
                val send = { text: String -> navigateToChatPage(nav, Uuid.random(), initText = text.base64Encode()) }
                if (wide || editor == null) {
                    Box(if (wide) Modifier.width(312.dp).padding(end = 12.dp) else Modifier.fillMaxWidth()) {
                        NoteContents(repository, null, list, ::open, send, null, openedId = editor?.id)
                    }
                }
                if (wide) androidx.compose.material3.VerticalDivider()
                Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                    val selected = editor
                    if (selected != null) Column(Modifier.widthIn(max = 800.dp).fillMaxSize().padding(horizontal = if (wide) 16.dp else 0.dp)) {
                        if (wide) Row(verticalAlignment = Alignment.CenterVertically) {
                            NoteTitleField(selected, list, Modifier.weight(1f))
                            NoteActions(selected, list)
                        }
                        NoteEditor(repository, selected, { open(null) }, send)
                    }
                }
            }
        }
    }
}

@Composable
internal fun TabletNotes(
    tablet: TabletState,
    item: MaterialPage,
    onSource: (String?) -> Unit,
    retry: () -> Unit,
    header: @Composable (@Composable () -> Unit, @Composable () -> Unit) -> Unit,
) {
    val repository = koinInject<NoteRepository>()
    val list = remember(tablet.activeChatId) {
        tablet.activeChatId?.let { tablet.session.noteLists.getOrPut(it) { NoteListState() } } ?: NoteListState()
    }
    val notes by remember(repository) { repository.observeAll() }.collectAsStateWithLifecycle(null)
    val nav = LocalNavController.current
    val id = (item as? MaterialPage.Note)?.id
    var editor by remember(id) { mutableStateOf<NoteEditorState?>(null) }
    var missing by remember(id) { mutableStateOf(false) }
    val selected = notes?.firstOrNull { it.id == id }
    val pin = tablet.pin?.takeIf { it.page == item }
    LaunchedEffect(id, selected?.id, selected?.createdAt, notes == null) {
        if (id == null || notes == null) return@LaunchedEffect
        val original = repository.getById(id)
        val current = editor
        if (id == list.newId && original == null && pin == null && current == null) {
            list.newId = null
            editor = NoteEditorState(repository, id = id)
        } else if (original == null || pin != null && pin.source != original.createdAt.toString()) {
            if (current != null && !current.detached && !current.busy) current.conflict = true else missing = true
            onSource(null)
        } else {
            if (editor == null) editor = NoteEditorState(
                repository, original, position = list.positions.getOrPut(id) { WorkspaceEditorPosition() },
            )
            onSource(original.createdAt.toString())
        }
    }
    val current = editor
    DisposableEffect(tablet, current) {
        tablet.validateLeave = { current?.finish() != false }
        onDispose { tablet.validateLeave = null }
    }
    BackHandler(tablet.rightBack && (current?.let { it.actionsOpen || it.appendOpen || it.confirmDelete } == true ||
        item == MaterialPage.Notes && (list.searching || list.confirmFile))) {
        if (current != null) current.dismissAction() else list.dismissAction()
    }
    header(
        { NoteTitleField(current, list, Modifier.fillMaxWidth()) },
        {
            if (!missing && (id == null || current != null)) {
                NoteActions(current, list) {
                    val draftId = Uuid.random().toString()
                    list.newId = draftId
                    tablet.open(MaterialPage.Note(draftId))
                }
            }
        },
    )
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(horizontal = 12.dp)) {
        if (missing) Unavailable(retry)
        else if (id == null || current != null) {
            if (current != null) {
                NoteEditor(repository, current, {
                    tablet.session.expanded = false
                    tablet.close()
                }, { navigateToChatPage(nav, initText = it.base64Encode()) }, tablet)
            } else {
                val receiver = tablet.pasteNote
                NoteRows(repository, list, notes.orEmpty(), { noteId ->
                    list.focusSearch = false
                    tablet.open(MaterialPage.Note(noteId))
                }, receiver?.let { paste ->
                    { payload ->
                        val accepted = tablet.rightVisible && paste(payload)
                        if (accepted) tablet.showChat()
                        accepted
                    }
                })
            }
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
    openedId: String? = null,
) {
    val notes by remember(repository) { repository.observeAll() }.collectAsStateWithLifecycle(initialValue = null)
    if (editor != null) {
        NoteEditor(repository, editor, onClose = { onEdit(null) }, onSendToAi = onSendToAi, floating = true)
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
                            onEdit(NoteEditorState(repository, it, position = list.positions.getOrPut(id) { WorkspaceEditorPosition() }))
                        }
                    }
                },
                onPaste = onPaste,
                openedId = openedId,
            )
        }
    }
}

internal class NoteListState {
    val positions = mutableMapOf<String, WorkspaceEditorPosition>()
    var newId: String? = null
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
    openedId: String? = null,
) {
    val settings = LocalSettings.current
    val files = koinInject<FilesManager>()
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val search = list.search
    val selected = list.selected
    val conflicts by repository.conflicts.collectAsStateWithLifecycle()
    LaunchedEffect(notes) {
        if (selected.isNotEmpty()) {
            val ids = notes.mapTo(hashSetOf()) { it.id }
            selected.removeAll { it !in ids }
            if (selected.isEmpty()) list.confirmFile = false
        }
    }
    var preparing by remember { mutableStateOf(false) }
    var confirmedReceiver by remember(list) { mutableStateOf<(suspend (NotePaste) -> Boolean)?>(null) }
    DisposableEffect(list) { onDispose { list.confirmFile = false } }
    val chosen = selected.mapNotNull { id -> notes.find { it.id == id } }
    val scrollable by remember(list) { derivedStateOf { list.scroll.canScrollForward || list.scroll.canScrollBackward } }
    var chosenShown by remember { mutableStateOf(true) }
    LaunchedEffect(search, selected.size) { chosenShown = true }
    val followScroll = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (consumed.y != 0f) chosenShown = consumed.y > 0f
                return Offset.Zero
            }
        }
    }
    val visibleNotes = remember(notes, search) {
        val query = search.trim()
        if (query.isEmpty()) notes else notes.filter { it.content.contains(query, ignoreCase = true) }
    }

    fun toggle(id: String) {
        if (!selected.remove(id)) selected.add(id)
    }

    fun prepare(mode: AssistiveNotePasteMode) {
        if (preparing || selected.isEmpty()) return
        val ids = selected.toList()
        val converting = list.confirmFile
        val paste = if (converting) confirmedReceiver ?: return else onPaste ?: return
        focus.clearFocus()
        keyboard?.hide()
        preparing = true
        scope.launch {
            var attachments = emptyList<FilesManager.LocalAttachment>()
            var accepted = false
            try {
                val current = ids.mapNotNull { repository.getById(it) }
                if (current.size != ids.size) return@launch
                val payload = if (mode == AssistiveNotePasteMode.AS_TEXT) {
                    val text = joinedNoteText(current)
                    if (noteTextExceedsLimit(text, settings.displaySetting.pasteLongTextThreshold)) {
                        confirmedReceiver = paste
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
                if (!accepted) {
                    list.confirmFile = false
                    Toast.makeText(context, R.string.note_paste_failed, Toast.LENGTH_SHORT).show()
                    return@launch
                }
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
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                LazyColumn(
                    Modifier.fillMaxSize().nestedScroll(followScroll),
                    state = list.scroll,
                    // The list of chosen notes floats over the rows; the last row must still scroll clear of it.
                    contentPadding = PaddingValues(bottom = if (onPaste != null && chosen.isNotEmpty()) 48.dp else 0.dp),
                ) {
                    if (onOpen != null) items(conflicts.entries.toList(), key = { "draft-${it.key}" }) { (token, text) ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Text(stringResource(R.string.tablet_note_changed), color = MaterialTheme.colorScheme.error)
                            Text(text, maxLines = 4, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { context.writeClipboardText(text) }) { Text(stringResource(R.string.copy)) }
                            TextButton(onClick = { repository.setConflict(token, null) }) { Text(stringResource(R.string.tablet_discard)) }
                            Button(onClick = {
                                scope.launch {
                                    try {
                                        repository.saveConflict(token)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        Toast.makeText(context, R.string.workspace_editor_save_failed, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }) { Text(stringResource(R.string.tablet_save_as_note)) }
                        }
                    }
                    if (visibleNotes.isEmpty() && (onOpen == null || conflicts.isEmpty())) {
                        item {
                            Text(stringResource(R.string.note_empty), Modifier.fillMaxWidth().padding(8.dp),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(visibleNotes, key = { it.id }) { note ->
                        val checked = note.id in selected
                        val open = note.id == openedId
                        val row = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                        Row(
                            if (onOpen == null) row.clickable(enabled = !preparing) { toggle(note.id) }
                            else row.then(
                                if (open) Modifier.background(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.shapes.small)
                                else Modifier
                            ).selectable(open, enabled = !preparing) { onOpen(note.id) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (onPaste != null) Checkbox(checked, onCheckedChange = { toggle(note.id) }, enabled = !preparing)
                            Text(
                                noteTitle(note.content), Modifier.weight(1f).padding(vertical = 8.dp),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = if (open) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                                color = if (open) MaterialTheme.colorScheme.onSecondaryContainer else LocalContentColor.current,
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
                if (onPaste != null && chosen.isNotEmpty()) {
                    ChosenNotes(chosen, chosenShown || !scrollable, !preparing, ::toggle, Modifier.align(Alignment.BottomCenter))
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

/** Everything ticked so far, in paste order, whatever the search currently shows. */
@Composable
private fun ChosenNotes(
    notes: List<NoteEntity>,
    visible: Boolean,
    enabled: Boolean,
    onRemove: (String) -> Unit,
    modifier: Modifier,
) {
    AnimatedVisibility(
        visible, modifier,
        enter = slideInVertically { it } + fadeIn(),
        exit = slideOutVertically { it } + fadeOut(),
    ) {
        val row = rememberLazyListState()
        LaunchedEffect(notes.last().id) { row.animateScrollToItem(notes.lastIndex) }
        Row(
            Modifier.fillMaxWidth().composerSurface(MaterialTheme.shapes.medium).height(42.dp).padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.note_chosen_count, notes.size), style = MaterialTheme.typography.labelLarge)
            LazyRow(
                Modifier.weight(1f),
                state = row,
                contentPadding = PaddingValues(end = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(notes, key = { it.id }) { note ->
                    val title = noteTitle(note.content)
                    Row(
                        Modifier.height(30.dp).keySurface(
                            MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small,
                            pressed = false, surface = LocalFinishes.current.control,
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            title, Modifier.widthIn(max = 144.dp).padding(start = 10.dp),
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Box(
                            Modifier.width(34.dp).fillMaxHeight()
                                .clickable(enabled = enabled, role = Role.Button) { onRemove(note.id) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                HugeIcons.Cancel01, stringResource(R.string.note_chosen_remove, title),
                                Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoteEditor(
    repository: NoteRepository,
    state: NoteEditorState,
    onClose: () -> Unit,
    onSendToAi: (String) -> Unit,
    tablet: TabletState? = null,
    floating: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var readingOpen by remember(state) { mutableStateOf(false) }
    var readingViewport by remember(state) { mutableStateOf(IntSize.Zero) }
    if (readingOpen) ReadingPanel(
        ReadingScene.NOTE, state.textState.readingSample(state.position.lineStart),
        viewport = if (tablet?.rightVisible == false || state.conflict) IntSize.Zero else readingViewport,
    ) { readingOpen = false }
    DisposableEffect(state) {
        state.attach()
        onDispose { state.release() }
    }
    if ((tablet == null || tablet.rightVisible) && !state.conflict) {
        LifecycleResumeEffect(state) {
            state.interactive = true
            repository.editorOpened(state, state.storedId)
            onPauseOrDispose {
                state.flush()
                state.interactive = false
                repository.editorClosed(state)
            }
        }
    }
    if (state.appendOpen && !state.conflict) {
        NoteAppendPicker(state.content, onClose = { state.appendOpen = false })
        return
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            WorkspaceMarkdownEditor(
                state = state.textState,
                scene = ReadingScene.NOTE,
                onViewport = if (floating) null else { size -> readingViewport = size },
                markdown = true,
                showToolbar = false,
                formatKind = WorkspaceFormatKind.MARKDOWN,
                placeholder = { Text(stringResource(R.string.note_markdown)) },
                onSourceChange = state::save,
                active = tablet == null || tablet.rightBack,
                readOnly = state.busy || state.conflict,
                position = state.position,
                onQuote = tablet?.boundQuote(),
                flushController = state.flushController,
                modifier = Modifier.fillMaxWidth().weight(1f).then(
                    if (LocalFinishes.current.control == null) Modifier.clip(MaterialTheme.shapes.medium)
                    else Modifier.inputSurface().padding(3.dp)
                ),
            )
        }
        if (state.actionsOpen && !state.conflict) {
            NotePrompt(stringResource(R.string.note_actions), onDismiss = { state.actionsOpen = false }) {
                Column(Modifier.fillMaxWidth()) {
                    TextButton(onClick = {
                        val text = state.content
                        state.actionsOpen = false
                        context.writeClipboardText(text)
                        Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
                    }) { Text(stringResource(R.string.copy)) }
                    TextButton(onClick = {
                        state.actionsOpen = false
                        scope.launch {
                            if (state.finish()) onSendToAi(state.textState.text.toString())
                        }
                    }) { Text(stringResource(R.string.note_send_ai)) }
                    TextButton(onClick = {
                        state.actionsOpen = false
                        scope.launch {
                            if (state.finish()) state.appendOpen = true
                        }
                    }) { Text(stringResource(R.string.note_append)) }
                    if (!floating) TextButton(onClick = {
                        state.actionsOpen = false
                        readingOpen = true
                    }) { Text(stringResource(R.string.reading_appearance)) }
                    TextButton(onClick = {
                        state.flush()
                        state.actionsOpen = false
                        state.confirmDelete = true
                    }) { Text(stringResource(R.string.delete)) }
                }
            }
        }
        if (state.conflict) {
            NotePrompt(stringResource(R.string.tablet_note_changed)) {
                TextButton(onClick = { context.writeClipboardText(state.textState.text.toString()) }) { Text(stringResource(R.string.copy)) }
                TextButton(enabled = !state.busy, onClick = {
                    state.discard()
                    onClose()
                }) { Text(stringResource(R.string.tablet_discard)) }
                Button(enabled = !state.busy, onClick = {
                    scope.launch {
                        try {
                            if (state.saveCopy()) onClose()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Toast.makeText(context, R.string.workspace_editor_save_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                }) { Text(stringResource(R.string.tablet_save_as_note)) }
            }
        }
        if (state.confirmDelete && !state.conflict) {
            NotePrompt(stringResource(R.string.note_delete_confirm), onDismiss = { state.confirmDelete = false }) {
                TextButton(onClick = { state.confirmDelete = false }) { Text(stringResource(R.string.common_cancel)) }
                Button(onClick = {
                    state.flush()
                    state.confirmDelete = false
                    scope.launch {
                        try {
                            if (state.delete()) onClose()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Toast.makeText(context, R.string.workspace_editor_save_failed, Toast.LENGTH_SHORT).show()
                        }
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
            error = failure.message ?: failure.javaClass.simpleName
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
                                    else -> failure.message ?: failure.javaClass.simpleName
                                }
                            } catch (failure: Exception) {
                                error = failure.message ?: failure.javaClass.simpleName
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
