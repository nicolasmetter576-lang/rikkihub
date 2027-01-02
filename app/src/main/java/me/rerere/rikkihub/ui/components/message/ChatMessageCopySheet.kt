package me.rerere.rikkihub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.richtext.LocalSelectionActions
import me.rerere.rikkihub.ui.components.richtext.SelectedText
import me.rerere.rikkihub.ui.components.ui.LongLineOutput
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText
import me.rerere.rikkihub.utils.copyMessageToClipboard
import me.rerere.rikkihub.utils.writeClipboardText

private object QuoteSelectionKey
private object TranslateSelectionKey
private object AnnotateSelectionKey

@Composable
fun ChatMessageCopySheet(
    message: UIMessage,
    onQuote: ((String) -> Boolean)? = null,
    displayTextOverride: String? = null,
    allowAnnotate: Boolean = true,
    onDismissRequest: () -> Unit
) {
    val context = LocalContext.current
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        sheetGesturesEnabled = false,
        dragHandle = null,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        onDismissRequest()
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(HugeIcons.Cancel01, null, modifier = Modifier.size(20.dp))
                }

                Text(
                    text = stringResource(R.string.select_and_copy),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )

                TextButton(
                    onClick = {
                        if (displayTextOverride != null) context.writeClipboardText(displayTextOverride)
                        else context.copyMessageToClipboard(message)
                        onDismissRequest()
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Copy01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.copy_all))
                }
            }

            // Content
            val textParts = if (displayTextOverride != null) {
                displayTextOverride.takeIf { it.isNotBlank() }?.let { listOf(UIMessagePart.Text(it)) }.orEmpty()
            } else {
                message.parts.filterIsInstance<UIMessagePart.Text>().map { it.copy(text = message.displayTextOf(it)) }.filter { it.text.isNotBlank() }
            }

            if (textParts.isEmpty()) {
                // No text content available
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = stringResource(R.string.no_text_content_to_copy),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        textAlign = TextAlign.Center
                    )
                }
            } else if (onQuote != null) {
                val text = remember(textParts) { textParts.joinToString("\n\n") { it.text } }
                val field = remember(text) { TextFieldState(text) }
                val label = stringResource(R.string.message_quote)
                val actions = LocalSelectionActions.current
                val translate = stringResource(R.string.translate)
                val annotate = stringResource(R.string.reply_note)
                BasicTextField(
                    state = field,
                    readOnly = true,
                    outputTransformation = LongLineOutput,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    modifier = Modifier.weight(1f).fillMaxWidth().appendTextContextMenuComponents {
                        val range = field.selection
                        selectedReplyText(text, range.start, range.end)?.takeIf { it.isNotBlank() }?.let { selected ->
                            item(key = QuoteSelectionKey, label = label) {
                                if (field.selection == range && onQuote(selected)) onDismissRequest()
                                close()
                            }
                            if (actions == null) return@let
                            fun choose(action: (SelectedText) -> Unit) {
                                action(SelectedText(message.id, emptyList(), selected.trim(), sentence = null, context = null))
                                onDismissRequest()
                            }
                            item(key = TranslateSelectionKey, label = translate) {
                                choose(actions.translate)
                                close()
                            }
                            val add = actions.annotate
                            if (allowAnnotate && add != null && message.role == MessageRole.ASSISTANT) {
                                item(key = AnnotateSelectionKey, label = annotate) {
                                    choose(add)
                                    close()
                                }
                            }
                        }
                    },
                )
            } else {
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                    ) {
                        textParts.fastForEach { textPart ->
                            Text(
                                text = rememberLongLineText(textPart.text),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }
        }
    }
}
