package me.rerere.rikkihub.ui.components.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.blur.material3.Material3
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRStatus
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Undo
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.codex.CodexAccountRepository
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getQuickMessagesOfAssistant
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.service.MessageQueueState
import me.rerere.rikkihub.service.QueuedMessage
import me.rerere.rikkihub.ui.components.ai.completion.ChatCompletionContext
import me.rerere.rikkihub.ui.components.ai.completion.ChatCompletionItem
import me.rerere.rikkihub.ui.components.ai.completion.ChatCompletionList
import me.rerere.rikkihub.ui.components.ai.completion.ChatCompletionProvider
import me.rerere.rikkihub.ui.components.ui.ComposerModelIcon
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.KeepScreenOn
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkihub.ui.components.ui.permission.PermissionRecordAudio
import me.rerere.rikkihub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalASRState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.floating.assistive.AssistiveChatCommand
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.pages.chat.PromptPolishState
import me.rerere.rikkihub.ui.pages.chat.VoicePhase
import me.rerere.rikkihub.ui.pages.chat.VoiceSessionState
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.Glyph
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.theme.dockedComposerTopSeam
import me.rerere.rikkihub.utils.SoundEffectPlayer
import me.rerere.rikkihub.utils.computeAIIconByName
import org.koin.compose.koinInject
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.ReadingPanel
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.pages.extensions.workspace.readingSample
import me.rerere.rikkihub.ui.pages.extensions.workspace.rememberReadingSelection
import androidx.compose.ui.unit.IntSize
import me.rerere.rikkihub.ui.pages.extensions.workspace.readingFieldSelectionColors
import androidx.compose.runtime.saveable.rememberSaveable
import me.rerere.rikkihub.ui.pages.extensions.QuickMessagesSheet
import androidx.compose.material3.DropdownMenuItem
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.ui.components.ui.LongLineOutput

private val LocalNarrowComposer = compositionLocalOf { false }

private val narrowComposer: Boolean
    @Composable get() = LocalNarrowComposer.current

// The send/stop buttons and live dictation have natural widths. Keep their hit boxes intact,
// then spend only the available space between adjacent centres, starting at the physical right.
internal object TabletComposerActions : Arrangement.Horizontal {
    override fun Density.arrange(totalSize: Int, sizes: IntArray, layoutDirection: LayoutDirection, outPositions: IntArray) {
        val step = 50.dp.roundToPx()
        var extra = totalSize - sizes.sum()
        var end = totalSize
        for (i in sizes.indices.reversed()) {
            if (i < sizes.lastIndex) {
                val gap = minOf(extra, step - (sizes[i] + sizes[i + 1]) / 2).coerceAtLeast(0)
                end -= gap
                extra -= gap
            }
            end -= sizes[i]
            outPositions[i] = end
        }
    }
}

private val composerSendSize = 38.dp
internal val ComposerHeaderButtonSize: DpSize
    @Composable get() = DpSize(if (narrowComposer) 34.dp else composerSendSize, 34.dp)

internal val ComposerHeaderIconSize = 25.dp
private val composerToolSize = DpSize(48.dp, 40.dp)
private val composerToolIconSize = 26.dp

internal data class ChatInputTools(
    val searchMode: SearchMode,
    val onSearchClick: () -> Unit,
    val onLongPressSearch: (() -> Unit)?,
    val onPickImage: () -> Unit,
    val onOpenPrompt: () -> Unit,
    val onLongPressPrompt: (() -> Unit)?,
    val onOpenNotes: () -> Unit,
    val onPickFile: () -> Unit,
    val onOpenExtensions: () -> Unit,
)

