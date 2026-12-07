package me.rerere.rikkihub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.rikkihub.ui.pages.notes.NoteList
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.ui.floating.assistive.AssistiveChatCommand
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import android.net.Uri
import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.ui.pages.chat.cli.CliInput
import me.rerere.rikkihub.ui.pages.chat.cli.CliSessionSheet
import me.rerere.rikkihub.ui.pages.chat.cli.CliSlashCompletionProvider
import me.rerere.rikkihub.ui.pages.chat.cli.CliBarState
import me.rerere.rikkihub.ui.pages.chat.cli.CliModelCapsule
import me.rerere.rikkihub.ui.pages.chat.cli.CliTopBarButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.message.LocalActiveCharacter
import me.rerere.rikkihub.ui.components.message.DiceActions
import me.rerere.rikkihub.ui.components.message.LocalDiceActions
import me.rerere.rikkihub.ui.components.message.LocalQubaguActions
import me.rerere.rikkihub.ui.components.message.QubaguActions
import me.rerere.rikkihub.ui.components.message.EditedFilePreview
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.creator.definition.CreatorToolNamespace
import me.rerere.rikkihub.ui.components.richtext.LocalChatWorkspaceId
import me.rerere.rikkihub.ui.components.creator.CreatorProposalsButton
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.datastore.getCurrentChatModel
import me.rerere.rikkihub.data.datastore.getSelectedASRProvider
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.CompressState
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressSuggestion
import me.rerere.rikkihub.service.ContextCheckpointRecord
import me.rerere.rikkihub.service.ContextUsageBreakdown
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
import me.rerere.rikkihub.ui.components.ai.ChatInput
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
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.hooks.EditStateContent
import me.rerere.rikkihub.ui.hooks.useEditState
import me.rerere.rikkihub.utils.base64Decode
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
    val selectedFolderId by drawerVm.selectedFolderId.collectAsStateWithLifecycle()
    LaunchedEffect(selectedFolderId) {
        vm.updateDraftFolder(selectedFolderId)
    }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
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

    // Handle back press when drawer is open
    BackHandler(enabled = drawerState.isOpen && !filesOpen) {
        scope.launch {
            drawerState.close()
        }
    }

    LaunchedEffect(workspaceId) {
        if (ChatWorkspaceSwipe.shouldResetFilesOpen(lastWorkspaceId, workspaceId)) {
            lastWorkspaceId = workspaceId
            filesOpen = false
        }
    }

    // Hide keyboard when either drawer/overlay is open; clear focus so popup transitions cannot reopen it.
    LaunchedEffect(drawerState.isOpen, filesOpen) {
        if (drawerState.isOpen || filesOpen) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    LaunchedEffect(filesOpen) {
        if (filesOpen && drawerState.isOpen) {
            drawerState.close()
        }
    }

    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen) {
        if (isBigScreen && drawerState.isOpen) {
            drawerState.close()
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
    LaunchedEffect(files, text) {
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
            inputState.messageContent = parts
        }
        text?.base64Decode()?.let { decodedText ->
            if (decodedText.isNotEmpty()) {
                inputState.setMessageText(decodedText)
            }
        }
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
                chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
            }
            vm.chatListInitialized = true
        }
    }

    val filesGesturesEnabled = ChatWorkspaceSwipe.filesGesturesEnabled(
        workspaceBound = workspaceId != null,
        conversationDrawerOpen = drawerState.isOpen,
    )
    val conversationGesturesEnabled = ChatWorkspaceSwipe.conversationGesturesEnabled(filesOpen)

    ChatWorkspaceFilesHost(
        workspaceId = workspaceId,
        isOpen = filesOpen,
        onOpenChange = { filesOpen = it },
        gesturesEnabled = filesGesturesEnabled && previewFilePath == null,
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
        val latestUserMessageId = conversation.currentMessages.lastOrNull { it.role == MessageRole.USER }
            ?.takeUnless { it.literalInput }?.id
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
                            drawerState = drawerState,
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
                    ModalNavigationDrawer(
                        drawerState = drawerState,
                        gesturesEnabled = conversationGesturesEnabled && previewFilePath == null,
                        drawerContent = {
                            ChatDrawerContent(
                                navController = navController,
                                currentId = conversation.id,
                                vm = vm,
                                settings = setting,
                                drawerState = drawerState,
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
                            drawerState = drawerState,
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
private fun ChatPageContent(
    onStartVoiceMode: (() -> Unit)?,
    inputState: ChatInputState,
    loadingJob: Job?,
    replyMessageId: Uuid? = null,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    conversation: Conversation,
    drawerState: DrawerState,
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
    val compressState by vm.compressState.collectAsStateWithLifecycle()
    val compressSuggestion by vm.compressSuggestion.collectAsStateWithLifecycle()
    var showCompressDialog by remember { mutableStateOf(false) }
    // 摘要生成好、等确认时自动弹一次；关掉后从状态条再打开
    var showReviewDialog by remember { mutableStateOf(false) }
    var showContextRecordsSheet by remember { mutableStateOf(false) }
    var showContextBreakdownSheet by remember { mutableStateOf(false) }
    var showClearContextConfirm by remember { mutableStateOf(false) }
    var pendingStaleEdit by remember { mutableStateOf<Triple<Uuid, List<UIMessagePart>, Int>?>(null) }
    var pendingStaleDelete by remember { mutableStateOf<Pair<UIMessage, Int>?>(null) }
    var pendingCascadeCheckpoint by remember { mutableStateOf<ContextCheckpointRecord?>(null) }
    var lastCompressState by remember(conversation.id) { mutableStateOf<CompressState?>(null) }
    val completedToast = compressState?.takeIf { it.status == CompressStatus.SUCCEEDED }?.let { compressResultMetaLine(it) }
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
        if (sameRun && current?.status == CompressStatus.SUCCEEDED) {
            if (targetId != null && current.origin == CompressOrigin.APP) {
                toaster.show(newConvToast, type = ToastType.Success)
                navigateToChatPage(navController, chatId = targetId)
            } else if (completedToast != null) {
                toaster.show(completedToast, type = ToastType.Success)
            }
        }
    }
    val cliProcess by vm.cliProcessState.collectAsStateWithLifecycle()
    val cliRuntime = cliProcess?.takeIf { it.conversationId == conversation.id }?.runtime?.collectAsStateWithLifecycle()?.value
    val cliCatalogStore: me.rerere.rikkihub.data.cli.CliCatalogStore = koinInject()
    LaunchedEffect(cliCatalogStore) { cliCatalogStore.ensureLoaded() }
    val cliCatalogs by cliCatalogStore.catalogs.collectAsStateWithLifecycle()
    var showCliSheet by remember { mutableStateOf(false) }
    val conversationAssistant = remember(setting.assistants, conversation.assistantId, setting.assistantId) {
        setting.getAssistantById(conversation.assistantId) ?: setting.getCurrentAssistant()
    }
    val assistant = conversationAssistant
    val runtimeManager: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager = koinInject()
    val sharedRuntimeSnapshot by runtimeManager.sharedRuntimeState.collectAsStateWithLifecycle()
    val allWorkspaces by workspaceRepository.listFlow().collectAsStateWithLifecycle(initialValue = emptyList())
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
    val cliWorkspace by remember(cliWorkspaceId, workspaceRepository) {
        if (cliWorkspaceId == null || cliWorkspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            kotlinx.coroutines.flow.flowOf(null)
        } else {
            workspaceRepository.getByIdFlow(cliWorkspaceId)
        }
    }.collectAsStateWithLifecycle(initialValue = null)
    if (showCliSheet) {
        CliSessionSheet(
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
                cliWorkspaceId == me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID ||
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
    var showFilesSheet by remember { mutableStateOf(false) }
    var showNotesSheet by remember(conversation.id) { mutableStateOf(false) }
    var showInjectionSheet by remember { mutableStateOf(false) }
    var showSearchSheet by remember { mutableStateOf(false) }
    // 上次开着的搜索方式，「网络搜索」按钮点开时恢复它
    var lastSearchMode by rememberSharedPreferenceString("lastWebSearchMode")
    val onUpdateSearchMode: (SearchMode) -> Unit = { mode ->
        if (mode != SearchMode.OFF) lastSearchMode = mode.name
        // 助手和模型都从最新的设置里取，不用界面手里的旧快照覆盖
        vm.updateSettings { latest ->
            val current = latest.getAssistantById(conversation.assistantId) ?: latest.getCurrentAssistant()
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
    }
    val onUpdateSearchService: (Int) -> Unit = { index ->
        vm.updateSettings { latest -> latest.copy(searchServiceSelected = index) }
    }
    val searchEnabledMsg = stringResource(R.string.web_search_enabled)
    val searchDisabledMsg = stringResource(R.string.web_search_disabled)
    val onToggleSearch: () -> Unit = {
        val model = setting.getCurrentChatModel()
        val next = nextSearchModeOnToggle(
            current = currentSearchMode(enableWebSearch, model),
            lastMode = SearchMode.entries.find { it.name == lastSearchMode },
            builtInSupported = supportsBuiltInSearch(model?.findProvider(setting.providers)),
        )
        onUpdateSearchMode(next)
        toaster.show(
            message = if (next != SearchMode.OFF) searchEnabledMsg else searchDisabledMsg,
            duration = 1.seconds,
            type = if (next != SearchMode.OFF) ToastType.Success else ToastType.Normal,
        )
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
    if (routeActivity != null) {
        val request by routeActivity.assistiveCommands.collectAsStateWithLifecycle()
        LaunchedEffect(request, conversation.id) {
            val pending = request ?: return@LaunchedEffect
            if (pending.conversationId != conversation.id || pending.command == AssistiveChatCommand.DICTATE ||
                !routeActivity.takeAssistiveCommand(pending)
            ) return@LaunchedEffect
            when (pending.command) {
                AssistiveChatCommand.CAMERA -> {
                    runCatching { attachmentPickerActions.onTakePicture() }.onFailure {
                        routeActivity.showAssistiveMessage(R.string.assistive_action_unavailable)
                    }
                }
                AssistiveChatCommand.SCROLL_BOTTOM ->
                    chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
                AssistiveChatCommand.DICTATE -> Unit
            }
        }
    }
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

    val cliLocalLabels = mapOf(
        CliInput.Local.MODEL to stringResource(R.string.cli_model),
        CliInput.Local.MODE to stringResource(R.string.cli_mode),
        CliInput.Local.EFFORT to stringResource(R.string.cli_effort),
        CliInput.Local.STATUS to stringResource(R.string.cli_title),
        CliInput.Local.RESTART to stringResource(R.string.cli_restart),
        CliInput.Local.LOGIN to stringResource(R.string.cli_login),
    )
    val cliEnabled = conversation.cliSession != null
    val noWorkspaceError = stringResource(R.string.cli_error_no_workspace)
    val remoteWorkspaceCliError = stringResource(R.string.cli_error_remote_workspace)
    val completionProviders = remember(
        assistant.workspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped, workspaceRepository, cliEnabled,
    ) {
        listOfNotNull(
            CliSlashCompletionProvider(
                agentCommands = {
                    vm.cliProcessState.value?.takeIf { it.conversationId == conversation.id }?.runtime?.value?.commands.orEmpty()
                },
                localLabels = cliLocalLabels,
            ).takeIf { cliEnabled },
        ) + assistant.workspaceId?.let { workspaceId ->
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
    val canClear = canClearContext(conversation.messageNodes)
    val latestConversation by rememberUpdatedState(conversation)
    val latestLoadingJob by rememberUpdatedState(loadingJob)
    val latestOnPreviewFile by rememberUpdatedState(onPreviewFile)
    val handleCompressAndRetry = remember(vm) { { id: Uuid -> vm.compressAndRetry(id) } }
    val handlePreviewWorkspaceFile = remember { { path: String -> latestOnPreviewFile(path) } }
    val handleOpenContextBreakdown = remember { { showContextBreakdownSheet = true } }
    val handleRegenerate = remember(vm) { { msg: UIMessage -> vm.regenerateAtMessage(msg) } }
    val handleEdit = remember(inputState) {
        { msg: UIMessage ->
            inputState.editingMessage = msg.id
            inputState.setContents(msg.parts)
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

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize()
    ) {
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
                    conversation = conversation,
                    bigScreen = bigScreen,
                    drawerState = drawerState,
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
                    onOpenCli = { showCliSheet = true },
                    canClearContext = canClear,
                    onOpenCompressDialog = { showCompressDialog = true },
                    onOpenContextRecords = { showContextRecordsSheet = true },
                    onOpenContextBreakdown = { showContextBreakdownSheet = true },
                    onClearContext = { showClearContextConfirm = true },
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
                Column(
                    Modifier.onGloballyPositioned { coordinates ->
                        val y = coordinates.positionOnScreen().y
                        if (y.isFinite()) routeActivity?.reportAssistiveInputTop(conversation.id, y.toInt())
                    },
                ) {
                    CompressionStatusBar(
                        state = compressState,
                        onCancel = vm::cancelCompression,
                        onReview = { showReviewDialog = true },
                    )
                    CompressSuggestionBar(
                        suggestion = compressSuggestion.takeIf { compressState?.status != CompressStatus.RUNNING },
                        onCompress = { showCompressDialog = true },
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
                    ChatInput(
                        assistiveConversationId = conversation.id,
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
                                    onClick = { showCliSheet = true },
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
                            vm.stopGeneration()
                        },
                        enableSearch = enableWebSearch,
                        onUpdateSearchMode = onUpdateSearchMode,
                        onToggleSearch = onToggleSearch,
                        onSendClick = {
                            if (conversation.cliSession == null && currentChatModel == null) {
                                toaster.show(context.getString(R.string.media_creation_page_select_model_first), type = ToastType.Error)
                                return@ChatInput
                            }
                            if (conversation.cliSession != null && !inputState.isEditing()) {
                                if (cliWorkspace?.remoteEnabled == true) {
                                    toaster.show(remoteWorkspaceCliError, type = ToastType.Error)
                                    return@ChatInput
                                }
                                when (val input = CliInput.parse(inputState.textContent.text.toString())) {
                                    is CliInput.LocalCommand -> {
                                        when (input.local) {
                                            CliInput.Local.RESTART -> vm.restartCliSession()
                                            CliInput.Local.LOGIN -> {
                                                val workspace = cliWorkspaceId
                                                if (workspace == null) {
                                                    toaster.show(noWorkspaceError, type = ToastType.Error)
                                                    return@ChatInput
                                                }
                                                val agent = CliAgent.find(setting, conversation.cliSession.agentId)
                                                navController.navigate(Screen.WorkspaceTerminal(workspace, agent?.loginCommand?.ifBlank { null }))
                                            }
                                            else -> showCliSheet = true
                                        }
                                        inputState.clearInput()
                                        return@ChatInput
                                    }
                                    is CliInput.Shell -> {
                                        vm.runCliShellCommand(input.command)
                                        inputState.clearInput()
                                        return@ChatInput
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
                                    chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
                                }
                                inputState.clearInput()
                            }
                        },
                        onLongSendClick = {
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
                                    chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
                                }
                                inputState.clearInput()
                            }
                        },
                        onUpdateChatModel = {
                            vm.setChatModel(assistant = assistant, model = it)
                        },
                        onUpdateSearchService = onUpdateSearchService,
                        onMoreClick = {
                            showFilesSheet = true
                        },
                        onUploadFileClick = {
                            attachmentPickerActions.onPickFile()
                        },
                        onExtensionsClick = {
                            showInjectionSheet = true
                        },
                    )
                }
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            Box(Modifier.fillMaxSize()) {
                ChatList(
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

        if (showFilesSheet) {
            ChatFilesPickerSheet(
                inputState = inputState,
                setting = setting,
                conversation = conversation,
                assistant = assistant,
                vm = vm,
                attachmentPickerActions = attachmentPickerActions,
                onUpdateAssistant = onUpdateAssistant,
                onShowInjectionSheetChange = { showInjectionSheet = it },
                onStartVoiceMode = onStartVoiceMode.takeIf { !cliEnabled },
                onOpenNotes = {
                    showFilesSheet = false
                    showNotesSheet = true
                },
                onToggleSearch = onToggleSearch,
                onOpenSearch = {
                    showFilesSheet = false
                    showSearchSheet = true
                },
                onOpenCompressDialog = { showCompressDialog = true },
                onOpenContextBreakdown = { showContextBreakdownSheet = true },
                onDismiss = { showFilesSheet = false },
            )
        }

        if (showNotesSheet && routeActivity != null) {
            val targetId = conversation.id
            val notesSheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
            ModalBottomSheet(
                sheetState = notesSheetState,
                onDismissRequest = { showNotesSheet = false },
            ) {
                Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).padding(16.dp)) {
                    Text(stringResource(R.string.notes), style = MaterialTheme.typography.titleMedium)
                    NoteList(repository = koinInject(), onPaste = { paste ->
                        routeActivity.pasteNotes(targetId, paste)
                        showNotesSheet = false
                    })
                }
            }
        }

        if (showCompressDialog) {
            val chatModel = remember(setting.providers, assistant) {
                setting.findModelById(assistant.chatModelId ?: setting.chatModelId)
            }
            val compressionModel = remember(setting.providers, chatModel, setting.compression.modelId) {
                setting.compression.modelId?.let { setting.findModelById(it) } ?: chatModel
            }
            CompressContextDialog(
                compressState = compressState,
                conversation = conversation,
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
        compressState?.reviewSummary?.takeIf { showReviewDialog }?.let { summary ->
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
            val records = remember(conversation.messageNodes) { listContextRecords(conversation.messageNodes) }
            ContextRecordsSheet(
                records = records,
                canClear = remember(conversation.messageNodes) { canClearContext(conversation.messageNodes) },
                isBusy = loadingJob != null || compressState?.status == CompressStatus.RUNNING,
                onDismiss = { showContextRecordsSheet = false },
                onJumpToNode = { targetNodeId ->
                    previewMode = false
                    val idx = conversation.messageNodes.indexOfFirst { it.id == targetNodeId }
                    if (idx >= 0) {
                        scope.launch {
                            chatListState.requestScrollToItem(idx)
                        }
                    }
                },
                onRevoke = { nodeId, cascade ->
                    vm.revokeCheckpoints(nodeId, cascade) {
                        toaster.show(revokedToast, type = ToastType.Success)
                    }
                },
                onClearContext = {
                    vm.clearContext {
                        toaster.show(clearSuccessToast, type = ToastType.Success)
                    }
                },
            )
        }

        if (showContextBreakdownSheet) {
            var breakdown by remember { mutableStateOf<ContextUsageBreakdown?>(null) }
            var breakdownLoading by remember { mutableStateOf(true) }
            var breakdownError by remember { mutableStateOf<String?>(null) }
            val draftSnapshot = remember(showContextBreakdownSheet) { inputState.getContents() }
            LaunchedEffect(showContextBreakdownSheet, conversation.id, conversation.messageNodes.size) {
                breakdownLoading = true
                breakdownError = null
                runCatching {
                    vm.loadContextUsageBreakdown(draftSnapshot)
                }.onSuccess {
                    breakdown = it
                }.onFailure {
                    breakdownError = it.message ?: it.javaClass.simpleName
                }
                breakdownLoading = false
            }
            ContextUsageBreakdownSheet(
                breakdown = breakdown,
                isLoading = breakdownLoading,
                error = breakdownError,
                onDismiss = { showContextBreakdownSheet = false },
                onOpenCompress = {
                    showContextBreakdownSheet = false
                    showCompressDialog = true
                },
            )
        }

        if (showClearContextConfirm) {
            AlertDialog(
                onDismissRequest = { showClearContextConfirm = false },
                title = { Text(stringResource(R.string.chat_page_context_clear_confirm_title)) },
                text = { Text(stringResource(R.string.chat_page_context_clear_confirm_message)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showClearContextConfirm = false
                            vm.clearContext {
                                toaster.show(clearSuccessToast, type = ToastType.Success)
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

        if (showSearchSheet) {
            SearchPickerSheet(
                enableSearch = enableWebSearch,
                settings = setting,
                model = setting.getCurrentChatModel(),
                onUpdateSearchMode = onUpdateSearchMode,
                onUpdateSearchService = onUpdateSearchService,
                onDismiss = { showSearchSheet = false },
            )
        }

        if (showInjectionSheet) {
            InjectionQuickConfigSheet(
                conversation = conversation,
                assistant = assistant,
                settings = setting,
                onUpdateAssistant = onUpdateAssistant,
                onUpdateConversation = onUpdateConversation,
                onDismiss = { showInjectionSheet = false },
                onDismissAll = {
                    showInjectionSheet = false
                    showFilesSheet = false
                },
            )
        }
    }
}

@Composable
private fun ChatFilesPickerSheet(
    inputState: ChatInputState,
    setting: Settings,
    conversation: Conversation,
    assistant: Assistant,
    vm: ChatVM,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onUpdateAssistant: (Assistant) -> Unit,
    onShowInjectionSheetChange: (Boolean) -> Unit,
    onStartVoiceMode: (() -> Unit)?,
    onOpenNotes: () -> Unit,
    onToggleSearch: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenCompressDialog: () -> Unit,
    onDismiss: () -> Unit,
    onOpenContextBreakdown: (() -> Unit)? = null,
) {
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    fun dismissAll() {
        onShowInjectionSheetChange(false)
        onDismiss()
    }

    val filesSheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(
        sheetState = filesSheetState,
        onDismissRequest = { dismissAll() },
    ) {
        FilesPicker(
            conversation = conversation,
            state = inputState,
            assistant = assistant,
            mcpManager = vm.mcpManager,
            onOpenCompressDialog = {
                dismissAll()
                onOpenCompressDialog()
            },
            onUpdateAssistant = onUpdateAssistant,
            onUpdateConversation = {
                vm.updateConversation(it)
                vm.saveConversationAsync()
            },
            onShowInjectionSheetChange = onShowInjectionSheetChange,
            onToggleCacheKeepAlive = { enabled -> vm.setCacheKeepAliveEnabled(enabled) },
            onToggleQubagu = { enabled -> vm.setQubaguEnabled(enabled) },
            onToggleSearch = onToggleSearch.takeIf { conversation.cliSession == null },
            onOpenSearch = onOpenSearch,
            onOpenContextBreakdown = onOpenContextBreakdown?.let { callback ->
                {
                    dismissAll()
                    callback()
                }
            },
            onDismiss = { dismissAll() },
            onTakePic = attachmentPickerActions.onTakePicture,
            onPickImage = attachmentPickerActions.onPickImage,
            onPickVideo = attachmentPickerActions.onPickVideo,
            onPickAudio = attachmentPickerActions.onPickAudio,
            onSketch = attachmentPickerActions.onSketch,
            onOpenNotes = onOpenNotes,
            onStartVoiceMode = if (
                onStartVoiceMode != null &&
                conversation.cliSession == null &&
                setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true &&
                voiceState.phase == VoicePhase.Off
            ) {
                {
                    dismissAll()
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
    conversation: Conversation,
    drawerState: DrawerState,
    bigScreen: Boolean,
    previewMode: Boolean,
    workspaceBound: Boolean,
    cliState: CliBarState,
    cliModelName: String?,
    onOpenCli: () -> Unit,
    canClearContext: Boolean,
    onOpenCompressDialog: () -> Unit,
    onOpenContextRecords: () -> Unit,
    onOpenContextBreakdown: () -> Unit,
    onClearContext: () -> Unit,
    onClickMenu: () -> Unit,
    onNewChat: () -> Unit,
    onUpdateTitle: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val titleState = useEditState<String> {
        onUpdateTitle(it)
    }

    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        navigationIcon = {
            if (!bigScreen) {
                IconButton(
                    onClick = {
                        scope.launch { drawerState.open() }
                    },
                    modifier = Modifier.testTag("chat_drawer_button"),
                ) {
                    Icon(HugeIcons.Menu03, "Messages")
                }
            }
        },
        title = {
            val editTitleWarning = stringResource(R.string.chat_page_edit_title_warning)
            Surface(
                onClick = {
                    if (conversation.messageNodes.isNotEmpty()) {
                        titleState.open(conversation.title)
                    } else {
                        toaster.show(editTitleWarning, type = ToastType.Warning)
                    }
                },
                color = Color.Transparent,
            ) {
                Column {
                    val assistant = remember(settings.assistants, conversation.assistantId, settings.assistantId) {
                        settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
                    }
                    val model = remember(
                        settings.providers, assistant.chatModelId, settings.chatModelId
                    ) {
                        assistant.chatModelId?.let { settings.findModelById(it) } ?: settings.getCurrentChatModel()
                    }
                    val provider = remember(model, settings.providers) {
                        model?.findProvider(providers = settings.providers, checkOverwrite = false)
                    }
                    Text(
                        text = conversation.title.ifBlank { stringResource(R.string.chat_page_new_chat) },
                        maxLines = 1,
                        style = MaterialTheme.typography.bodyMedium,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val character = LocalActiveCharacter.current
                    val cliAgent = remember(conversation.cliSession, settings.customCliAgents) {
                        conversation.cliSession?.let { CliAgent.find(settings, it.agentId) }
                    }
                    if (cliAgent != null) {
                        Text(
                            text = "${assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }} / ${cliAgent.name} CLI" +
                                cliModelName?.let { " · $it" }.orEmpty(),
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.65f),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                        )
                    } else if (model != null && provider != null) {
                        Text(
                            text = (character?.let { "${it.name} · " } ?: "") +
                                "${assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }} / ${model.displayName} (${provider.name})",
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.65f),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 8.sp,
                            )
                        )
                    }
                }
            }
        },
        actions = {
            if (CreatorAssistantDefinition.isCreator(conversation.assistantId)) {
                // 刷新键：已执行的 creator_* 调用数（新提案只会由它们产生）
                val creatorCalls = remember(conversation) {
                    conversation.currentMessages.sumOf { message ->
                        message.parts.count { part ->
                            part is UIMessagePart.Tool && part.isExecuted &&
                                CreatorToolNamespace.isCreatorWireName(part.toolName)
                        }
                    }
                }
                CreatorProposalsButton(
                    conversationId = conversation.id.toString(),
                    refreshKey = creatorCalls,
                )
            }

            // 工作区文件改由右边缘滑动打开；这个位置给工作区 CLI
            if (workspaceBound || conversation.cliSession != null) {
                CliTopBarButton(state = cliState, onClick = onOpenCli)
            }

            IconButton(
                onClick = {
                    onClickMenu()
                }
            ) {
                Icon(if (previewMode) HugeIcons.Cancel01 else HugeIcons.LeftToRightListBullet, "Chat Options")
            }

            IconButton(
                onClick = {
                    onNewChat()
                }
            ) {
                Icon(HugeIcons.MessageAdd01, "New Message")
            }

            if (conversation.cliSession == null) {
                var showContextMenu by remember { mutableStateOf(false) }
                Box {
                    IconButton(
                        onClick = { showContextMenu = true },
                        modifier = Modifier.testTag("chat_topbar_context_menu"),
                    ) {
                        Icon(HugeIcons.MoreVertical, stringResource(R.string.chat_page_context_menu))
                    }
                    me.rerere.rikkihub.ui.components.ui.DropdownMenu(
                        expanded = showContextMenu,
                        onDismissRequest = { showContextMenu = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_page_compress_context)) },
                            leadingIcon = { Icon(HugeIcons.Package01, null, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                showContextMenu = false
                                onOpenCompressDialog()
                            },
                            modifier = Modifier.testTag("menu_compress_context"),
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_page_context_records)) },
                            leadingIcon = { Icon(HugeIcons.TransactionHistory, null, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                showContextMenu = false
                                onOpenContextRecords()
                            },
                            modifier = Modifier.testTag("menu_context_records"),
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_page_context_usage_breakdown)) },
                            leadingIcon = { Icon(HugeIcons.ChartColumn, null, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                showContextMenu = false
                                onOpenContextBreakdown()
                            },
                            modifier = Modifier.testTag("menu_context_breakdown"),
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_page_context_clear)) },
                            leadingIcon = { Icon(HugeIcons.Clean, null, modifier = Modifier.size(18.dp)) },
                            enabled = canClearContext,
                            onClick = {
                                showContextMenu = false
                                onClearContext()
                            },
                            modifier = Modifier.testTag("menu_clear_context"),
                        )
                    }
                }
            }
        },
        expandedHeight = AppTopBarHeight,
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
