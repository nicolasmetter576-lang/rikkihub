package me.rerere.rikkihub.ui.components.message

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.FavouriteCircle
import me.rerere.hugeicons.stroke.GitFork
import me.rerere.hugeicons.stroke.FolderOpen
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.TextFont
import me.rerere.hugeicons.stroke.TextSelection
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.ui.CardGroupCorner
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalTTSState
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.utils.copyMessageToClipboard
import me.rerere.rikkihub.utils.extractQuotedContentAsText
import me.rerere.rikkihub.utils.removeBracketedContent
import me.rerere.rikkihub.utils.toLocalString
import me.rerere.rikkihub.utils.toMessageTimeString
import me.rerere.rikkihub.ui.theme.LocalReadingColors

@Composable
fun ColumnScope.ChatMessageActionButtons(
    message: UIMessage,
    node: MessageNode,
    onUpdate: (MessageNode) -> Unit,
    onRegenerate: () -> Unit,
    onOpenActionSheet: () -> Unit,
    confirmInChat: Boolean = false,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
) {
    val context = LocalContext.current
    val settings = LocalSettings.current
    var showTranslateDialog by remember { mutableStateOf(false) }
    var showRegenerateConfirm by remember { mutableStateOf(false) }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        val actionIconColor = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant

        GlyphIcon(
            icon = Glyphs.Copy,
            contentDescription = stringResource(R.string.copy),
            modifier = Modifier
                .clip(CircleShape)
                .clickable { context.copyMessageToClipboard(message) }
                .padding(8.dp)
                .size(16.dp),
            tint = actionIconColor
        )

        GlyphIcon(
            icon = Glyphs.Retry,
            contentDescription = stringResource(R.string.regenerate),
            modifier = Modifier
                .clip(CircleShape)
                .clickable {
                    if (message.role == MessageRole.USER && !confirmInChat) {
                        showRegenerateConfirm = true
                    } else {
                        onRegenerate()
                    }
                }
                .padding(8.dp)
                .size(16.dp),
            tint = actionIconColor
        )

        if (message.role == MessageRole.ASSISTANT) {
            val tts = LocalTTSState.current
            val isSpeaking by tts.isSpeaking.collectAsStateWithLifecycle()
            val isAvailable by tts.isAvailable.collectAsStateWithLifecycle()
            val speaker = Modifier
                    .clip(CircleShape)
                    .clickable(
                        enabled = isAvailable,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = LocalIndication.current,
                        onClick = {
                            if (!isSpeaking) {
                                val text = message.toText()
                                var textToSpeak = text
                                if (settings.displaySetting.ttsOnlyReadQuoted) {
                                    textToSpeak = textToSpeak.extractQuotedContentAsText() ?: textToSpeak
                                }
                                if (settings.displaySetting.ttsOnlyReadOutsideBrackets) {
                                    textToSpeak = textToSpeak.removeBracketedContent() ?: textToSpeak
                                }
                                tts.speak(textToSpeak)
                            } else {
                                tts.stop()
                            }
                        }
                    )
                    .padding(8.dp)
                    .size(16.dp)
            val label = stringResource(R.string.tts)
            val tint = if (isAvailable) actionIconColor else actionIconColor.copy(alpha = .38f)
            if (isSpeaking) Icon(HugeIcons.StopCircle, label, speaker, tint)
            else GlyphIcon(Glyphs.Speak, label, speaker, tint)

            // Translation button
            if (onTranslate != null) {
                GlyphIcon(
                    icon = Glyphs.Translate,
                    contentDescription = stringResource(R.string.chat_translate_message),
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = LocalIndication.current,
                            onClick = {
                                showTranslateDialog = true
                            }
                        )
                        .padding(8.dp)
                        .size(16.dp),
                    tint = actionIconColor
                )
            }
        }

        GlyphIcon(
            icon = Glyphs.Actions,
            contentDescription = stringResource(R.string.more_options),
            modifier = Modifier
                .clip(CircleShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = LocalIndication.current,
                    onClick = {
                        onOpenActionSheet()
                    }
                )
                .padding(8.dp)
                .size(16.dp),
            tint = actionIconColor
        )

        ChatMessageBranchSelector(
            node = node,
            onUpdate = onUpdate,
        )

        if (settings.displaySetting.showDateTimeInMessage) {
            Text(
                text = message.createdAt.toJavaLocalDateTime().toMessageTimeString(),
                style = MaterialTheme.typography.labelSmall,
                color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                maxLines = 1,
            )
        }
    }

    // Translation dialog
    if (showTranslateDialog && onTranslate != null) {
        LanguageSelectionDialog(
            onLanguageSelected = { language ->
                showTranslateDialog = false
                onTranslate(message, language)
            },
            onClearTranslation = {
                showTranslateDialog = false
                onClearTranslation(message)
            },
            onDismissRequest = {
                showTranslateDialog = false
            },
        )
    }

    // Regenerate confirmation dialog
    RikkaConfirmDialog(
        show = showRegenerateConfirm,
        title = stringResource(R.string.regenerate),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            showRegenerateConfirm = false
            onRegenerate()
        },
        onDismiss = { showRegenerateConfirm = false },
        text = { Text(stringResource(R.string.regenerate_confirm_message)) }
    )
}