@Composable
internal fun ChatInput(
    state: ChatInputState,
    modelId: Uuid?,
    loading: Boolean,
    settings: Settings,
    hazeState: HazeState,
    assistant: Assistant?,
    modifier: Modifier = Modifier,
    placeholderText: String? = null,
    completionProviders: List<ChatCompletionProvider> = emptyList(),
    currentCliEffort: String?,
    pureText: Boolean,
    onUpdateChatModel: (Model, String?) -> Unit,
    onMoreClick: () -> Unit,
    collaborationButton: @Composable () -> Unit,
    tools: ChatInputTools,
    onCancelClick: () -> Unit,
    onSendClick: () -> Unit,
    onLongSendClick: () -> Unit,
    onLongCancelClick: (() -> Unit)? = null,
    messageQueue: MessageQueueState = MessageQueueState(),
    onRemoveQueuedMessage: (QueuedMessage) -> Unit = {},
    onReviewQueuedMessage: (QueuedMessage) -> Unit = {},
    onBeginEditQueuedMessage: (Uuid) -> QueuedMessage? = { null },
    onFinishEditQueuedMessage: (Uuid, List<UIMessagePart>?) -> Unit = { _, _ -> },
    onResumeMessageQueue: () -> Unit = {},
    onStartVoiceMode: (() -> Unit)? = null,
    voiceState: VoiceSessionState = VoiceSessionState(),
    onStopVoiceMode: () -> Unit = {},
    polishState: PromptPolishState = PromptPolishState.Idle,
    onPolish: () -> Unit = {},
    onCancelPolish: () -> Unit = {},
    onUndoPolish: () -> Unit = {},
    onPolishTextChanged: (String) -> Unit = {},
    onOpenPolishSettings: () -> Unit = {},
    // CLI chats supply their own model capsule.
    cliCapsule: (@Composable () -> Unit)? = null,
    assistiveConversationId: Uuid? = null,
    codexDialog: CodexDialog? = null,
    materialTarget: String? = null,
    materialRecipient: String? = null,
    materialBusy: Boolean = false,
    onInputFocusChanged: (Boolean) -> Unit = {},
    mainStopVisible: Boolean = false,
    stopTarget: Any? = null,
    commandRunning: Boolean = false,
    notesRow: @Composable () -> Unit = {},
) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val polishing = polishState is PromptPolishState.Running
    LaunchedEffect(state) {
        snapshotFlow { state.textContent.text.toString() }.collect {
            state.syncManualTextEdit(it)
            onPolishTextChanged(it)
        }
    }

    val navController = LocalNavController.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val modelListState = rememberModelListState(
        modelId = modelId,
        providers = settings.providers,
        type = ModelType.CHAT,
        modelFilter = { _, provider -> provider.enabled },
    )

    fun sendMessage() {
        if (state.savingHistoryEdit) return
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading && state.isEmpty()) onCancelClick() else onSendClick()
    }

    fun sendMessageWithoutAnswer() {
        if (state.savingHistoryEdit) return
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (loading && state.isEmpty()) onLongCancelClick?.invoke() else onLongSendClick()
    }

    val asr = LocalASRState.current
    val asrState by asr.state.collectAsStateWithLifecycle()
    val hapticFeedback = LocalHapticFeedback.current
    val soundEffectPlayer: SoundEffectPlayer = koinInject()
    LaunchedEffect(Unit) {
        soundEffectPlayer.preload(R.raw.asr_start, R.raw.asr_stop)
    }
    val asrPermission = rememberPermissionState(PermissionRecordAudio)
    PermissionManager(permissionState = asrPermission)
    var asrBaseText by remember { mutableStateOf("") }
    fun startDictation() {
        asrBaseText = state.textContent.text.toString()
        asr.start { transcript ->
            val spacer = if (asrBaseText.isBlank() || transcript.isBlank()) "" else " "
            state.textContent.setTextAndPlaceCursorAtEnd(asrBaseText + spacer + transcript)
        }
    }
    fun toggleDictation() {
        if (polishing) return
        when (asrState.status) {
            ASRStatus.Connecting, ASRStatus.Listening -> asr.stop()
            ASRStatus.Idle, ASRStatus.Error -> {
                if (!asrPermission.allRequiredPermissionsGranted) {
                    asrPermission.requestPermissions()
                } else {
                    startDictation()
                }
            }
            ASRStatus.Stopping -> Unit
        }
    }
    val routeActivity = LocalContext.current as? RouteActivity
    if (routeActivity != null && assistiveConversationId != null) {
        val request by routeActivity.assistiveCommands.collectAsStateWithLifecycle()
        LaunchedEffect(request, assistiveConversationId) {
            val pending = request ?: return@LaunchedEffect
            if (pending.conversationId == assistiveConversationId &&
                pending.command == AssistiveChatCommand.DICTATE && routeActivity.takeAssistiveCommand(pending)
            ) {
                if (voiceState.isActive || polishing || !asrState.isAvailable) {
                    routeActivity.showAssistiveMessage(R.string.assistive_action_unavailable)
                } else if (!asrState.isRecording) {
                    toggleDictation()
                }
            }
        }
    }
    LaunchedEffect(asrState.status) {
        when (asrState.status) {
            ASRStatus.Listening -> {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                soundEffectPlayer.play(R.raw.asr_start)
            }

            ASRStatus.Stopping -> {
                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                soundEffectPlayer.play(R.raw.asr_stop)
            }

            else -> {}
        }
    }
    LaunchedEffect(asrState.errorMessage) {
        asrState.errorMessage?.takeIf { it.isNotBlank() }?.let { message ->
            toaster.show(message = message, type = ToastType.Error)
        }
    }

    val model = modelListState.currentModel
    val modelProvider = model?.findProvider(settings.providers)
    val codex = modelProvider as? ProviderSetting.Codex
    val codexAccounts = if (codex != null && codexDialog != null) {
        koinInject<CodexAccountRepository>().accounts.collectAsStateWithLifecycle().value
    } else emptyList()
    val originalAllowed = codexAccounts.any { account ->
        account.enabled && (codexDialog?.account == null || account.key == codexDialog.account) &&
            account.models.any { it.slug == model?.modelId && it.original }
    }
    ChatInputPanel(
        state = state,
        modifier = modifier,
        hazeState = hazeState,
        tools = tools,
        placeholder = placeholderText ?: stringResource(R.string.chat_input_placeholder),
        onMoreClick = onMoreClick,
        collaborationButton = collaborationButton,
        readOnly = polishing || state.savingHistoryEdit,
        commandRunning = commandRunning,
        stopTarget = stopTarget,
        stopCurrentTurn = if (loading && !mainStopVisible && (!state.isEmpty() || asrState.isRecording || polishing)) {
            onCancelClick
        } else null,
        beforePanel = {
            if (cliCapsule == null && modelProvider is ProviderSetting.Siwc) {
                Box(Modifier.padding(horizontal = 8.dp)) {
                    me.rerere.rikkihub.ui.pages.setting.components.SiwcUsageNotice(modelProvider.enabled)
                }
            }
            if (codexDialog != null && assistiveConversationId != null) {
                Box(Modifier.padding(horizontal = 8.dp)) {
                    CodexNotices(assistiveConversationId, codexDialog, modelListState::open)
                }
            }
            if (state.canUndoDraftInsert) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            if (state.undoLastDraftInsert()) {
                                toaster.show(context.getString(R.string.draft_insert_undone), type = ToastType.Info)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = 30.dp).testTag("chat_input_undo_insert"),
                    ) {
                        Text(
                            stringResource(R.string.draft_undo_insert),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            if (messageQueue.messages.isNotEmpty()) {
                Box(Modifier.padding(horizontal = 8.dp)) {
                    MessageQueuePanel(
                        state = messageQueue,
                        onRemove = onRemoveQueuedMessage,
                        onReview = onReviewQueuedMessage,
                        onBeginEdit = onBeginEditQueuedMessage,
                        onFinishEdit = onFinishEditQueuedMessage,
                        onResume = onResumeMessageQueue,
                    )
                }
            }
        },
        model = {
            if (cliCapsule != null) {
                cliCapsule()
            } else {
                val providerAvatar = remember(model, settings.providers) {
                    model?.findProvider(settings.providers, checkOverwrite = false)?.avatar
                }
                ChatModelButton(
                    modelId = model?.modelId,
                    avatar = model?.avatar,
                    providerAvatar = providerAvatar,
                    label = model?.let {
                        val label = it.selectionLabel(settings.providers, currentCliEffort)
                        if (codexDialog != null && it.id.toString() in codexDialog.fast) "Fast · $label" else label
                    }
                        ?: stringResource(R.string.model_list_select_model),
                    pureText = pureText,
                    onClick = modelListState::open,
                    onLongClick = { navController.navigate(Screen.SettingProvider) },
                )
            }
        },
        assistant = assistant,
        editor = { onOpenFullScreen ->
            if (voiceState.phase != VoicePhase.Off) {
                Box(Modifier.padding(horizontal = 7.dp)) {
                    VoiceModeRow(
                        state = voiceState,
                        onStop = onStopVoiceMode,
                        onRetry = { onStartVoiceMode?.invoke() },
                    )
                }
                androidx.compose.material3.HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 7.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
            }
            notesRow()
            if (state.messageContent.isNotEmpty()) {
                Box(Modifier.padding(horizontal = 7.dp)) {
                    MediaFileInputRow(
                        originalAllowed = originalAllowed,
                        state = state,
                        materialTarget = materialTarget,
                        materialRecipient = materialRecipient,
                        busy = materialBusy,
                        provider = modelProvider,
                    )
                }
            }

            TextInputRow(
                state = state,
                onInputFocusChanged = onInputFocusChanged,
                completionProviders = completionProviders,
                onSendMessage = { if (!polishing) sendMessage() },
                placeholderText = placeholderText,
                readOnly = polishing || state.savingHistoryEdit,
                onOpenFullScreen = onOpenFullScreen,
            )
        },
        actions = {
            if (settings.promptPolish.enabled || polishing) PolishButton(
                modifier = Modifier.weight(1f, fill = false),
                state = polishState,
                enabled = !state.textContent.text.isBlank() && !voiceState.isActive && !asrState.isRecording,
                onPolish = {
                    // Like Send: drop focus first, otherwise every streamed write restarts the IME
                    // and pops the keyboard back up.
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    onPolish()
                },
                onCancel = onCancelPolish,
                onUndo = onUndoPolish,
                onLongClick = onOpenPolishSettings,
            )

            if (!voiceState.isActive && (asrState.isAvailable || asrState.isRecording)) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    AsrButton(
                        state = asrState,
                        onClick = ::toggleDictation,
                    )
                }
            }

            // 回答流式生成与语音听写共用同一个 KeepScreenOn，避免其中一个结束时清掉窗口常亮标志
            if (loading || asrState.isRecording) {
                KeepScreenOn()
            }

            AnimatedVisibility(
                visible = !asrState.isRecording,
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut(),
            ) {
                val empty = state.isEmpty()
                key(loading && empty, stopTarget.takeIf { loading && empty }) {
                    ChatSendButton(
                        showStop = loading && empty,
                        enabled = !polishing && (loading || !empty),
                        tag = "chat_send_button",
                        onClick = { sendMessage() },
                        onLongClick = { sendMessageWithoutAnswer() },
                    )
                }
            }
        },
    )

    ModelListSheet(
        state = modelListState,
        header = {
            if (codexDialog != null && model != null && codex != null && assistiveConversationId != null) {
                CodexModelControls(assistiveConversationId, model, codex, codexDialog)
            }
        },
        currentCliEffort = currentCliEffort,
        onSelectWithEffort = onUpdateChatModel,
    )
}

