package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.ui.theme.titleSurface
import me.rerere.rikkihub.ui.theme.titleColors
import androidx.compose.ui.graphics.SolidColor
import me.rerere.ai.core.MessageRole
import me.rerere.rikkihub.ui.pages.notes.NoteList
import me.rerere.rikkihub.ui.pages.notes.NotePaste
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.ui.floating.assistive.AssistiveBallTopBarButton
import me.rerere.rikkihub.ui.floating.assistive.AssistiveChatCommand
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import me.rerere.ai.ui.UIMessage
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.ui.pages.chat.cli.CliSessionSheet
import me.rerere.rikkihub.ui.pages.chat.cli.CliSheetMode
import me.rerere.rikkihub.ui.pages.chat.cli.CliCommandHint
import me.rerere.rikkihub.ui.pages.chat.cli.defaultCliSheetModeForTarget
import me.rerere.rikkihub.ui.pages.chat.cli.rememberCliSlashProvider
import me.rerere.rikkihub.ui.pages.chat.cli.rememberCompactDecision
import me.rerere.rikkihub.ui.pages.chat.cli.CliBarState
import me.rerere.rikkihub.ui.pages.chat.cli.CliModelCapsule
import me.rerere.rikkihub.ui.pages.chat.cli.CliTopBarButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.message.LocalActiveCharacter
import me.rerere.rikkihub.ui.components.message.DiceActions
import me.rerere.rikkihub.ui.components.message.LocalDiceActions
import me.rerere.rikkihub.ui.components.message.LocalQubaguActions
import me.rerere.rikkihub.ui.components.message.QubaguActions
import me.rerere.rikkihub.ui.components.message.EditedFilePreview
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.board.BoardCharacterPackBridge
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.ui.pages.extensions.workspace.book.turnCards
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.board.BundledBoardInfo
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.creator.definition.CreatorToolNamespace
import me.rerere.rikkihub.ui.components.richtext.LocalChatWorkspaceId
import me.rerere.rikkihub.ui.components.creator.CreatorProposalsButton
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.codex.CodexSessions
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.datastore.getCurrentChatModel
import me.rerere.rikkihub.data.datastore.getSelectedASRProvider
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.CompressState
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressErrorCodes
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.service.CompressRequest
import me.rerere.rikkihub.service.CompressSuggestion
import me.rerere.rikkihub.service.ContextCheckpointRecord
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextMeter
import me.rerere.rikkihub.service.contextMeter
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.service.affectedCheckpointsForMessage
import me.rerere.rikkihub.service.canClearContext
import me.rerere.rikkihub.service.compressionInputBudget
import me.rerere.rikkihub.service.listContextRecords
import me.rerere.rikkihub.ui.components.ai.CompressContextDialog
import me.rerere.rikkihub.ui.components.ai.CompressReviewDialog
import me.rerere.rikkihub.ui.components.ai.ContextRecordsSheet
import me.rerere.rikkihub.ui.components.ai.ContextUsageBreakdownSheet
import me.rerere.rikkihub.ui.components.ai.compressResultMetaLine
import me.rerere.rikkihub.ui.components.ai.ChatAttachmentPickerActions
import me.rerere.rikkihub.ui.components.ai.AssistantSwitchSheet
import me.rerere.rikkihub.ui.components.ai.ChatInput
import me.rerere.rikkihub.ui.components.ai.ChatInputTools
import me.rerere.rikkihub.ui.components.ai.ComposerHeaderButtonSize
import me.rerere.rikkihub.ui.components.ai.DraftAttachmentLeases
import me.rerere.rikkihub.ui.components.ai.FilesPicker
import me.rerere.rikkihub.ui.components.ai.InjectionQuickConfigSheet
import me.rerere.rikkihub.ui.components.ai.SearchMode
import me.rerere.rikkihub.ui.components.ai.SearchPickerSheet
import me.rerere.rikkihub.ui.components.ai.currentSearchMode
import me.rerere.rikkihub.ui.components.ai.nextSearchModeOnToggle
import me.rerere.rikkihub.ui.components.ai.supportsBuiltInSearch
import me.rerere.rikkihub.ui.hooks.rememberSharedPreferenceString
import me.rerere.rikkihub.data.ai.polish.PromptPolishException
import me.rerere.rikkihub.data.datastore.mergeObjectEdits
import me.rerere.rikkihub.ui.components.ai.completion.WorkspaceCompletionProvider
import me.rerere.rikkihub.ui.components.ai.rememberChatAttachmentPickerActions
import me.rerere.rikkihub.claudelife.rememberCacheWarmPlaceholder
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.board.BoardBackgroundLayer
import me.rerere.rikkihub.ui.pages.chat.board.BoardDock
import me.rerere.rikkihub.ui.pages.chat.board.BoardFloatWindow
import me.rerere.rikkihub.ui.pages.chat.board.BoardSheet
import me.rerere.rikkihub.ui.pages.chat.board.BoardSheetLayer
import me.rerere.rikkihub.ui.pages.chat.board.ChatBoard
import me.rerere.rikkihub.ui.pages.chat.board.StewardInputBar
import me.rerere.rikkihub.ui.pages.chat.board.StewardDisplayItem
import me.rerere.rikkihub.ui.pages.chat.board.StewardHistory
import me.rerere.rikkihub.ui.pages.chat.board.StewardPane
import me.rerere.rikkihub.ui.pages.chat.board.boardDoubleTap
import me.rerere.rikkihub.ui.pages.chat.board.rememberChatBoard
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.hooks.EditStateContent
import me.rerere.rikkihub.ui.hooks.useEditState
import me.rerere.rikkihub.utils.base64Decode
import me.rerere.rikkihub.utils.writeClipboardText
import me.rerere.rikkihub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