@Composable
fun ChatMessageActionsSheet(
    message: UIMessage,
    model: Model?,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onFork: () -> Unit,
    onSelectAndCopy: () -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onWebViewPreview: () -> Unit,
    activationCount: Int = 0,
    onShowActivations: () -> Unit = {},
    onQubagu: (() -> Unit)? = null,
    onOpenContextRecords: (() -> Unit)? = null,
    onEditTitle: (() -> Unit)? = null,
    onSaveDocument: (() -> Unit)? = null,
    onWriteSelection: (() -> Unit)? = null,
    onQuote: (() -> Unit)? = null,
    onDismissRequest: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        val hasTextContent = message.parts.filterIsInstance<UIMessagePart.Text>()
            .any { it.text.isNotBlank() }

        val actions = buildList {
            add(MessageSheetAction(HugeIcons.TextSelection, stringResource(R.string.select_and_copy), onSelectAndCopy))
            if (hasTextContent) {
                add(MessageSheetAction(HugeIcons.WebDesign01, stringResource(R.string.render_with_webview), onWebViewPreview))
            }
            if (onQubagu != null) {
                add(MessageSheetAction(HugeIcons.Clean, stringResource(R.string.qubagu_title), onQubagu, testTag = "message-action-qubagu"))
            }
            if (activationCount > 0) {
                add(MessageSheetAction(HugeIcons.BookOpen01, stringResource(R.string.worldinfo_activations_action, activationCount), onShowActivations))
            }
            if (onOpenContextRecords != null) {
                add(MessageSheetAction(
                    HugeIcons.TransactionHistory, stringResource(R.string.message_context_records), onOpenContextRecords,
                    testTag = "message-action-context-records",
                ))
            }
            add(MessageSheetAction(HugeIcons.Edit01, stringResource(R.string.edit), onEdit))
            if (onEditTitle != null) {
                add(MessageSheetAction(HugeIcons.TextFont, stringResource(R.string.chat_message_edit_title), onEditTitle))
            }
            if (hasTextContent && onWriteSelection != null) add(MessageSheetAction(
                HugeIcons.TextSelection, stringResource(R.string.tablet_write), onWriteSelection, testTag = "tablet_write",
            ))
            if (hasTextContent && onSaveDocument != null) add(MessageSheetAction(
                HugeIcons.FolderOpen, stringResource(R.string.work_save), onSaveDocument, testTag = "message-action-save-work",
            ))
            if (hasTextContent && onQuote != null) add(MessageSheetAction(
                HugeIcons.ArrowTurnBackward, stringResource(R.string.message_quote), onQuote,
                testTag = "message-action-quote",
            ))
            add(MessageSheetAction(HugeIcons.Share04, stringResource(R.string.share), onShare))
            add(MessageSheetAction(HugeIcons.GitFork, stringResource(R.string.create_fork), onFork))
            if (onToggleFavorite != null) {
                add(
                    MessageSheetAction(
                        icon = HugeIcons.FavouriteCircle,
                        label = stringResource(
                            if (isFavorite) R.string.chat_message_remove_favorite
                            else R.string.chat_message_add_favorite,
                        ),
                        onClick = onToggleFavorite,
                    )
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                shape = RoundedCornerShape(CardGroupCorner),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    actions.forEachIndexed { index, action ->
                        if (index > 0) CardGroupDivider()
                        MessageActionRow(
                            icon = action.icon,
                            label = action.label,
                            onClick = {
                                onDismissRequest()
                                action.onClick()
                            },
                            modifier = if (action.testTag != null) Modifier.testTag(action.testTag) else Modifier,
                        )
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(CardGroupCorner),
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                MessageActionRow(
                    icon = HugeIcons.Delete01,
                    label = stringResource(R.string.delete),
                    onClick = {
                        onDismissRequest()
                        onDelete()
                    },
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                )
            }

            // Message Info
            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = message.createdAt.toJavaLocalDateTime().toLocalString(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (model != null) {
                        Text(
                            text = model.displayName,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private data class MessageSheetAction(
    val icon: ImageVector,
    val label: String,
    val onClick: () -> Unit,
    val testTag: String? = null,
)

@Composable
private fun MessageActionRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentColor: Color = LocalContentColor.current,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 42.dp)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = contentColor,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 14.5.sp, lineHeight = 19.sp),
            color = contentColor,
        )
    }
}