@Composable
internal fun ChatInputPanel(
    state: ChatInputState,
    hazeState: HazeState,
    tools: ChatInputTools,
    placeholder: String,
    onMoreClick: () -> Unit,
    collaborationButton: @Composable () -> Unit,
    model: @Composable () -> Unit,
    editor: @Composable (onOpenFullScreen: () -> Unit) -> Unit,
    actions: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    readOnly: Boolean = false,
    moreTag: String? = null,
    beforePanel: (@Composable () -> Unit)? = null,
    assistant: Assistant? = null,
    stopCurrentTurn: (() -> Unit)? = null,
    stopTarget: Any? = null,
    commandRunning: Boolean = false,
) {
    var isFullScreen by remember(state) { mutableStateOf(false) }
    val settings = LocalSettings.current
    val blur = settings.displaySetting.enableBlurEffect
    val design = LocalDesign.current
    val face = LocalFinishes.current
    val tablet = LocalTablet.current?.enabled == true
    BoxWithConstraints(modifier.fillMaxWidth().imePadding()) {
        CompositionLocalProvider(LocalNarrowComposer provides (maxWidth < 340.dp)) {
            val inset = if (narrowComposer) minOf(design.composerInset, 6.dp) else design.composerInset
            val headerSize = ComposerHeaderButtonSize
            val containerShape = if (inset == 0.dp) RectangleShape else MaterialTheme.shapes.medium
            Surface(
                color = Color.Transparent,
            ) {
                Column(
                    modifier = Modifier
                        .then(if (inset > 0.dp) Modifier.navigationBarsPadding() else Modifier)
                        .padding(horizontal = inset)
                        .padding(bottom = if (inset == 0.dp) 0.dp else 4.dp),
                    verticalArrangement = Arrangement.spacedBy(if (tablet) 0.dp else 8.dp)
                ) {
                    if (tablet || stopCurrentTurn != null) {
                        Column(
                            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) { beforePanel?.invoke() }
                    } else beforePanel?.invoke()
                    if (stopCurrentTurn != null) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(if (commandRunning) R.string.freehand_command_running else R.string.chat_generating_reply),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            key(stopTarget) {
                                TextButton(
                                    onClick = stopCurrentTurn,
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("chat_stop_current_turn"),
                                ) { Text(stringResource(R.string.chat_stop_current_turn), color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (face.control != null) Modifier.drawWithCache {
                                val depth = 4.dp.toPx()
                                val shade = Brush.verticalGradient(listOf(Color.Transparent, Color(0x22000000)), -depth, 0f)
                                onDrawBehind { drawRect(shade, topLeft = Offset(0f, -depth), size = Size(size.width, depth)) }
                            } else Modifier)
                            .clip(containerShape)
                            .then(
                                if (blur) Modifier.hazeBlur(
                                    input = HazeInput.Sources(hazeState),
                                    style = HazeBlurStyle.Material3 { blurRadius(12.dp) },
                                ) else Modifier
                            ),
                        shape = containerShape,
                        tonalElevation = 0.dp,
                        border = if (inset == 0.dp) null else amoledOutlineBorder(),
                        color = Color.Transparent,
                    ) {
                        Column(
                            modifier = Modifier
                                .composerSurface(containerShape, blur)
                                .then(if (inset == 0.dp) Modifier.dockedComposerTopSeam() else Modifier)
                                .then(
                                    if (inset == 0.dp) {
                                        Modifier.windowInsetsPadding(
                                            WindowInsets.navigationBars.exclude(WindowInsets.ime).only(WindowInsetsSides.Bottom)
                                        )
                                    } else Modifier
                                )
                                .padding(vertical = 4.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 7.dp)
                                    .padding(start = AppSpacing.xxs, end = (composerSendSize - headerSize.width) / 2),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.weight(1f)) { model() }
                                QuickMessageButton(assistant, state, enabled = !readOnly && assistant != null)
                                IconButton(
                                    onClick = tools.onOpenNotes,
                                    modifier = Modifier.size(headerSize),
                                    shape = MaterialTheme.shapes.small,
                                ) {
                                    GlyphIcon(Glyphs.Notes, size = ComposerHeaderIconSize)
                                }
                                SearchPickerButton(
                                    mode = tools.searchMode,
                                    settings = settings,
                                    onClick = tools.onSearchClick,
                                    onLongClick = tools.onLongPressSearch,
                                )
                                collaborationButton()
                            }
                            val extras = rememberScrollState()
                            Column(
                                if (tablet) Modifier.weight(1f, fill = false).verticalScroll(extras, reverseScrolling = true) else Modifier,
                            ) { editor { if (!readOnly) isFullScreen = true } }
                            // Reserve the natural width for recording and send/stop. All other icons share the rest.
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = if (tablet) TabletComposerActions else Arrangement.SpaceBetween,
                            ) {
                                if (!state.agyHistoryEditor) ToolbarIconButton(tools.onPickImage, Glyphs.Photo)
                                ToolbarIconButton(
                                    onClick = tools.onOpenPrompt,
                                    icon = Glyphs.Prompt,
                                    onLongClick = tools.onLongPressPrompt,
                                    onLongClickLabel = stringResource(R.string.chat_more_open_assistant_settings),
                                    tag = "chat_more_prompt",
                                )
                                if (!state.agyHistoryEditor) ToolbarIconButton(tools.onPickFile, Glyphs.File)
                                ToolbarIconButton(tools.onOpenExtensions, Glyphs.Extensions)
                                if (!state.agyHistoryEditor) ToolbarIconButton(onMoreClick, Glyphs.More, tag = moreTag)
                                actions()
                            }
                        }
                    }
                }
            }
        }
    }
    if (isFullScreen) {
        FullScreenEditor(
            textState = state.textContent,
            placeholder = placeholder,
            onDone = { isFullScreen = false },
        )
    }
}