@Composable
fun ChatPage(id: Uuid, text: String?, files: List<Uri>, nodeId: Uuid? = null, characterId: Uuid? = null) {
    val vm: ChatVM = koinViewModel(
        parameters = {
            parametersOf(id.toString(), characterId)
        }
    )
    val filesManager: FilesManager = koinInject()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val setting by vm.settings.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val loadingJob by vm.conversationJob.collectAsStateWithLifecycle()
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val replyMessageId by vm.replyMessageId.collectAsStateWithLifecycle()
    val currentChatModel by vm.currentChatModel.collectAsStateWithLifecycle()
    val activeCharacter by vm.activeCharacter.collectAsStateWithLifecycle()
    val enableWebSearch by vm.enableWebSearch.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()

    // 新会话发出第一条消息前，跟随抽屉当前选中的文件夹
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = LocalContext.current as ComponentActivity)
    val drawerFilter by drawerVm.filter.collectAsStateWithLifecycle()
    val selectedFolderId = (drawerFilter as? DrawerFilter.Folder)?.id
    LaunchedEffect(selectedFolderId) {
        vm.updateDraftFolder(selectedFolderId)
    }

    val drawerCoordinator = remember { ChatDrawerCoordinator() }
    var drawerOpen by rememberSaveable { mutableStateOf(false) }
    var drawerDragging by remember { mutableStateOf(false) }
    var boardSheetActive by remember { mutableStateOf(false) }
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val assistant = remember(setting.assistants, conversation.assistantId, setting.assistantId) {
        setting.getAssistantById(conversation.assistantId) ?: setting.getCurrentAssistant()
    }
    val workspaceId = assistant.workspaceId?.toString()
    // A new state per conversation/workspace/scope closes the preview; the callback below is keyed on
    // it, so it never keeps writing to the state of a conversation that has since loaded or changed.
    val previewFilePathState = remember(
        conversation.id, workspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped,
    ) { mutableStateOf<String?>(null) }
    var previewFilePath by previewFilePathState
    var filesOpen by rememberSaveable { mutableStateOf(false) }
    var lastWorkspaceId by rememberSaveable { mutableStateOf(workspaceId) }
    val focusManager = LocalFocusManager.current

    LaunchedEffect(workspaceId) {
        if (ChatWorkspaceSwipe.shouldResetFilesOpen(lastWorkspaceId, workspaceId)) {
            lastWorkspaceId = workspaceId
            filesOpen = false
            drawerCoordinator.release(ChatWorkspaceSwipe.DrawerOwner.Files)
        }
    }

    // Hide keyboard when either drawer/overlay is open; clear focus so popup transitions cannot reopen it.
    LaunchedEffect(drawerOpen, drawerDragging, filesOpen) {
        if (drawerOpen || drawerDragging || filesOpen) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    LaunchedEffect(filesOpen) {
        if (filesOpen && drawerOpen) {
            drawerOpen = false
        }
    }

    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen) {
        if (isBigScreen) {
            drawerOpen = false
            drawerDragging = false
            drawerCoordinator.release(ChatWorkspaceSwipe.DrawerOwner.Conversation)
        }
    }

    val startVoiceMode = rememberVoiceModeStarter(vm, setting)

    val inputState = vm.inputState
    val routeActivity = LocalContext.current as? RouteActivity
    if (routeActivity != null) {
        val attachment by routeActivity.assistiveCaptureAttachment.collectAsStateWithLifecycle()
        LaunchedEffect(attachment, id) {
            val request = attachment?.takeIf { it.first == id } ?: return@LaunchedEffect
            if (routeActivity.assistiveCaptureAttachment.compareAndSet(request, null)) {
                val images = withContext(Dispatchers.IO) { filesManager.createChatFilesByContents(listOf(request.second)) }
                inputState.addImages(images)
            }
        }
    }

    var inputInitialized by remember(id, files, text) { mutableStateOf(false) }
    // 初始化输入状态（处理传入的 files 和 text 参数）
    LaunchedEffect(inputState, files, text) {
        val arguments = files to text
        // Recreating the page must not recopy an attachment and drop its direct-only destination.
        if (inputState.importedArguments == arguments) {
            inputInitialized = true
            return@LaunchedEffect
        }
        if (files.isNotEmpty()) {
            val parts = withContext(Dispatchers.IO) {
                val localFiles = filesManager.createChatFilesByContents(files)
                val contentTypes = files.mapNotNull { file ->
                    filesManager.getFileMimeType(file)
                }
                buildList {
                    localFiles.forEachIndexed { index, file ->
                        val type = contentTypes.getOrNull(index)
                        if (type?.startsWith("image/") == true) {
                            add(UIMessagePart.Image(url = file.toString()))
                        } else if (type?.startsWith("video/") == true) {
                            add(UIMessagePart.Video(url = file.toString()))
                        } else if (type?.startsWith("audio/") == true) {
                            add(UIMessagePart.Audio(url = file.toString()))
                        }
                    }
                }
            }
            inputState.messageContent += parts
        }
        text?.base64Decode()?.let { decodedText ->
            if (decodedText.isNotEmpty()) {
                inputState.appendText(decodedText)
            }
        }
        inputState.importedArguments = arguments
        inputInitialized = true
    }

    if (inputInitialized && routeActivity != null) {
        DisposableEffect(routeActivity, id, inputState) {
            routeActivity.bindNoteInput(id, inputState)
            onDispose { routeActivity.unbindNoteInput(id, inputState) }
        }
    }

    val chatListState = rememberLazyListState()
    LaunchedEffect(nodeId, conversation.messageNodes.size) {
        if (!vm.chatListInitialized && conversation.messageNodes.isNotEmpty()) {
            if (nodeId != null) {
                val index = conversation.messageNodes.indexOfFirst { it.id == nodeId }
                if (index >= 0) {
                    chatListState.scrollToItem(index)
                }
            } else {
                chatListState.requestScrollToItem(conversation.messageNodes.size + 5)
            }
            vm.chatListInitialized = true
        }
    }

    val board = rememberChatBoard(
        rememberUpdatedState(conversation),
        rememberUpdatedState(loadingJob != null),
        vm::ensureConversationSaved,
    )
    val boardOverlayActive = boardSheetActive || board.floatPanelId != null
    LaunchedEffect(boardOverlayActive) {
        drawerCoordinator.boardOverlayActive = boardOverlayActive
    }
    val filesGesturesEnabled = ChatWorkspaceSwipe.filesGesturesEnabled(
        workspaceBound = workspaceId != null,
        conversationDrawerOpen = drawerOpen || drawerDragging,
    ) && previewFilePath == null && !boardSheetActive
    val canOpenConversationByGesture = ChatWorkspaceSwipe.conversationGesturesEnabled(filesOpen) &&
        previewFilePath == null && !boardSheetActive
    val openConversationDrawer = remember(drawerCoordinator) {
        {
            if (!drawerCoordinator.boardOverlayActive && drawerCoordinator.tryClaim(ChatWorkspaceSwipe.DrawerOwner.Conversation)) {
                drawerOpen = true
            }
        }
    }

    ChatWorkspaceFilesHost(
        workspaceId = workspaceId,
        isOpen = filesOpen,
        onOpenChange = { filesOpen = it },
        gesturesEnabled = filesGesturesEnabled,
        coordinator = drawerCoordinator,
    ) {
        val qubaguRefining by vm.qubaguRefining.collectAsStateWithLifecycle()
        val qubaguActions = remember(vm, qubaguRefining) {
            QubaguActions(
                refining = qubaguRefining,
                setApplied = { message, part, edit, applied -> vm.setQubaguApplied(message.id, part, edit, applied) },
                scan = { vm.scanWithQubagu(it.id) },
                refine = { vm.refineWithQubagu(it.id) },
            )
        }
        val latestUserMessageId = conversation.messageNodes.lastOrNull { it.currentMessage.role == MessageRole.USER }
            ?.currentMessage?.takeUnless { it.literalInput }?.id
        val diceActions = remember(vm, latestUserMessageId) { DiceActions(latestUserMessageId, vm::rerollDice) }
        val handlePreviewFile = remember(previewFilePathState) { { path: String? -> previewFilePathState.value = path } }
        val handleDismissError = remember(vm) { { id: Uuid -> vm.dismissError(id) } }
        val handleClearAllErrors = remember(vm) { { vm.clearAllErrors() } }
        CompositionLocalProvider(
            LocalChatWorkspaceId provides workspaceId,
            LocalActiveCharacter provides activeCharacter,
            LocalQubaguActions provides qubaguActions,
            LocalDiceActions provides diceActions,
        ) {
            when {
                isBigScreen -> {
                    PermanentNavigationDrawer(
                        drawerContent = {
                            ChatDrawerContent(
                                navController = navController,
                                currentId = conversation.id,
                                vm = vm,
                                settings = setting,
                            )
                        }
                    ) {
                        ChatPageContent(
                            onStartVoiceMode = startVoiceMode.takeIf { conversation.cliSession == null },
                            inputState = inputState,
                            loadingJob = loadingJob,
                            replyMessageId = replyMessageId,
                            processingStatus = processingStatus,
                            setting = setting,
                            conversation = conversation,
                            board = board,
                            onBoardSheetActiveChange = {
                                boardSheetActive = it
                                drawerCoordinator.boardOverlayActive = it || board.floatPanelId != null
                            },
                            onBoardDockBoundsChange = { drawerCoordinator.boardDockBounds = it },
                            onBoardFloatBoundsChange = { drawerCoordinator.boardFloatWindowBounds = it },
                            onChatAreaChange = {},
                            onOpenDrawer = {},
                            navController = navController,
                            vm = vm,
                            chatListState = chatListState,
                            enableWebSearch = enableWebSearch,
                            currentChatModel = currentChatModel,
                            bigScreen = true,
                            workspaceBound = workspaceId != null,
                            previewFilePath = previewFilePath,
                            onPreviewFile = handlePreviewFile,
                            errors = errors,
                            onDismissError = handleDismissError,
                            onClearAllErrors = handleClearAllErrors,
                        )
                    }
                }

                else -> {
                    ChatConversationDrawerHost(
                        isOpen = drawerOpen,
                        onOpenChange = { drawerOpen = it },
                        canOpenByGesture = canOpenConversationByGesture,
                        coordinator = drawerCoordinator,
                        onDraggingChange = { drawerDragging = it },
                        drawerContent = { contentVisible ->
                            ChatDrawerContent(
                                navController = navController,
                                currentId = conversation.id,
                                vm = vm,
                                settings = setting,
                                contentVisible = contentVisible,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                    ) {
                        ChatPageContent(
                            onStartVoiceMode = startVoiceMode.takeIf { conversation.cliSession == null },
                            inputState = inputState,
                            loadingJob = loadingJob,
                            replyMessageId = replyMessageId,
                            processingStatus = processingStatus,
                            setting = setting,
                            conversation = conversation,
                            board = board,
                            onBoardSheetActiveChange = {
                                boardSheetActive = it
                                drawerCoordinator.boardOverlayActive = it || board.floatPanelId != null
                            },
                            onBoardDockBoundsChange = { drawerCoordinator.boardDockBounds = it },
                            onBoardFloatBoundsChange = { drawerCoordinator.boardFloatWindowBounds = it },
                            onChatAreaChange = { drawerCoordinator.conversationSwipeArea = it },
                            onOpenDrawer = openConversationDrawer,
                            navController = navController,
                            vm = vm,
                            chatListState = chatListState,
                            enableWebSearch = enableWebSearch,
                            currentChatModel = currentChatModel,
                            bigScreen = false,
                            workspaceBound = workspaceId != null,
                            previewFilePath = previewFilePath,
                            onPreviewFile = handlePreviewFile,
                            errors = errors,
                            onDismissError = handleDismissError,
                            onClearAllErrors = handleClearAllErrors,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberSendAction(action: () -> Unit): () -> Unit {
    val latestAction by rememberUpdatedState(action)
    return remember { { latestAction() } }
}

@Composable
private fun ChatPageContent(
    onStartVoiceMode: (() -> Unit)?,
    inputState: ChatInputState,
    loadingJob: Job?,
    replyMessageId: Uuid? = null,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    conversation: Conversation,
    board: ChatBoard,
    onBoardSheetActiveChange: (Boolean) -> Unit,
    onBoardDockBoundsChange: (Rect?) -> Unit,
    onBoardFloatBoundsChange: (Rect?) -> Unit,
    onChatAreaChange: (Rect?) -> Unit,
    onOpenDrawer: () -> Unit,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    enableWebSearch: Boolean,
    currentChatModel: Model?,
    workspaceBound: Boolean,
    previewFilePath: String?,
    onPreviewFile: (String?) -> Unit,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val characterRepository: CharacterRepository = koinInject()
    val boardPresetRegistry: BoardPresetRegistry = koinInject()
    val boardSteward: CompanionEngine = koinInject()
    val conversationAssistant = remember(setting.assistants, conversation.assistantId, setting.assistantId) {
        setting.getAssistantById(conversation.assistantId) ?: setting.getCurrentAssistant()
    }
    val assistant = conversationAssistant
    val library by rememberSpecialistLibrary()
    val route = remember(conversation, assistant, board.view?.board, library, setting) {
        CompanionRoute(conversation, assistant, board.view?.board, library?.presets.orEmpty(), setting)
    }
    val collaborationAllowed = !CreatorAssistantDefinition.isCreator(conversation.assistantId) && assistant.id == conversation.assistantId
    val showCompanion = collaborationAllowed && board.viewLoaded && route.mode != CollaborationMode.SOLO
    val companionTitle = if (route.mode == CollaborationMode.FUSION) {
        route.specialist?.name ?: stringResource(R.string.collab_assistant)
    } else stringResource(R.string.board_steward_title)
    var showCollaboration by remember(conversation.id) { mutableStateOf(false) }
    var focusInboxItem by remember(conversation.id) { mutableStateOf<String?>(null) }
    val recipient = if (showCompanion && library != null) route.identity else null
    val materialDraft = vm.materialDraft
    var stewardViewActive by rememberSaveable(conversation.id.toString()) { mutableStateOf(false) }
    LaunchedEffect(board.viewLoaded, showCompanion) {
        if (board.viewLoaded && !showCompanion) {
            stewardViewActive = false
        }
    }
    BackHandler(enabled = stewardViewActive) { stewardViewActive = false }
    val stewardHistory = if (stewardViewActive) androidx.compose.runtime.key(conversation.id) {
        remember(boardSteward, conversation.id) {
            boardSteward.observeMessages(conversation.id).map { StewardHistory(it) }
                .flowOn(Dispatchers.Default).buffer(0)
        }.collectAsStateWithLifecycle(initialValue = null).value
    } else null
    val stewardInbox = if (stewardViewActive) {
        remember(route, boardSteward) { boardSteward.observeInbox(route) }
            .collectAsStateWithLifecycle(initialValue = emptyList()).value
    } else emptyList()
    val stewardLiveReplies = if (stewardViewActive) boardSteward.liveReplies.collectAsStateWithLifecycle() else null
    val stewardProblems by boardSteward.problems.collectAsStateWithLifecycle()
    val stewardModelWarnings by boardSteward.modelWarnings.collectAsStateWithLifecycle()
    val stewardCompressStates by boardSteward.compressStates.collectAsStateWithLifecycle()
    val stewardKey = conversation.id.toString()
    val stewardProblem = stewardProblems[stewardKey]
    val stewardBackend = remember(route) {
        boardSteward.resolveBackend(route)
    }
    val stewardApiModel = (stewardBackend as? CompanionEngine.StewardBackend.Api)?.model
    val stewardDisplayItems = remember(stewardHistory, stewardInbox) {
        stewardHistory?.displayItems(stewardInbox).orEmpty()
    }
    val stewardInputState = vm.stewardInputState
    val stewardListState = remember(conversation.id) { LazyListState() }
    var sendingToCompanion by remember(conversation.id) { mutableStateOf(false) }
    var stewardCompressJob by remember(conversation.id) { mutableStateOf<Job?>(null) }
    val stewardActiveCompressState = stewardCompressStates[stewardKey]
    val isAgy = conversation.cliSession?.agentId == CliAgent.AGY
    val activeShowContextControls = if (stewardViewActive) {
        stewardBackend !is CompanionEngine.StewardBackend.Unavailable
    } else conversation.cliSession == null || isAgy
    val activeContextConversation = if (stewardViewActive) {
        remember(conversation.id, conversation.assistantId, conversation.compression, stewardHistory) {
            Conversation(
                id = conversation.id,
                assistantId = conversation.assistantId,
                messageNodes = stewardHistory?.nodes.orEmpty(),
                compression = conversation.compression,
            )
        }
    } else conversation
    val activeCharacterRevision = LocalActiveCharacter.current?.takeIf { it.id == conversation.characterId }?.record?.revision
    var bundledBoardInfo by remember(conversation.id, conversation.characterId) { mutableStateOf<BundledBoardInfo?>(null) }
    var bundledBoardEnabling by remember(conversation.id, conversation.characterId) { mutableStateOf(false) }
    var pendingScriptBundle by remember(conversation.id, conversation.characterId) { mutableStateOf<BundledBoardInfo?>(null) }
    LaunchedEffect(conversation.id, conversation.characterId, board.viewLoaded, board.view == null, activeCharacterRevision) {
        val charId = conversation.characterId
        if (charId == null || !board.viewLoaded || board.view != null) {
            bundledBoardInfo = null
            return@LaunchedEffect
        }
        val info = withContext(Dispatchers.IO) {
            val record = characterRepository.get(charId) ?: return@withContext null
            val extracted = BoardCharacterPackBridge.extractBundledPack(record.card, boardPresetRegistry)
                ?: return@withContext null
            val prefs = context.getSharedPreferences("board_char_bundle_dismiss", Context.MODE_PRIVATE)
            if (prefs.getBoolean("${conversation.id}:${extracted.digestSha256}", false)) null else extracted
        }
        bundledBoardInfo = info
    }
    val enableBundledBoard: (BundledBoardInfo) -> Unit = { info ->
        if (!bundledBoardEnabling) {
            bundledBoardEnabling = true
            board.enableBundledCharacterBoard(info.rawPackJson) { result ->
                bundledBoardEnabling = false
                result.onSuccess {
                    bundledBoardInfo = null
                    toaster.show(context.getString(R.string.board_character_bundle_enabled), type = ToastType.Success)
                }.onFailure { err ->
                    toaster.show(err.message ?: "error", type = ToastType.Error)
                }
            }
        }
    }
    val compressState by vm.compressState.collectAsStateWithLifecycle()
    val compressSuggestion by vm.compressSuggestion.collectAsStateWithLifecycle()
    var showCompressDialog by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    // 摘要生成好、等确认时自动弹一次；关掉后从状态条再打开
    var showReviewDialog by remember(conversation.id) { mutableStateOf(false) }
    var contextAnchor by remember(conversation.id) { mutableStateOf<String?>(null) }
    var inspectorRole by remember(conversation.id) { mutableStateOf("main") }
    var showContextRecordsSheet by remember(conversation.id) { mutableStateOf(false) }
    var showContextBreakdownSheet by remember(conversation.id) { mutableStateOf(false) }
    val work = koinInject<ChatService>().work
    val tasks by remember(work, conversation.id) {
        work?.ledger?.observe(conversation.id.toString()) ?: kotlinx.coroutines.flow.flowOf(emptyList())
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    var treeRoot by remember(conversation.id) { mutableStateOf<WorkTask?>(null) }
    var showWork by remember(conversation.id) { mutableStateOf(false) }
    fun stopWork(task: WorkTask) {
        scope.launch {
            if (work?.control(task, Uuid.random().toString(), WorkAction.STOP) != true) {
                toaster.show(context.getString(R.string.work_conflict), ToastType.Warning)
            }
        }
    }
    if (work != null) {
        treeRoot?.let { WorkTreeConfirmation(work, it) { treeRoot = null } }
        if (showWork) WorkPanel(work, conversation.id.toString(), global = false, onInspect = {
            showWork = false
            inspectorRole = it
            showContextBreakdownSheet = true
        }, onDismiss = { showWork = false })
    }
    var showClearContextConfirm by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    var pendingStaleEdit by remember { mutableStateOf<Triple<Uuid, List<UIMessagePart>, Int>?>(null) }
    var pendingStaleDelete by remember { mutableStateOf<Pair<UIMessage, Int>?>(null) }
    var pendingCascadeCheckpoint by remember { mutableStateOf<ContextCheckpointRecord?>(null) }
    var lastCompressState by remember(conversation.id) { mutableStateOf<CompressState?>(null) }
    val completedToast = compressState?.takeIf { it.status == CompressStatus.SUCCEEDED }?.let {
        when {
            it.cliNative -> stringResource(R.string.cli_native_complete)
            it.cliOperationId != null -> stringResource(R.string.chat_page_compress_checkpoint_title)
            else -> compressResultMetaLine(it)
        }
    }
    val newConvToast = stringResource(R.string.chat_page_compress_new_conversation_created)
    val clearSuccessToast = stringResource(R.string.chat_page_context_clear_success)
    val revokedToast = stringResource(R.string.chat_page_context_record_revoked)
    LaunchedEffect(compressState) {
        val current = compressState
        val previous = lastCompressState
        lastCompressState = current
        showReviewDialog = current?.status == CompressStatus.AWAITING_REVIEW && current.origin == CompressOrigin.APP
        val sameRun = previous != null &&
            (previous.status == CompressStatus.RUNNING || previous.status == CompressStatus.AWAITING_REVIEW) &&
            previous.startedAt == current?.startedAt
        val targetId = current?.targetConversationId
        if (sameRun && current?.cliOperationId != null && current.status == CompressStatus.FAILED) {
            current.errorMessage?.let { toaster.show(it, type = ToastType.Error) }
        } else if (sameRun && current?.status == CompressStatus.SUCCEEDED) {
            if (targetId != null && current.origin == CompressOrigin.APP) {
                toaster.show(newConvToast, type = ToastType.Success)
                navigateToChatPage(navController, chatId = targetId)
            } else if (completedToast != null) {
                toaster.show(completedToast, type = ToastType.Success)
            }
        }
    }
    val cliProcess by vm.cliProcessState.collectAsStateWithLifecycle()
    val cliRuntime = cliProcess?.takeIf {
        it.conversationId == conversation.id && it.agentId == conversation.cliSession?.agentId
    }?.runtime?.collectAsStateWithLifecycle()?.value
    val cliCatalogStore: me.rerere.rikkihub.data.cli.CliCatalogStore = koinInject()
    LaunchedEffect(cliCatalogStore) { cliCatalogStore.ensureLoaded() }
    val cliCatalogs by cliCatalogStore.catalogs.collectAsStateWithLifecycle()
    var showCliSheet by remember(conversation.id) { mutableStateOf(false) }
    var cliSheetTarget by remember(conversation.id) { mutableStateOf<CliInput.Local?>(null) }
    var cliSheetMode by remember(conversation.id) { mutableStateOf(CliSheetMode.FULL) }
    var cliSheetRequestId by remember(conversation.id) { mutableIntStateOf(0) }
    fun openCliSheet(
        target: CliInput.Local? = null,
        mode: CliSheetMode = defaultCliSheetModeForTarget(target),
    ) {
        cliSheetTarget = target
        cliSheetMode = mode
        cliSheetRequestId++
        showCliSheet = true
    }

    val runtimeManager: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager = koinInject()
    val sharedRuntimeSnapshot by runtimeManager.sharedRuntimeState.collectAsStateWithLifecycle()
    val allWorkspaces by remember(workspaceRepository) { workspaceRepository.listFlow() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val sharedCliWorkspaceId by androidx.compose.runtime.produceState<String?>(
        initialValue = null,
        setting.sharedCliWorkspaceId,
        workspaceRepository,
        sharedRuntimeSnapshot,
        allWorkspaces,
    ) {
        value = workspaceRepository.resolveSharedCliWorkspaceId(setting.sharedCliWorkspaceId)
    }
    val cliWorkspaceId = conversationAssistant.workspaceId?.toString() ?: sharedCliWorkspaceId
    val cliUsesSharedWorkspace = conversationAssistant.workspaceId == null && sharedCliWorkspaceId != null
    val cliWorkspace = remember(cliWorkspaceId, allWorkspaces) {
        if (cliWorkspaceId == null || cliWorkspaceId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            null
        } else {
            allWorkspaces.firstOrNull { it.id == cliWorkspaceId }
        }
    }
    if (showCliSheet) {
        CliSessionSheet(
            target = cliSheetTarget,
            initialMode = cliSheetMode,
            requestId = cliSheetRequestId,
            conversation = conversation,
            assistant = conversationAssistant,
            settings = setting,
            workspaceId = cliWorkspaceId,
            processState = cliProcess,
            onDismiss = { showCliSheet = false },
            onSelectAgent = { agentId ->
                vm.selectCli(agentId)?.let { newChat ->
                    showCliSheet = false
                    navigateToChatPage(navController, chatId = newChat)
                }
            },
            onExitCliToOrdinaryChat = {
                vm.exitCliToOrdinaryChat()
                showCliSheet = false
            },
            onPermissionMode = vm::setCliPermissionMode,
            onConfigOption = vm::setCliConfigOption,
            onModel = vm::setCliModel,
            onMode = vm::setCliMode,
            onRestart = {
                vm.restartCliSession()
                showCliSheet = false
            },
            onAssistantDefault = vm::setCliAssistantDefault,
            onOpenTerminal = { command ->
                val wsId = cliWorkspaceId ?: return@CliSessionSheet
                showCliSheet = false
                navController.navigate(Screen.WorkspaceTerminal(wsId, command?.ifBlank { null }))
            },
            onUpdateSettings = { vm.updateSettings(it) },
            stderrTail = vm::cliStderrTail,
            remoteWorkspace = !cliUsesSharedWorkspace && cliWorkspace?.remoteEnabled == true,
            workspaceResolved = cliWorkspaceId == null ||
                cliWorkspaceId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID ||
                cliWorkspace != null,
            workspace = cliWorkspace,
            usesSharedWorkspace = cliUsesSharedWorkspace,
            onProfileMode = vm::setCliProfileMode,
            onWorkspaceAgent = vm::setCliWorkspaceAgent,
            onReplaceWorkspaceAgentBody = vm::setCliReplaceWorkspaceAgentBody,
            onBuildAgyPreview = vm::buildAgyContextPreview,
            onLoadAgyTraceDetail = vm::readAgyTranscriptStepDetail,
            onRunAgySelfTest = {
                val wsId = cliWorkspaceId ?: error("No workspace")
                vm.runAgyGuardSelfTest(wsId)
            },
            onOpenCliSettings = {
                showCliSheet = false
                navController.navigate(Screen.SettingCli)
            },
            onProbeCatalog = { agentId -> vm.probeCliCatalog(agentId, cliWorkspaceId) },
        )
    }
    var previewMode by rememberSaveable { mutableStateOf(false) }
    val hazeState = rememberHazeState()
    var showFilesSheet by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    var showNotesSheet by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    var showPromptSheet by rememberSaveable(conversation.id.toString(), stewardViewActive) { mutableStateOf(false) }
    var showInjectionSheet by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    var showSearchSheet by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    // 上次开着的搜索方式，「网络搜索」按钮点开时恢复它
    var lastSearchMode by rememberSharedPreferenceString("lastWebSearchMode")
    val assistantId = conversation.assistantId
    val searchEnabledMsg = stringResource(R.string.web_search_enabled)
    val searchDisabledMsg = stringResource(R.string.web_search_disabled)
    val defaultSearchModel = setting.findModelById(assistant.chatModelId ?: setting.chatModelId)
    val codexSessions = if (conversation.cliSession == null && defaultSearchModel?.findProvider(setting.providers) is ProviderSetting.Codex) {
        koinInject<CodexSessions>()
    } else null
    val codexDialog = if (codexSessions != null) {
        androidx.compose.runtime.key(conversation.id) {
            remember(conversation.id) { codexSessions.observe(conversation.id.toString()) }
                .collectAsStateWithLifecycle(initialValue = CodexDialog()).value
        }
    } else null
    val searchModel = defaultSearchModel?.let { codexDialog?.modelFor(it) ?: it }
    val effectiveSearch = codexDialog?.search?.let { it == "local" } ?: enableWebSearch
    val canToggleSearch = !stewardViewActive && conversation.cliSession == null
    val searchMode = if (canToggleSearch) currentSearchMode(effectiveSearch, searchModel) else SearchMode.OFF
    val onUpdateSearchMode: (SearchMode) -> Unit = update@{ mode ->
        if (mode != SearchMode.OFF) lastSearchMode = mode.name
        if (codexSessions != null) {
            val search = when (mode) {
                SearchMode.OFF -> "off"
                SearchMode.BUILT_IN -> "native"
                SearchMode.LOCAL -> "local"
            }
            scope.launch { codexSessions.edit(conversation.id.toString()) { it.copy(search = search) } }
            return@update
        }
        // 助手和模型都从最新的设置里取，不用界面手里的旧快照覆盖
        vm.updateSettings { latest ->
            val current = latest.getAssistantById(assistantId) ?: latest.getCurrentAssistant()
            val model = current.chatModelId?.let { latest.findModelById(it) } ?: latest.getCurrentChatModel()
            latest.copy(
                assistants = latest.assistants.map { assistant ->
                    if (assistant.id == current.id) {
                        assistant.copy(enableWebSearch = mode == SearchMode.LOCAL)
                    } else {
                        assistant
                    }
                },
                providers = if (model == null) {
                    latest.providers
                } else {
                    latest.providers.map { provider ->
                        provider.editModel(
                            model.copy(
                                tools = if (mode == SearchMode.BUILT_IN) {
                                    model.tools + BuiltInTools.Search
                                } else {
                                    model.tools - BuiltInTools.Search
                                }
                            )
                        )
                    }
                },
            )
        }
        toaster.show(
            message = if (mode != SearchMode.OFF) searchEnabledMsg else searchDisabledMsg,
            duration = 1.seconds,
            type = if (mode != SearchMode.OFF) ToastType.Success else ToastType.Normal,
        )
    }
    val onUpdateSearchService: (Int) -> Unit = { index ->
        vm.updateSettings { latest -> latest.copy(searchServiceSelected = index) }
    }
    val polishErrorMessages = mapOf(
        PromptPolishException.Reason.NO_MODEL to stringResource(R.string.chat_input_polish_error_no_model),
        PromptPolishException.Reason.EMPTY_RESULT to stringResource(R.string.chat_input_polish_error_empty),
        PromptPolishException.Reason.INPUT_TOO_LONG to stringResource(R.string.chat_input_polish_error_too_long),
    )
    val polishFailed = stringResource(R.string.chat_input_polish_failed)
    LaunchedEffect(vm) {
        vm.promptPolishErrors.collect { error ->
            val message = (error as? PromptPolishException)?.let { polishErrorMessages[it.reason] }
                ?: "$polishFailed: ${error.message ?: error.javaClass.simpleName}"
            toaster.show(message, type = ToastType.Error)
        }
    }
    val attachmentPickerActions = rememberChatAttachmentPickerActions(
        inputState = inputState,
        setting = setting,
        fileManagerRequest = "chat:${conversation.id}",
        onAttachmentAdded = { showFilesSheet = false },
    )
    val routeActivity = context as? RouteActivity
    val onUpdateAssistant: (Assistant) -> Unit = { updated ->
        // 面板改的是界面上的这份助手：只把改到的字段写到最新的助手上
        val base = assistant
        vm.updateSettings { latest ->
            latest.copy(
                assistants = latest.assistants.map { current ->
                    if (current.id == updated.id) mergeObjectEdits(Assistant.serializer(), base, updated, current)
                    else current
                }
            )
        }
    }
    val onUpdateConversation: (Conversation) -> Unit = { updated ->
        vm.updateConversation(updated)
        vm.saveConversationAsync()
    }

    val cliProvider = rememberCliSlashProvider(conversation.cliSession?.agentId, cliRuntime)
    val cliEnabled = conversation.cliSession != null
    val noWorkspaceError = stringResource(R.string.cli_error_no_workspace)
    val remoteWorkspaceCliError = stringResource(R.string.cli_error_remote_workspace)
    val completionProviders = remember(
        assistant.workspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped, workspaceRepository, cliProvider,
    ) {
        listOfNotNull(cliProvider) + assistant.workspaceId?.let { workspaceId ->
            listOf(
                WorkspaceCompletionProvider(
                    workspaceId = workspaceId.toString(),
                    repository = workspaceRepository,
                    currentCwd = conversation.workspaceCwd,
                    scoped = conversation.workspaceCwdScoped,
                )
            )
        }.orEmpty()
    }

    TTSAutoPlay(vm = vm, setting = setting, conversation = conversation)

    val hasCustomBg = assistant.useGradientBackground || assistant.background != null
    val canClear = activeShowContextControls &&
        remember(activeContextConversation.messageNodes) { canClearContext(activeContextConversation.messageNodes) }
    val stewardSubtitle = if (route.usesAgy) {
        val cliLabel = remember(cliRuntime, cliCatalogs, cliWorkspaceId, conversation.cliSession) {
            conversation.cliSession?.let { cli ->
                cliCatalogs.resolveModelLabel(cli, cliRuntime, cliWorkspaceId) ?: cli.modelId
            }
        }
        if (cliLabel.isNullOrBlank()) "agy" else "agy · $cliLabel"
    } else {
        route.apiModel?.let { it.displayName.ifBlank { it.modelId } }
            ?: stringResource(R.string.model_list_select_model)
    }
    val latestConversation by rememberUpdatedState(conversation)
    val decideCompact = androidx.compose.runtime.key(conversation.id, stewardViewActive) { rememberCompactDecision() }
    var requestingCompact by remember(conversation.id) { mutableStateOf(false) }
    var pendingShell by remember(conversation.id) { mutableStateOf<Job?>(null) }
    fun compactMain(draft: List<UIMessagePart>?) {
        if (requestingCompact) return
        val id = conversation.id
        requestingCompact = true
        scope.launch {
            try {
                if (draft == null) {
                    val hint = if (cliRuntime?.commands?.any { it.name == "compact" } == true) {
                        R.string.cli_summary_native
                    } else R.string.cli_summary_app
                    if (decideCompact(context.getString(hint), false) != true) return@launch
                }
                val accepted = vm.compactCli(conversation.revision, draft, decideCompact)
                if (accepted && draft != null && latestConversation.id == id &&
                    !inputState.isEditing() && inputState.directAttachments.isEmpty() && inputState.getContents() == draft
                ) inputState.clearInput()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (latestConversation.id == id) {
                    toaster.show(e.message ?: context.getString(R.string.error_title_compress_conversation), type = ToastType.Error)
                }
            } finally {
                requestingCompact = false
            }
        }
    }
    fun openCompress() {
        if (!stewardViewActive && isAgy) compactMain(null) else showCompressDialog = true
    }
    if (routeActivity != null) {
        val request by routeActivity.assistiveCommands.collectAsStateWithLifecycle()
        LaunchedEffect(request, conversation.id, conversation.cliSession?.agentId, cliWorkspaceId) {
            val pending = request ?: return@LaunchedEffect
            if (pending.command is AssistiveChatCommand.Cli && (conversation.cliSession == null || cliWorkspaceId == null)) {
                return@LaunchedEffect
            }
            if (pending.conversationId != conversation.id || pending.command == AssistiveChatCommand.DICTATE ||
                !routeActivity.takeAssistiveCommand(pending)
            ) return@LaunchedEffect
            when (val command = pending.command) {
                AssistiveChatCommand.CAMERA -> {
                    runCatching { attachmentPickerActions.onTakePicture() }.onFailure {
                        routeActivity.showAssistiveMessage(R.string.assistive_action_unavailable)
                    }
                }
                AssistiveChatCommand.SCROLL_BOTTOM ->
                    chatListState.requestScrollToItem(conversation.messageNodes.size + 5)
                AssistiveChatCommand.DICTATE -> Unit
                is AssistiveChatCommand.Context -> {
                    stewardViewActive = false
                    inspectorRole = "main"
                    contextAnchor = command.messageId?.toString()
                    showContextRecordsSheet = contextAnchor != null
                    showContextBreakdownSheet = contextAnchor == null
                }
                is AssistiveChatCommand.Cli -> {
                    stewardViewActive = false
                    when (val input = CliInput.parse(command.text)) {
                        is CliInput.LocalCommand -> {
                            if (input.local == CliInput.Local.LOGIN) {
                                val agent = CliAgent.find(setting, conversation.cliSession?.agentId ?: return@LaunchedEffect)
                                navController.navigate(Screen.WorkspaceTerminal(cliWorkspaceId ?: return@LaunchedEffect, agent?.loginCommand?.ifBlank { null }))
                            } else openCliSheet(target = input.local)
                            command.accepted()
                        }
                        CliInput.Prompt -> if (isAgy && CliInput.slashName(command.text) == "compact") {
                            if (!inputState.isEmpty() || inputState.isEditing()) {
                                toaster.show(context.getString(R.string.cli_draft_kept), type = ToastType.Info)
                            } else {
                                inputState.setMessageText(command.text)
                                command.accepted()
                                compactMain(inputState.getContents())
                            }
                        }
                        is CliInput.Shell -> Unit
                    }
                }
            }
        }
    }
    val filesManager: FilesManager = koinInject()
    val materialRecipient = recipient?.let { identity ->
        val label = when (stewardBackend) {
            is CompanionEngine.StewardBackend.Api -> stewardBackend.recipientLabel
            is CompanionEngine.StewardBackend.Agy -> stewardSubtitle
            is CompanionEngine.StewardBackend.Unavailable -> return@let null
        }
        val runtimeId = if (stewardBackend is CompanionEngine.StewardBackend.Agy) cliRuntime?.currentModelId ?: conversation.cliSession?.modelId else null
        MaterialRecipient(identity, "$identity:$runtimeId:$companionTitle", "$companionTitle · $label")
    }
    val latestMaterialKey by rememberUpdatedState(materialRecipient?.key)
    if (!materialDraft.visible && materialDraft.input.messageContent.isNotEmpty()) {
        DraftAttachmentLeases(materialDraft.input, filesManager)
    }
    if (stewardViewActive && inputState.messageContent.isNotEmpty()) {
        DraftAttachmentLeases(inputState, filesManager)
    }
    var routing by remember(conversation.id) { mutableStateOf(false) }
    fun sendRoutedAttachments(answer: Boolean): Boolean {
        if (routing) return true
        val direct = inputState.directAttachments
        if (direct.isEmpty()) return false
        if (inputState.savingSketch) {
            toaster.show(context.getString(R.string.material_saving), type = ToastType.Info)
            return true
        }
        if (materialRecipient == null || direct.any { inputState.materialTarget(it) != materialRecipient.key }) {
            toaster.show(context.getString(R.string.collab_reselect_hint), type = ToastType.Error)
            return true
        }
        val main = inputState.getContents()
        if (main.isNotEmpty()) {
            if (conversation.cliSession == null && currentChatModel == null) {
                toaster.show(context.getString(R.string.media_creation_page_select_model_first), type = ToastType.Error)
                return true
            }
            if (conversation.cliSession != null && cliWorkspace?.remoteEnabled == true) {
                toaster.show(remoteWorkspaceCliError, type = ToastType.Error)
                return true
            }
            val input = inputState.textContent.text.toString()
            if (cliEnabled && (CliInput.parse(input) != CliInput.Prompt || isAgy && CliInput.slashName(input) == "compact")) {
                toaster.show(context.getString(R.string.collab_main_command), type = ToastType.Error)
                return true
            }
        }
        val target = conversation.id
        val originalText = inputState.textContent.text.toString()
        val originalParts = inputState.messageContent
        routing = true
        scope.launch {
            try {
                val payload = filesManager.prepareMaterial(direct)
                if (latestConversation.id != target || inputState.directAttachments != direct) return@launch
                if (latestMaterialKey != materialRecipient.key || direct.any { inputState.materialTarget(it) != materialRecipient.key }) {
                    toaster.show(context.getString(R.string.collab_reselect_hint), type = ToastType.Error)
                    return@launch
                }
                val result = boardSteward.submitMaterial(target, payload.documents, payload.images, materialRecipient.identity)
                if (latestConversation.id != target) return@launch
                if (result.isFailure) {
                    toaster.show(result.exceptionOrNull()?.message ?: context.getString(R.string.collab_retry_failed), type = ToastType.Error)
                    return@launch
                }
                if (inputState.messageContent == originalParts && inputState.textContent.text.toString() == originalText &&
                    !inputState.isEditing() && vm.conversation.value.id == target && latestMaterialKey == materialRecipient.key
                ) {
                    if (main.isNotEmpty()) {
                        vm.handleMessageSend(main, answer)
                        chatListState.requestScrollToItem(conversation.messageNodes.size + 5)
                    }
                    inputState.clearInput()
                } else {
                    inputState.messageContent = inputState.messageContent.filterNot { part -> direct.any { it === part } }
                }
                toaster.show(context.getString(R.string.collab_sent, companionTitle), type = ToastType.Success)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (limit: MaterialLimit) {
                if (latestConversation.id == target) toaster.show(limit.describe(context), type = ToastType.Error)
            } catch (_: Exception) {
                if (latestConversation.id == target) toaster.show(context.getString(R.string.collab_unreadable), type = ToastType.Error)
            } finally {
                routing = false
            }
        }
        return true
    }
    val latestLoadingJob by rememberUpdatedState(loadingJob)
    val latestOnPreviewFile by rememberUpdatedState(onPreviewFile)
    val handleCompressAndRetry = remember(vm) { { id: Uuid -> vm.compressAndRetry(id) } }
    val handlePreviewWorkspaceFile = remember { { path: String -> latestOnPreviewFile(path) } }
    val handleOpenContextBreakdown: (Uuid) -> Unit = remember(conversation.id) {
        { messageId ->
            contextAnchor = messageId.toString()
            inspectorRole = "main"
            showContextRecordsSheet = true
        }
    }
    val handleRegenerate = remember(vm) { { msg: UIMessage -> vm.regenerateAtMessage(msg) } }
    val handleEdit = remember(inputState, context, toaster) {
        { msg: UIMessage ->
            if (inputState.directAttachments.isNotEmpty()) {
                toaster.show(context.getString(R.string.material_finish_first), type = ToastType.Error)
            } else {
                inputState.editingMessage = msg.id
                inputState.setContents(msg.parts)
            }
            Unit
        }
    }
    val handleForkMessage = remember(scope, vm, navController) {
        { msg: UIMessage ->
            scope.launch {
                val fork = vm.forkMessage(message = msg)
                navigateToChatPage(navController, chatId = fork.id)
            }
            Unit
        }
    }
    val handleDelete = remember(vm) {
        { msg: UIMessage ->
            val currentConversation = latestConversation
            if (latestLoadingJob != null) {
                vm.showDeleteBlockedWhileGeneratingError()
            } else if (msg.isContextCheckpoint) {
                val record = listContextRecords(currentConversation.messageNodes)
                    .firstOrNull { r -> r.messageId == msg.id }
                if (record != null && record.laterCheckpointNodeIds.isNotEmpty()) {
                    pendingCascadeCheckpoint = record
                } else {
                    vm.deleteMessage(msg)
                }
            } else {
                val affected = affectedCheckpointsForMessage(currentConversation.messageNodes, msg.id)
                if (affected.isNotEmpty()) {
                    pendingStaleDelete = msg to affected.size
                } else {
                    vm.deleteMessage(msg)
                }
            }
        }
    }
    val handleUpdateMessage = remember(vm) {
        { newNode: MessageNode ->
            val currentConversation = latestConversation
            vm.updateConversation(
                currentConversation.copy(
                    messageNodes = currentConversation.messageNodes.map { node ->
                        if (node.id == newNode.id) newNode else node
                    }
                )
            )
            vm.saveConversationAsync()
        }
    }
    val handleClickSuggestion = remember(inputState) {
        { suggestion: String ->
            inputState.editingMessage = null
            inputState.setMessageText(suggestion)
        }
    }
    val handleTranslate = remember(vm) {
        { message: UIMessage, locale: java.util.Locale ->
            vm.translateMessage(message, locale)
        }
    }
    val handleClearTranslation = remember(vm) {
        { message: UIMessage ->
            vm.clearTranslationField(message.id)
        }
    }
    val handleJumpToMessage = remember(scope, chatListState) {
        { index: Int ->
            previewMode = false
            scope.launch {
                chatListState.requestScrollToItem(index)
            }
            Unit
        }
    }
    val handleToolApproval = remember(vm) {
        { toolCallId: String, approved: Boolean, reason: String ->
            vm.handleToolApproval(toolCallId, approved, reason)
        }
    }
    val handleToolAnswer = remember(vm) {
        { toolCallId: String, answer: String ->
            vm.handleToolAnswer(toolCallId, answer)
        }
    }
    val handleToggleFavorite = remember(vm) {
        { node: MessageNode ->
            vm.toggleMessageFavorite(node)
        }
    }
    val handleConversationSystemPromptChange = remember(vm) {
        { newPrompt: String? ->
            vm.updateConversation(latestConversation.copy(customSystemPrompt = newPrompt))
            vm.saveConversationAsync()
        }
    }

    val terminalId = when {
        cliWorkspace?.shellReady == true && (assistant.workspaceId != null || cliEnabled) -> cliWorkspace.id
        cliEnabled && cliWorkspaceId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID &&
            sharedRuntimeSnapshot.ready -> cliWorkspaceId
        else -> null
    }
    val inputTools = ChatInputTools(
        onOpenTerminal = {
            if (terminalId != null) navController.navigate(Screen.WorkspaceTerminal(terminalId))
            else navController.navigate(Screen.Workspaces)
        },
        searchMode = searchMode,
        onSearchClick = {
            if (canToggleSearch) {
                onUpdateSearchMode(nextSearchModeOnToggle(
                    current = searchMode,
                    lastMode = SearchMode.entries.find { it.name == lastSearchMode },
                    builtInSupported = supportsBuiltInSearch(searchModel?.findProvider(setting.providers)),
                ))
            } else navController.navigate(Screen.SettingSearch)
        },
        onLongPressSearch = if (canToggleSearch) ({ showSearchSheet = true }) else null,
        onPickImage = if (stewardViewActive) {
            { materialDraft.open(CompanionMaterialDraft.PickFiles(materialRecipient, "image/*")) }
        } else attachmentPickerActions.onPickImage,
        onOpenPrompt = { showPromptSheet = true },
        onLongPressPrompt = if (stewardViewActive) null else {
            { navController.navigate(Screen.AssistantDetail(assistant.id.toString())) }
        },
        onOpenNotes = { showNotesSheet = true },
        onPickFile = if (stewardViewActive) {
            { materialDraft.open(CompanionMaterialDraft.PickFiles(materialRecipient, "*/*")) }
        } else attachmentPickerActions.onPickFile,
        onOpenExtensions = { showInjectionSheet = true },
    )
    val stewardSendFailed = stringResource(R.string.board_steward_send_failed)
    fun sendToCompanion(boardMessage: String? = null) {
        val text = boardMessage ?: stewardInputState.textContent.text.toString().trim()
        if (text.isEmpty() || sendingToCompanion) return
        val targetId = conversation.id
        sendingToCompanion = true
        scope.launch {
            var draft = text
            try {
                // Only a command typed into the companion editor may trigger local compression.
                if (boardMessage == null && stewardBackend is CompanionEngine.StewardBackend.Agy && CliInput.slashName(text) == "compact") {
                    val followUp = CliInput.arguments(text)
                    val summary = if (followUp.isEmpty()) true else {
                        decideCompact(context.getString(R.string.cli_summary_continue_hint), true) ?: return@launch
                    }
                    if (summary) {
                        val request = CompressRequest(review = setting.compression.reviewBeforeApply)
                        val operation = Uuid.random().toString()
                        val first = boardSteward.compress(targetId, request, route.identity, operation)
                        val error = first.exceptionOrNull()
                        if (error is CompressRejectedException && error.code == CompressErrorCodes.CLI_MULTIPLE_REQUESTS) {
                            if (decideCompact(error.message.orEmpty(), false) != true) return@launch
                            boardSteward.compress(targetId, request, route.identity, operation, allowMultiple = true).getOrThrow()
                        } else first.getOrThrow()
                        if (latestConversation.id != targetId) return@launch
                        if (stewardInputState.textContent.text.toString().trim() == text) {
                            stewardInputState.setMessageText(followUp)
                        }
                        toaster.show(context.getString(R.string.chat_page_compress_checkpoint_title), type = ToastType.Success)
                        if (followUp.isEmpty()) return@launch
                        draft = followUp
                    }
                }
                val queued = boardSteward.request(targetId, CompanionEngine.Source.STEWARD_VIEW, draft, route.identity)
                if (latestConversation.id != targetId) return@launch
                if (queued) {
                    if (boardMessage == null && stewardInputState.textContent.text.toString().trim() == draft) {
                        stewardInputState.clearInput()
                    }
                    delay(60.milliseconds)
                    stewardListState.requestScrollToItem(stewardDisplayItems.size + 5)
                } else toaster.show(stewardSendFailed, type = ToastType.Error)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (latestConversation.id == targetId) toaster.show(e.message ?: stewardSendFailed, type = ToastType.Error)
            } finally {
                sendingToCompanion = false
            }
        }
    }

    val activeInput = if (stewardViewActive) stewardInputState else inputState
    val boardFill = remember(activeInput) { { text: String -> activeInput.setMessageText(text) } }
    val boardSend: (String) -> Unit = { text ->
        if (stewardViewActive) {
            sendToCompanion(text)
        } else if (conversation.cliSession == null && (currentChatModel == null ||
                currentChatModel.findProvider(setting.providers, false) is ProviderSetting.Siwc)) {
            inputState.setMessageText(text)
        } else {
            vm.handleMessageSend(listOf(UIMessagePart.Text(text)), fromBoard = true)
            scope.launch {
                delay(100.milliseconds)
                chatListState.requestScrollToItem(conversation.messageNodes.size + 5)
            }
        }
    }
    val boardCopy = remember(context) {
        { text: String ->
            context.writeClipboardText(text)
            toaster.show(context.getString(R.string.copied), type = ToastType.Success)
        }
    }

    val face = LocalFinishes.current
    Surface(
        color = face.paper,
        contentColor = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.fillMaxSize()
    ) {
        if (!hasCustomBg && face.grain > 0f) {
            Box(Modifier.fillMaxSize().finish(SolidColor(face.paper), grain = face.grain))
        }
        if (hasCustomBg) {
            AssistantBackground(
                setting = setting,
                modifier = if (setting.displaySetting.enableBlurEffect) Modifier.hazeSource(hazeState) else Modifier,
            )
        }
        Scaffold(
            topBar = {
                TopBar(
                    settings = setting,
                    title = conversation.title,
                    assistant = conversationAssistant,
                    cliAgentId = conversation.cliSession?.agentId,
                    creatorConversation = conversation.takeIf { CreatorAssistantDefinition.isCreator(it.assistantId) },
                    bigScreen = bigScreen,
                    onOpenDrawer = onOpenDrawer,
                    previewMode = previewMode,
                    workspaceBound = (workspaceBound || (cliUsesSharedWorkspace && conversation.characterId == null)) &&
                        (cliUsesSharedWorkspace || cliWorkspace?.remoteEnabled != true),
                    cliState = when {
                        conversation.cliSession == null -> CliBarState.OFF
                        conversation.messageNodes.lastOrNull()?.currentMessage?.parts.orEmpty()
                            .any { it is UIMessagePart.Tool && it.isPending } -> CliBarState.AWAITING_APPROVAL
                        cliProcess?.let { it.conversationId == conversation.id && it.busy } == true -> CliBarState.RUNNING
                        else -> CliBarState.DORMANT
                    },
                    cliModelName = conversation.cliSession?.let { cli ->
                        cliCatalogs.resolveModelLabel(cli, cliRuntime, cliWorkspaceId)
                    } ?: cliRuntime?.currentModelName,
                    onOpenCli = { openCliSheet(mode = CliSheetMode.FULL) },
                    companionTitle = companionTitle,
                    stewardViewActive = stewardViewActive,
                    stewardSubtitle = if (library == null && route.mode == CollaborationMode.FUSION) stringResource(R.string.collab_checking) else stewardSubtitle,
                    onNewChat = {
                        navigateToChatPage(navController)
                    },
                    onClickMenu = {
                        previewMode = !previewMode
                    },
                    onUpdateTitle = {
                        vm.updateTitle(it)
                    }
                )
            },
            bottomBar = {
                val messageQueue by vm.messageQueue.collectAsStateWithLifecycle()
                val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
                val cacheWarmStatus by vm.cacheWarmStatus.collectAsStateWithLifecycle()
                val cacheWarmPlaceholder = rememberCacheWarmPlaceholder(cacheWarmStatus, vm::cacheWarmNowMs)
                val polishState by vm.promptPolisher.state.collectAsStateWithLifecycle()
                val running = showCompanion && board.updating
                val botClock = rememberCompanionBotClock(conversation.id, running)
                val collaborationButton: @Composable () -> Unit = {
                    if (collaborationAllowed) {
                        val action = when {
                            stewardViewActive -> stringResource(R.string.board_steward_back_to_main)
                            showCompanion -> stringResource(R.string.collab_switch_to, companionTitle)
                            else -> stringResource(R.string.collab_title)
                        }
                        IconButton(
                            onClick = {
                                if (showCompanion) stewardViewActive = !stewardViewActive
                                else showCollaboration = true
                            },
                            enabled = board.viewLoaded,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .size(ComposerHeaderButtonSize)
                                .testTag("chat_input_collaboration")
                                .semantics { if (showCompanion) selected = stewardViewActive },
                        ) {
                            CompanionBotIcon(
                                active = stewardViewActive,
                                running = running,
                                elapsedMillis = botClock,
                                contentDescription = if (running) "$action · ${stringResource(R.string.collab_running)}" else action,
                            )
                        }
                    }
                }
                Column(
                    Modifier.onGloballyPositioned { coordinates ->
                        val y = coordinates.positionOnScreen().y
                        if (y.isFinite()) routeActivity?.reportAssistiveInputTop(conversation.id, y.toInt())
                    },
                ) {
                    if (!stewardViewActive) {
                        CompressionStatusBar(
                            state = compressState,
                            onCancel = vm::cancelCompression,
                            onReview = { showReviewDialog = true },
                        )
                        CompressSuggestionBar(
                            suggestion = compressSuggestion.takeIf { compressState?.status != CompressStatus.RUNNING },
                            onCompress = { openCompress() },
                            onDismiss = vm::dismissCompressSuggestion,
                        )
                        TavernOffBar(
                            show = conversation.characterId != null &&
                                setting.assistants.firstOrNull { it.id == conversation.assistantId }?.tavernMode == false,
                            onTurnOn = {
                                vm.updateSettings { latest ->
                                    latest.copy(assistants = latest.assistants.map {
                                        if (it.id == conversation.assistantId) it.copy(tavernMode = true) else it
                                    })
                                }
                            },
                        )
                        BundledCharacterBoardBar(
                            info = bundledBoardInfo.takeIf {
                                conversation.characterId != null && board.viewLoaded && board.view == null
                            },
                            enabling = bundledBoardEnabling,
                            onEnable = { info ->
                                if (info.containsCustomScript) {
                                    pendingScriptBundle = info
                                } else {
                                    enableBundledBoard(info)
                                }
                            },
                            onDismiss = { info ->
                                context.getSharedPreferences("board_char_bundle_dismiss", Context.MODE_PRIVATE)
                                    .edit()
                                    .putBoolean("${conversation.id}:${info.digestSha256}", true)
                                    .apply()
                                bundledBoardInfo = null
                            },
                        )
                    }
                    BoardDock(
                        board = board,
                        onFill = boardFill,
                        onSend = boardSend,
                        onCopy = boardCopy,
                        onBoundsChange = onBoardDockBoundsChange,
                    )
                    WorkStrip(tasks, onOpen = { showWork = true }, onStop = ::stopWork, onTree = { treeRoot = it })
                    SpecialistMemoryReviews(conversation.id.toString())
                    if (stewardViewActive) {
                        val activity = boardSteward.activity.collectAsStateWithLifecycle().value[stewardKey]
                        val companionTask = tasks.find { it.id == activity?.taskId && it.status == WorkStatus.RUNNING }
                        val stewardCompressing = stewardActiveCompressState?.status == CompressStatus.RUNNING
                        if (stewardCompressing) {
                            CompressionStatusBar(
                                state = stewardActiveCompressState,
                                onCancel = { boardSteward.cancelCompression(conversation.id) },
                                onReview = {},
                            )
                        }
                        StewardInputBar(
                            state = stewardInputState,
                            tools = inputTools,
                            hazeState = hazeState,
                            modelLabel = stewardSubtitle,
                            modelId = if (route.usesAgy) cliRuntime?.currentModelId ?: conversation.cliSession?.modelId
                                else route.apiModel?.modelId,
                            onOpenModel = { showCollaboration = true },
                            collaborationButton = collaborationButton,
                            companionTitle = companionTitle,
                            sending = sendingToCompanion,
                            running = board.updating || stewardCompressing,
                            isAgy = stewardBackend is CompanionEngine.StewardBackend.Agy,
                            onMoreClick = { showFilesSheet = true },
                            onLongStopClick = companionTask?.let { task -> { treeRoot = task } },
                            onStopClick = {
                                if (companionTask != null) stopWork(companionTask)
                                else if (!boardSteward.cancelCompression(conversation.id)) scope.launch {
                                    when {
                                        activity?.background == true -> boardSteward.stopActivity(
                                            conversation.id, activity.startedAt, activity.anchor, activity.taskId,
                                        )
                                        activity?.synchronous == true && activity.taskId != null ->
                                            boardSteward.stopQuestion(conversation.id, activity.startedAt, activity.taskId)
                                        else -> boardSteward.stop(conversation.id)
                                    }
                                }
                            },
                            onSendClick = { sendToCompanion() },
                        )
                    } else {
                        if (cliEnabled && !inputState.isEditing()) {
                            CliCommandHint(inputState.textContent, cliRuntime, isAgy, { openCliSheet(target = it) })
                        }
                        ChatInput(
                            collaborationButton = collaborationButton,
                            assistiveConversationId = conversation.id,
                            codexDialog = codexDialog,
                            materialTarget = materialRecipient?.key,
                            materialRecipient = materialRecipient?.title,
                            materialBusy = routing,
                            placeholderText = cacheWarmPlaceholder,
                            onStartVoiceMode = onStartVoiceMode.takeIf { !cliEnabled },
                            voiceState = voiceState,
                            onStopVoiceMode = vm.voiceSession::stop,
                            polishState = polishState,
                            onPolish = vm.promptPolisher::start,
                            onCancelPolish = vm.promptPolisher::cancel,
                            onUndoPolish = vm.promptPolisher::undo,
                            onPolishTextChanged = vm.promptPolisher::onTextChanged,
                            onOpenPolishSettings = { navController.navigate(Screen.SettingPromptPolish) },
                            cliCapsule = conversation.cliSession?.let { cli ->
                                {
                                    CliModelCapsule(
                                        agentName = CliAgent.find(setting, cli.agentId)?.name ?: cli.agentId,
                                        runtime = cliRuntime,
                                        cliSession = cli,
                                        catalogSnapshot = cliCatalogs,
                                        hostKey = cliWorkspaceId,
                                        onClick = { openCliSheet(mode = CliSheetMode.QUICK) },
                                    )
                                }
                            },
                            state = inputState,
                            messageQueue = messageQueue,
                            onRemoveQueuedMessage = vm::removeQueuedMessage,
                            onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                            onFinishEditQueuedMessage = vm::finishEditQueuedMessage,
                            onResumeMessageQueue = vm::resumeMessageQueue,
                            loading = loadingJob != null,
                            settings = setting,
                            hazeState = hazeState,
                            completionProviders = completionProviders,
                            onCancelClick = {
                                val main = tasks.singleOrNull { it.role == "main" && it.status == WorkStatus.RUNNING }
                                if (main == null) vm.stopGeneration() else stopWork(main)
                            },
                            onLongCancelClick = {
                                treeRoot = tasks.singleOrNull { it.role == "main" && it.status == WorkStatus.RUNNING }
                                if (treeRoot == null) toaster.show(context.getString(R.string.work_no_children))
                            },
                            assistant = assistant,
                            onSendClick = rememberSendAction {
                                if (sendRoutedAttachments(answer = true)) return@rememberSendAction
                                if (conversation.cliSession == null && currentChatModel == null) {
                                    toaster.show(context.getString(R.string.media_creation_page_select_model_first), type = ToastType.Error)
                                    return@rememberSendAction
                                }
                                if (conversation.cliSession != null && !inputState.isEditing()) {
                                    if (cliWorkspace?.remoteEnabled == true) {
                                        toaster.show(remoteWorkspaceCliError, type = ToastType.Error)
                                        return@rememberSendAction
                                    }
                                    val text = inputState.textContent.text.toString()
                                    val input = CliInput.parse(text)
                                    val compact = isAgy && CliInput.slashName(text) == "compact"
                                    if (inputState.messageContent.isNotEmpty() &&
                                        (input != CliInput.Prompt || compact && CliInput.isBareCompact(text))
                                    ) {
                                        toaster.show(context.getString(R.string.cli_command_attachments), type = ToastType.Error)
                                        return@rememberSendAction
                                    }
                                    if (compact) {
                                        compactMain(inputState.getContents())
                                        return@rememberSendAction
                                    }
                                    val clearCommand: () -> Unit = {
                                        if (latestConversation.id == conversation.id && inputState.textContent.text.toString() == text &&
                                            !inputState.isEditing() && inputState.messageContent.isEmpty()
                                        ) inputState.clearInput()
                                    }
                                    when (input) {
                                        is CliInput.LocalCommand -> {
                                            when (input.local) {
                                                CliInput.Local.RESTART -> {
                                                    vm.restartCliSession(clearCommand)
                                                    return@rememberSendAction
                                                }
                                                CliInput.Local.LOGIN -> {
                                                    val workspace = cliWorkspaceId
                                                    if (workspace == null) {
                                                        toaster.show(noWorkspaceError, type = ToastType.Error)
                                                        return@rememberSendAction
                                                    }
                                                    val agent = CliAgent.find(setting, conversation.cliSession.agentId)
                                                    navController.navigate(Screen.WorkspaceTerminal(workspace, agent?.loginCommand?.ifBlank { null }))
                                                }
                                                else -> openCliSheet(target = input.local)
                                            }
                                            inputState.clearInput()
                                            return@rememberSendAction
                                        }
                                        is CliInput.Shell -> {
                                            if (pendingShell?.isActive == true) {
                                                toaster.show(context.getString(R.string.floating_chat_cli_cmd_busy), type = ToastType.Info)
                                            } else pendingShell = vm.runCliShellCommand(input.command, clearCommand)
                                            return@rememberSendAction
                                        }
                                        CliInput.Prompt -> Unit
                                    }
                                }
                                if (inputState.isEditing()) {
                                    val editingId = inputState.editingMessage!!
                                    val editedParts = inputState.getContents()
                                    val affected = affectedCheckpointsForMessage(conversation.messageNodes, editingId)
                                    if (affected.isNotEmpty()) {
                                        pendingStaleEdit = Triple(editingId, editedParts, affected.size)
                                    } else {
                                        vm.handleMessageEdit(
                                            parts = editedParts,
                                            messageId = editingId,
                                        )
                                        inputState.clearInput()
                                    }
                                } else {
                                    vm.handleMessageSend(inputState.getContents())
                                    scope.launch {
                                        delay(100.milliseconds)
                                        chatListState.requestScrollToItem(conversation.messageNodes.size + 5)
                                    }
                                    inputState.clearInput()
                                }
                            },
                            onLongSendClick = rememberSendAction {
                                if (sendRoutedAttachments(answer = false)) return@rememberSendAction
                                if (inputState.isEditing()) {
                                    val editingId = inputState.editingMessage!!
                                    val editedParts = inputState.getContents()
                                    val affected = affectedCheckpointsForMessage(conversation.messageNodes, editingId)
                                    if (affected.isNotEmpty()) {
                                        pendingStaleEdit = Triple(editingId, editedParts, affected.size)
                                    } else {
                                        vm.handleMessageEdit(
                                            parts = editedParts,
                                            messageId = editingId,
                                        )
                                        inputState.clearInput()
                                    }
                                } else {
                                    vm.handleMessageSend(content = inputState.getContents(), answer = false)
                                    scope.launch {
                                        chatListState.requestScrollToItem(conversation.messageNodes.size + 5)
                                    }
                                    inputState.clearInput()
                                }
                            },
                            onUpdateChatModel = {
                                vm.setChatModel(assistant = assistant, model = it)
                            },
                            onMoreClick = { showFilesSheet = true },
                            tools = inputTools,
                        )
                    }
                }
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            val density = LocalDensity.current
            Box(
                Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { coords ->
                        // The chat area between the bars: where a rightward swipe may open the conversation drawer.
                        val origin = coords.positionOnScreen()
                        if (origin.x.isFinite() && origin.y.isFinite()) {
                            val top = with(density) { innerPadding.calculateTopPadding().toPx() }
                            val bottom = coords.size.height - with(density) { innerPadding.calculateBottomPadding().toPx() }
                            onChatAreaChange(Rect(origin.x, origin.y + top, origin.x + coords.size.width, origin.y + bottom))
                        }
                    }
                    .boardDoubleTap(enabled = !previewMode) { board.open() },
            ) {
                BoardBackgroundLayer(board, Modifier.padding(innerPadding))
                if (stewardViewActive) {
                    val bookHistory: BookHistory = koinInject()
                    val bookWorkspace = assistant.workspaceId?.toString()
                    val turnRecords by remember(bookWorkspace, conversation.id) {
                        bookWorkspace?.let { bookHistory.conversationTurns(it, conversation.id.toString()) }
                            ?: kotlinx.coroutines.flow.flowOf(emptyMap())
                    }.collectAsStateWithLifecycle(emptyMap())
                    val reviewCards = remember(turnRecords, activeContextConversation.messageNodes) {
                        turnCards(turnRecords, muted = true, nodes = activeContextConversation.messageNodes)
                    }
                    // A newer checkpoint can render above this reply. Use insertion order for eligibility.
                    val resumable = stewardHistory?.lastRow?.takeIf { row ->
                        row.conversationId == stewardKey && row.kind == CompanionEngine.KIND_STEWARD &&
                            (row.status == CompanionEngine.STATUS_FAILED || row.status == CompanionEngine.STATUS_STOPPED ||
                                row.status == CompanionEngine.STATUS_INTERRUPTED) &&
                            stewardInbox.all { it.held } &&
                            (stewardDisplayItems.lastOrNull { it !is StewardDisplayItem.PendingInbox } as? StewardDisplayItem.Reply)?.seq == row.seq &&
                            recipient != null && !sendingToCompanion && !board.updating &&
                            loadingJob == null && stewardActiveCompressState?.status != CompressStatus.RUNNING
                    }
                    var confirming by remember(
                        resumable?.seq, recipient, resumable?.let { route.pathFingerprint },
                        route.board?.settings, route.board?.locked, board.view?.revision?.id,
                    ) { mutableStateOf(false) }
                    if (confirming && resumable != null && recipient != null) {
                        val failure = stringResource(R.string.companion_continue_unavailable)
                        AlertDialog(
                            onDismissRequest = { confirming = false },
                            title = { Text(stringResource(R.string.companion_continue_title, companionTitle)) },
                            text = { Text(stringResource(R.string.companion_continue_message)) },
                            dismissButton = {
                                TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    if (!confirming || sendingToCompanion) return@TextButton
                                    confirming = false
                                    sendingToCompanion = true
                                    val target = conversation.id
                                    scope.launch {
                                        try {
                                            val queued = boardSteward.continueLast(target, resumable.seq, recipient)
                                            if (latestConversation.id != target) return@launch
                                            if (queued) {
                                                stewardListState.requestScrollToItem(stewardDisplayItems.size + 5)
                                            } else toaster.show(failure, type = ToastType.Error)
                                        } catch (e: kotlinx.coroutines.CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            if (latestConversation.id == target) toaster.show(failure, type = ToastType.Error)
                                        } finally {
                                            sendingToCompanion = false
                                        }
                                    }
                                }) { Text(stringResource(R.string.companion_continue)) }
                            },
                        )
                    }
                    if (stewardHistory != null) StewardPane(
                        onContinue = if (resumable != null) ({ confirming = true }) else null,
                        reviewCards = reviewCards,
                        onReview = { record ->
                            if (bookWorkspace != null) {
                                navController.navigate(Screen.BookTurnReview(bookWorkspace, record.conversationId, record.messageId))
                            }
                        },
                        innerPadding = innerPadding,
                        listState = stewardListState,
                        assistant = assistant,
                        settings = setting,
                        items = stewardDisplayItems,
                        liveReply = { stewardLiveReplies?.value?.get(stewardKey) },
                        stewardRunning = board.updating,
                        backend = stewardBackend,
                        companionTitle = companionTitle,
                        problem = stewardProblem
                            ?: (stewardBackend as? CompanionEngine.StewardBackend.Unavailable)?.reason?.takeIf { library != null },
                        modelWarning = stewardModelWarnings[stewardKey],
                        onOpenBoardSettings = {
                            if (route.legacyBoard) board.sheet = BoardSheet.SETTINGS else showCollaboration = true
                        },
                        legacyBoard = route.legacyBoard,
                        onOpenInbox = {
                            focusInboxItem = it
                            showCollaboration = true
                        },
                        onRevokeCheckpoint = { nodeId ->
                            scope.launch {
                                boardSteward.revokeCheckpoints(conversation.id, nodeId, cascadeLater = false)
                                    .onSuccess { toaster.show(revokedToast, type = ToastType.Success) }
                                    .onFailure { toaster.show(it.message ?: "error", type = ToastType.Error) }
                            }
                        },
                        onCopy = boardCopy,
                    )
                } else {
                ChatList(
                    acceptsCompanionReport = if (recipient != null && route.config.mainAware) route::acceptsDestination else null,
                    onOpenCompanion = if (showCompanion) ({ stewardViewActive = true }) else null,
                    innerPadding = innerPadding,
                    conversation = conversation,
                    state = chatListState,
                    loading = loadingJob != null,
                    replyMessageId = replyMessageId,
                    processingStatus = processingStatus,
                    previewMode = previewMode,
                    settings = setting,
                    hazeState = hazeState,
                    errors = errors,
                    onDismissError = onDismissError,
                    onClearAllErrors = onClearAllErrors,
                    onCompressAndRetry = handleCompressAndRetry,
                    onPreviewWorkspaceFile = handlePreviewWorkspaceFile,
                    onOpenContextBreakdown = handleOpenContextBreakdown,
                    onRegenerate = handleRegenerate,
                    onEdit = handleEdit,
                    onForkMessage = handleForkMessage,
                    onDelete = handleDelete,
                    onUpdateMessage = handleUpdateMessage,
                    onClickSuggestion = handleClickSuggestion,
                    onTranslate = handleTranslate,
                    onClearTranslation = handleClearTranslation,
                    onJumpToMessage = handleJumpToMessage,
                    onToolApproval = handleToolApproval,
                    onToolAnswer = handleToolAnswer,
                    onToggleFavorite = handleToggleFavorite,
                    onConversationSystemPromptChange = handleConversationSystemPromptChange,
                )
                val workspaceId = assistant.workspaceId?.toString()
                if (previewFilePath != null && workspaceId != null) {
                    EditedFilePreview(
                        workspaceId = workspaceId,
                        path = previewFilePath,
                        workspaceCwd = conversation.workspaceCwd,
                        workspaceCwdScoped = conversation.workspaceCwdScoped,
                        onDismiss = { onPreviewFile(null) },
                        modifier = Modifier.padding(innerPadding),
                    )
                }
                }
            }
        }
        BoardSheetLayer(
            board = board,
            onFill = boardFill,
            onSend = boardSend,
            onCopy = boardCopy,
            onActiveChange = onBoardSheetActiveChange,
            onOpenSteward = { stewardViewActive = true },
            onOpenCollaboration = { showCollaboration = true },
        )
        BoardFloatWindow(
            board = board,
            onFill = boardFill,
            onSend = boardSend,
            onCopy = boardCopy,
            onBoundsChange = onBoardFloatBoundsChange,
        )

        if ((showCollaboration || stewardViewActive && showPromptSheet) && collaborationAllowed && board.viewLoaded) {
            CollaborationSheet(
                assistant = assistant,
                instructionsOnly = showPromptSheet,
                route = route,
                generating = loadingJob != null,
                library = library,
                backend = stewardBackend,
                focusInboxItem = focusInboxItem,
                onOpenBoard = { board.sheet = BoardSheet.SETTINGS },
                onOpenCli = { openCliSheet(mode = CliSheetMode.FULL) },
                onDismiss = {
                    showCollaboration = false
                    showPromptSheet = false
                    focusInboxItem = null
                },
                onSave = { vm.updateConversationCollaboration(conversation.id, it) },
            )
        }
        if (materialDraft.visible) {
            MaterialSheet(
                route = route,
                recipient = materialRecipient,
                draft = materialDraft,
                onDismiss = { materialDraft.visible = false },
                onSent = {
                    materialDraft.visible = false
                    if (latestConversation.id == conversation.id) {
                        toaster.show(context.getString(R.string.collab_sent, companionTitle), type = ToastType.Success)
                    }
                },
            )
        }
        if (showFilesSheet) {
            val revision by ContextJournal.changes.collectAsStateWithLifecycle()
            val activeRole = if (stewardViewActive) "companion" else "main"
            val meter = remember(revision, activeRole, activeContextConversation, setting, currentChatModel, stewardBackend) {
                contextMeter(activeContextConversation, setting, assistant,
                    if (stewardViewActive) stewardApiModel else setting.findModelById(assistant.chatModelId ?: setting.chatModelId), activeRole,
                    if (stewardViewActive) stewardBackend is CompanionEngine.StewardBackend.Agy else isAgy)
            }
            ChatFilesPickerSheet(
                onOpenCollaboration = if (collaborationAllowed && board.viewLoaded) ({ showCollaboration = true }) else null,
                onSendMaterial = if (recipient != null || materialDraft.hasContent()) ({
                    if (!materialDraft.hasContent()) materialDraft.destination = materialRecipient
                    materialDraft.visible = true
                }) else null,
                setting = setting,
                conversation = conversation,
                assistant = assistant,
                vm = vm,
                attachmentPickerActions = attachmentPickerActions,
                onUpdateAssistant = onUpdateAssistant,
                onStartVoiceMode = onStartVoiceMode.takeIf { !cliEnabled && !stewardViewActive },
                onOpenCompressDialog = { openCompress() },
                onOpenContextBreakdown = {
                    inspectorRole = activeRole
                    showContextBreakdownSheet = true
                },
                onOpenContextRecords = {
                    inspectorRole = activeRole
                    contextAnchor = null
                    showContextRecordsSheet = true
                },
                onClearContext = if (activeShowContextControls) ({ showClearContextConfirm = true }) else null,
                canClearContext = canClear,
                showContextControls = activeShowContextControls,
                contextConversation = activeContextConversation,
                meter = meter,
                isStewardView = stewardViewActive,
                onOpenBoard = {
                    board.sheet = if (board.view != null) BoardSheet.SETTINGS else BoardSheet.SWITCH
                },
                boardLoaded = board.viewLoaded,
                hasBoard = board.view != null,
                onDismiss = { showFilesSheet = false },
            )
        }

        if (showNotesSheet && routeActivity != null) {
            val targetId = conversation.id
            val forSteward = stewardViewActive
            val notesSheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
            ModalBottomSheet(
                sheetState = notesSheetState,
                onDismissRequest = { showNotesSheet = false },
            ) {
                Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).padding(16.dp)) {
                    NoteList(repository = koinInject(), onPaste = { paste ->
                        fun current() = showNotesSheet && latestConversation.id == targetId &&
                            stewardViewActive == forSteward
                        val accepted = when {
                            !current() -> false
                            !forSteward -> routeActivity.pasteNotes(targetId, paste, ::current)
                            latestMaterialKey != materialRecipient?.key -> false
                            else -> when (paste) {
                                is NotePaste.Files -> materialDraft.pasteNotes(materialRecipient, paste) {
                                    current() && latestMaterialKey == materialRecipient?.key
                                }
                                is NotePaste.Text -> {
                                    stewardInputState.insertTextAtSelection(paste.text)
                                    true
                                }
                            }
                        }
                        if (accepted) showNotesSheet = false
                        accepted
                    })
                }
            }
        }

        me.rerere.rikkihub.ui.pages.chat.board.StewardCompressionReview(conversation.id, stewardActiveCompressState, boardSteward)
        if (showCompressDialog && !(stewardViewActive && stewardActiveCompressState?.status == CompressStatus.AWAITING_REVIEW)) {
            if (stewardViewActive) {
                val stewardModel = stewardApiModel
                CompressContextDialog(
                    compressState = stewardActiveCompressState,
                    conversation = ContextJournal.policy(conversation.id, "companion").project(activeContextConversation),
                    config = setting.compression,
                    budget = remember(stewardModel, assistant.maxTokens) {
                        stewardModel?.let { compressionInputBudget(it, assistant.maxTokens) }
                    },
                    compressionBudget = remember(stewardModel, setting.compression.summaryTokens) {
                        stewardModel?.let { compressionInputBudget(it, setting.compression.summaryTokens) }
                    },
                    separateModel = false,
                    onDismiss = { showCompressDialog = false },
                    onConfirm = { request ->
                        val targetId = conversation.id
                        stewardCompressJob?.cancel()
                        stewardCompressJob = scope.launch {
                            boardSteward.compress(targetId, request, expectedIdentity = route.identity, allowMultiple = true).onSuccess {
                                showCompressDialog = false
                                toaster.show(context.getString(R.string.chat_page_compress_checkpoint_title), type = ToastType.Success)
                            }.onFailure { err ->
                                if (err !is CancellationException) {
                                    toaster.show(err.message ?: "error", type = ToastType.Error)
                                }
                            }
                        }
                    },
                    onOverrideChange = vm::updateCompressionOverride,
                    onCancelCompression = {
                        if (!boardSteward.cancelCompression(conversation.id)) stewardCompressJob?.cancel()
                    },
                )
            } else {
                val chatModel = remember(setting.providers, assistant) {
                    setting.findModelById(assistant.chatModelId ?: setting.chatModelId)
                }
                val compressionModel = remember(setting.providers, chatModel, setting.compression.modelId) {
                    setting.compression.modelId?.let { setting.findModelById(it) } ?: chatModel
                }
                CompressContextDialog(
                    compressState = compressState,
                    conversation = ContextJournal.policy(conversation.id).project(conversation),
                    config = setting.compression,
                    budget = remember(chatModel, assistant.maxTokens) {
                        chatModel?.let { compressionInputBudget(it, assistant.maxTokens) }
                    },
                    compressionBudget = remember(compressionModel, setting.compression.summaryTokens) {
                        compressionModel?.let { compressionInputBudget(it, setting.compression.summaryTokens) }
                    },
                    separateModel = chatModel != null && compressionModel != null && compressionModel.id != chatModel.id,
                    onDismiss = { showCompressDialog = false },
                    onConfirm = vm::startCompression,
                    onOverrideChange = vm::updateCompressionOverride,
                    onCancelCompression = vm::cancelCompression,
                )
            }
        }
        compressState?.reviewSummary?.takeIf { showReviewDialog && !stewardViewActive }?.let { summary ->
            CompressReviewDialog(
                summary = summary,
                compressState = compressState,
                createNewConversation = compressState?.createNewConversation == true,
                onApply = { text ->
                    showReviewDialog = false
                    vm.resolveCompressionReview(text)
                },
                onDiscard = {
                    showReviewDialog = false
                    vm.resolveCompressionReview(null)
                },
                onDismiss = { showReviewDialog = false },
            )
        }

        if (showContextRecordsSheet) {
            val records = remember(activeContextConversation.messageNodes) { listContextRecords(activeContextConversation.messageNodes) }
            val recordsBusy = if (stewardViewActive) {
                board.updating || stewardActiveCompressState?.status == CompressStatus.RUNNING
            } else {
                loadingJob != null || compressState?.status == CompressStatus.RUNNING
            }
            ContextRecordsSheet(
                conversationId = conversation.id,
                initialAnchor = contextAnchor,
                initialRole = inspectorRole,
                agy = !stewardViewActive && isAgy,
                onInspectRole = {
                    inspectorRole = it
                    showContextRecordsSheet = false
                    showContextBreakdownSheet = true
                },
                records = records,
                canClear = canClear,
                isBusy = recordsBusy,
                onDismiss = { showContextRecordsSheet = false },
                onJumpToNode = { targetNodeId ->
                    if (stewardViewActive) {
                        val headerCount = (if (stewardProblem != null) 1 else 0) +
                            (if (stewardModelWarnings[stewardKey] != null) 1 else 0)
                        val idx = stewardDisplayItems.indexOfFirst { it.nodeId == targetNodeId }
                        if (idx >= 0) {
                            scope.launch { stewardListState.requestScrollToItem(headerCount + idx) }
                        }
                    } else {
                        previewMode = false
                        val idx = conversation.messageNodes.indexOfFirst { it.id == targetNodeId }
                        if (idx >= 0) {
                            scope.launch {
                                chatListState.requestScrollToItem(idx)
                            }
                        }
                    }
                },
                onRevoke = { nodeId, cascade ->
                    if (stewardViewActive) {
                        scope.launch {
                            boardSteward.revokeCheckpoints(conversation.id, nodeId, cascade)
                                .onSuccess { toaster.show(revokedToast, type = ToastType.Success) }
                                .onFailure { toaster.show(it.message ?: "error", type = ToastType.Error) }
                        }
                    } else {
                        vm.revokeCheckpoints(nodeId, cascade) {
                            toaster.show(revokedToast, type = ToastType.Success)
                        }
                    }
                },
                onClearContext = {
                    if (stewardViewActive) {
                        scope.launch {
                            boardSteward.clearContext(conversation.id)
                                .onSuccess { toaster.show(clearSuccessToast, type = ToastType.Success) }
                                .onFailure { toaster.show(it.message ?: "error", type = ToastType.Error) }
                        }
                    } else {
                        vm.clearContext {
                            toaster.show(clearSuccessToast, type = ToastType.Success)
                        }
                    }
                },
            )
        }

        if (showContextBreakdownSheet) {
            val draftSnapshot = remember(conversation.id, inspectorRole) {
                when (inspectorRole) {
                    "main" -> inputState.getContents()
                    "companion" -> stewardInputState.getContents()
                    else -> emptyList()
                }
            }
            val names = buildMap {
                put("main", stringResource(R.string.journal_main))
                if (showCompanion) put("companion", companionTitle)
                put("expert:00000000-0000-0000-0000-000000000000", stringResource(R.string.ctx_worker))
                for (preset in route.presets) if (preset.enabled) put("expert:${preset.id}", preset.name)
                val local = allWorkspaces.firstOrNull { it.id == assistant.workspaceId?.toString() }
                local?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }.orEmpty()
                    .filter { it.enabled && it.libraryPresetId == null }.forEach { put("expert:${it.id}", it.name) }
            }
            ContextUsageBreakdownSheet(
                role = inspectorRole,
                roles = names,
                onRole = { inspectorRole = it },
                onOpenRecords = {
                    contextAnchor = null
                    showContextBreakdownSheet = false
                    showContextRecordsSheet = true
                },
                onSource = { section ->
                    val origin = section.origin.orEmpty()
                    val id = origin.substringAfter('/')
                    val destination = when (origin.substringBefore('/')) {
                        "memory" -> Screen.AssistantMemory(id)
                        "skills" -> Screen.Skills
                        "character" -> Screen.CharacterDetail(id)
                        "book" -> Screen.Lorebook(id)
                        "tools" -> Screen.SettingTools
                        "assistant" -> Screen.AssistantPrompt(id)
                        "dice" -> Screen.Prompts(2)
                        "library" -> Screen.Prompts(0)
                        "cli" -> Screen.SettingCli
                        else -> null
                    }
                    if (destination != null) {
                        showContextBreakdownSheet = false
                        navController.navigate(destination)
                    } else {
                        val sourceId = section.messageId?.substringBefore("/tool/")
                        val index = conversation.messageNodes.indexOfFirst { it.currentMessage.id.toString() == sourceId }
                        if (index >= 0) {
                            showContextBreakdownSheet = false
                            stewardViewActive = false
                            chatListState.requestScrollToItem(index)
                        } else {
                            contextAnchor = sourceId
                            showContextBreakdownSheet = false
                            showContextRecordsSheet = true
                        }
                    }
                },
                onLoad = { vm.inspectContext(inspectorRole, draftSnapshot) },
                onStats = {
                    if (inspectorRole == "companion") boardSteward.contextUsageBreakdown(conversation.id, draftSnapshot)
                    else vm.loadContextUsageBreakdown(draftSnapshot)
                },
                onSave = vm::editContext,
                onSend = if (inspectorRole == "main" && !stewardViewActive && !inputState.isEditing() &&
                    inputState.directAttachments.isEmpty() && loadingJob == null
                ) { token ->
                    require(inputState.getContents() == draftSnapshot) { context.getString(R.string.context_preview_stale) }
                    vm.sendPreview(draftSnapshot, token)
                    if (inputState.getContents() == draftSnapshot) inputState.clearInput()
                    showContextBreakdownSheet = false
                    chatListState.requestScrollToItem(conversation.messageNodes.size + 5)
                } else null,
                onDismiss = { showContextBreakdownSheet = false },
                onOpenCompress = if (inspectorRole == (if (stewardViewActive) "companion" else "main")) ({
                    showContextBreakdownSheet = false
                    openCompress()
                }) else null,
            )
        }

        if (showClearContextConfirm) {
            AlertDialog(
                onDismissRequest = { showClearContextConfirm = false },
                title = { Text(stringResource(R.string.chat_page_context_clear_confirm_title)) },
                text = {
                    Text(stringResource(if (isAgy && !stewardViewActive) R.string.context_acy_clear_detail else R.string.chat_page_context_clear_confirm_message) +
                        "\n" + stringResource(R.string.work_rebuild))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showClearContextConfirm = false
                            if (stewardViewActive) {
                                scope.launch {
                                    boardSteward.clearContext(conversation.id)
                                        .onSuccess { toaster.show(clearSuccessToast, type = ToastType.Success) }
                                        .onFailure { toaster.show(it.message ?: "error", type = ToastType.Error) }
                                }
                            } else {
                                vm.clearContext {
                                    toaster.show(clearSuccessToast, type = ToastType.Success)
                                }
                            }
                        },
                        modifier = Modifier.testTag("context_clear_confirm_button"),
                    ) {
                        Text(stringResource(R.string.chat_page_context_clear))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showClearContextConfirm = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
        }

        pendingStaleEdit?.let { (messageId, editedParts, count) ->
            AlertDialog(
                onDismissRequest = { pendingStaleEdit = null },
                title = { Text(stringResource(R.string.chat_page_stale_edit_title)) },
                text = { Text(stringResource(R.string.chat_page_stale_edit_message, count)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingStaleEdit = null
                            vm.handleMessageEdit(editedParts, messageId, revokeAffectedCheckpoints = true)
                            inputState.clearInput()
                        },
                        modifier = Modifier.testTag("stale_edit_and_revoke"),
                    ) {
                        Text(stringResource(R.string.chat_page_stale_edit_and_revoke))
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { pendingStaleEdit = null }) {
                            Text(stringResource(R.string.cancel))
                        }
                        TextButton(
                            onClick = {
                                pendingStaleEdit = null
                                vm.handleMessageEdit(editedParts, messageId, revokeAffectedCheckpoints = false)
                                inputState.clearInput()
                            },
                            modifier = Modifier.testTag("stale_edit_only"),
                        ) {
                            Text(stringResource(R.string.chat_page_stale_edit_only))
                        }
                    }
                },
            )
        }

        pendingStaleDelete?.let { (message, count) ->
            AlertDialog(
                onDismissRequest = { pendingStaleDelete = null },
                title = { Text(stringResource(R.string.chat_page_stale_delete_title)) },
                text = { Text(stringResource(R.string.chat_page_stale_delete_message, count)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingStaleDelete = null
                            vm.deleteMessage(message, revokeAffectedCheckpoints = true)
                        },
                        modifier = Modifier.testTag("stale_delete_and_revoke"),
                    ) {
                        Text(
                            stringResource(R.string.chat_page_stale_delete_and_revoke),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { pendingStaleDelete = null }) {
                            Text(stringResource(R.string.cancel))
                        }
                        TextButton(
                            onClick = {
                                pendingStaleDelete = null
                                vm.deleteMessage(message, revokeAffectedCheckpoints = false)
                            },
                            modifier = Modifier.testTag("stale_delete_only"),
                        ) {
                            Text(stringResource(R.string.chat_page_stale_delete_only))
                        }
                    }
                },
            )
        }

        pendingCascadeCheckpoint?.let { target ->
            AlertDialog(
                onDismissRequest = { pendingCascadeCheckpoint = null },
                title = { Text(stringResource(R.string.chat_page_context_record_revoke_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.chat_page_context_record_revoke_later_message,
                            target.laterCheckpointNodeIds.size,
                        )
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingCascadeCheckpoint = null
                            vm.revokeCheckpoints(target.nodeId, cascadeLater = true) {
                                toaster.show(revokedToast, type = ToastType.Success)
                            }
                        },
                        modifier = Modifier.testTag("context_record_revoke_cascade"),
                    ) {
                        Text(
                            stringResource(R.string.chat_page_context_record_revoke_cascade),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { pendingCascadeCheckpoint = null }) {
                            Text(stringResource(R.string.cancel))
                        }
                        TextButton(
                            onClick = {
                                pendingCascadeCheckpoint = null
                                vm.revokeCheckpoints(target.nodeId, cascadeLater = false) {
                                    toaster.show(revokedToast, type = ToastType.Success)
                                }
                            },
                            modifier = Modifier.testTag("context_record_revoke_single"),
                        ) {
                            Text(stringResource(R.string.chat_page_context_record_revoke_single))
                        }
                    }
                },
            )
        }

        if (showPromptSheet && !stewardViewActive) {
            AssistantSwitchSheet(
                assistant = assistant,
                isCliSession = cliEnabled,
                onUpdateAssistant = onUpdateAssistant,
                onDismiss = { showPromptSheet = false },
            )
        }
        if (showSearchSheet) {
            SearchPickerSheet(
                enableSearch = effectiveSearch,
                onRestoreDefault = if (codexSessions != null && codexDialog?.search != null) ({
                    scope.launch { codexSessions.edit(conversation.id.toString()) { it.copy(search = null) } }
                }) else null,
                settings = setting,
                model = searchModel,
                onUpdateSearchMode = onUpdateSearchMode,
                onUpdateSearchService = onUpdateSearchService,
                onDismiss = { showSearchSheet = false },
            )
        }

        pendingScriptBundle?.let { info ->
            AlertDialog(
                onDismissRequest = { pendingScriptBundle = null },
                title = { Text(info.packName.ifBlank { stringResource(R.string.board_default_name) }) },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.board_character_bundle_script_warning),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            SelectionContainer {
                                Text(
                                    text = info.scriptSnippets.joinToString("\n\n---\n\n"),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !bundledBoardEnabling,
                        onClick = {
                            pendingScriptBundle = null
                            enableBundledBoard(info)
                        },
                    ) {
                        Text(stringResource(R.string.board_character_bundle_enable))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingScriptBundle = null }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
        }

        if (showInjectionSheet) {
            InjectionQuickConfigSheet(
                conversation = conversation,
                assistant = assistant,
                settings = setting,
                onUpdateAssistant = onUpdateAssistant,
                onUpdateConversation = onUpdateConversation,
                scopeLabel = if (stewardViewActive) stringResource(R.string.journal_main) + " · " + assistant.name else null,
                onDismiss = { showInjectionSheet = false },
            )
        }
    }
}

@Composable
private fun ChatFilesPickerSheet(
    setting: Settings,
    conversation: Conversation,
    assistant: Assistant,
    vm: ChatVM,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onUpdateAssistant: (Assistant) -> Unit,
    onStartVoiceMode: (() -> Unit)?,
    onOpenCompressDialog: () -> Unit,
    onDismiss: () -> Unit,
    onOpenContextBreakdown: (() -> Unit)? = null,
    onOpenContextRecords: (() -> Unit)? = null,
    onClearContext: (() -> Unit)? = null,
    canClearContext: Boolean = false,
    showContextControls: Boolean = conversation.cliSession == null,
    contextConversation: Conversation = conversation,
    meter: ContextMeter,
    isStewardView: Boolean = false,
    onOpenBoard: (() -> Unit)? = null,
    onOpenCollaboration: (() -> Unit)? = null,
    onSendMaterial: (() -> Unit)? = null,
    boardLoaded: Boolean = true,
    hasBoard: Boolean = false,
) {
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val filesSheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(
        sheetState = filesSheetState,
        onDismissRequest = onDismiss,
    ) {
        FilesPicker(
            conversation = conversation,
            assistant = assistant,
            mcpManager = vm.mcpManager,
            onOpenCompressDialog = {
                onDismiss()
                onOpenCompressDialog()
            },
            onUpdateAssistant = onUpdateAssistant,
            onUpdateConversation = {
                vm.updateConversation(it)
                vm.saveConversationAsync()
            },
            onToggleCacheKeepAlive = { enabled -> vm.setCacheKeepAliveEnabled(enabled) },
            onToggleQubagu = { enabled -> vm.setQubaguEnabled(enabled) },
            onOpenContextBreakdown = onOpenContextBreakdown?.let { callback ->
                {
                    onDismiss()
                    callback()
                }
            },
            onOpenContextRecords = onOpenContextRecords?.let { callback ->
                {
                    onDismiss()
                    callback()
                }
            },
            onClearContext = onClearContext?.let { callback ->
                {
                    onDismiss()
                    callback()
                }
            },
            canClearContext = canClearContext,
            showContextControls = showContextControls,
            contextConversation = contextConversation,
            meter = meter,
            isStewardView = isStewardView,
            onOpenCollaboration = onOpenCollaboration?.let { callback -> { onDismiss(); callback() } },
            onSendMaterial = onSendMaterial?.let { callback -> { onDismiss(); callback() } },
            onOpenBoard = onOpenBoard?.let { callback ->
                {
                    onDismiss()
                    callback()
                }
            },
            boardLoaded = boardLoaded,
            hasBoard = hasBoard,
            onDismiss = onDismiss,
            onTakePic = attachmentPickerActions.onTakePicture,
            onPickVideo = attachmentPickerActions.onPickVideo,
            onPickAudio = attachmentPickerActions.onPickAudio,
            onSketch = attachmentPickerActions.onSketch,
            onStartVoiceMode = if (
                onStartVoiceMode != null &&
                conversation.cliSession == null &&
                setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true &&
                voiceState.phase == VoicePhase.Off
            ) {
                {
                    onDismiss()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    onStartVoiceMode()
                }
            } else null,
        )
    }
}

@Composable
private fun TopBar(
    settings: Settings,
    title: String,
    assistant: Assistant,
    cliAgentId: String?,
    creatorConversation: Conversation?,
    onOpenDrawer: () -> Unit,
    bigScreen: Boolean,
    previewMode: Boolean,
    workspaceBound: Boolean,
    cliState: CliBarState,
    cliModelName: String?,
    onOpenCli: () -> Unit,
    companionTitle: String,
    stewardViewActive: Boolean,
    stewardSubtitle: String?,
    onClickMenu: () -> Unit,
    onNewChat: () -> Unit,
    onUpdateTitle: (String) -> Unit
) {
    val titleState = useEditState<String> {
        onUpdateTitle(it)
    }

    TopAppBar(
        modifier = Modifier.titleSurface(),
        colors = titleColors(),
        navigationIcon = {
            if (!bigScreen) {
                IconButton(
                    onClick = onOpenDrawer,
                    modifier = Modifier.size(40.dp).testTag("chat_drawer_button"),
                ) {
                    TitleGlyph(Glyphs.Menu, "Messages")
                }
            }
        },
        title = {
            Surface(
                onClick = {
                    if (stewardViewActive) return@Surface
                    titleState.open(title)
                },
                color = Color.Transparent,
            ) {
                Column {
                    if (stewardViewActive) {
                        Text(
                            text = companionTitle,
                            maxLines = 1,
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!stewardSubtitle.isNullOrBlank()) {
                            Text(
                                text = stewardSubtitle,
                                overflow = TextOverflow.Ellipsis,
                                maxLines = 1,
                                color = LocalContentColor.current.copy(0.65f),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            )
                        }
                    } else {
                    val model = remember(
                        settings.providers, assistant.chatModelId, settings.chatModelId
                    ) {
                        assistant.chatModelId?.let { settings.findModelById(it) } ?: settings.getCurrentChatModel()
                    }
                    val provider = remember(model, settings.providers) {
                        model?.findProvider(providers = settings.providers, checkOverwrite = false)
                    }
                    Text(
                        text = title.ifBlank { stringResource(R.string.chat_page_new_chat) },
                        maxLines = 1,
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val character = LocalActiveCharacter.current
                    val cliAgent = remember(cliAgentId, settings.customCliAgents) {
                        cliAgentId?.let { CliAgent.find(settings, it) }
                    }
                    if (cliAgent != null) {
                        Text(
                            text = "${assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }} / ${cliAgent.name} CLI" +
                                cliModelName?.let { " · $it" }.orEmpty(),
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.65f),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        )
                    } else if (model != null && provider != null) {
                        Text(
                            text = (character?.let { "${it.name} · " } ?: "") +
                                "${assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }} / ${model.displayName} (${provider.name})",
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.65f),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                            )
                        )
                    }
                    }
                }
            }
        },
        actions = {
            AssistiveBallTopBarButton(enabled = !settings.init)

            if (creatorConversation != null) {
                // 刷新键：已执行的 creator_* 调用数（新提案只会由它们产生）
                val creatorCalls = remember(creatorConversation.messageNodes) {
                    creatorConversation.messageNodes.sumOf { node ->
                        node.currentMessage.parts.count { part ->
                            part is UIMessagePart.Tool && part.isExecuted &&
                                CreatorToolNamespace.isCreatorWireName(part.toolName)
                        }
                    }
                }
                CreatorProposalsButton(
                    conversationId = creatorConversation.id.toString(),
                    refreshKey = creatorCalls,
                )
            }

            // 工作区文件改由右边缘滑动打开；这个位置给工作区 CLI
            if (workspaceBound || cliAgentId != null) {
                CliTopBarButton(state = cliState, onClick = onOpenCli)
            }

            IconButton(
                modifier = Modifier.size(36.dp),
                onClick = {
                    onClickMenu()
                }
            ) {
                if (previewMode) Icon(HugeIcons.Cancel01, "Chat Options") else GlyphIcon(Glyphs.Options, "Chat Options")
            }

            IconButton(
                modifier = Modifier.size(36.dp),
                onClick = {
                    onNewChat()
                }
            ) {
                GlyphIcon(Glyphs.NewChat, "New Message")
            }
        },
        expandedHeight = 50.dp,
    )
    titleState.EditStateContent { title, onUpdate ->
        AlertDialog(
            onDismissRequest = {
                titleState.dismiss()
            },
            title = {
                Text(stringResource(R.string.chat_page_edit_title))
            },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        titleState.confirm()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        titleState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }
}

/** Background compression in progress, also when started from the web. */
/** 会话绑了角色、所用助手却关着酒馆模式：角色卡不会发送，给一条提示和一键打开。 */
@Composable
private fun BundledCharacterBoardBar(
    info: BundledBoardInfo?,
    enabling: Boolean,
    onEnable: (BundledBoardInfo) -> Unit,
    onDismiss: (BundledBoardInfo) -> Unit,
) {
    if (info == null) return
    val packName = info.packName.ifBlank { stringResource(R.string.board_default_name) }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.board_character_bundle_banner, packName),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(enabled = !enabling, onClick = { onEnable(info) }) {
                Text(stringResource(R.string.board_character_bundle_enable))
            }
            TextButton(enabled = !enabling, onClick = { onDismiss(info) }) {
                Text(stringResource(R.string.board_character_bundle_dismiss))
            }
        }
    }
}

@Composable
private fun TavernOffBar(show: Boolean, onTurnOn: () -> Unit) {
    if (!show) return
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.chat_page_tavern_off),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onTurnOn) {
                Text(stringResource(R.string.chat_page_tavern_turn_on))
            }
        }
    }
}

