package me.rerere.rikkihub.ui.context

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.message.EditedFilePreview
import me.rerere.rikkihub.ui.components.message.extractEditedFilePaths
import me.rerere.rikkihub.ui.pages.chat.WorkDocument
import me.rerere.rikkihub.ui.pages.extensions.workspace.*
import me.rerere.rikkihub.ui.pages.notes.TabletNotes
import me.rerere.rikkihub.ui.theme.*
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.utils.JsonInstant
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

@Composable
internal fun TabletMaterial(tablet: TabletState, item: MaterialPage) = key(
    tablet.session.materialOwner?.toString(),
    // The hash of File contains an enum instance, which changes after process death.
    if (item is MaterialPage.File) "${item.workspace}\u0000${item.area.name}\u0000${item.path}" else item,
) {
    val session = tablet.session
    val pinned = tablet.pin?.takeIf { it.page == item }
    val workspaceId = when (item) {
        is MaterialPage.Reader -> item.file.workspace
        is MaterialPage.Folder -> item.workspace
        is MaterialPage.File -> item.workspace
        is MaterialPage.Preview -> item.workspace
        else -> null
    }
    val workspaces = koinInject<WorkspaceRepository>()
    val workspace = workspaceId?.let { id ->
        remember(id) { workspaces.getByIdFlow(id) }.collectAsStateWithLifecycle(null).value
    }
    val face = LocalFinishes.current
    var source by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val invalid = pinned != null && session.generation != pinned.generation
    val host = if (item is MaterialPage.File && !invalid) remember(item, retry) {
        WorkspaceEditorHost(session.position(item)).apply {
            expectedSource = pinned?.source
            onSourceChanged = { old, updated ->
                if (tablet.pin?.page == item) session.saved(item, old, updated)
            }
            onExit = { tablet.close() }
            onOpenFile = { path -> tablet.openFile(item.workspace, item.area, path) }
            onCompare = {
                session.comparing = it
                session.expanded = it
                session.right = true
            }
        }
    } else null
    if (host != null) {
        DisposableEffect(host) {
            tablet.editor = host
            onDispose { if (tablet.editor === host) tablet.editor = null }
        }
        val quote = tablet.boundQuote()
        SideEffect {
            host.onQuote = quote
            host.expectedSource = pinned?.source
            host.visible = tablet.rightVisible
            host.backEnabled = tablet.rightBack
        }
    }
    val title = when (item) {
        is MaterialPage.Reader -> item.file.path.substringAfterLast('/')
        is MaterialPage.Folder -> workspace?.name ?: stringResource(R.string.workspace_detail_tab_files)
        is MaterialPage.File -> item.path.substringAfterLast('/')
        is MaterialPage.Preview -> item.path.substringAfterLast('/')
        is MaterialPage.Note, MaterialPage.Notes -> stringResource(R.string.notes)
        is MaterialPage.Document -> stringResource(R.string.work_result)
        is MaterialPage.Attachment -> stringResource(if (item.image) R.string.photo else R.string.upload_file)
        MaterialPage.Board -> stringResource(R.string.board_default_name)
    }
    val subtitle = when (item) {
        is MaterialPage.File -> listOfNotNull(workspace?.name, item.area.name, item.path.substringBeforeLast('/', "")
            .takeIf(String::isNotEmpty)).joinToString(" / ")
        is MaterialPage.Reader -> workspace?.name
        is MaterialPage.Preview -> listOfNotNull(workspace?.name, item.path).joinToString(" / ")
        is MaterialPage.Note, MaterialPage.Notes, MaterialPage.Board -> tablet.recipientName
        else -> null
    }
    val pinSource = if (item is MaterialPage.File) host?.source else source
    Column(
        Modifier.fillMaxSize().background(face.paper)
            .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
    ) {
        @Composable
        fun Header(customTitle: (@Composable () -> Unit)? = null, actions: @Composable () -> Unit = {}) {
            CompositionLocalProvider(LocalContentColor provides face.barInk) {
                Row(
                    Modifier.fillMaxWidth().titleSurface()
                        .padding(horizontal = 4.dp).heightIn(min = 50.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!tablet.split && !session.expanded) {
                        IconButton(onClick = tablet::showChat, modifier = Modifier.testTag("tablet_to_chat")) {
                            TitleGlyph(Glyphs.Companion, stringResource(R.string.tablet_switch_chat))
                        }
                    }
                    if (session.stack.size > 1) {
                        IconButton(onClick = { tablet.close() }, modifier = Modifier.testTag("tablet_previous")) {
                            TitleGlyph(Glyphs.Back)
                        }
                    }
                    Column(Modifier.weight(1f).padding(start = 6.dp)) {
                        if (customTitle != null) customTitle() else Text(title, maxLines = 1, style = MaterialTheme.typography.titleSmall, overflow = TextOverflow.Ellipsis)
                        if (!subtitle.isNullOrBlank()) Text(
                            subtitle, maxLines = 1, style = MaterialTheme.typography.labelSmall,
                            color = face.barInk.copy(alpha = .72f), overflow = TextOverflow.Ellipsis,
                        )
                    }
                    actions()
                    if (tablet.pin != null && pinned == null) {
                        IconButton(onClick = { tablet.pin?.let { tablet.open(it.page) } }, modifier = Modifier.testTag("tablet_return_pin")) {
                            TitleGlyph(Glyphs.Undo, stringResource(R.string.tablet_pinned))
                        }
                    }
                    if (pinned != null || pinSource != null) {
                        TextButton(
                            modifier = Modifier.testTag("tablet_pin"),
                            onClick = {
                                if (pinned != null) tablet.leave { session.setPin(null) }
                                else tablet.leave {
                                    val identity = host?.source ?: source
                                    val epoch = session.generation
                                    if (identity != null && epoch != null) session.setPin(MaterialPin(item, identity, epoch))
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp),
                        ) {
                            Text(stringResource(if (pinned == null) R.string.tablet_pin else R.string.tablet_unpin),
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 96.dp))
                        }
                    }
                    if (tablet.wide && !session.comparing) {
                        IconButton(onClick = {
                            session.right = true
                            session.expanded = !session.expanded
                        }, modifier = Modifier.testTag("tablet_expand")) {
                            if (session.expanded) TitleGlyph(Glyphs.Window, stringResource(R.string.tablet_restore))
                            else TitleGlyph(Glyphs.Fullscreen)
                        }
                    }
                    IconButton(onClick = { tablet.close(all = true) }, modifier = Modifier.testTag("tablet_close")) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.material_close))
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
        }
        if (!invalid && (item == MaterialPage.Notes || item is MaterialPage.Note)) {
            key(retry) {
                TabletNotes(tablet, item, { source = it }, { retry++ }) { heading, actions ->
                    Header(heading, actions)
                }
            }
            return@Column
        }
        if (item is MaterialPage.Reader) {
            WorkspaceReaderPage(item.file.workspace, item.file.area, item.file.path, item.source) { name, action ->
                Header({ Text(name, maxLines = 1, style = MaterialTheme.typography.titleSmall, overflow = TextOverflow.Ellipsis) }, action)
            }
            return@Column
        }
        Header()
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
            key(retry) {
                if (invalid) {
                    Unavailable { retry++ }
                } else when (item) {
                    is MaterialPage.Folder -> TabletFiles(tablet, item)
                    is MaterialPage.File -> Box(
                        Modifier.widthIn(max = if (session.comparing) Dp.Unspecified else 960.dp).fillMaxSize()
                    ) {
                        WorkspaceFileEditorPage(item.workspace, item.area, item.path, editorHost = host)
                    }
                    is MaterialPage.Preview -> Preview(tablet, item, pinned, { source = it }, { retry++ })
                    MaterialPage.Board -> tablet.board.Content()
                    MaterialPage.Notes, is MaterialPage.Note, is MaterialPage.Reader -> Unit
                    is MaterialPage.Attachment -> me.rerere.rikkihub.ui.components.message.TabletAttachment(
                        tablet, item, pinned?.source, { source = it }, { retry++ },
                    )
                    is MaterialPage.Document -> {
                        val work = koinInject<ChatService>().work
                        if (work == null) Unavailable { retry++ }
                        else WorkDocument(work, item.version, item.owner, tablet, item.digest, { source = it }) { tablet.close() }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Unavailable(retry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.tablet_missing))
        TextButton(onClick = retry) { Text(stringResource(R.string.workspace_editor_retry)) }
    }
}

@Composable
private fun TabletFiles(tablet: TabletState, folder: MaterialPage.Folder) {
    val id = folder.workspace
    CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner()) {
        val vm: WorkspaceDetailVM = koinViewModel(parameters = { parametersOf(id) })
        val state by vm.state.collectAsStateWithLifecycle()
        val session = tablet.session
        val directory = remember(vm) { session.materialOwner to id }
        LaunchedEffect(vm) { session.directories[directory]?.let { (area, path) -> vm.openDirectoryOnce(area, path) } }
        DisposableEffect(vm) {
            onDispose { session.directories[directory] = vm.state.value.run { area to path } }
        }
        BackHandler(tablet.rightBack) {
            if (vm.state.value.path.isNotBlank()) vm.goUp() else tablet.close()
        }
        Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (state.workspace?.bookMode == true) {
                    val nav = LocalNavController.current
                    TextButton(onClick = { nav.navigate(me.rerere.rikkihub.Screen.WorkspaceDetail(id)) }) {
                        Text(stringResource(R.string.workspace_mode_book))
                    }
                }
                IconButton(onClick = vm::refresh) {
                    Icon(HugeIcons.Refresh01, stringResource(R.string.workspace_editor_retry))
                }
            }
            WorkspaceFilesBrowser(
                id, vm, state, modifier = Modifier.weight(1f),
                onOpenTextFile = { area, path -> tablet.openFile(id, area, path) },
                backEnabled = tablet.rightBack,
            )
        }
    }
}