@Composable
internal fun ChatSendButton(
    showStop: Boolean,
    enabled: Boolean,
    tag: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val face = LocalFinishes.current
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val containerColor = when {
        showStop -> MaterialTheme.colorScheme.errorContainer
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> face.action
    }
    val contentColor = when {
        showStop -> MaterialTheme.colorScheme.onErrorContainer
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        else -> face.actionInk
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(composerSendSize)
            .testTag(tag)
            .clip(CircleShape)
            .combinedClickable(
                interactionSource = press,
                indication = androidx.compose.foundation.LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
                onLongClickLabel = if (showStop && onLongClick != null) stringResource(R.string.work_stop_tree) else null,
                onLongClick = onLongClick,
            )
    ) {
        Box(
            Modifier.size(35.dp).keySurface(
                containerColor, CircleShape, pressed,
                surface = if (!enabled) face.control else null,
            )
        )
        if (showStop) {
            Icon(HugeIcons.Cancel01, stringResource(R.string.stop), Modifier.size(18.dp), contentColor)
        } else {
            GlyphIcon(Glyphs.Send, tint = contentColor, size = 20.dp)
        }
    }
}

/**
 * 润色：点一下用润色模型改写输入框文字（直接覆盖）；润色中点 = 取消并恢复原文；完成后点 = 撤销。
 * 长按打开润色设置。
 */
