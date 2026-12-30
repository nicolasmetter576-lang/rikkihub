package me.rerere.rikkihub.ui.context

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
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
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CommandLine
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.model.ChatWorkspaceSelection
import me.rerere.rikkihub.data.model.decodeWorkspaceSelectionColumn
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.workspaceImageContext
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.message.EditedFilePreview
import me.rerere.rikkihub.ui.components.message.extractEditedFilePaths
import me.rerere.rikkihub.ui.pages.chat.WorkDocument
import me.rerere.rikkihub.ui.pages.extensions.workspace.*
import me.rerere.rikkihub.ui.pages.notes.TabletNotes
import me.rerere.rikkihub.ui.theme.*
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.ai.ui.decodeStoredMessages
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
        is MaterialPage.Preview -> {
            val lineLabel = item.startLine?.takeIf { it > 1 || (item.endLine != null && item.endLine > it) }?.let { start ->
                if (item.endLine != null && item.endLine > start) "L$start–${item.endLine}" else "L$start"
            }
            listOfNotNull(workspace?.name, item.path, lineLabel).joinToString(" / ")
        }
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
        val settingsState = LocalSettings.current
        val activeAssistant = settingsState.getCurrentAssistant()
        val materialWorkspaceContext = remember(workspaceId, item) {
            when (item) {
                is MaterialPage.Preview -> workspaceImageContext(item.workspace, item.cwd, item.scoped)
                else -> workspaceId?.let { workspaceImageContext(it, null, false) }
            }
        }
        val materialUriHandler = rememberSafeUriHandler(
            workspaceContext = materialWorkspaceContext,
            onOpenWorkspaceLink = materialWorkspaceContext?.let { wsCtx ->
                { ref ->
                    val chat = tablet.activeChatId?.toString()
                    val assistantId = (item as? MaterialPage.Preview)?.assistant ?: activeAssistant.id.toString()
                    val cwd = (item as? MaterialPage.Preview)?.cwd
                    val scoped = (item as? MaterialPage.Preview)?.scoped ?: false
                    if (chat != null) {
                        tablet.open(
                            MaterialPage.Preview(
                                chat = chat,
                                assistant = assistantId,
                                workspace = wsCtx.workspaceId,
                                path = ref.guestPath,
                                cwd = cwd,
                                scoped = scoped,
                                message = "",
                                fallbackPath = ref.fallbackPath,
                                startLine = ref.lines?.first,
                                endLine = ref.lines?.last,
                                fromLink = true,
                            )
                        )
                    }
                }
            },
        )
        CompositionLocalProvider(LocalUriHandler provides materialUriHandler) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                key(retry) {
                    if (invalid) {
                        Unavailable { retry++ }
                    } else when (item) {
                        is MaterialPage.Folder -> TabletFiles(tablet, item)
                        is MaterialPage.File -> {
                            val initialReveal = remember(item) {
                                session.pendingReveal?.takeIf { it.first == item }?.second.orEmpty().also {
                                    if (session.pendingReveal?.first == item) session.pendingReveal = null
                                }
                            }
                            Box(
                                Modifier.widthIn(max = if (session.comparing) Dp.Unspecified else 960.dp).fillMaxSize()
                            ) {
                                WorkspaceFileEditorPage(item.workspace, item.area, item.path, reveal = initialReveal, editorHost = host)
                            }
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
    val nav = LocalNavController.current
    val workspaces = koinInject<WorkspaceRepository>()
    val allWorkspaces by remember(workspaces) { workspaces.listFlow() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val workspacesById = remember(allWorkspaces) { allWorkspaces.associateBy { it.id } }
    val switcherIds = tablet.workspaceIds.takeIf { it.size > 1 && id in it }.orEmpty()
    LaunchedEffect(tablet.workspaceIds, id) {
        if (tablet.activeChatId == tablet.session.materialOwner && tablet.workspaceIds.isNotEmpty() && id !in tablet.workspaceIds) {
            tablet.open(MaterialPage.Folder(tablet.workspaceIds.first()))
        } else if (tablet.activeChatId == tablet.session.materialOwner && tablet.workspaceIds.isEmpty()) {
            tablet.close()
        }
    }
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
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (switcherIds.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        switcherIds.forEachIndexed { index, wsId ->
                            val name = workspacesById[wsId]?.name ?: wsId.take(8)
                            val label = if (index == 0) {
                                "$name · ${stringResource(R.string.workspace_primary_badge)}"
                            } else name
                            FilterChip(
                                selected = wsId == id,
                                onClick = { if (wsId != id) tablet.open(MaterialPage.Folder(wsId)) },
                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                val activeWorkspace = state.workspace ?: workspacesById[id]
                if (activeWorkspace?.shellReady == true && !activeWorkspace.isSandbox) {
                    IconButton(onClick = { nav.navigate(Screen.WorkspaceTerminal(id)) }) {
                        Icon(HugeIcons.CommandLine, stringResource(R.string.workspace_terminal), Modifier.size(18.dp))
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
    val assistantId = remember(item.assistant) { Uuid.parseOrNull(item.assistant) }
    val assistant = assistantId?.let { LocalSettings.current.getAssistantById(it) }
    val chatId = remember(item.chat) { Uuid.parseOrNull(item.chat) }
    val chatLinkOnly = item.fromLink && item.message.isEmpty()
    val messageId = remember(item.message) { item.message.takeIf { it.isNotEmpty() }?.let(Uuid::parseOrNull) }
    val sameBranch = chatId != null && (
        chatLinkOnly || (messageId != null && (tablet.activeChatId != chatId || messageId in tablet.messagePath))
    )
    val origin by remember(item) { workspace.getByIdFlow(item.workspace) }.collectAsStateWithLifecycle(null)
    val epochs by workspace.runtimeGate.epochsFlow(item.workspace).collectAsStateWithLifecycle()
    var available by remember { mutableStateOf<Boolean?>(null) }
    var readIdentity by remember { mutableStateOf(pinned?.source) }
    var resolvedPath by remember(item) { mutableStateOf(item.path) }
    val scope = remember(item) {
        runCatching { me.rerere.workspace.WorkspaceFilesScope.normalize(item.cwd).takeIf { item.scoped } }
    }
    suspend fun owner(): String? {
        if (assistantId == null || chatId == null || (!chatLinkOnly && messageId == null)) return null
        val previous = readIdentity?.substringBefore('/')
        var selectionColumn: String? = null
        val current = database.withTransaction {
            val chat = database.conversationDao().getConversationById(item.chat) ?: return@withTransaction null
            if (chat.assistantId != item.assistant || chat.workspaceCwd != item.cwd.orEmpty() ||
                chat.workspaceCwdScoped != item.scoped
            ) return@withTransaction null
            selectionColumn = chat.workspaceSelection
            if (chatLinkOnly) {
                return@withTransaction "${chat.generation}:"
            }
            val dao = database.messageNodeDao()
            val nodes = if (previous == null) dao.findNodesContaining(item.chat, item.message)
                else listOfNotNull(dao.getNodeById(item.chat, previous.substringAfter(':')))
            val node = nodes.firstOrNull { row ->
                val selected = decodeStoredMessages(row.messages).getOrNull(row.selectIndex)
                selected != null && selected.id == messageId && (
                    item.fromLink || item.path in extractEditedFilePaths(selected.parts, item.cwd, item.scoped)
                )
            } ?: return@withTransaction null
            "${chat.generation}:${node.id}"
        } ?: return null
        val effectiveWorkspaceIds = when (val sel = decodeWorkspaceSelectionColumn(selectionColumn)) {
            is ChatWorkspaceSelection.Unlocked -> settings.settingsFlow.value.getAssistantById(assistantId)
                ?.workspaceIds?.map { it.toString() }.orEmpty()
            is ChatWorkspaceSelection.Locked -> sel.ids.map { it.toString() }
            is ChatWorkspaceSelection.Corrupted -> emptyList()
        }
        if (previous != null && previous != current || item.workspace !in effectiveWorkspaceIds ||
            (!chatLinkOnly && tablet.activeChatId == chatId && messageId !in tablet.messagePath)
        ) return null
        return current
    }
    fun unavailable() {
        available = false
        onSource(null)
    }
    LaunchedEffect(item, assistant?.workspaceIds, sameBranch, origin, epochs.viewEpoch, tablet.rightVisible) {
        if (!tablet.rightVisible) return@LaunchedEffect
        try {
            val source = readIdentity?.substringAfter('/')
            if (origin == null || !sameBranch ||
                source != null && !workspace.matchesPreviewSource(item.workspace, resolvedPath, scope.getOrThrow(), source)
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
            val filesScope = scope.getOrThrow()
            var targetPath = resolvedPath
            if (readIdentity == null) {
                val primaryStat = runCatching { workspace.statRootfsWithoutWake(item.workspace, targetPath, filesScope) }
                if (
                    item.fallbackPath != null && targetPath == item.path &&
                    (primaryStat.isFailure || primaryStat.getOrNull()?.let { !it.exists || !it.isFile } == true)
                ) {
                    val altStat = runCatching { workspace.statRootfsWithoutWake(item.workspace, item.fallbackPath, filesScope) }
                    if (altStat.getOrNull()?.let { it.exists && it.isFile } == true) {
                        targetPath = item.fallbackPath
                        resolvedPath = targetPath
                    } else {
                        val info = primaryStat.getOrThrow()
                        if (!info.exists || !info.isFile) throw java.io.FileNotFoundException("File not found: $targetPath")
                    }
                } else {
                    val info = primaryStat.getOrThrow()
                    if (!info.exists || !info.isFile) throw java.io.FileNotFoundException("File not found: $targetPath")
                }
            }
            val (bytes, source) = workspace.readEditorPreview(
                item.workspace, targetPath, filesScope, readIdentity?.substringAfter('/'),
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
            EditedFilePreview(
                workspaceId = item.workspace,
                path = resolvedPath,
                workspaceCwd = item.cwd,
                workspaceCwdScoped = item.scoped,
                onDismiss = { tablet.close() },
                modifier = Modifier.navigationBarsPadding().imePadding(),
                startLine = item.startLine,
                endLine = item.endLine,
                showCloseButton = false,
                backEnabled = tablet.rightBack,
                visible = tablet.rightVisible,
                readPreview = ::readPreview,
                onQuote = checkedQuote,
                onOpenEditor = { relativePath, reveal ->
                    tablet.openFile(item.workspace, me.rerere.workspace.WorkspaceStorageArea.FILES, relativePath, reveal)
                },
            )
        }
    }
}