@Composable
private fun Preview(
    tablet: TabletState, item: MaterialPage.Preview, pinned: MaterialPin?, onSource: (String?) -> Unit, retry: () -> Unit,
) {
    val database = koinInject<AppDatabase>()
    val settings = koinInject<SettingsStore>()
    val workspace = koinInject<WorkspaceRepository>()
    val assistantId = Uuid.parse(item.assistant)
    val assistant = LocalSettings.current.getAssistantById(assistantId)
    val messageId = Uuid.parse(item.message)
    val chatId = Uuid.parse(item.chat)
    val sameBranch = tablet.activeChatId != chatId || messageId in tablet.messagePath
    val origin by remember(item) { workspace.getByIdFlow(item.workspace) }.collectAsStateWithLifecycle(null)
    val epochs by workspace.runtimeGate.epochsFlow(item.workspace).collectAsStateWithLifecycle()
    var available by remember { mutableStateOf<Boolean?>(null) }
    var readIdentity by remember { mutableStateOf(pinned?.source) }
    val scope = remember(item) {
        runCatching { me.rerere.workspace.WorkspaceFilesScope.normalize(item.cwd).takeIf { item.scoped } }
    }
    suspend fun owner(): String? {
        val previous = readIdentity?.substringBefore('/')
        val current = database.withTransaction {
            val chat = database.conversationDao().getConversationById(item.chat) ?: return@withTransaction null
            if (chat.assistantId != item.assistant || chat.workspaceCwd != item.cwd.orEmpty() ||
                chat.workspaceCwdScoped != item.scoped
            ) return@withTransaction null
            val dao = database.messageNodeDao()
            val nodes = if (previous == null) dao.findNodesContaining(item.chat, item.message)
                else listOfNotNull(dao.getNodeById(item.chat, previous.substringAfter(':')))
            val node = nodes.firstOrNull { row ->
                val selected = JsonInstant.decodeFromString<List<UIMessage>>(row.messages).getOrNull(row.selectIndex)
                selected?.id == messageId && item.path in extractEditedFilePaths(selected.parts, item.cwd, item.scoped)
            } ?: return@withTransaction null
            "${chat.generation}:${node.id}"
        } ?: return null
        if (previous != null && previous != current || settings.settingsFlow.value.getAssistantById(assistantId)
                ?.workspaceId?.toString() != item.workspace || tablet.activeChatId == chatId && messageId !in tablet.messagePath
        ) return null
        return current
    }
    fun unavailable() {
        available = false
        onSource(null)
    }
    LaunchedEffect(item, assistant?.workspaceId, sameBranch, origin, epochs.viewEpoch, tablet.rightVisible) {
        if (!tablet.rightVisible) return@LaunchedEffect
        try {
            val source = readIdentity?.substringAfter('/')
            if (origin == null || !sameBranch || assistant?.workspaceId?.toString() != item.workspace ||
                source != null && !workspace.matchesPreviewSource(item.workspace, item.path, scope.getOrThrow(), source)
            ) return@LaunchedEffect unavailable()
            // Selecting a different reply may only change message_node.select_index.
            database.invalidationTracker.createFlow("conversationentity", "message_node").collect {
                if (owner() == null) unavailable() else available = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { unavailable() }
    }
    val missing = stringResource(R.string.tablet_missing)
    suspend fun readPreview(): ByteArray {
        try {
            val before = owner() ?: throw WorkspaceRepository.EditorSourceChanged()
            val (bytes, source) = workspace.readEditorPreview(
                item.workspace, item.path, scope.getOrThrow(), readIdentity?.substringAfter('/'),
            )
            if (owner() != before || tablet.page != item || !tablet.rightVisible) throw WorkspaceRepository.EditorSourceChanged()
            readIdentity = "$before/$source"
            onSource(readIdentity)
            return bytes
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (readIdentity == null && e !is WorkspaceRepository.EditorSourceChanged) throw e
            unavailable()
            throw IllegalStateException(missing, e)
        }
    }
    when (available) {
        null -> CircularProgressIndicator()
        false -> Unavailable(retry)
        true -> {
            val actions = rememberCoroutineScope()
            val quote = tablet.boundQuote()
            val checkedQuote = remember(quote, readIdentity) {
                { text: String ->
                    actions.launch {
                        try {
                            readPreview()
                            quote(text)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) { tablet.message(R.string.tablet_missing) }
                    }
                    Unit
                }
            }
            EditedFilePreview(item.workspace, item.path, item.cwd, item.scoped, { tablet.close() },
                Modifier.navigationBarsPadding().imePadding(), backEnabled = tablet.rightBack,
                visible = tablet.rightVisible, readPreview = ::readPreview, onQuote = checkedQuote)
        }
    }
}