@Composable
private fun PolishButton(
    modifier: Modifier,
    state: PromptPolishState,
    enabled: Boolean,
    onPolish: () -> Unit,
    onCancel: () -> Unit,
    onUndo: () -> Unit,
    onLongClick: () -> Unit,
) {
    val hapticFeedback = LocalHapticFeedback.current
    val active = state !is PromptPolishState.Idle || enabled
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(composerToolSize)
            .testTag("chat_polish_button")
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                onClick = {
                    when (state) {
                        is PromptPolishState.Running -> onCancel()
                        is PromptPolishState.Done -> onUndo()
                        PromptPolishState.Idle -> if (enabled) onPolish()
                    }
                },
                onLongClick = {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                },
            )
    ) {
        when (state) {
            is PromptPolishState.Running -> Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.chat_input_polish_cancel),
                    modifier = Modifier.size(10.dp),
                )
            }

            is PromptPolishState.Done -> GlyphIcon(
                icon = Glyphs.Undo,
                contentDescription = stringResource(R.string.chat_input_polish_undo),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )

            PromptPolishState.Idle -> GlyphIcon(
                icon = Glyphs.Polish,
                contentDescription = stringResource(R.string.chat_input_polish),
                tint = LocalContentColor.current.copy(alpha = if (active) 1f else .56f),
                size = composerToolIconSize,
            )
        }
    }
}

