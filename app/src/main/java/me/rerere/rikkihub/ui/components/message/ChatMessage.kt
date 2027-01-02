package me.rerere.rikkihub.ui.components.message

import me.rerere.rikkihub.ui.pages.chat.ContextCollapsedStepsRow
import me.rerere.rikkihub.ui.pages.chat.ContextShortenedTag
import me.rerere.rikkihub.ui.pages.chat.PartDisplaySegment
import me.rerere.rikkihub.ui.pages.chat.expandedCollapsedOriginBorder
import me.rerere.rikkihub.ui.pages.chat.segmentMessageParts
import me.rerere.rikkihub.ui.pages.chat.visibleMessageText
import me.rerere.rikkihub.ui.pages.chat.RefineStatus
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.finish
import androidx.compose.ui.graphics.lerp
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.debounce
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.IMAGE_STAGE_PENDING
import me.rerere.ai.ui.IMAGE_STAGE_PREVIEW
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.ui.imageStage
import me.rerere.ai.ui.isTemporaryImagePreview
import me.rerere.ai.ui.stripMessageTitle
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkihub.ui.pages.chat.LocalChatWait
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.isSynchronousCompanionRequest
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.board.StewardLetters
import me.rerere.rikkihub.data.board.StewardRecord
import me.rerere.rikkihub.data.ai.qubagu.qubaguRecords
import me.rerere.rikkihub.data.ai.tavern.ActivationRecord
import me.rerere.rikkihub.data.ai.tavern.TavernRegexes
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.Screen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.data.projects.ProjectTurn
import org.koin.compose.koinInject
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.service.agyBodyParts
import me.rerere.rikkihub.ui.components.charts.ChartCard
import me.rerere.rikkihub.ui.pages.chat.LocalChatReadingPosition
import me.rerere.rikkihub.ui.pages.chat.rememberDeferWhileEnteringDrag
import me.rerere.rikkihub.ui.components.richtext.LocalFindHighlight
import me.rerere.rikkihub.ui.components.richtext.ChatMessageBody
import me.rerere.rikkihub.ui.components.richtext.LocalBodyMarks
import me.rerere.rikkihub.ui.components.richtext.LocalMessageTextLayout
import me.rerere.rikkihub.ui.components.richtext.LocalSelectionActions
import me.rerere.rikkihub.ui.components.richtext.LocalTextPath
import me.rerere.rikkihub.ui.components.richtext.MessageSelectionContainer
import me.rerere.rikkihub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkihub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkihub.ui.components.webview.WebViewContentCache
import me.rerere.rikkihub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkihub.ui.components.ui.ChainOfThought
import me.rerere.rikkihub.ui.components.ui.Favicon
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.modifier.shimmer
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.theme.LocalChatFontFamily
import me.rerere.rikkihub.ui.theme.rememberChatFontFamily
import me.rerere.rikkihub.ui.theme.extendColors
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.openUrl
import me.rerere.rikkihub.utils.urlDecode
import me.rerere.rikkihub.utils.writeClipboardText
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.components.richtext.MessageTextTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import me.rerere.rikkihub.ui.theme.ReadingColors
import me.rerere.rikkihub.ui.pages.chat.canReadOn
import me.rerere.rikkihub.ui.pages.chat.compositeBound

private val BASE64_IMAGE_PLACEHOLDER_REGEX = Regex("^data:image/[^;]*;base64,\\s*$")

internal val LocalIsCliSession = compositionLocalOf { false }