@Composable
private fun CompressionStatusBar(state: CompressState?, onCancel: () -> Unit, onReview: () -> Unit) {
    val awaitingReview = state?.status == CompressStatus.AWAITING_REVIEW
    if (state?.status != CompressStatus.RUNNING && !awaitingReview) return
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    awaitingReview -> stringResource(R.string.chat_page_compress_review_ready)
                    state.chunked && state.totalChunks > 0 -> stringResource(
                        R.string.chat_page_compress_running_chunked,
                        (state.completedChunks + 1).coerceAtMost(state.totalChunks),
                        state.totalChunks,
                    )
                    state.origin == CompressOrigin.AUTO -> stringResource(R.string.chat_page_compress_auto_running)
                    else -> stringResource(R.string.chat_page_compress_running)
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            if (awaitingReview) {
                TextButton(onClick = onReview, modifier = Modifier.testTag("compress_review_open")) {
                    Text(stringResource(R.string.chat_page_compress_review_open))
                }
            }
            TextButton(onClick = onCancel) {
                Text(stringResource(if (awaitingReview) R.string.chat_page_compress_review_discard else R.string.chat_page_compress_cancel))
            }
        }
    }
}

/** 「仅提醒」档位：用量越过触发比例时在输入框上方提示，点「压缩」打开压缩对话框。 */
@Composable
private fun CompressSuggestionBar(suggestion: CompressSuggestion?, onCompress: () -> Unit, onDismiss: () -> Unit) {
    if (suggestion == null) return
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("compress_suggestion"),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = (if (suggestion.exact) "" else "≈ ") +
                    stringResource(R.string.chat_page_compress_suggestion, suggestion.percent),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onCompress) { Text(stringResource(R.string.chat_page_compress_now)) }
            IconButton(onClick = onDismiss) {
                Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.chat_page_compress_hide), modifier = Modifier.size(16.dp))
            }
        }
    }
}
