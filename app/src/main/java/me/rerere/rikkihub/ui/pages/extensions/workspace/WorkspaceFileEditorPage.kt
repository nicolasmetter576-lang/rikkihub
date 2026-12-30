package me.rerere.rikkihub.ui.pages.extensions.workspace

import me.rerere.rikkihub.ui.components.ai.cliRuntime
import me.rerere.rikkihub.ui.components.ai.label
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoHandler
import me.rerere.rikkihub.data.ai.zaizao.ZaizaoHandler
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.rememberScrollState
import me.rerere.rikkihub.ui.components.ui.AppBarAction
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.hugeicons.stroke.TextFont
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.FolderOpen
import me.rerere.hugeicons.stroke.Layout2Column
import me.rerere.hugeicons.HugeIcons
import androidx.compose.material3.IconButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import android.content.ClipData
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.widthIn
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import java.io.File
import androidx.compose.ui.platform.testTag
import me.rerere.hugeicons.stroke.BookOpen01
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoCandidate
import me.rerere.rikkihub.data.ai.zaizao.ZaizaoException
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.workspaceFileExtension
import me.rerere.rikkihub.ui.components.webview.WebView
import me.rerere.rikkihub.ui.components.webview.rememberWebViewState
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceTextSnapshot
import org.koin.compose.koinInject
import me.rerere.rikkihub.data.ai.UsageRecorder
import androidx.compose.foundation.clickable
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.flowOf
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.ai.qubagu.QubaguRefiner
import me.rerere.rikkihub.data.ai.qubagu.Qubagu
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.ReadingScene
import androidx.compose.ui.unit.IntSize

/**
 * The editor page: the file being written, and a reference side the user swipes to (or opens with the
 * 对照 button) to read or edit a second file of the workspace next to it. The reference side starts as
 * the workspace file list at the main file's folder; a text file picked there opens on that side.
 */
@Composable
internal fun WorkspaceFileEditorPage(
    id: String,
    area: WorkspaceStorageArea,
    path: String,
    reveal: String = "",
    editorHost: WorkspaceEditorHost? = null,
) {
    if (editorHost == null) {
        WorkspaceEditorContent(id, area, path, reveal, null)
    } else key(id, area.name, path) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner()) {
            WorkspaceEditorContent(id, area, path, reveal, editorHost)
        }
    }
}

@Composable
private fun WorkspaceEditorContent(
    id: String,
    area: WorkspaceStorageArea,
    path: String,
    reveal: String,
    editorHost: WorkspaceEditorHost?,
) {
    val nav = LocalNavController.current
    val toaster = LocalToaster.current
    val sameFileMessage = stringResource(R.string.workspace_reference_same_file)
    val unavailable = stringResource(R.string.workspace_editor_unavailable)
    val scope = rememberCoroutineScope()
    // "AREA\u0000path" of the reference file; null = its side shows the file list.
    var referenceTarget by rememberSaveable(id, area, path) { mutableStateOf<String?>(null) }
    var showReference by rememberSaveable(id, area, path) { mutableStateOf(false) }
    var comparing by rememberSaveable(id, area, path) { mutableStateOf(false) }
    val pageVisible = editorHost?.visible != false
    val backEnabled = editorHost?.backEnabled != false && pageVisible
    fun compare(value: Boolean) {
        showReference = value
        comparing = value
        editorHost?.onCompare?.invoke(value)
    }
    val mainHandle = remember(id, area, path) { WorkspaceEditorPaneHandle() }
    val referenceHandle = remember(id, area, path) { WorkspaceEditorPaneHandle() }
    val repository = koinInject<WorkspaceRepository>()
    val workspace by remember(id, repository) { repository.getByIdFlow(id) }.collectAsStateWithLifecycle(initialValue = null)
    val remotePollEnabled = workspace?.remoteEnabled == true && area == WorkspaceStorageArea.FILES
    val diskChanges = remember(id, repository) {
        repository.runtimeGate.epochsFlow(id).map { it.viewEpoch }.distinctUntilChanged().drop(1).map { Unit }
    }
    val reference = referenceTarget?.let { target ->
        val (targetArea, targetPath) = target.split('\u0000', limit = 2)
        WorkspaceStorageArea.valueOf(targetArea) to targetPath
    }

    fun openFile(target: String) {
        if (editorHost != null) editorHost.onOpenFile(target)
        else {
            mainHandle.discardCleanDraft()
            referenceHandle.discardCleanDraft()
            nav.popBackStack()
            nav.navigate(Screen.WorkspaceFileEditor(id, area.name, target))
        }
    }

    suspend fun flushPanes(): Boolean {
        do {
            if (!mainHandle.flush()) {
                showReference = false
                return false
            }
            if (reference != null && !referenceHandle.flush()) {
                showReference = true
                return false
            }
        } while (mainHandle.blocksLeave() || referenceHandle.blocksLeave())
        return true
    }

    if (editorHost != null) {
        SideEffect {
            editorHost.pending = { mainHandle.blocksLeave() || referenceHandle.blocksLeave() }
            editorHost.saveAll = ::flushPanes
            editorHost.selectionTarget = if (comparing || showReference) null else ({ mainHandle.prepare?.invoke() })
        }
        DisposableEffect(editorHost) {
            onDispose {
                editorHost.pending = null
                editorHost.saveAll = null
                editorHost.selectionTarget = null
            }
        }
    }
    BackHandler(enabled = backEnabled && comparing && !showReference) { compare(false) }
    WorkspaceEditorPanes(
        showSecond = showReference,
        compare = comparing,
        onShowSecondChange = { second, alongside ->
            showReference = second
            if (!alongside) {
                comparing = second
                editorHost?.onCompare?.invoke(second)
            }
        },
        first = { visible, active, alongside ->
            WorkspaceFileEditorPane(
                rememberWorkspaceEditorDocument(id, area, path), WorkspaceEditorPaneRole.MAIN, active && backEnabled,
                visible = visible && pageVisible,
                host = editorHost,
                embeddedActions = editorHost != null && !comparing,
                workspaceName = workspace?.name,
                beforeOpen = ::flushPanes,
                onExit = {
                    referenceHandle.discardCleanDraft()
                    if (editorHost != null) editorHost.onExit() else nav.popBackStack()
                },
                onSwitch = {
                    scope.launch {
                        if (alongside || flushPanes()) compare(!alongside)
                    }
                },
                reveal = reveal,
                onOpenFile = ::openFile,
                handle = mainHandle,
                diskChanges = diskChanges,
                remotePollEnabled = remotePollEnabled,
                // Unsaved reference edits keep the page open: that side asks first.
                beforeLeave = {
                    if (!referenceHandle.blocksLeave()) true else {
                        showReference = true
                        referenceHandle.requestLeave()
                        false
                    }
                },
            )
        },
        second = { visible, active ->
            if (reference == null) {
                WorkspaceReferenceBrowser(
                    workspaceId = id,
                    startArea = area,
                    startDirectory = path.substringBeforeLast('/', missingDelimiterValue = ""),
                    active = active && backEnabled,
                    onOpen = { openedArea, openedPath ->
                        scope.launch {
                            val same = try {
                                repository.EditorFile(id, area, path).sameTarget(openedArea, openedPath)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                toaster.show(unavailable, type = ToastType.Error)
                                return@launch
                            }
                            if (referenceTarget != null || !showReference && !comparing) return@launch
                            if (same) {
                                compare(false)
                                toaster.show(sameFileMessage, type = ToastType.Info)
                            } else referenceTarget = "${openedArea.name}\u0000$openedPath"
                        }
                    },
                    onShowMain = { compare(false) },
                )
            } else {
                key(referenceTarget) {
                    CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner()) {
                        WorkspaceFileEditorPane(
                            rememberWorkspaceEditorDocument(id, reference.first, reference.second), WorkspaceEditorPaneRole.REFERENCE, active && backEnabled,
                            visible = visible && pageVisible,
                            workspaceName = workspace?.name,
                            beforeOpen = ::flushPanes,
                            onExit = {
                                referenceHandle.discardCleanDraft()
                                referenceTarget = null
                            },
                            onSwitch = { compare(false) },
                            handle = referenceHandle,
                            diskChanges = diskChanges,
                            remotePollEnabled = workspace?.remoteEnabled == true && reference.first == WorkspaceStorageArea.FILES,
                        )
                    }
                }
            }
        },
    )
}