@Composable
internal fun ChatModelButton(
    label: String,
    modelId: String?,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    pureText: Boolean = false,
    avatar: me.rerere.ai.provider.AIAvatar? = null,
    providerAvatar: me.rerere.ai.provider.AIAvatar? = null,
) {
    Row(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .then(
                if (onClick != null) {
                    Modifier.combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongClick)
                } else Modifier
            )
            .heightIn(min = ComposerHeaderButtonSize.height)
            .padding(start = 4.dp, end = if (narrowComposer) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (narrowComposer) 3.dp else 6.dp),
    ) {
        val iconName = remember(modelId, label) {
            modelId?.takeIf { computeAIIconByName(it) != null } ?: label
        }
        ComposerModelIcon(
            name = iconName,
            modifier = Modifier.size(21.dp).clearAndSetSemantics { },
            avatar = avatar,
            providerAvatar = providerAvatar,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = if (" · " in label) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (pureText) Text(
            stringResource(R.string.agy_plain), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
        )
        if (onClick != null) GlyphIcon(Glyphs.Model, null, size = 13.dp)
    }
}

@Composable
private fun RowScope.ToolbarIconButton(
    onClick: () -> Unit,
    icon: Glyph,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    tag: String? = null,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .weight(1f, fill = false)
            .size(composerToolSize)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = onLongClickLabel.takeIf { onLongClick != null },
            ),
    ) {
        GlyphIcon(icon, size = composerToolIconSize)
    }
}

@Composable
internal fun ChatComposerField(
    state: TextFieldState,
    modifier: Modifier,
    placeholder: String,
    readOnly: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: KeyboardActionHandler? = null,
    onOpenFullScreen: (() -> Unit)? = null,
) {
    var lineCount by remember { mutableIntStateOf(1) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextField(
            state = state,
            readOnly = readOnly,
            outputTransformation = LongLineOutput,
            modifier = modifier.weight(1f).heightIn(min = 44.dp),
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp),
            contentPadding = PaddingValues(
                start = 15.dp,
                top = 10.dp,
                end = if (onOpenFullScreen != null) 2.dp else 15.dp,
                bottom = 10.dp,
            ),
            placeholder = {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
            onTextLayout = { getResult -> lineCount = getResult()?.lineCount ?: 1 },
            keyboardOptions = keyboardOptions,
            onKeyboardAction = onKeyboardAction,
            colors = TextFieldDefaults.colors().copy(
                unfocusedIndicatorColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
            ),
        )
        if (onOpenFullScreen != null) {
            ComposerFullscreenEdgeBar(
                multiline = lineCount >= 3,
                enabled = !readOnly,
                onClick = onOpenFullScreen,
            )
        }
    }
}

@Composable
private fun ComposerFullscreenEdgeBar(
    multiline: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.text_area_fullscreen_edit)
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val barHeight by animateDpAsState(if (multiline) 28.dp else 20.dp)
    val targetAlpha = when {
        !enabled -> 0.14f
        pressed -> 0.56f
        multiline -> 0.36f
        else -> 0.24f
    }
    val barColor by animateColorAsState(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = targetAlpha))
    Box(
        contentAlignment = Alignment.CenterEnd,
        modifier = modifier
            .size(width = 20.dp, height = barHeight + 16.dp)
            .systemGestureExclusion()
            .testTag("chat_input_fullscreen")
            .semantics { contentDescription = label }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                interactionSource = source,
                indication = null,
                onClickLabel = label,
                onClick = onClick,
            )
            .padding(end = 3.dp),
    ) {
        Box(
            Modifier
                .size(width = 3.5.dp, height = barHeight)
                .clip(CircleShape)
                .background(barColor),
        )
    }
}