private fun ReadingColors.bubbleGradient(top: Color, bottom: Color): Pair<Color, Color> {
    if (!guard || bottom.alpha == 0f) return top to bottom
    val underneath = if (dark) maxRgb else minRgb
    fun extreme(a: Float, b: Float) = if (dark) maxOf(a, b) else minOf(a, b)
    fun passes(a: Color, b: Color): Boolean {
        val edge = Color(extreme(a.red, b.red), extreme(a.green, b.green), extreme(a.blue, b.blue), bottom.alpha)
        return canReadOn(edge.compositeBound(underneath, upper = dark))
    }
    if (passes(top, bottom)) return top to bottom

    // Keep opacity, text and markers intact. Even pure white ink may have no headroom left.
    val base = bg.copy(alpha = bottom.alpha)
    if (!passes(base, base)) {
        // Different pixels can supply the channel extrema. A monotone tint still improves every pixel.
        val safe = (if (dark) Color.Black else Color.White).copy(alpha = bottom.alpha)
        return safe to safe
    }
    var low = 0f
    var high = 1f
    var best = base to base
    repeat(10) {
        val weight = (low + high) / 2
        val a = lerp(base, top, weight)
        val b = lerp(base, bottom, weight)
        if (passes(a, b)) {
            best = a to b
            low = weight
        } else high = weight
    }
    if (best.second == base) {
        val shade = if (dark) Color.Black else Color.White
        val a = lerp(bg, shade, .07f).copy(alpha = bottom.alpha)
        val b = lerp(bg, shade, .12f).copy(alpha = bottom.alpha)
        if (passes(a, b)) return a to b
    }
    return best
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatMessage(
    node: MessageNode,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    model: Model? = null,
    assistant: Assistant? = null,
    lastMessage: Boolean = false,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onQuote: ((String, UIMessage?) -> Boolean)? = null,
    onDelete: () -> Unit,
    onUpdate: (MessageNode) -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((target: PendingToolRef, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((target: PendingToolRef, answer: String) -> Unit)? = null,
    onPreviewWorkspaceFile: ((String) -> Unit)? = null,
    onPreviewWorkspaceRequest: ((WorkspacePreviewRequest) -> Unit)? = null,
    workspaceId: String? = assistant?.workspaceId?.toString(),
    boundWorkspaceIds: List<String> = listOfNotNull(workspaceId),
    onOpenContextBreakdown: (() -> Unit)? = null,
    onInsertDraft: ((String) -> Boolean)? = null,
    onEditUserMessage: ((UIMessage) -> Unit)? = null,
    onOpenWorkTask: ((me.rerere.rikkihub.data.board.WorkTask) -> Unit)? = null,
    turnNodes: List<MessageNode> = emptyList(),
    workspaceCwd: String? = null,
    workspaceCwdScoped: Boolean = false,
    isCliSession: Boolean = LocalIsCliSession.current,
    conversationId: kotlin.uuid.Uuid? = null,
    attachedSend: me.rerere.rikkihub.service.AttachedSendState? = null,
    onContinueAttachedSend: (() -> Unit)? = null,
    onCancelAttachedSend: (() -> Unit)? = null,
    onReconnectHistory: (() -> Unit)? = null,
    workspaceConnected: Boolean = false,
    partMarks: List<me.rerere.rikkihub.data.freehand.ContextDisplay.Part>? = null,
    expandedOriginalParts: Set<Int> = emptySet(),
    onToggleOriginalPart: ((Int) -> Unit)? = null,
    expandedCollapsedRuns: Set<Int> = emptySet(),
    onToggleCollapsedRun: ((Int) -> Unit)? = null,
) {
    val message = node.currentMessage
    if (message.isNoticeOnly()) {
        return
    }
    if (message.isContextCheckpoint) {
        ChatMessageContextCheckpoint(
            message = message,
            onEdit = onEdit,
            onDelete = onDelete,
            modifier = modifier,
        )
        return
    }
    val settings = LocalSettings.current.displaySetting
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle = LocalTextStyle.current.copy(
        fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
        lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
        fontFamily = chatFontFamily
    )
    var menuActions by remember { mutableStateOf<Pair<() -> Unit, () -> Unit>?>(null) }
    var savingDocument by remember(message.id) { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    var showActivations by remember { mutableStateOf(false) }
    val activations = remember(message.parts) { ActivationRecord.of(message) }
    val qubaguActions = LocalQubaguActions.current
    val qubaguRecords = remember(message.parts) { message.qubaguRecords() }
    var showQubagu by remember { mutableStateOf(false) }
    val diceResults = remember(message.parts, message.role) { DiceRecord.of(message) }
    val diceActions = LocalDiceActions.current
    var showDice by remember { mutableStateOf(false) }
    val projectTurn = remember(message) { ProjectTurn.of(message) }
    val stewardLetters = remember(message.parts, message.role) { StewardRecord.of(message)?.letters.orEmpty() }
    var showTitleEditor by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val hasCliStatus = remember(message.role, message.cliHistoryStatus, message.cliInput, message.cliNotices, message.stopped) {
        hasCliDeliveryStatus(message)
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (projectTurn == null && (!message.parts.isEmptyUIMessage() || message.stopReason != null || message.cliHistoryStatus != null || hasCliStatus)) {
            CompositionLocalProvider(LocalContentColor provides (LocalReadingColors.current?.ink ?: LocalContentColor.current)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    ChatMessageAssistantAvatar(
                        message = message,
                        model = model,
                        assistant = assistant,
                        loading = loading,
                        modifier = Modifier.weight(1f)
                    )
                    ChatMessageUserAvatar(
                        message = message,
                        avatar = settings.userAvatar,
                        nickname = settings.userNickname,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
        ProvideTextStyle(textStyle) {
            if (projectTurn != null) {
                ProjectTurnCard(projectTurn, message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text })
            } else MessagePartsBlock(
                assistant = assistant,
                role = message.role,
                parts = message.parts,
                annotations = message.annotations,
                loading = loading,
                model = model,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onUserMessageClick = if (message.role == MessageRole.USER) onEdit else null,
                isCliSession = isCliSession,
                workspaceCwd = workspaceCwd,
                conversationId = conversationId,
                onInsertDraft = onInsertDraft,
                messageId = message.id,
                partMarks = partMarks,
                expandedOriginalParts = expandedOriginalParts,
                onToggleOriginalPart = onToggleOriginalPart,
                expandedCollapsedRuns = expandedCollapsedRuns,
                onToggleCollapsedRun = onToggleCollapsedRun,
            )

            message.translation?.let { translation ->
                CollapsibleTranslationText(
                    content = translation,
                    onClickCitation = {}
                )
            }
        }

        val matchingAttached = attachedSend?.takeIf { !loading && message.role == MessageRole.USER && it.messageId == message.id }
        val waiting = LocalChatWait.current?.takeIf {
            it.state.messageId == message.id && message.role == MessageRole.USER &&
                it.state.reason != "write" && it.state.reason != "approval" && matchingAttached?.holdReason == null
        }
        if (waiting != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(waiting.label), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f, fill = false))
                waiting.cancel?.let { cancel ->
                    TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) }
                }
            }
        } else if (matchingAttached != null) {
            Column(
                modifier = Modifier.padding(top = 2.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                FlowRow(
                    itemVerticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                ) {
                    Text(
                        text = stringResource(
                            if (matchingAttached.holdReason == "WAITING_SOURCE") R.string.workspace_history_wait
                            else R.string.agy_attached_send_unsent,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (matchingAttached.canContinueWithConfirm && matchingAttached.holdReason != "WAITING_SOURCE" &&
                        onContinueAttachedSend != null
                    ) {
                        TextButton(
                            onClick = onContinueAttachedSend,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 28.dp).testTag("attached_send_continue"),
                        ) {
                            Text(
                                text = stringResource(when (matchingAttached.holdReason) {
                                    "WORKSPACE_CHANGED", "IMPORTED" -> R.string.workspace_review_target
                                    "HISTORY_CHOICE" -> R.string.workspace_history_choose
                                    else -> R.string.agy_attached_send_continue
                                }),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                    if (onCancelAttachedSend != null) {
                        TextButton(
                            onClick = onCancelAttachedSend,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.heightIn(min = 28.dp).testTag("attached_send_cancel"),
                        ) {
                            Text(
                                text = stringResource(R.string.agy_attached_send_cancel),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
                val detail = if (matchingAttached.holdReason == "HISTORY_CHOICE") {
                    stringResource(R.string.workspace_history_missing)
                } else matchingAttached.reason
                detail?.let { reason ->
                    Text(
                        text = reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else if (!loading && message.role == MessageRole.USER && message.cliHistoryStatus == "cancelled") {
            Text(
                text = stringResource(R.string.agy_attached_send_cancelled),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        if (!loading && (message.role == MessageRole.ASSISTANT || hasCliStatus)) {
            if (hasCliStatus || workspaceConnected) {
                CliDeliveryStatusSection(
                    message = message,
                    turnNodes = turnNodes,
                    conversationId = conversationId,
                    onInsertDraft = onInsertDraft,
                    onQuote = onQuote,
                    onEditUserMessage = onEditUserMessage,
                    onOpenContextBreakdown = onOpenContextBreakdown,
                    onOpenWorkTask = onOpenWorkTask,
                    onReconnectHistory = onReconnectHistory,
                    workspaceConnected = workspaceConnected,
                )
            }
            message.stopReason?.takeUnless {
                it == MessageStopReason.INCOMPLETE && (message.cliHistoryStatus == "uncertain" || message.stopped != null ||
                    message.cliNotices.any { notice -> notice.kind == "budget_error" || notice.kind == "no_answer_request" })
            }?.let { stopReason ->
                MessageStopReasonNotice(stopReason = stopReason)
            }
        }

        if (!diceResults.isNullOrEmpty()) {
            DiceBar(results = diceResults, onClick = { showDice = true })
        }

        if (stewardLetters.isNotEmpty()) {
            StewardLettersBadge(letters = stewardLetters)
        }

        qubaguActions?.progress?.takeIf { it.messageId == message.id }?.let {
            RefineStatus(it, qubaguActions.skip) { qubaguActions.refine(message) }
        }
        if (qubaguActions != null && qubaguRecords.isNotEmpty() && !loading) {
            QubaguBar(records = qubaguRecords, onClick = { showQubagu = true })
        }

        val showActions = !loading && (
            lastMessage || message.parts.isEmptyUIMessage().not() || message.stopReason != null || message.cliHistoryStatus != null || hasCliStatus
        )

        AnimatedVisibility(
            visible = showActions,
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut()
        ) {
            Column(
                modifier = Modifier.animateContentSize()
            ) {
                ChatMessageActionButtons(
                    message = message,
                    onRegenerate = onRegenerate,
                    node = node,
                    onUpdate = onUpdate,
                    onOpenActionSheet = {
                        menuActions = onFork to onDelete
                    },
                    onTranslate = onTranslate,
                    onClearTranslation = onClearTranslation,
                    onCopyText = if (partMarks != null) ({
                        context.writeClipboardText(
                            visibleMessageText(
                                message = message,
                                partMarks = partMarks,
                                expandedOriginalParts = expandedOriginalParts,
                                expandedCollapsedRuns = expandedCollapsedRuns,
                            )
                        )
                        Unit
                    }) else null,
                )
            }
        }

        EditedFilesList(
            parts = message.parts,
            assistant = assistant,
            onPreviewFile = onPreviewWorkspaceFile,
            onPreviewFileRequest = onPreviewWorkspaceRequest,
            workspaceId = workspaceId,
            boundWorkspaceIds = boundWorkspaceIds,
            workspaceCwd = workspaceCwd,
            workspaceCwdScoped = workspaceCwdScoped,
        )

        ProvideTextStyle(textStyle) {
            ChatMessageNerdLine(
                message = message,
                loading = loading,
                color = LocalReadingColors.current?.ink ?: colorScheme.onSurfaceVariant.copy(alpha = .88f),
                onOpenContextBreakdown = onOpenContextBreakdown,
            )
        }

    }
    if (savingDocument && conversationId != null) {
        me.rerere.rikkihub.ui.pages.chat.SaveWorkDialog(
            conversationId.toString(),
            remember(message) { message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text } },
        ) { savingDocument = false }
    }
    val tablet = me.rerere.rikkihub.ui.context.LocalTablet.current
    val writable = tablet?.editor != null && tablet.activeChatId == conversationId &&
        message.role == MessageRole.ASSISTANT && !loading
    var selectingReply by remember(message.id, writable) { mutableStateOf(false) }
    if (selectingReply && tablet != null) ReplySelection(tablet, message, assistant) { selectingReply = false }
    val scope = rememberCoroutineScope()
    menuActions?.let { (capturedFork, capturedDelete) ->
        val runtime = koinInject<TavernRuntime>()
        val depth = LocalMessageDepthFromEnd.current
        val character = LocalActiveCharacter.current
        val currentSettings = LocalSettings.current
        val toaster = LocalToaster.current
        ChatMessageActionsSheet(
            onQuote = if (onQuote != null && !loading) ({
                scope.launch {
                    val scripts = TavernRegexes(runtime)
                    val text = message.parts.filterIsInstance<UIMessagePart.Text>().map { part ->
                        scripts.display(message.displayTextOf(part), message.role, depth, currentSettings, assistant, character = character)
                    }.filter { it.isNotBlank() }.joinToString("\n\n")
                    if (text.isBlank()) toaster.show(context.getString(R.string.no_text_content_to_copy))
                    else onQuote(text, message.takeIf { it.stopped != null && it.agyBodyParts().joinToString("") == text })
                }
            }) else null,
            onWriteSelection = if (writable) ({ selectingReply = true }) else null,
            onSaveDocument = if (!loading && conversationId != null) ({ savingDocument = true }) else null,
            message = message,
            onOpenContextRecords = onOpenContextBreakdown,
            onEdit = onEdit,
            onDelete = capturedDelete,
            onShare = onShare,
            onFork = capturedFork,
            model = model,
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            activationCount = activations?.total ?: 0,
            onShowActivations = { showActivations = true },
            onQubagu = qubaguActions?.takeIf { message.role == MessageRole.ASSISTANT }?.let { actions ->
                {
                    if (qubaguRecords.isEmpty()) actions.scan(message)
                    showQubagu = true
                }
            },
            onWebViewPreview = {
                val textContent = message.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { message.displayTextOf(it) }
                    .trim()
                if (textContent.isNotBlank()) {
                    val htmlContent = buildMarkdownPreviewHtml(
                        context = context,
                        markdown = textContent,
                        colorScheme = colorScheme
                    )
                    val contentId = WebViewContentCache.store(context.cacheDir, htmlContent)
                    navController.navigate(Screen.WebView(contentId = contentId))
                }
            },
            onEditTitle = if (message.role == MessageRole.ASSISTANT) {
                { showTitleEditor = true }
            } else null,
            onDismissRequest = {
                menuActions = null
            }
        )
    }

    if (showTitleEditor) {
        MessageTitleEditDialog(
            initial = message.title.orEmpty(),
            onDismiss = { showTitleEditor = false },
            onSave = { title ->
                showTitleEditor = false
                // 只改字段，不回改原文：原文要原样发回历史，改了会破坏提示词缓存前缀
                onUpdate(node.copy(messages = node.messages.map {
                    if (it.id == message.id) it.copy(title = title.trim().ifEmpty { null }) else it
                }))
            },
        )
    }

    if (showQubagu && qubaguActions != null) {
        QubaguSheet(message = message, records = qubaguRecords, actions = qubaguActions, onDismiss = { showQubagu = false })
    }

    if (showDice && diceResults != null) {
        val reroll = diceActions?.takeIf { it.latestUserMessageId == message.id }
        DiceResultSheet(
            results = diceResults,
            onReroll = reroll?.let { actions -> { showDice = false; actions.reroll(message.id) } },
            onDismiss = { showDice = false },
        )
    }

    if (showActivations && activations != null) {
        WorldInfoActivationSheet(summary = activations, onDismiss = { showActivations = false })
    }

    if (showSelectCopySheet) {
        val visibleOverride = partMarks?.let { marks ->
            val current = visibleMessageText(
                message = message,
                partMarks = marks,
                expandedOriginalParts = expandedOriginalParts,
                expandedCollapsedRuns = expandedCollapsedRuns,
            )
            current.takeIf { it != message.toText() }
        }
        val viewingShortenedText = partMarks != null && message.parts.indices.any { idx ->
            partMarks.getOrNull(idx)?.kind == me.rerere.rikkihub.data.freehand.ContextDisplay.Kind.TEXT &&
                idx !in expandedOriginalParts
        }
        ChatMessageCopySheet(
            message = message,
            displayTextOverride = visibleOverride,
            allowAnnotate = !viewingShortenedText,
            onQuote = onQuote?.let { quote ->
                { text ->
                    val source = message.takeIf {
                        it.stopped != null && it.parts.count { part -> part is UIMessagePart.Text } == 1 &&
                            it.agyBodyParts().singleOrNull() == text
                    }
                    quote(text, source)
                }
            },
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }
}

@Composable
private fun MessageTitleEditDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var title by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_message_edit_title)) },
        text = {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it.replace('\n', ' ') },
                singleLine = true,
                placeholder = { Text(stringResource(R.string.chat_message_title_placeholder)) },
            )
        },
        confirmButton = { TextButton(onClick = { onSave(title) }) { Text(stringResource(R.string.chat_page_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.chat_page_cancel)) } },
    )
}

private const val COLLAPSED_USER_TEXT_LINES = 9

/** 长的用户消息：只显示前几行、底部渐隐，下面一个展开 / 收起按钮；内容其实没超出时不显示按钮。 */
@Composable
private fun CollapsibleUserText(content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var overflowing by remember { mutableStateOf(true) }
    val reading = LocalChatReadingPosition.current
    // 会话内查找跳到这条消息时自动展开，免得命中藏在折叠的部分里
    val revealForFind = LocalFindHighlight.current?.current == true
    LaunchedEffect(revealForFind) { if (revealForFind) expanded = true }
    val style = LocalTextStyle.current
    val lineHeight = if (style.lineHeight.isSpecified) style.lineHeight else style.fontSize * 1.45f
    val bodyLineHeight = lineHeight * LocalSettings.current.displaySetting.chatLineHeightRatio
    val maxHeightPx = with(LocalDensity.current) { (bodyLineHeight * COLLAPSED_USER_TEXT_LINES).roundToPx() }
    val suppressSizeAnim = rememberDeferWhileEnteringDrag(reading, reading)
    Column {
        Box(
            modifier = (if (suppressSizeAnim) Modifier else Modifier.animateContentSize())
                .clipToBounds()
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
                    val overflow = placeable.height > maxHeightPx
                    if (overflow != overflowing) overflowing = overflow
                    val height = if (expanded || !overflow) placeable.height else maxHeightPx
                    layout(placeable.width, height) { placeable.place(0, 0) }
                }
                .then(
                    if (!expanded && overflowing) {
                        Modifier
                            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                            .drawWithContent {
                                drawContent()
                                drawRect(
                                    brush = Brush.verticalGradient(0.72f to Color.Black, 1f to Color.Transparent),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                    } else Modifier
                ),
        ) {
            val layout = LocalMessageTextLayout.current.takeIf { expanded || !overflowing }
            CompositionLocalProvider(LocalMessageTextLayout provides layout, content = content)
        }
        if (overflowing || expanded) {
            Text(
                text = stringResource(if (expanded) R.string.chat_message_collapse_long_text else R.string.chat_message_expand_long_text),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        reading?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = false)
                        expanded = !expanded
                    }
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun ProjectTurnCard(turn: ProjectTurn, text: String) {
    val nav = LocalNavController.current
    val state by koinInject<ProjectStore>().state.collectAsStateWithLifecycle()
    val task = state.tasks.firstOrNull { it.id == turn.taskId }
    var raw by rememberSaveable(turn) { mutableStateOf(false) }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlyphIcon(Glyphs.Work, null)
                val label = if (turn.posts.isEmpty()) R.string.hub_start_card else R.string.hub_board_card
                Text(
                    listOf(stringResource(label), turn.taskName).filter { it.isNotBlank() }.joinToString(" · "),
                    modifier = Modifier.weight(1f).clickable(enabled = task != null) {
                        nav.navigate(Screen.Work("projects", target = "task", id = turn.taskId))
                    },
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                )
                TextButton(onClick = { raw = !raw }) {
                    Text(stringResource(if (raw) R.string.code_block_collapse else R.string.hub_original_content))
                }
            }
            if (turn.posts.isEmpty() && !raw) {
                Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            for (post in turn.posts) {
                val current = state.posts.find { it.id == post.id && it.taskId == turn.taskId }
                val handled = current?.active == false && state.processed(turn.taskId).any { it.post.id == post.id }
                val available = current?.active == true || handled
                val status = when {
                    handled -> stringResource(R.string.work_processed)
                    current == null || !current.active -> stringResource(R.string.wp_unavailable)
                    current.revision != post.revision -> stringResource(R.string.hub_later_edit)
                    else -> null
                }
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = available) {
                        nav.navigate(Screen.Work("projects", target = "post", id = post.id))
                    }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val sender = post.author.ifBlank { stringResource(R.string.wp_user) }
                    Text(listOfNotNull(post.number.ifBlank { null }, post.title, sender, status).joinToString(" · "), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    if (available) GlyphIcon(Glyphs.Forward, null, size = 16.dp)
                }
            }
            if (raw) SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun StewardLettersBadge(letters: List<StewardLetters.Letter>) {
    var expanded by remember(letters) { mutableStateOf(false) }
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Surface(
            onClick = { expanded = !expanded },
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.testTag("steward_mail_badge"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (letters.size == 1) {
                        stringResource(R.string.board_steward_mail_badge)
                    } else {
                        stringResource(R.string.board_steward_mail_badge_count, letters.size)
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().testTag("steward_mail_expanded"),
            ) {
                SelectionContainer {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        letters.forEach { letter ->
                            Text(
                                text = letter.text.trim(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

// 思考链折叠时默认保留的尾部步骤数
private const val COLLAPSED_VISIBLE_STEPS = 2

@OptIn(FlowPreview::class)
@Composable
internal fun MessagePartsBlock(
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
    onToolApproval: ((target: PendingToolRef, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((target: PendingToolRef, answer: String) -> Unit)? = null,
    onUserMessageClick: (() -> Unit)? = null,
    isCliSession: Boolean = LocalIsCliSession.current,
    conversationId: kotlin.uuid.Uuid? = null,
    messageId: kotlin.uuid.Uuid? = null,
    workspaceCwd: String? = null,
    onInsertDraft: ((String) -> Boolean)? = null,
    partMarks: List<me.rerere.rikkihub.data.freehand.ContextDisplay.Part>? = null,
    expandedOriginalParts: Set<Int> = emptySet(),
    onToggleOriginalPart: ((Int) -> Unit)? = null,
    expandedCollapsedRuns: Set<Int> = emptySet(),
    onToggleCollapsedRun: ((Int) -> Unit)? = null,
) {
    val context = LocalContext.current
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(parts)

    val handleClickCitation: (String) -> Unit = remember {
        handler@{ citationId ->
            partsState.forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val items =
                        runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject["items"]?.jsonArray }.getOrNull()
                            ?: return@forEach
                    items.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(loading, settings.displaySetting) {
        if (!loading) return@LaunchedEffect
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                if (parts.isNotEmpty() && settings.displaySetting.enableMessageGenerationHapticEffect) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    if (partMarks == null) {
        val groupedParts = remember(parts) { parts.groupMessageParts() }
        RenderMessagePartBlocks(
            groupedParts = groupedParts,
            assistant = assistant,
            role = role,
            model = model,
            loading = loading,
            handleClickCitation = handleClickCitation,
            onToolApproval = onToolApproval,
            onToolAnswer = onToolAnswer,
            onUserMessageClick = onUserMessageClick,
            isCliSession = isCliSession,
            conversationId = conversationId,
            messageId = messageId,
            workspaceCwd = workspaceCwd,
            onInsertDraft = onInsertDraft,
            expandedOriginalParts = emptySet(),
            onToggleOriginalPart = null,
        )
    } else {
        val segments = remember(parts, partMarks) {
            segmentMessageParts(parts, partMarks)
        }
        val lineColor = LocalReadingColors.current?.ink?.copy(alpha = 0.25f) ?: MaterialTheme.colorScheme.outlineVariant
        segments.fastForEachIndexed { segmentIndex, segment ->
            when (segment) {
                is PartDisplaySegment.Collapsed -> {
                    val runKey = segment.firstPartIndex
                    key("collapsed_part_run_$runKey") {
                        val expanded = runKey in expandedCollapsedRuns
                        ContextCollapsedStepsRow(
                            stepCount = segment.stepCount,
                            expanded = expanded,
                            onToggle = { onToggleCollapsedRun?.invoke(runKey) },
                        )
                        if (expanded) {
                            val collapsedBlocks = remember(segment.entries) {
                                groupVisiblePartEntries(segment.entries, ignoreMarks = true)
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .expandedCollapsedOriginBorder(lineColor),
                                horizontalAlignment = if (role == MessageRole.USER) Alignment.End else Alignment.Start,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                RenderMessagePartBlocks(
                                    groupedParts = collapsedBlocks,
                                    assistant = assistant,
                                    role = role,
                                    model = model,
                                    loading = loading,
                                    handleClickCitation = handleClickCitation,
                                    onToolApproval = onToolApproval,
                                    onToolAnswer = onToolAnswer,
                                    onUserMessageClick = onUserMessageClick,
                                    isCliSession = isCliSession,
                                    conversationId = conversationId,
                                    messageId = messageId,
                                    workspaceCwd = workspaceCwd,
                                    onInsertDraft = onInsertDraft,
                                    expandedOriginalParts = emptySet(),
                                    onToggleOriginalPart = null,
                                )
                            }
                        }
                    }
                }

                is PartDisplaySegment.Visible -> {
                    key("visible_part_seg_${segmentIndex}_${segment.entries.firstOrNull()?.partIndex ?: -1}") {
                        val visibleBlocks = remember(segment.entries) {
                            groupVisiblePartEntries(segment.entries, ignoreMarks = false)
                        }
                        RenderMessagePartBlocks(
                            groupedParts = visibleBlocks,
                            assistant = assistant,
                            role = role,
                            model = model,
                            loading = loading,
                            handleClickCitation = handleClickCitation,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onUserMessageClick = onUserMessageClick,
                            isCliSession = isCliSession,
                            conversationId = conversationId,
                            messageId = messageId,
                            workspaceCwd = workspaceCwd,
                            onInsertDraft = onInsertDraft,
                            expandedOriginalParts = expandedOriginalParts,
                            onToggleOriginalPart = onToggleOriginalPart,
                        )
                    }
                }
            }
        }
    }

    // Annotations (always rendered at the end)
    if (annotations.isNotEmpty()) {
        Column(
            modifier = if (!loading) Modifier.animateContentSize() else Modifier,
        ) {
            var expand by remember { mutableStateOf(false) }
            if (expand) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = LocalReadingColors.current?.link ?: MaterialTheme.extendColors.gray8.copy(alpha = 0.65f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .drawWithContent {
                                drawContent()
                                drawRoundRect(
                                    color = contentColor.copy(alpha = 0.2f),
                                    size = Size(width = 10f, height = size.height),
                                )
                            }
                            .padding(start = 16.dp)
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        annotations.fastForEachIndexed { index, annotation ->
                            when (annotation) {
                                is UIMessageAnnotation.UrlCitation -> {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                        Text(
                                            text = buildAnnotatedString {
                                                append("${index + 1}. ")
                                                withLink(LinkAnnotation.Url(annotation.url)) {
                                                    append(annotation.title.urlDecode())
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = {
                    expand = !expand
                }
            ) {
                Text(stringResource(R.string.citations_count, annotations.size),
                    color = LocalReadingColors.current?.link ?: Color.Unspecified)
            }
        }
    }
}

@Composable
private fun RenderMessagePartBlocks(
    groupedParts: List<MessagePartBlock>,
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    loading: Boolean,
    handleClickCitation: (String) -> Unit,
    onToolApproval: ((target: PendingToolRef, approved: Boolean, reason: String) -> Unit)?,
    onToolAnswer: ((target: PendingToolRef, answer: String) -> Unit)?,
    onUserMessageClick: (() -> Unit)?,
    isCliSession: Boolean,
    conversationId: kotlin.uuid.Uuid?,
    messageId: kotlin.uuid.Uuid?,
    workspaceCwd: String?,
    onInsertDraft: ((String) -> Boolean)?,
    expandedOriginalParts: Set<Int>,
    onToggleOriginalPart: ((Int) -> Unit)?,
) {
    val context = LocalContext.current
    val settings = LocalSettings.current
    groupedParts.fastForEachIndexed { blockIndex, block ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                if (block.steps.isNotEmpty()) {
                    val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
                    // 等待审批的工具不能折叠起来，否则用户看不到审批按钮，这一轮会一直卡在等待审批
                    val firstPendingIndex = block.steps.indexOfFirst {
                        it is ThinkingStep.ToolStep && (it.tool.isPending ||
                            loading && conversationId != null && it.tool.isSynchronousCompanionRequest())
                    }
                    val pendingStepCount = if (firstPendingIndex == -1) 0 else block.steps.size - firstPendingIndex
                    val chainOfThoughtStyle = settings.displaySetting.chainOfThoughtStyle
                    // 只有一个步骤时摘要和步骤本身说的是同一件事，直接显示步骤，省得点两次
                    val isSingleStep = block.steps.size == 1
                    val collapsedVisibleCount = when (chainOfThoughtStyle) {
                        ChainOfThoughtStyle.CARD -> maxOf(COLLAPSED_VISIBLE_STEPS, pendingStepCount)
                        ChainOfThoughtStyle.TEXT -> if (isSingleStep) 1 else pendingStepCount
                    }
                    val isLastBlock = blockIndex == groupedParts.lastIndex
                    val lastStep = block.steps.lastOrNull()
                    ChainOfThought(
                        modifier = Modifier.animateContentSize(),
                        steps = block.steps,
                        collapsedVisibleCount = collapsedVisibleCount,
                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                        style = chainOfThoughtStyle,
                        collapsedSummary = if (isSingleStep) {
                            null
                        } else {
                            {
                                ThinkingStepsSummary(
                                    steps = block.steps,
                                    loading = loading,
                                    assistant = assistant,
                                    workspaceCwd = workspaceCwd,
                                )
                            }
                        },
                        cardColors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = settings.displaySetting.bubbleOpacity),
                        ),
                    ) { step ->
                        when (step) {
                            is ThinkingStep.ReasoningStep -> {
                                val stepKey = if (step.partIndex >= 0) {
                                    "reasoning:${step.partIndex}"
                                } else {
                                    "reasoning:${blockIndex}_${step.reasoning.createdAt}"
                                }
                                key(stepKey) {
                                    val reasoningOwner = remember(conversationId, messageId, stepKey) {
                                        Triple(conversationId, messageId, stepKey)
                                    }
                                    ChatMessageReasoningStep(
                                        reasoning = step.reasoning,
                                        model = model,
                                        assistant = assistant,
                                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                        isCliSession = isCliSession,
                                        parentLoading = loading,
                                        segments = step.segments,
                                        isCompactSummaryList = step.isCompactSummaryList,
                                        keepPreviewWhileTrailing = loading && isLastBlock && step === lastStep,
                                        owner = reasoningOwner,
                                    )
                                }
                            }

                            is ThinkingStep.ToolStep -> {
                                key(messageId, step.partIndex, step.tool.toolCallId, step.tool.toolName) {
                                    val target = messageId?.let { PendingToolRef(it, step.partIndex, step.tool) }
                                    ChatMessageToolStep(
                                        messageId = messageId,
                                        partIndex = step.partIndex,
                                        onInsertDraft = onInsertDraft,
                                        tool = step.tool,
                                        loading = loading && !step.tool.isExecuted,
                                        onToolApproval = if (target != null && onToolApproval != null) {
                                            { approved, reason -> onToolApproval(target, approved, reason) }
                                        } else null,
                                        onToolAnswer = if (target != null && onToolAnswer != null) {
                                            { answer -> onToolAnswer(target, answer) }
                                        } else null,
                                        workspaceCwd = workspaceCwd,
                                        memoryId = assistant?.memoryId,
                                        conversationId = conversationId,
                                        outputOverride = step.outputOverride,
                                    )
                                }
                            }

                            is ThinkingStep.ServerToolStep -> {
                                key(step.tool.toolCallId.ifBlank { "${blockIndex}_${step.tool.toolName}" }) {
                                    ChatMessageServerToolStep(
                                        tool = step.tool,
                                        loading = loading,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            is MessagePartBlock.ChartBlock -> key(block.index) {
                ChartCard(spec = block.spec)
            }

            is MessagePartBlock.ContentBlock -> key(block.index) {
                when (val part = block.part) {
                    is UIMessagePart.Text -> {
                        val hasShortened = block.shortenedText != null
                        val showingOriginal = !hasShortened || block.index in expandedOriginalParts
                        val showingShortened = hasShortened && !showingOriginal
                        val rawText = if (showingShortened) block.shortenedText.orEmpty() else part.text
                        val text = if (role == MessageRole.ASSISTANT) {
                            rawText.stripMessageTitle(streaming = loading && !showingShortened)
                        } else {
                            rawText
                        }
                        val textOwner = remember(conversationId, messageId, block.index, showingShortened) {
                            Triple(conversationId, messageId, if (showingShortened) -1 - block.index else block.index)
                        }
                        val displayResult = rememberRegexedDisplay(
                            text = text,
                            role = if (role == MessageRole.USER) MessageRole.USER else MessageRole.ASSISTANT,
                            settings = settings,
                            assistant = assistant,
                            streaming = loading && !showingShortened && role == MessageRole.ASSISTANT,
                            owner = textOwner,
                        )
                        val displayText = displayResult.text
                        val textSettled = (!loading || showingShortened) && displayResult.settled
                        val face = LocalFinishes.current
                        val paper = LocalReadingColors.current
                        val opacity = settings.displaySetting.bubbleOpacity
                        val user = role == MessageRole.USER
                        val accent = when {
                            !user && !settings.displaySetting.showAssistantBubble -> Color.Transparent
                            !user -> if (paper == null) MaterialTheme.colorScheme.surfaceContainerHigh else lerp(paper.bg, paper.ink, .09f)
                            paper != null -> lerp(paper.bg, paper.link, .17f)
                            else -> lerp(face.paper, MaterialTheme.colorScheme.secondary, if (LocalDarkMode.current) .27f else .17f)
                        }
                        val top = if (!user || face.light.alpha == 0f) accent else lerp(accent, paper?.bg ?: face.paper, .48f)
                        val (bubbleTop, bubbleBottom) = remember(paper, top, accent, opacity) {
                            val start = top.copy(alpha = top.alpha * opacity)
                            val end = accent.copy(alpha = accent.alpha * opacity)
                            paper?.bubbleGradient(start, end) ?: (start to end)
                        }
                        val views = if (!showingShortened && textSettled && role == MessageRole.ASSISTANT &&
                            LocalTavernViewEnabled.current && "```" in displayText
                        ) remember(displayText) { messageViews(displayText) } else emptyList()
                        val textContent = @Composable {
                            val deferInteractive = rememberDeferWhileEnteringDrag(textOwner, LocalChatReadingPosition.current)
                            val sizeAnimModifier = if (!loading && !deferInteractive) Modifier.animateContentSize() else Modifier
                            if (user) {
                                Surface(
                                    modifier = sizeAnimModifier,
                                    shape = MaterialTheme.shapes.medium,
                                    color = Color.Transparent,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                    onClick = { onUserMessageClick?.invoke() },
                                ) {
                                    Column(
                                        Modifier.finish(
                                            Brush.verticalGradient(listOf(bubbleTop, bubbleBottom)),
                                            MaterialTheme.shapes.medium, rim = face.rim, light = face.light,
                                        ).padding(horizontal = 12.dp, vertical = 8.dp)
                                    ) {
                                        val body = @Composable {
                                            ChatMessageBody(
                                                content = displayText,
                                                readingPart = if (showingShortened) -1 else block.index,
                                                onClickCitation = handleClickCitation,
                                                owner = textOwner,
                                            )
                                        }
                                        if (!showingShortened && settings.displaySetting.collapseLongUserMessages &&
                                            displayText.length > settings.displaySetting.collapseLongUserMessageChars.coerceAtLeast(50)
                                        ) {
                                            CollapsibleUserText(content = body)
                                        } else {
                                            body()
                                        }
                                    }
                                }
                            } else if (views.isNotEmpty() && conversationId != null && messageId != null) {
                                TavernMessageView(conversationId, messageId, block.index, displayText, views, handleClickCitation)
                            } else {
                                val assistantStreaming = loading && role == MessageRole.ASSISTANT
                                if (settings.displaySetting.showAssistantBubble) {
                                    Surface(
                                        modifier = sizeAnimModifier,
                                        shape = MaterialTheme.shapes.medium,
                                        color = bubbleBottom,
                                    ) {
                                        Column(modifier = Modifier.padding(8.dp)) {
                                            ChatMessageBody(
                                                content = displayText,
                                                readingPart = if (showingShortened) -1 else block.index,
                                                onClickCitation = handleClickCitation,
                                                isStreaming = assistantStreaming,
                                                owner = textOwner,
                                            )
                                        }
                                    }
                                } else {
                                    ChatMessageBody(
                                        content = displayText,
                                        readingPart = if (showingShortened) -1 else block.index,
                                        onClickCitation = handleClickCitation,
                                        modifier = sizeAnimModifier,
                                        isStreaming = assistantStreaming,
                                        owner = textOwner,
                                    )
                                }
                            }
                        }

                        val readingForSelection = LocalChatReadingPosition.current
                        val deferSelection = rememberDeferWhileEnteringDrag(textOwner, readingForSelection)

                        // 流式生成期间或侧边刻度拖动期间新入屏行不启用 SelectionContainer；正在看精简内容时不提供按原文位置记录的选段引用
                        MessageTextTheme(paper) {
                            if (!textSettled) {
                                textContent()
                            } else if (showingShortened) {
                                CompositionLocalProvider(
                                    LocalMessageTextLayout provides null,
                                    LocalBodyMarks provides null,
                                    LocalTextPath provides null,
                                ) {
                                    if (deferSelection) {
                                        textContent()
                                    } else {
                                        MessageSelectionContainer {
                                            textContent()
                                        }
                                    }
                                }
                            } else if (deferSelection) {
                                val selectionActions = LocalSelectionActions.current
                                val hasAnyMarks = role == MessageRole.ASSISTANT &&
                                    messageId != null &&
                                    selectionActions?.hasMarks?.invoke(messageId) == true
                                val marks = if (hasAnyMarks) {
                                    selectionActions?.marks?.invoke(messageId!!)
                                } else null
                                CompositionLocalProvider(
                                    LocalBodyMarks provides marks,
                                    LocalTextPath provides if (marks == null) null else listOf(block.index),
                                ) {
                                    textContent()
                                }
                            } else {
                                val marks = if (role == MessageRole.ASSISTANT && messageId != null) {
                                    LocalSelectionActions.current?.marks?.invoke(messageId)
                                } else null
                                CompositionLocalProvider(
                                    LocalBodyMarks provides marks,
                                    LocalTextPath provides if (marks == null) null else listOf(block.index),
                                ) {
                                    MessageSelectionContainer {
                                        textContent()
                                    }
                                }
                            }
                        }
                        if (hasShortened) {
                            ContextShortenedTag(
                                showingOriginal = showingOriginal,
                                onToggle = { onToggleOriginalPart?.invoke(block.index) },
                            )
                        }
                    }

                    is UIMessagePart.Video -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                                Icon(HugeIcons.Video01, null)
                            }
                        }
                    }

                    is UIMessagePart.Audio -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.MusicNote03,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    is UIMessagePart.Image -> {
                        val stage = part.imageStage()
                        val isImageLoading =
                            stage == IMAGE_STAGE_PENDING ||
                                part.url.isBlank() ||
                                part.url.matches(BASE64_IMAGE_PLACEHOLDER_REGEX)
                        val isImagePreview = stage == IMAGE_STAGE_PREVIEW
                        val isTemporaryPreview = part.isTemporaryImagePreview()
                        if (isImageLoading) {
                            val generatingLabel = stringResource(R.string.codex_image_generating)
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier
                                    .heightIn(min = 56.dp)
                                    .semantics(mergeDescendants = true) {
                                        contentDescription = generatingLabel
                                    },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .shimmer(isLoading = true)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    Text(
                                        text = generatingLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        } else {
                            val previewLabel = if (isImagePreview) {
                                stringResource(R.string.codex_image_preview_badge)
                            } else null
                            val tabletClick = tabletAttachmentAction(
                                chat = conversationId,
                                assistant = assistant?.id,
                                message = messageId,
                                index = block.index,
                                part = part,
                                loading = loading,
                            )
                            val imageView = @Composable {
                                ZoomableAsyncImage(
                                    model = part.url,
                                    onClick = tabletClick,
                                    allowDownload = !isTemporaryPreview,
                                    contentDescription = previewLabel,
                                    modifier = Modifier
                                        .clip(MaterialTheme.shapes.medium)
                                        .height(72.dp),
                                )
                            }
                            if (previewLabel != null) {
                                Box {
                                    imageView()
                                    Text(
                                        text = previewLabel,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontSize = 10.sp,
                                            lineHeight = 12.sp,
                                        ),
                                        color = Color.White,
                                        modifier = Modifier
                                            .align(Alignment.TopStart)
                                            .padding(4.dp)
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(Color.Black.copy(alpha = 0.58f))
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            } else {
                                imageView()
                            }
                        }
                    }

                    is UIMessagePart.Document -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = tabletAttachmentAction(conversationId, assistant?.id, messageId, block.index, part)
                                ?: { openMessageDocument(context, part.url) },
                            modifier = Modifier,
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    when (part.mime) {
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                            androidx.compose.material3.Icon(
                                                painter = painterResource(R.drawable.docx),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        "application/pdf" -> {
                                            androidx.compose.material3.Icon(
                                                painter = painterResource(R.drawable.pdf),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        else -> {
                                            GlyphIcon(
                                                icon = Glyphs.Attachment,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }

                                    Text(
                                        text = part.fileName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 200.dp)
                                    )
                                }
                            }
                        }
                    }

                    else -> {
                        // Skip unknown part types (e.g., deprecated ToolCall, ToolResult, Search)
                    }
                }
            }
        }
    }
}

@StringRes
internal fun MessageStopReason.labelRes(): Int = when (this) {
    MessageStopReason.MAX_TOKENS -> R.string.chat_message_stop_reason_max_tokens
    MessageStopReason.CONTENT_FILTER -> R.string.chat_message_stop_reason_content_filter
    MessageStopReason.STEP_LIMIT -> R.string.chat_message_stop_reason_step_limit
    MessageStopReason.INCOMPLETE -> R.string.chat_message_stop_reason_incomplete
}

@Composable
private fun MessageStopReasonNotice(
    stopReason: MessageStopReason,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.padding(top = 4.dp),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Alert01,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Text(
                text = stringResource(stopReason.labelRes()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}