internal enum class WorkspaceEditorPaneRole { MAIN, REFERENCE }

/** The text file an editor pane shows: where it is read from and saved to. */
internal class WorkspaceEditorDocument(
    /** Unique per file: keys the pane's drafts and view models. */
    val key: String,
    val fileName: String,
    /** Shown in the status bar. */
    val displayPath: String,
    val editable: Boolean,
    val read: suspend (source: String?, cleanRevision: String?) -> Pair<WorkspaceTextSnapshot, String?>,
    val write: suspend (text: String, revision: String, source: String?, reply: WorkspaceRepository.ReplyEdit?) -> Pair<String, String?>,
    /** Lightweight single-file remote change check; null = fall back to [read]. */
    val checkRemoteChanged: (suspend (expectedRevision: String, source: String?) -> WorkspaceTextSnapshot?)? = null,
    /** Opens the paged reading mode on this file (workspace Markdown / text files); null = not offered. */
    val openReader: (() -> Unit)? = null,
    val reviewEndpoint: (suspend (source: String) -> String?)? = null,
)

@Composable
private fun rememberWorkspaceEditorDocument(id: String, area: WorkspaceStorageArea, path: String): WorkspaceEditorDocument {
    val repository = koinInject<WorkspaceRepository>()
    val nav = LocalNavController.current
    return remember(id, area, path) {
        val file = repository.EditorFile(id, area, path)
        WorkspaceEditorDocument(
            key = "$id\u0000$area\u0000$path",
            fileName = path.substringAfterLast('/').ifBlank { path },
            displayPath = workspaceGuestPath(area, path),
            editable = true,
            read = file::read,
            write = file::write,
            checkRemoteChanged = file::poll,
            reviewEndpoint = file::reviewEndpoint,
            openReader = { nav.navigate(Screen.WorkspaceReader(id, area.name, path)) }.takeIf { isReadableName(path) },
        )
    }
}

/** Saves or prompts for this pane before a page-level action. */
internal class WorkspaceEditorPaneHandle {
    var blocksLeave: () -> Boolean = { false }
    var requestLeave: () -> Unit = {}
    var flushEdits: suspend () -> Boolean = { false }
    var discardCleanDraft: () -> Unit = {}
    var prepare: (suspend () -> WorkspaceReplyTarget?)? = null

    suspend fun flush(): Boolean = flushEdits()
}

/** Source is the only editable state. VM retains state across configuration changes; Bundle
 * holds only a UUID, with source, selection, CAS baseline AND opened text in the private noBackup draft.
 * Autosaves (CAS) once input pauses; a failure pauses autosave, never retries. Revert restores the
 * text the file had when opened, as one undoable edit that autosave then writes back.
 *
 * One side of [WorkspaceFileEditorPage]. [active] = the side on screen: it owns the back key, and the
 * side that slides away saves at once. [onExit] runs once the file can be left (saved, or discarded):
 * MAIN leaves the page, REFERENCE goes back to the file list. [onSwitch] slides to the other side
 * (null: there is no other side, as in the file manager).
 */