@Composable
private fun TextInputRow(
    state: ChatInputState,
    onInputFocusChanged: (Boolean) -> Unit,
    completionProviders: List<ChatCompletionProvider>,
    onSendMessage: () -> Unit,
    placeholderText: String?,
    readOnly: Boolean = false,
    onOpenFullScreen: (() -> Unit)? = null,
) {
    val settings = LocalSettings.current
    val filesManager: FilesManager = koinInject()
    var isEditingReasoning by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (state.isEditing()) {
            Surface(
                modifier = Modifier.padding(horizontal = 7.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(state.agyHistoryLabel ?: R.string.editing),
                        modifier = Modifier.weight(1f),
                    )
                    if (state.historyFields.size > 1) {
                        TextButton(enabled = state.historyIndex > 0, onClick = { state.historyIndex-- }) { Text("‹") }
                        Text("${state.historyIndex + 1}/${state.historyFields.size}")
                        TextButton(enabled = state.historyIndex < state.historyFields.lastIndex,
                            onClick = { state.historyIndex++ }) { Text("›") }
                    }
                    if (state.editingReasoning != null) {
                        TextButton(onClick = { isEditingReasoning = true }) {
                            Text(stringResource(R.string.chat_input_edit_reasoning))
                        }
                    }
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.cancel_edit),
                        modifier = Modifier.clickable(enabled = !state.savingHistoryEdit) { state.clearInput() }
                    )
                }
            }
        }

        var isFocused by remember { mutableStateOf(false) }
        var completionList by remember { mutableStateOf<ChatCompletionList?>(null) }
        val receiveContentListener = remember(
            state, settings.displaySetting.pasteLongTextAsFile, settings.displaySetting.pasteLongTextThreshold
        ) {
            ReceiveContentListener { transferableContent ->
                when {
                    state.agyHistoryEditor -> transferableContent
                    transferableContent.hasMediaType(MediaType.Image) -> {
                        transferableContent.consume { item ->
                            val uri = item.uri
                            if (uri != null) {
                                state.addImages(
                                    filesManager.createChatFilesByContents(
                                        listOf(uri)
                                    )
                                )
                            }
                            uri != null
                        }
                    }

                    settings.displaySetting.pasteLongTextAsFile && transferableContent.hasMediaType(MediaType.Text) -> {
                        transferableContent.consume { item ->
                            val text = item.text?.toString()
                            if (text != null && text.length > settings.displaySetting.pasteLongTextThreshold) {
                                val document = filesManager.createChatTextFile(text)
                                state.addFiles(listOf(document))
                                true
                            } else {
                                false
                            }
                        }
                    }

                    else -> transferableContent
                }
            }
        }

        LaunchedEffect(completionProviders, isFocused) {
            if (!isFocused || completionProviders.isEmpty()) {
                completionList = null
                return@LaunchedEffect
            }

            snapshotFlow {
                ChatCompletionContext(
                    text = state.textContent.text.toString(),
                    selection = state.textContent.selection,
                )
            }.collectLatest { context ->
                val lists = completionProviders.mapNotNull { provider ->
                    try {
                        provider.complete(context)
                            ?.takeIf { it.items.isNotEmpty() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                val primary = lists.firstOrNull()
                completionList = primary?.let { list ->
                    val mergedItems = lists
                        .filter { it.replacementRange == list.replacementRange }
                        .flatMap { it.items }
                        .distinctBy { it.label to it.insertText }
                        .sortedWith(
                            compareByDescending<ChatCompletionItem> { it.sortScore }
                                .thenBy { it.label.length }
                                .thenBy { it.label.lowercase() }
                        )
                        .take(list.displayLimit)
                    list.copy(items = mergedItems)
                }
            }
        }

        completionList?.takeIf { it.items.isNotEmpty() }?.let { list ->
            Box(Modifier.padding(horizontal = 7.dp)) {
                CompletionPopup(
                    completionList = list,
                    onItemClick = { item ->
                        state.applyCompletion(list.replacementRange, item)
                        completionList = null
                    },
                )
            }
        }

        ChatComposerField(
            state = state.textContent,
            readOnly = readOnly,
            placeholder = placeholderText ?: stringResource(R.string.chat_input_placeholder),
            modifier = Modifier
                .testTag("chat_input")
                .contentReceiver(receiveContentListener)
                .onFocusChanged {
                    isFocused = it.isFocused
                    onInputFocusChanged(it.isFocused)
                },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = if (settings.displaySetting.sendOnEnter) ImeAction.Send else ImeAction.Default
            ),
            onKeyboardAction = {
                if (settings.displaySetting.sendOnEnter && !state.isEmpty()) {
                    onSendMessage()
                }
            },
            onOpenFullScreen = onOpenFullScreen,
        )
        val reasoningState = state.editingReasoning
        if (isEditingReasoning && reasoningState != null) {
            FullScreenEditor(
                textState = reasoningState,
                placeholder = stringResource(R.string.chat_input_reasoning_placeholder),
            ) {
                isEditingReasoning = false
            }
        }
    }
}