@Composable
internal fun WorkspaceFileEditorPane(
    document: WorkspaceEditorDocument,
    role: WorkspaceEditorPaneRole,
    active: Boolean,
    onExit: () -> Unit,
    onSwitch: (() -> Unit)?,
    beforeLeave: () -> Boolean = { true },
    visible: Boolean = active,
    host: WorkspaceEditorHost? = null,
    embeddedActions: Boolean = false,
    workspaceName: String? = null,
    beforeOpen: (suspend () -> Boolean)? = null,
    handle: WorkspaceEditorPaneHandle? = null,
    /** Text to select and scroll to once, when the file first opens; empty = none. */
    reveal: String = "",
    onOpenFile: ((String) -> Unit)? = null,
    diskChanges: Flow<Unit> = emptyFlow(),
    remotePollEnabled: Boolean = false,
) {
    val tuiqiaoHandler = koinInject<TuiqiaoHandler>()
    val zaizaoHandler = koinInject<ZaizaoHandler>()
    val runtime = cliRuntime()
    val tuiqiaoCache = koinInject<WorkspaceTuiqiaoCache>()
    val zaizaoCache = koinInject<WorkspaceZaizaoCache>()
    val settingsStore = koinInject<SettingsStore>()
    val tavernRuntime = koinInject<TavernRuntime>()
    val providerManager = koinInject<ProviderManager>()
    val usageRecorder = koinInject<UsageRecorder>()
    val toaster = LocalToaster.current
    val nav = LocalNavController.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val draftStore = remember {
        WorkspaceEditorDraftStore(File(context.noBackupFilesDir, WorkspaceEditorDraftStore.DIR_NAME),
            onError = { Log.w(DRAFT_LOG_TAG, "workspace editor draft io failure", it) })
    }
    var leaveTarget by rememberSaveable(document.key) { mutableStateOf<String?>(null) }
    fun exit() {
        val target = leaveTarget
        val open = onOpenFile
        if (target != null && open != null) open(target) else onExit()
    }
    val editable = document.editable
    val fileName = document.fileName
    val extension = workspaceFileExtension(fileName)
    val supportsWebPreview = extension in setOf("html", "htm", "svg")
    val isMarkdown = isWorkspaceMarkdownFile(fileName)
    val fileKey = document.key
    var showWebPreview by rememberSaveable(fileKey) { mutableStateOf(supportsWebPreview && reveal.isEmpty()) }
    val draftVm: WorkspaceEditorDraftViewModel = viewModel(key = "workspace-editor:$fileKey") {
        WorkspaceEditorDraftViewModel()
    }.also { it.draftStore = draftStore }
    val textState = draftVm.textState
    fun bindSource(next: String?) {
        val previous = draftVm.source ?: host?.expectedSource
        draftVm.source = next
        if (host != null) {
            host.source = next
            host.sourceChanged = false
            if (previous != null && next != null && previous != next) {
                if (host.position.source == previous) host.position.source = next
                host.onSourceChanged(previous, next)
            }
        }
    }
    val tableFlush = remember(fileKey) { WorkspaceEditorFlushController() }
    rememberSaveable(fileKey, saver = Saver<WorkspaceEditorDraftViewModel, String>(
        save = { current ->
            tableFlush.flushNow()
            if (!current.hasLiveDraft(fileKey)) null else {
                val text = current.textState.text
                val original = current.originalText
                if (original != null && text.sameTextAs(original) && current.openedText == original) {
                    if (current.draftToken != null) current.discardBoundDraft()
                    null
                } else {
                    val selection = current.textState.selection
                    val fingerprint = workspaceEditorDraftFingerprint(text)
                    val verify = current.source != null && (current.saving.value || current.autoSavePause != null)
                    if (current.persistedVerify == verify && current.persistedSource == current.source &&
                        current.persistedDraftFingerprint == fingerprint && current.persistedSelection == selection &&
                        current.persistedBaselineRevision == current.baselineRevision && draftStore.hasDraft(current.draftToken)) current.draftToken
                    else {
                        val token = draftStore.save(fileKey, text, selection.start, selection.end, current.draftToken,
                            current.originalText, current.baselineRevision, current.openedText, current.source, verify)
                        if (token != null) {
                            current.bindDraftToken(token, fingerprint, selection, verify)
                            token
                        } else current.draftToken?.takeIf { draftStore.hasDraft(it) }
                    }
                }
            }
        },
        restore = { token ->
            val draft = draftStore.restore(token)
            if (draft != null && draft.fileKey == fileKey) draftVm.adoptRestoredDraft(
                draft.text, draft.selStart, draft.selEnd, token, fileKey, draft.originalText, draft.revision, draft.openedText, draft.source,
                draft.verifyBeforeSaving)
            draftVm
        },
    )) { draftVm }
    var loading by remember(fileKey) { mutableStateOf(true) }
    var loadError by remember(fileKey) { mutableStateOf(false) }
    var saving by draftVm.saving
    var applyingReply by draftVm.applyingReply
    val position = host?.position ?: remember(fileKey) { WorkspaceEditorPosition() }
    var leaveConfirm by rememberSaveable(fileKey) { mutableStateOf(false) }
    var flushConfirm by rememberSaveable(fileKey) { mutableStateOf(false) }
    var reloadConfirm by rememberSaveable(fileKey) { mutableStateOf(false) }
    var loadRetry by rememberSaveable(fileKey) { mutableStateOf(0) }
    var closeWhenSaved by remember(fileKey) { mutableStateOf(false) }
    // Read fresh by save/leave: they also run from effects, after the composition that built them.
    fun isDirty() = tableFlush.hasPendingEdits || draftVm.originalText == null || !textState.text.sameTextAs(draftVm.originalText)
    fun hasValidBaseline() = draftVm.originalText != null && draftVm.baselineRevision?.matches(Regex("[0-9a-f]{64}")) == true
    fun canAutoSave() = !applyingReply && editable && !loading && !loadError && hasValidBaseline() && draftVm.autoSavePause == null
    fun mustVerify() = draftVm.autoSavePause == WorkspaceEditorAutoSavePause.CONFLICT ||
        draftVm.autoSavePause == WorkspaceEditorAutoSavePause.UNVERIFIED ||
        draftVm.autoSavePause == WorkspaceEditorAutoSavePause.UNCONFIRMED
    val dirtyState = remember(draftVm, textState, tableFlush) {
        derivedStateOf {
            tableFlush.hasPendingEdits || draftVm.originalText == null || !textState.text.sameTextAs(draftVm.originalText)
        }
    }
    val canRevertState = remember(draftVm, textState, tableFlush) {
        derivedStateOf {
            val opened = draftVm.openedText
            opened != null && (tableFlush.hasPendingEdits || !textState.text.sameTextAs(opened))
        }
    }
    val validBaseline = hasValidBaseline()
    var verifying by remember(fileKey) { mutableStateOf(false) }
    var verification by remember(fileKey) { mutableStateOf<Triple<WorkspaceTextSnapshot, String?, String?>?>(null) }
    val savedMessage = stringResource(R.string.workspace_editor_saved)
    val failedMessage = stringResource(R.string.workspace_editor_save_failed)
    val conflictMessage = stringResource(R.string.workspace_editor_conflict)
    val revertedMessage = stringResource(R.string.workspace_editor_reverted)
    val revealMissingMessage = stringResource(R.string.workspace_editor_reveal_missing)
    val tuiqiaoReplacedMessage = stringResource(R.string.tuiqiao_replaced)
    val tuiqiaoChangedMessage = stringResource(R.string.tuiqiao_source_changed)
    val tuiqiaoCopiedMessage = stringResource(R.string.tuiqiao_copied)
    val tuiqiaoEmptyMessage = stringResource(R.string.tuiqiao_error_empty)
    val tuiqiaoVm: WorkspaceTuiqiaoViewModel = viewModel(key = "workspace-tuiqiao:$fileKey") {
        WorkspaceTuiqiaoViewModel(tuiqiaoCache, settingsStore, fileKey, tuiqiaoHandler, runtime)
    }
    val zaizaoVm: WorkspaceZaizaoViewModel = viewModel(key = "workspace-zaizao:$fileKey") {
        WorkspaceZaizaoViewModel(zaizaoCache, settingsStore, fileKey, zaizaoHandler)
    }
    // 推敲 replaces source text, so it needs what autosave needs; only file types enabled in its settings.
    val tuiqiaoConfig = LocalSettings.current.tuiqiao
    val canTuiqiao = editable && tuiqiaoConfig.enabledFor(fileName) && !loading && !loadError &&
        validBaseline && draftVm.autoSavePause == null
    // A sheet left open while 推敲 stopped being available (file type turned off in its settings,
    // autosave paused) could no longer replace anything: close it. Not keyed on `loading`, which is
    // briefly true after a configuration change while the sheet's request keeps running.
    val tuiqiaoTurnedOff = !tuiqiaoConfig.enabledFor(fileName) || draftVm.autoSavePause != null
    LaunchedEffect(tuiqiaoTurnedOff) {
        if (tuiqiaoTurnedOff && tuiqiaoVm.session != null) tuiqiaoVm.close()
        if (tuiqiaoTurnedOff && zaizaoVm.shown != null) zaizaoVm.close()
    }
    val onTuiqiao: ((Int, Int) -> Unit)? = if (!canTuiqiao) null else { start, end ->
        tableFlush.flushNow()
        when (tuiqiaoVm.open(fileName, textState.text.toString(), start, end)) {
            null -> Unit
            else -> toaster.show(tuiqiaoEmptyMessage, type = ToastType.Info)
        }
    }
    // 再造 works wherever 推敲 does (same file types and the same need for a working autosave).
    val onZaizao: ((Int, Int) -> Unit)? = if (!canTuiqiao) null else { start, end ->
        tableFlush.flushNow()
        when (zaizaoVm.open(fileName, textState.text.toString(), start, end)) {
            null -> Unit
            else -> toaster.show(tuiqiaoEmptyMessage, type = ToastType.Info)
        }
    }
    // 八股 marks need what autosave needs too: applying a suggestion edits the file.
    val canQubagu = editable && workspaceFormatKind(fileName) != null && !loading && !loadError && validBaseline && draftVm.autoSavePause == null
    val qubaguVm: WorkspaceQubaguViewModel = viewModel(key = "workspace-qubagu:$fileKey") {
        val engine = Qubagu(tavernRuntime.regexFactory)
        WorkspaceQubaguViewModel(engine, QubaguRefiner(engine, providerManager, usageRecorder), settingsStore)
    }
    LaunchedEffect(canQubagu) {
        if (!canQubagu && qubaguVm.active) qubaguVm.stop()
    }
    val qubaguMessages = mapOf(
        WorkspaceQubaguScan.NO_RULES to stringResource(R.string.qubagu_scan_no_rules),
        WorkspaceQubaguScan.NOTHING_FOUND to stringResource(R.string.qubagu_test_none),
        WorkspaceQubaguScan.TOO_LARGE to stringResource(R.string.qubagu_scan_too_large, WorkspaceQubaguViewModel.MAX_CHARS),
    )
    val qubaguChangedMessage = stringResource(R.string.qubagu_scan_changed)
    val qubagu = if (!canQubagu) null else WorkspaceEditorQubagu(
        active = qubaguVm.active,
        scanning = qubaguVm.scanning,
        marks = qubaguVm.marks?.marks.orEmpty(),
        onToggle = {
            if (qubaguVm.active) qubaguVm.stop()
            else {
                tableFlush.flushNow()
                qubaguVm.start(textState.text.toString()) { result -> qubaguMessages[result]?.let { toaster.show(it, type = ToastType.Info) } }
            }
        },
        onOpen = qubaguVm::open,
    )
    // Anything else that changes the text under the marks (Revert, a restored draft) closes them.
    LaunchedEffect(qubaguVm) {
        snapshotFlow { textState.text to qubaguVm.marks }.collect { (text, marks) ->
            if (marks != null && !marks.matches(text)) {
                qubaguVm.stop()
                toaster.show(qubaguChangedMessage, type = ToastType.Info)
            }
        }
    }
    /** Applies one mark's replacement to the text (one undoable, autosaved edit) if the marks still match the text. */
    fun applyQubagu(change: Pair<WorkspaceQubaguEdit, WorkspaceQubaguMarks>) {
        val marks = qubaguVm.marks ?: return
        if (!marks.matches(textState.text)) {
            qubaguVm.stop()
            toaster.show(qubaguChangedMessage, type = ToastType.Error)
            return
        }
        val (edit, next) = change
        textState.edit {
            replace(edit.start, edit.end, edit.text)
            selection = TextRange(edit.start + edit.text.length)
        }
        qubaguVm.update(next)
    }
    val clipboard = LocalClipboard.current
    fun copyTuiqiao(candidate: TuiqiaoCandidate) {
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("tuiqiao", candidate.text)))
            toaster.show(tuiqiaoCopiedMessage, type = ToastType.Success)
        }
    }
    /** Replaces the session's range if it still holds the original text: one undoable edit, autosaved. */
    fun applyTuiqiao(candidate: TuiqiaoCandidate) {
        tableFlush.flushNow()
        val session = tuiqiaoVm.session ?: return
        val text = textState.text
        if (!canTuiqiao || session.end > text.length || text.substring(session.start, session.end) != session.original) {
            toaster.show(tuiqiaoChangedMessage, type = ToastType.Error)
            return
        }
        textState.edit {
            replace(session.start, session.end, candidate.text)
            selection = TextRange(session.start + candidate.text.length)
        }
        tuiqiaoVm.consumed()
        toaster.show(tuiqiaoReplacedMessage, type = ToastType.Success)
    }
    fun copyZaizao(draft: WorkspaceZaizaoDraft) {
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("zaizao", draft.result)))
            toaster.show(tuiqiaoCopiedMessage, type = ToastType.Success)
        }
    }
    /** Replaces the session's original if it is still where the session last saw it; the session stays kept. */
    fun applyZaizao(draft: WorkspaceZaizaoDraft) {
        tableFlush.flushNow()
        val entry = zaizaoVm.shown ?: return
        if (!canTuiqiao || !entry.matches(textState.text.toString())) {
            toaster.show(tuiqiaoChangedMessage, type = ToastType.Error)
            return
        }
        val start = entry.liveStart
        textState.edit {
            replace(start, entry.liveEnd, draft.result)
            selection = TextRange(start + draft.result.length)
        }
        entry.applied = true
        draft.work?.let { work -> scope.launch { runtime.discardLongText(work.task.taskId, work.owner) } }
        zaizaoVm.close()
        toaster.show(tuiqiaoReplacedMessage, type = ToastType.Success)
    }

    fun requestLeave(target: String? = null) {
        tableFlush.flushNow()
        if (!beforeLeave()) return
        leaveTarget = target
        when {
            !saving && !(editable && draftVm.loadedFileKey == fileKey && isDirty()) -> {
                draftVm.discardBoundDraft()
                exit()
            }
            canAutoSave() -> closeWhenSaved = true // flush autosave, then close without asking
            else -> leaveConfirm = true
        }
    }
    var revealed by rememberSaveable(fileKey) { mutableStateOf(reveal.isEmpty()) }
    var revealRange by remember(fileKey) { mutableStateOf<TextRange?>(null) }
    LaunchedEffect(loading, loadError) {
        if (loading || loadError || revealed) return@LaunchedEffect
        revealed = true
        val found = QuoteLocator.locate(textState.text.toString(), reveal)
        if (found == null) toaster.show(revealMissingMessage, type = ToastType.Info)
        else {
            revealRange = TextRange(found.first, found.last + 1)
        }
    }
    // Writing drafts into the text needs what autosave needs, like 推敲.
    val canEditText = editable && !loading && !loadError && validBaseline && draftVm.autoSavePause == null && !qubaguVm.active
    /** [auto]: background save — silent on success, skipped when clean or paused; failure pauses it. */
    fun save(closeAfter: Boolean = false, auto: Boolean = false) {
        tableFlush.flushNow()
        if (saving || loading || loadError || !editable || !hasValidBaseline() || mustVerify()) return
        if (auto && (draftVm.autoSavePause != null || !isDirty())) return
        val frozenText = textState.text.toString()
        val expectedRevision = draftVm.baselineRevision ?: return
        saving = true
        draftVm.revisionEpoch++
        scope.launch {
            try {
                withContext(NonCancellable) {
                    val (revision, source) = document.write(frozenText, expectedRevision, draftVm.source, null)
                    if (draftVm.loadedFileKey != fileKey) return@withContext
                    // A later keystroke still belongs to the next save.
                    draftVm.originalText = frozenText
                    draftVm.baselineRevision = revision
                    bindSource(source)
                    draftVm.revisionEpoch++
                    draftVm.autoSavePause = null
                    position.revision = revision
                    position.source = source
                }
                if (draftVm.loadedFileKey != fileKey) return@launch
                if (!auto) {
                    toaster.show(savedMessage, type = ToastType.Success)
                    leaveConfirm = false
                    if (!isDirty()) flushConfirm = false
                }
                if (closeAfter && textState.text.sameTextAs(frozenText)) {
                    draftVm.resetSession()
                    exit()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (draftVm.loadedFileKey != fileKey) return@launch
                val conflict = error is WorkspaceFileRevisionConflictException || error is WorkspaceRepository.EditorSourceChanged
                draftVm.autoSavePause = when {
                    conflict -> WorkspaceEditorAutoSavePause.CONFLICT
                    error is WorkspaceRepository.UnconfirmedEditorWrite -> WorkspaceEditorAutoSavePause.UNCONFIRMED
                    else -> WorkspaceEditorAutoSavePause.FAILED
                }
                toaster.show(if (conflict) conflictMessage else failedMessage, type = ToastType.Error)
                if (closeAfter && auto) leaveConfirm = true
            } finally { saving = false }
        }
    }
    val latestSave by rememberUpdatedState(::save)
    val checkFailed = stringResource(R.string.workspace_editor_check_failed)
    val uncertainMessage = stringResource(R.string.workspace_editor_uncertain)
    val placeCursor = stringResource(R.string.workspace_editor_position_needed)
    suspend fun commitReply(
        before: String,
        after: String,
        range: IntRange,
        valid: () -> Boolean,
        publish: () -> Unit,
    ): Boolean {
        val revision = draftVm.baselineRevision ?: return false
        val source = draftVm.source ?: return false
        fun current() = draftVm.loadedFileKey == fileKey && draftVm.source == source &&
            draftVm.baselineRevision == revision && !tableFlush.hasPendingEdits &&
            draftVm.originalText == before && textState.text.sameTextAs(before) && valid()
        if (!canEditText || saving || mustVerify() || !current()) return false
        applyingReply = true
        saving = true
        draftVm.revisionEpoch++
        return try {
            withContext(NonCancellable) {
                val intent = WorkspaceRepository.ReplyEdit(range, ::current)
                val (next, origin) = document.write(after, revision, source, intent)
                if (draftVm.loadedFileKey != fileKey) return@withContext false
                // Only acknowledge the operation in a field that is still displaying the same baseline.
                if (!textState.text.sameTextAs(before) || tableFlush.hasPendingEdits) {
                    draftVm.autoSavePause = WorkspaceEditorAutoSavePause.CONFLICT
                    return@withContext false
                }
                publish()
                draftVm.originalText = after
                draftVm.baselineRevision = next
                bindSource(origin)
                draftVm.revisionEpoch++
                position.selection = textState.selection
                position.placed = true
                position.generation++
                position.revision = next
                position.source = origin
                true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = when (failure) {
                is WorkspaceFileRevisionConflictException, is WorkspaceRepository.EditorSourceChanged -> conflictMessage
                is WorkspaceRepository.UnconfirmedEditorWrite -> {
                    draftVm.autoSavePause = WorkspaceEditorAutoSavePause.UNCONFIRMED
                    uncertainMessage
                }
                else -> checkFailed
            }
            toaster.show(message, type = ToastType.Error)
            false
        } finally {
            applyingReply = false
            saving = false
        }
    }

    suspend fun replaceSelection(
        before: String,
        selected: TextRange,
        incoming: String,
        valid: () -> Boolean,
    ): Boolean {
        val start = selected.min
        val end = selected.max
        val after = before.replaceRange(start, end, incoming)
        if (after == before) return false
        val next = start + incoming.length
        return commitReply(before, after, start until end, valid) {
            textState.edit {
                replace(start, end, incoming)
                selection = TextRange(next)
            }
            draftVm.replies.record(before, after, start until end, start until next)
        }
    }

    fun historyStep(redo: Boolean) {
        if (applyingReply) return
        draftVm.replies.step(textState, redo) { next, range, publish ->
            val before = textState.text.toString()
            scope.launch {
                if (beforeOpen?.invoke() == false || !textState.text.sameTextAs(before)) return@launch
                commitReply(before, next, range, { scope.isActive && (host == null || host.saveAll != null) }, publish)
            }
        }
    }
    LaunchedEffect(fileKey) {
        runWorkspaceEditorAutoSave(textState, awaitIdle = { snapshotFlow { saving }.first { !it } }) {
            latestSave(false, true)
        }
    }
    LaunchedEffect(closeWhenSaved) {
        if (!closeWhenSaved) return@LaunchedEffect
        snapshotFlow { saving }.first { !it }
        closeWhenSaved = false
        when {
            !isDirty() -> {
                draftVm.resetSession()
                exit()
            }
            canAutoSave() -> save(closeAfter = true, auto = true)
            else -> leaveConfirm = true
        }
    }
    // The reference side's back key slides home; leaving it (for the file list) is its folder button.
    BackHandler(enabled = active && host == null) {
        if (role == WorkspaceEditorPaneRole.MAIN) requestLeave() else onSwitch?.invoke()
    }
    val refreshRequests = remember(fileKey) { MutableSharedFlow<Unit>(replay = 1) }
    LaunchedEffect(fileKey, visible) {
        if (visible) refreshRequests.tryEmit(Unit)
        else if (host == null) latestSave(false, true) // The side that slides away saves at once.
    }
    // Back in front with nothing unsaved: show what is on disk now, or the next key would end in a conflict.
    LifecycleResumeEffect(fileKey) {
        refreshRequests.tryEmit(Unit)
        onPauseOrDispose { }
    }
    fun canRefresh() = !loading && !loadError && !saving && !mustVerify() && draftVm.loadedFileKey == fileKey && hasValidBaseline() && !isDirty()
    LaunchedEffect(fileKey, diskChanges, visible) {
        if (!visible) return@LaunchedEffect
        merge(refreshRequests, diskChanges).collectLatest {
            if (!canRefresh()) return@collectLatest
            val revision = draftVm.baselineRevision
            val disk = try {
                document.read(draftVm.source, revision.takeIf { host?.expectedSource == null })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (host?.expectedSource != null && canRefresh() && draftVm.baselineRevision == revision) {
                    host.sourceChanged = failure is WorkspaceRepository.EditorSourceChanged
                    host.source = null
                    loadError = true
                }
                return@collectLatest
            }
            if (canRefresh() && draftVm.baselineRevision == revision) {
                bindSource(disk.second)
                if (disk.first.revision != revision) {
                    position.reset()
                    draftVm.adoptDiskText(disk.first.content, disk.first.revision)
                }
            }
        }
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val latestDocument by rememberUpdatedState(document)
    if (remotePollEnabled && visible) {
        LaunchedEffect(fileKey, lifecycleOwner) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                while (true) {
                    kotlinx.coroutines.delay(3_000L)
                    val doc = latestDocument
                    pollRemoteEditorOnce(
                        snapshotState = {
                            RemoteEditorPollState(
                                loading = loading,
                                loadError = loadError,
                                saving = saving,
                                editable = editable,
                                loadedFileMatches = draftVm.loadedFileKey == fileKey,
                                validBaseline = hasValidBaseline(),
                                dirty = isDirty(),
                                baselineRevision = draftVm.baselineRevision,
                                revisionEpoch = draftVm.revisionEpoch,
                                autoSavePaused = draftVm.autoSavePause != null,
                            )
                        },
                        checkChanged = { baseline ->
                            val poll = doc.checkRemoteChanged
                            if (poll == null) doc.read(draftVm.source, baseline).first.takeIf { it.revision != baseline }
                            else poll(baseline, draftVm.source)
                        },
                        onAdoptClean = { disk ->
                            position.reset()
                            draftVm.adoptDiskText(disk.content, disk.revision)
                        },
                        onConflict = {
                            draftVm.autoSavePause = WorkspaceEditorAutoSavePause.CONFLICT
                            toaster.show(conflictMessage, type = ToastType.Error)
                        },
                    )
                }
            }
        }
    }
    if (handle != null) {
        suspend fun flush(): Boolean {
            tableFlush.flushNow()
            snapshotFlow { saving }.first { !it }
            tableFlush.flushNow()
            while (editable && draftVm.loadedFileKey == fileKey && isDirty() && canAutoSave()) {
                val epoch = draftVm.revisionEpoch
                latestSave(false, true)
                snapshotFlow { saving }.first { !it }
                tableFlush.flushNow()
                if (draftVm.revisionEpoch <= epoch + 1 || draftVm.autoSavePause != null) break
            }
            if (!editable || draftVm.loadedFileKey != fileKey || !isDirty()) return true
            flushConfirm = true
            return false
        }
        suspend fun prepareReply(): WorkspaceReplyTarget? {
            if (host == null || !canEditText || !position.placed) {
                if (!position.placed) toaster.show(placeCursor, type = ToastType.Info)
                return null
            }
            if (beforeOpen?.invoke() == false || isDirty() || !position.placed) return null
            val before = textState.text.toString()
            val selected = position.selection
            if (selected.max > before.length) return null
            val generation = position.generation
            val epoch = draftVm.revisionEpoch
            val label = listOfNotNull(workspaceName, document.displayPath).joinToString(" · ")
            return WorkspaceReplyTarget(label, before.substring(selected.min, selected.max)) { text, replace, valid ->
                val incoming = text.replace("\r\n", "\n").replace('\r', '\n')
                if (incoming.isEmpty() || replace && selected.collapsed) return@WorkspaceReplyTarget false
                if (epoch != draftVm.revisionEpoch) return@WorkspaceReplyTarget false
                replaceSelection(before, if (replace) selected else TextRange(selected.end), incoming) {
                    host.selectionTarget != null && generation == position.generation && valid()
                }
            }
        }
        SideEffect {
            handle.prepare = ::prepareReply
            handle.blocksLeave = { saving || editable && draftVm.loadedFileKey == fileKey && isDirty() }
            handle.requestLeave = { requestLeave() }
            handle.flushEdits = ::flush
            handle.discardCleanDraft = {
                if (!saving && !(editable && draftVm.loadedFileKey == fileKey && isDirty())) {
                    draftVm.resetSession()
                }
            }
        }
        DisposableEffect(handle) {
            onDispose {
                handle.prepare = null
                handle.blocksLeave = { false }
                handle.requestLeave = {}
                handle.flushEdits = { false }
                handle.discardCleanDraft = {}
            }
        }
    }
    LaunchedEffect(fileKey, loadRetry) {
        if (draftVm.loadedFileKey == fileKey && !loadError) {
            if (draftVm.restoredFromDisk && document.checkRemoteChanged != null) {
                draftVm.reconnect(document, host?.expectedSource)?.let(::bindSource)
                draftVm.restoredFromDisk = false
            }
            if (draftVm.autoSavePause == null) host?.source = draftVm.source
            loading = false
            loadError = false
            refreshRequests.tryEmit(Unit)
            return@LaunchedEffect
        }
        loading = true
        loadError = false
        try {
            val (snapshot, source) = document.read(host?.expectedSource, null)
            bindSource(source)
            val anchor = position.takeIf { it.revision == snapshot.revision && it.source == source }
            if (anchor == null) position.reset()
            position.source = source
            position.revision = snapshot.revision
            textState.setTextAndPlaceCursorAtEnd(snapshot.content)
            if (anchor != null) textState.edit { selection = anchor.selection }
            draftVm.replies.clear()
            textState.undoState.clearHistory() // disk load is not an undoable source command
            draftVm.originalText = snapshot.content
            draftVm.baselineRevision = snapshot.revision
            draftVm.revisionEpoch++
            draftVm.openedText = snapshot.content
            draftVm.autoSavePause = null
            draftVm.loadedFileKey = fileKey
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is WorkspaceRepository.EditorSourceChanged) host?.sourceChanged = true
            loadError = true // Binary / invalid UTF-8 / permission / I/O: generic unavailable, no conversion.
        } finally { loading = false }
    }
    fun discardEdits(reload: Boolean) {
        if (saving) return
        tableFlush.flushNow()
        draftVm.resetSession()
        leaveConfirm = false
        reloadConfirm = false
        flushConfirm = false
        if (reload) {
            loadRetry++
        } else {
            exit()
        }
    }
    verification?.let { (disk, source, endpoint) ->
        me.rerere.rikkihub.ui.components.ui.AlertDialog(
            onDismissRequest = { verification = null },
            title = { Text(stringResource(R.string.workspace_editor_verify_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.sm)) {
                    Text(listOfNotNull(workspaceName, endpoint, document.displayPath).joinToString(" · "), style = MaterialTheme.typography.titleSmall)
                    SelectionContainer {
                        Column(Modifier.fillMaxWidth().heightIn(max = 170.dp).verticalScroll(rememberScrollState())) {
                            Text(disk.content)
                        }
                    }
                    Text(stringResource(R.string.workspace_editor_unsaved_title), style = MaterialTheme.typography.titleSmall)
                    SelectionContainer {
                        Column(Modifier.fillMaxWidth().heightIn(max = 170.dp).verticalScroll(rememberScrollState())) {
                            Text(textState.text.toString())
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    verification = null
                    draftVm.baselineRevision = disk.revision
                    draftVm.originalText = disk.content
                    bindSource(source)
                    draftVm.autoSavePause = null
                    save()
                }) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { verification = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    if (leaveConfirm || reloadConfirm || flushConfirm) WorkspaceEditorLeaveDialog(
        saving = saving,
        canSave = validBaseline && !reloadConfirm && !mustVerify(),
        onSave = { save(closeAfter = !flushConfirm) },
        onDiscard = { discardEdits(reload = reloadConfirm || flushConfirm) },
        onContinue = {
            leaveConfirm = false
            reloadConfirm = false
            flushConfirm = false
            leaveTarget = null
        },
    )
    val tuiqiaoSession = tuiqiaoVm.session
    if (tuiqiaoSession != null) {
        WorkspaceTuiqiaoSheet(
            session = tuiqiaoSession,
            entry = tuiqiaoVm.entry!!,
            onResume = tuiqiaoVm::resume,
            onSelectModel = { model, effort ->
                val source = textState.text.toString()
                if (tuiqiaoSession.end > source.length ||
                    source.substring(tuiqiaoSession.start, tuiqiaoSession.end) != tuiqiaoSession.original
                ) toaster.show(tuiqiaoChangedMessage, type = ToastType.Error)
                else if (tuiqiaoVm.select(source, model, effort) != null) toaster.show(tuiqiaoEmptyMessage)
            },
            status = tuiqiaoVm.status,
            slotStatus = tuiqiaoVm.slotStatus,
            items = tuiqiaoVm.items,
            config = tuiqiaoConfig,
            onModeChange = { tuiqiaoVm.regenerate(textState.text.toString(), it) },
            onExpandSentence = { tuiqiaoVm.expandToSentence(textState.text.toString()) },
            onExpandParagraph = { tuiqiaoVm.expandToParagraph(textState.text.toString()) },
            onRegenerate = { tuiqiaoVm.regenerate(textState.text.toString()) },
            onRetrySlot = tuiqiaoVm::retrySlot,
            onConfigChange = tuiqiaoVm::updateConfig,
            onOpenSettings = { nav.navigate(Screen.SettingTuiqiao) },
            onCopy = ::copyTuiqiao,
            onReplace = ::applyTuiqiao,
            onDismiss = tuiqiaoVm::close,
        )
    }
    val zaizaoEntry = zaizaoVm.shown
    if (zaizaoEntry != null) {
        val zaizaoErrorMessages = ZaizaoException.Reason.entries.associateWith { zaizaoErrorText(it, null) }
        fun reportZaizao(reason: ZaizaoException.Reason?) {
            reason?.let { toaster.show(zaizaoErrorMessages.getValue(it), type = ToastType.Info) }
        }
        WorkspaceZaizaoSheet(
            entry = zaizaoEntry,
            recent = LocalSettings.current.zaizao.recentRequirements,
            onExpandSentence = { reportZaizao(zaizaoVm.expandToSentence(textState.text.toString())) },
            onExpandParagraph = { reportZaizao(zaizaoVm.expandToParagraph(textState.text.toString())) },
            onSend = { reportZaizao(zaizaoVm.send()) },
            onAnother = zaizaoVm::another,
            onRetry = zaizaoVm::retry,
            onStop = zaizaoVm::stop,
            onContinueFrom = zaizaoVm::continueFrom,
            onForgetRecent = zaizaoVm::forgetRecent,
            onOpenSettings = { nav.navigate(Screen.SettingZaizao) },
            onCopy = ::copyZaizao,
            onReplace = ::applyZaizao,
            onDismiss = zaizaoVm::close,
        )
    }
    var translation by remember(fileKey, visible) { mutableStateOf<WorkspaceTranslation?>(null) }
    val currentTranslation by rememberUpdatedState(translation)
    val onTranslate: (() -> Unit)? = if (handle == null || draftVm.source == null || !canAutoSave()) null else ({
        val range = textState.selection
        when {
            range.collapsed || textState.text.subSequence(range.min, range.max).isBlank() ->
                toaster.show(context.getString(R.string.workspace_translate_select), type = ToastType.Info)
            else -> translation = WorkspaceTranslation(textState.text.toString(), range, fileKey)
        }
    })
    translation?.let { session ->
        val range = session.range
        fun current() = scope.isActive && currentTranslation === session && translation === session &&
            draftVm.loadedFileKey == fileKey &&
            textState.selection == range && textState.text.sameTextAs(session.before)
        val blocked = when {
            !current() || !canEditText -> tuiqiaoChangedMessage
            else -> null
        }
        WorkspaceTranslationSheet(
            session = session,
            markdown = isMarkdown,
            blocked = blocked,
            onApply = { replacement ->
                current() && beforeOpen?.invoke() != false && current() &&
                    replaceSelection(session.before, range, replacement, ::current)
            },
            onDismiss = { translation = null },
        )
    }
    val qubaguOpened = qubaguVm.opened
    val qubaguMark = qubaguOpened?.let { qubaguVm.marks?.marks?.getOrNull(it) }
    if (qubaguOpened != null && qubaguMark != null) {
        WorkspaceQubaguSheet(
            mark = qubaguMark,
            config = LocalSettings.current.qubagu,
            ai = qubaguVm.ai[qubaguMark.annotation],
            onIgnore = { qubaguVm.ignore(qubaguOpened) },
            onUndo = { qubaguVm.marks?.let { applyQubagu(it.undo(qubaguOpened)) } },
            onApply = { text ->
                qubaguVm.marks?.let { applyQubagu(it.apply(qubaguOpened, text)) }
                qubaguVm.dismiss()
            },
            onRequestAi = { qubaguVm.requestAi(qubaguOpened, textState.text.toString()) },
            onDismiss = qubaguVm::dismiss,
        )
    }
    var typographyOpen by remember(fileKey, role) { mutableStateOf(false) }
    var readingViewport by remember(fileKey, role) { mutableStateOf(IntSize.Zero) }
    if (typographyOpen) WorkspaceEditorTypographySheet(
        scene = ReadingScene.EDIT,
        viewport = if (visible && !loading && !loadError) readingViewport else IntSize.Zero,
        sample = textState.readingSample(position.lineStart),
        onDismiss = { typographyOpen = false },
    )
    var opening by remember(fileKey) { mutableStateOf(false) }
    fun openAfterSave(open: () -> Unit) {
        if (opening) return
        opening = true
        scope.launch {
            try {
                if (beforeOpen?.invoke() != false) open()
            } finally {
                opening = false
            }
        }
    }
    val opened = draftVm.openedText
    val revert: (() -> Unit)? = if (editable && !applyingReply && !loading &&
        !loadError && validBaseline && canRevertState.value && opened != null
    ) ({
        tableFlush.flushNow()
        textState.revertWorkspaceEditorTo(opened)
        toaster.show(revertedMessage, type = ToastType.Info)
    }) else null
    val allowSave = !saving && !mustVerify() && validBaseline && dirtyState.value
    val onToggleWebPreview: (() -> Unit)? = if (!supportsWebPreview || loading || loadError) null else ({
        if (!showWebPreview) tableFlush.flushNow()
        showWebPreview = !showWebPreview
    })
    val fileActions: (@Composable () -> Unit)? = if (!embeddedActions) null else ({
        WorkspaceEmbeddedFileActions(
            saving = saving,
            editable = editable,
            onSave = if (allowSave) ({ save() }) else null,
            onCompare = onSwitch?.takeIf { host?.source != null },
            onReader = document.openReader?.let { open -> { openAfterSave(open) } },
            onTypography = { typographyOpen = true },
            onRevert = revert,
            showingWebPreview = showWebPreview,
            onToggleWebPreview = onToggleWebPreview,
        )
    })
    Scaffold(
        topBar = {
            if (!embeddedActions) WorkspaceEditorTopBar(
                navigation = {
                    if (host != null) Unit
                    else if (role == WorkspaceEditorPaneRole.MAIN) AppBarAction(onClick = { requestLeave() }) { Text(stringResource(R.string.back)) }
                    else IconButton(onClick = { onSwitch?.invoke() }) {
                        Icon(HugeIcons.ArrowLeft01, contentDescription = stringResource(R.string.workspace_reference_back))
                    }
                },
                actions = {
                    if (role == WorkspaceEditorPaneRole.MAIN) {
                        if (onSwitch != null && (host == null || host.source != null)) IconButton(onClick = onSwitch) {
                            Icon(HugeIcons.Layout2Column, contentDescription = stringResource(R.string.workspace_reference_open))
                        }
                    } else IconButton(onClick = { requestLeave() }) {
                        Icon(HugeIcons.FolderOpen, contentDescription = stringResource(R.string.workspace_reference_files))
                    }
                    if (onToggleWebPreview != null) {
                        AppBarAction(onClick = onToggleWebPreview) {
                            Text(stringResource(if (showWebPreview) R.string.workspace_editor_source else R.string.workspace_editor_preview))
                        }
                    }
                    if (!loading && !loadError) {
                        document.openReader?.let { openReader ->
                            IconButton(
                                onClick = { openAfterSave(openReader) },
                                modifier = Modifier.testTag("workspace_editor_reader"),
                            ) {
                                Icon(HugeIcons.BookOpen01, contentDescription = stringResource(R.string.workspace_reader_open))
                            }
                        }
                        IconButton(onClick = { typographyOpen = true }) {
                            Icon(HugeIcons.TextFont, contentDescription = stringResource(R.string.editor_typography_title))
                        }
                    }
                    if (revert != null) AppBarAction(onClick = revert) { Text(stringResource(R.string.workspace_editor_revert)) }
                    if (editable && !loading && !loadError) {
                        AppBarAction(onClick = { save() }, enabled = allowSave) {
                            Text(stringResource(if (saving) R.string.workspace_editor_saving else R.string.common_save))
                        }
                    }
                },
            )
        }, containerColor = if (host == null) LocalFinishes.current.linen else LocalFinishes.current.paper,
    ) { innerPadding ->
        // innerPadding already holds the navigation bar; consumed, imePadding adds only the keyboard above it.
        Column(
            Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding).imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when {
                loading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                loadError -> Column(Modifier.fillMaxWidth().weight(1f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(if (host?.sourceChanged == true) R.string.workspace_editor_source_changed else R.string.workspace_editor_unavailable),
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { loadRetry++ }) { Text(stringResource(R.string.workspace_editor_retry)) }
                }
                else -> {
                    if (editable && !validBaseline && !mustVerify()) {
                        Text(stringResource(R.string.workspace_editor_unknown_baseline), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
                        TextButton(onClick = { reloadConfirm = true }) { Text(stringResource(R.string.workspace_editor_reload_discard)) }
                    }
                    val pause = draftVm.autoSavePause
                    if (editable && pause != null && (validBaseline || mustVerify())) {
                        Text(stringResource(pause.messageRes), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
                        if (mustVerify()) {
                            TextButton(
                                enabled = !verifying,
                                onClick = {
                                    verifying = true
                                    scope.launch {
                                        try {
                                            val result = document.read(null, null)
                                            val disk = result.first
                                            when {
                                                result.second == draftVm.source && disk.content == textState.text.toString() -> {
                                                    bindSource(result.second)
                                                    draftVm.originalText = disk.content
                                                    draftVm.baselineRevision = disk.revision
                                                    draftVm.autoSavePause = null
                                                    draftVm.revisionEpoch++
                                                    toaster.show(savedMessage, type = ToastType.Success)
                                                }
                                                else -> verification = Triple(
                                                    disk, result.second, result.second?.let { document.reviewEndpoint?.invoke(it) },
                                                )
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            toaster.show(uncertainMessage, type = ToastType.Error)
                                        } finally {
                                            verifying = false
                                        }
                                    }
                                },
                            ) { Text(stringResource(R.string.workspace_editor_verify)) }
                        }
                        if (pause != WorkspaceEditorAutoSavePause.FAILED) {
                            TextButton(onClick = { reloadConfirm = true }) { Text(stringResource(R.string.workspace_editor_reload_discard)) }
                        }
                    }
                    if (showWebPreview) {
                        if (embeddedActions && fileActions != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) { fileActions() }
                        }
                        WorkspaceWebPreview(
                            content = textState.text.toString(),
                            isSvg = extension == "svg",
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                        )
                    } else {
                        WorkspaceMarkdownEditor(textState, isMarkdown,
                            Modifier.weight(1f).widthIn(max = 860.dp), readOnly = !editable || !validBaseline || applyingReply, formatKind = workspaceFormatKind(fileName),
                            scene = ReadingScene.EDIT,
                            onViewport = { readingViewport = it },
                            onTuiqiao = onTuiqiao, onZaizao = onZaizao, onTranslate = onTranslate,
                            active = active, qubagu = qubagu,
                            reveal = revealRange, onRevealed = { revealRange = null },
                            flushController = tableFlush,
                            position = position,
                            onQuote = host?.onQuote,
                            onHistoryStep = if (handle == null) null else ::historyStep,
                            fileActions = fileActions,
                        )
                    }
                }
            }
            val hiddenTranslation = translation?.takeIf { it.collapsed }
            val hiddenTuiqiao = tuiqiaoVm.entry?.takeIf { !tuiqiaoVm.visible && canTuiqiao }
            val hiddenZaizao = zaizaoVm.entry?.takeIf { !zaizaoVm.visible && canTuiqiao && it.started && !it.applied }
            if (hiddenTranslation != null || hiddenTuiqiao != null || hiddenZaizao != null) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    hiddenTranslation?.let { session ->
                        CliChoiceChip(stringResource(R.string.agy_expand,
                            session.progress?.label() ?: stringResource(R.string.translate)), false, {
                            if (textState.text.sameTextAs(session.before)) textState.edit { selection = session.range }
                            session.collapsed = false
                        })
                    }
                    hiddenTuiqiao?.let { entry ->
                        CliChoiceChip(stringResource(R.string.agy_expand,
                            entry.work?.progress?.label() ?: stringResource(R.string.tuiqiao_title)), false, tuiqiaoVm::expandSheet)
                    }
                    hiddenZaizao?.let { entry ->
                        val work = entry.rounds.flatMap { it.drafts }.maxByOrNull { it.seq }?.work
                        CliChoiceChip(stringResource(R.string.agy_expand,
                            work?.progress?.label() ?: stringResource(R.string.zaizao_title)), false, zaizaoVm::expandSheet)
                    }
                }
            }
            WorkspaceEditorStatusBar(
                fileName = fileName,
                path = document.displayPath,
                state = textState.takeIf { !loading && !loadError },
                withSelection = true,
            )
        }
    }
}

internal class WorkspaceEditorDraftViewModel : ViewModel() {
    val saving = mutableStateOf(false)
    val applyingReply = mutableStateOf(false)
    val replies = WorkspaceReplyHistory()
    val textState: TextFieldState by lazy { TextFieldState() }
    var loadedFileKey: String? = null
        internal set
    var source: String? = null
    var restoredFromDisk = false
    var originalText: String? by mutableStateOf(null)
    var baselineRevision: String? by mutableStateOf(null)
    /** Monotonic counter bumped on load, save start, save commit, and adoptDiskText to defeat ABA conflict races. */
    var revisionEpoch: Long = 0L
    /** Disk text when this session opened the file: the Revert target. Null after a pre-v3 draft. */
    var openedText: String? by mutableStateOf(null)
    var autoSavePause: WorkspaceEditorAutoSavePause? by mutableStateOf(null)
    var draftToken: String? = null
        private set
    var persistedDraftFingerprint: String? = null
        private set
    var persistedSelection: TextRange? = null
        private set
    var persistedBaselineRevision: String? = null
        private set
    var persistedSource: String? = null
        private set
    var persistedVerify = false
        private set
    internal var draftStore: WorkspaceEditorDraftStore? = null
    fun hasLiveDraft(fileKey: String): Boolean = loadedFileKey == fileKey
    fun bindDraftToken(token: String, fingerprint: String, selection: TextRange, verify: Boolean = false) {
        val old = draftToken
        if (old != null && old != token) draftStore?.delete(old)
        draftToken = token
        persistedDraftFingerprint = fingerprint
        persistedSelection = selection
        persistedBaselineRevision = baselineRevision
        persistedSource = source
        persistedVerify = verify
    }
    /** The clean file changed on disk: shows that version, keeping the cursor inside it. */
    fun adoptDiskText(text: String, revision: String) {
        val selection = textState.selection
        textState.setTextAndPlaceCursorAtEnd(text)
        textState.edit { this.selection = TextRange(selection.start.coerceAtMost(text.length), selection.end.coerceAtMost(text.length)) }
        replies.clear()
        textState.undoState.clearHistory()
        originalText = text
        baselineRevision = revision
        revisionEpoch++
        openedText = text
        autoSavePause = null
    }
    fun adoptRestoredDraft(text: String, selStart: Int, selEnd: Int, token: String, fileKey: String,
        originalText: String? = null, revision: String? = null, openedText: String? = null, source: String? = null,
        verify: Boolean = false) {
        if (hasLiveDraft(fileKey)) {
            if (token != draftToken) draftStore?.delete(token)
            return
        }
        textState.setTextAndPlaceCursorAtEnd(text)
        val selection = TextRange(selStart, selEnd)
        textState.edit { this.selection = selection }
        replies.clear()
        textState.undoState.clearHistory()
        this.source = source
        restoredFromDisk = true
        if (verify) autoSavePause = WorkspaceEditorAutoSavePause.UNCONFIRMED
        this.originalText = originalText
        baselineRevision = revision
        revisionEpoch++
        this.openedText = openedText
        loadedFileKey = fileKey
        draftToken = token
        persistedDraftFingerprint = workspaceEditorDraftFingerprint(text)
        persistedSelection = selection
        persistedBaselineRevision = revision
        persistedSource = source
        persistedVerify = verify
    }
    suspend fun reconnect(document: WorkspaceEditorDocument, expected: String?): String? {
        val saved = source
        if (saved == null || expected != null && expected != saved) {
            autoSavePause = WorkspaceEditorAutoSavePause.UNVERIFIED
            return null
        }
        return try {
            // A retired editor may have included a per-process token or a private branch identifier.
            // Read without a stale precondition, then require both the file identity and the baseline.
            val (disk, current) = document.read(null, null)
            autoSavePause = when {
                current != saved.substringBefore(':') -> WorkspaceEditorAutoSavePause.UNVERIFIED
                disk.revision != baselineRevision -> WorkspaceEditorAutoSavePause.CONFLICT
                else -> null
            }
            current.takeIf { autoSavePause == null }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: WorkspaceRepository.EditorSourceChanged) {
            autoSavePause = WorkspaceEditorAutoSavePause.UNVERIFIED
            null
        } catch (_: Exception) {
            autoSavePause = WorkspaceEditorAutoSavePause.UNCONFIRMED
            null
        }
    }

    internal fun discardBoundDraft() {
        draftToken?.let { draftStore?.delete(it) }
        draftToken = null
        persistedDraftFingerprint = null
        persistedSelection = null
        persistedBaselineRevision = null
        persistedSource = null
        persistedVerify = false
    }
    /** 彻底结束本次编辑会话（放弃修改或干净退出窗格时调用）：防同会话再开同一文件复用旧脏稿/旧撤销栈。 */
    internal fun resetSession() {
        discardBoundDraft()
        loadedFileKey = null
        restoredFromDisk = false
        source = null
        autoSavePause = null
        originalText = null
        baselineRevision = null
        openedText = null
        revisionEpoch++
        replies.clear()
        textState.undoState.clearHistory()
    }
    // Do not delete onCleared: the system may still restore its saved-state UUID.
}

internal data class RemoteEditorPollState(
    val loading: Boolean,
    val loadError: Boolean,
    val saving: Boolean,
    val editable: Boolean,
    val loadedFileMatches: Boolean,
    val validBaseline: Boolean,
    val dirty: Boolean,
    val baselineRevision: String?,
    val revisionEpoch: Long,
    val autoSavePaused: Boolean,
)

/**
 * Single tick of the remote editor poller:
 * - Always propagates [CancellationException] (never swallows it).
 * - Re-validates `(loadedFileMatches, validBaseline, saving, dirty, baselineRevision, revisionEpoch, editable, !autoSavePaused)`
 *   after the network check so concurrent autosaves or R1->R2->R1 ABA edits never trigger false read-only CONFLICT.
 */
internal suspend fun pollRemoteEditorOnce(
    snapshotState: () -> RemoteEditorPollState,
    checkChanged: suspend (expectedRevision: String) -> WorkspaceTextSnapshot?,
    onAdoptClean: (WorkspaceTextSnapshot) -> Unit,
    onConflict: () -> Unit,
) {
    val before = snapshotState()
    if (before.loading || before.loadError || before.saving || !before.loadedFileMatches || !before.validBaseline) {
        return
    }
    val baseline = before.baselineRevision ?: return
    if (before.dirty && (before.autoSavePaused || !before.editable)) {
        return
    }
    val disk = try {
        checkChanged(baseline)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return
    } ?: return
    if (disk.revision == baseline) return

    val after = snapshotState()
    if (after.loading || after.loadError || after.saving || !after.loadedFileMatches || !after.validBaseline) {
        return
    }
    if (after.baselineRevision != baseline || after.revisionEpoch != before.revisionEpoch) {
        return
    }
    if (!after.dirty) {
        onAdoptClean(disk)
    } else if (after.editable && !after.autoSavePaused) {
        onConflict()
    }
}

@Composable
private fun WorkspaceWebPreview(
    content: String,
    isSvg: Boolean,
    modifier: Modifier = Modifier,
) {
    val state = rememberWebViewState(
        data = content,
        baseUrl = "https://workspace-preview.invalid/",
        mimeType = if (isSvg) "image/svg+xml" else "text/html",
        settings = {
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
        },
    )
    WebView(state = state, modifier = modifier)
}

internal fun CharSequence.sameTextAs(other: String?): Boolean =
    other != null && length == other.length && contentEquals(other)

private const val DRAFT_LOG_TAG = "WorkspaceFileEditor"