@Composable
private fun CompletionPopup(
    completionList: ChatCompletionList,
    onItemClick: (ChatCompletionItem) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 280.dp),
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
        ) {
            items(
                items = completionList.items,
                key = { item -> "${item.label}:${item.insertText}" },
            ) { item ->
                Surface(
                    onClick = { onItemClick(item) },
                    modifier = Modifier.fillMaxWidth(),
                    color = Color.Transparent,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        item.icon?.let { icon ->
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            item.detail?.let { detail ->
                                Text(
                                    text = detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun ChatInputState.applyCompletion(
    replacementRange: TextRange,
    item: ChatCompletionItem,
) {
    val textLength = textContent.text.length
    val start = replacementRange.min.coerceIn(0, textLength)
    val end = replacementRange.max.coerceIn(start, textLength)
    textContent.edit {
        replace(start, end, item.insertText)
        selection = TextRange(start + item.insertText.length)
    }
}

@Composable
internal fun ComposerHeaderAction(
    modifier: Modifier,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClickLabel: String,
    onLongClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(
        if (pressed) .88f else 1f,
        animationSpec = tween(if (pressed) 85 else 150),
        label = "Composer key press",
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(ComposerHeaderButtonSize).clip(MaterialTheme.shapes.small)
            .combinedClickable(
                interactionSource = source,
                indication = androidx.compose.foundation.LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
                onLongClickLabel = onLongClickLabel,
                onLongClick = onLongClick,
            ),
    ) {
        Box(Modifier.graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
            alpha = if (enabled) 1f else .38f
        }) { content() }
    }
}

private enum class QuickMessagePopup { OPTIONS, LIBRARY, NEW }

@Composable
private fun QuickMessageButton(assistant: Assistant?, state: ChatInputState, enabled: Boolean) {
    val settings = LocalSettings.current
    val messages = remember(settings.quickMessages, assistant?.quickMessageIds) {
        assistant?.let { settings.getQuickMessagesOfAssistant(it) }.orEmpty()
    }
    var popup by rememberSaveable(state, assistant?.id, enabled) { mutableStateOf<QuickMessagePopup?>(null) }
    ComposerHeaderAction(
        modifier = Modifier.testTag("chat_quick_messages"),
        enabled = enabled,
        onClick = { popup = QuickMessagePopup.OPTIONS },
        onLongClickLabel = stringResource(R.string.quick_manage),
        onLongClick = { popup = QuickMessagePopup.LIBRARY },
    ) {
        GlyphIcon(Glyphs.QuickMessages, size = ComposerHeaderIconSize)
        DropdownMenu(
            expanded = popup == QuickMessagePopup.OPTIONS,
            onDismissRequest = { popup = null },
            modifier = Modifier.widthIn(min = 200.dp, max = 360.dp),
        ) {
            if (messages.isEmpty()) {
                val hasLibrary = settings.quickMessages.isNotEmpty()
                Text(
                    stringResource(if (hasLibrary) R.string.quick_none_available else R.string.quick_messages_page_empty_title),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.quick_new)) },
                    leadingIcon = { Icon(HugeIcons.Add01, null, Modifier.size(18.dp)) },
                    onClick = { popup = QuickMessagePopup.NEW },
                    modifier = Modifier.testTag("quick_menu_new"),
                )
                if (hasLibrary) DropdownMenuItem(
                    text = { Text(stringResource(R.string.quick_enable_existing)) },
                    leadingIcon = { Icon(HugeIcons.Tick01, null, Modifier.size(18.dp)) },
                    onClick = { popup = QuickMessagePopup.LIBRARY },
                    modifier = Modifier.testTag("quick_menu_enable"),
                )
            }
            messages.forEach { message ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.quick_append),
                            onClick = {
                                state.appendText(message.content)
                                popup = null
                            },
                            onLongClickLabel = stringResource(R.string.quick_replace),
                            onLongClick = {
                                state.setMessageText(message.content)
                                popup = null
                            },
                        )
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    Text(
                        message.title.ifBlank { stringResource(R.string.quick_messages_page_untitled) },
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        message.content,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
    if (assistant != null && (popup == QuickMessagePopup.LIBRARY || popup == QuickMessagePopup.NEW)) {
        QuickMessagesSheet(assistant, create = popup == QuickMessagePopup.NEW) { popup = null }
    }
}

@Composable
private fun FullScreenEditor(
    textState: TextFieldState,
    placeholder: String,
    onDone: () -> Unit,
) {
    BasicAlertDialog(
        onDismissRequest = {
            onDone()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding(),
            verticalArrangement = Arrangement.Bottom
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = 800.dp)
                    .fillMaxHeight(0.9f),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                border = amoledOutlineBorder(),
            ) {
                Column(
                    modifier = Modifier
                        .padding(8.dp)
                        .fillMaxSize(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    var readingOpen by remember(textState) { mutableStateOf(false) }
                    var readingViewport by remember(textState) { mutableStateOf(IntSize.Zero) }
                    if (readingOpen) ReadingPanel(
                        ReadingScene.WRITE, textState.readingSample(), viewport = readingViewport,
                    ) { readingOpen = false }
                    Row {
                        TextButton(modifier = Modifier.weight(1f, fill = false), onClick = { readingOpen = true }) {
                            Text(stringResource(R.string.reading_appearance))
                        }
                        TextButton(
                            onClick = {
                                onDone()
                            }) {
                            Text(stringResource(R.string.chat_page_save))
                        }
                    }
                    ReadingSurface(ReadingScene.WRITE, Modifier.fillMaxSize(), onViewport = { readingViewport = it }) {
                        val paper = LocalReadingColors.current
                        TextField(
                            state = textState,
                            outputTransformation = rememberReadingSelection(),
                            modifier = Modifier
                                .padding(bottom = 2.dp)
                                .fillMaxSize(),
                            shape = MaterialTheme.shapes.medium,
                            placeholder = {
                                Text(placeholder)
                            },
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                            ),
                            colors = TextFieldDefaults.colors(
                                cursorColor = paper?.caret ?: Color.Unspecified,
                                selectionColors = readingFieldSelectionColors(),
                                focusedPlaceholderColor = paper?.ink ?: Color.Unspecified,
                                unfocusedPlaceholderColor = paper?.ink ?: Color.Unspecified,
                                unfocusedIndicatorColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                            ),
                        )
                    }
                }
            }
        }
    }
}
