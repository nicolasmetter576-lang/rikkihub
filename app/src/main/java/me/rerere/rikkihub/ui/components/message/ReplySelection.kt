package me.rerere.rikkihub.ui.components.message

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.stripMessageTitle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tavern.TavernRegexes
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.ui.LongLineOutput
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.TabletState
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceReplyTarget
import org.koin.compose.koinInject

internal fun selectedReplyText(text: String, start: Int, end: Int): String? {
    if (start == end) return null
    val low = minOf(start, end)
    val high = maxOf(start, end)
    if (text[low].isLowSurrogate() || text[high - 1].isHighSurrogate()) return null
    return text.substring(low, high)
}

internal fun reviewText(text: String) = buildString {
    var spaces = 0
    for (char in text) {
        if (char == ' ') {
            spaces++
            continue
        }
        repeat(spaces) { append(if (char == '\r' || char == '\n') "\\s" else " ") }
        spaces = 0
        when (char) {
            '\\' -> append("\\\\")
            '\r' -> append("\\r")
            '\n' -> append("\\n\n")
            '\t' -> append("\\t")
            else -> append(char)
        }
    }
    repeat(spaces) { append("\\s") }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun ReplySelection(
    tablet: TabletState,
    message: UIMessage,
    assistant: Assistant?,
    close: () -> Unit,
) {
    val runtime = koinInject<TavernRuntime>()
    val settings = LocalSettings.current
    val depth = LocalMessageDepthFromEnd.current
    val character = LocalActiveCharacter.current
    val chat = remember { tablet.activeChatId }
    val branch = remember { tablet.messagePath }
    val scripts = remember(runtime) { TavernRegexes(runtime) }
    val names = scripts.namesFor(settings, assistant, character)
    val rendering = remember(depth, character, settings.tavern.regexScripts, assistant?.promptPreset, names,
        settings.tavern.globalVariables) { Any() }
    val originalRendering = remember { rendering }
    val latestRendering by rememberUpdatedState(rendering)
    val recipient = remember { tablet.quote }
    val editor = remember { tablet.editor }
    val initial = remember { message }
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf(true) }
    var field by remember { mutableStateOf<TextFieldState?>(null) }
    var target by remember { mutableStateOf<WorkspaceReplyTarget?>(null) }
    var pending by remember { mutableStateOf<String?>(null) }
    var previousRange by remember { mutableStateOf<TextRange?>(null) }
    var showSpaces by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    var busy by remember { mutableStateOf(false) }
    var invalid by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(message)
    fun valid() = active && !invalid && initial == latest && chat == tablet.activeChatId &&
        branch == tablet.messagePath && originalRendering === latestRendering &&
        recipient === tablet.quote && tablet.editor === editor && !tablet.leaving
    DisposableEffect(Unit) { onDispose { active = false } }
    LaunchedEffect(initial) {
        val visible = initial.parts.groupMessageParts().mapNotNull { block ->
            val part = (block as? MessagePartBlock.ContentBlock)?.part as? UIMessagePart.Text ?: return@mapNotNull null
            scripts.display(part.text.stripMessageTitle(streaming = false), MessageRole.ASSISTANT, depth,
                settings, assistant, character = character)
        }.joinToString("\n")
        field = TextFieldState(visible)
        target = editor?.prepare()
        invalid = target == null || visible.isBlank() || !valid()
    }
    fun commit(selected: String, replace: Boolean) {
        val destination = target ?: return
        if (busy || !valid()) return
        busy = true
        scope.launch {
            if (destination.apply(selected, replace, ::valid)) {
                tablet.session.right = true
                close()
            } else {
                busy = false
                invalid = true
            }
        }
    }
    fun back() {
        if (!busy) {
            if (pending != null) pending = null else close()
        }
    }
    Dialog(onDismissRequest = ::back) {
        Surface(modifier = Modifier.semantics { testTagsAsResourceId = true }, shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.82f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val state = field
                val destination = target
                val replacement = pending
                Text(stringResource(R.string.tablet_write), style = MaterialTheme.typography.titleMedium)
                if (!valid()) {
                    Text(stringResource(R.string.tablet_select), Modifier.weight(1f))
                } else if (state == null || destination == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.weight(1f))
                } else if (replacement == null) {
                    LaunchedEffect(state) {
                        previousRange?.let { range ->
                            focus.requestFocus()
                            state.edit { selection = range }
                        }
                    }
                    BasicTextField(
                        state = state, readOnly = true, outputTransformation = LongLineOutput,
                        modifier = Modifier.fillMaxWidth().weight(1f).focusRequester(focus).testTag("tablet_reply_text"),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = LocalContentColor.current),
                    )
                    val range = state.selection
                    val selected = remember(range) { selectedReplyText(state.text.toString(), range.start, range.end) }
                    Button(modifier = Modifier.fillMaxWidth().testTag("tablet_insert"), enabled = selected != null && !busy,
                        onClick = { selected?.let { commit(it, false) } }) {
                        Text(stringResource(R.string.tablet_insert, destination.name), maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis)
                    }
                    if (destination.selection.isNotEmpty()) {
                        OutlinedButton(modifier = Modifier.fillMaxWidth().testTag("tablet_replace"), enabled = selected != null && !busy,
                            onClick = {
                                previousRange = range
                                showSpaces = destination.selection.trim() == selected?.trim() ||
                                    destination.selection.lines().any { it.endsWith(' ') } || selected?.lines()?.any { it.endsWith(' ') } == true
                                pending = selected
                            }) {
                            Text(stringResource(R.string.tablet_replace, destination.name), maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis)
                        }
                    }
                } else {
                    TextButton(onClick = { showSpaces = !showSpaces }) {
                        Text(stringResource(if (showSpaces) R.string.tablet_original_text else R.string.tablet_visible_spaces))
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.tablet_before), color = MaterialTheme.colorScheme.error)
                        Text(rememberLongLineText(if (showSpaces) reviewText(destination.selection) else destination.selection), fontFamily = FontFamily.Monospace)
                        HorizontalDivider(Modifier.padding(vertical = 12.dp))
                        Text(stringResource(R.string.tablet_after), color = MaterialTheme.colorScheme.primary)
                        Text(rememberLongLineText(if (showSpaces) reviewText(replacement) else replacement), fontFamily = FontFamily.Monospace)
                    }
                    Button(modifier = Modifier.fillMaxWidth().testTag("tablet_confirm_replace"), enabled = !busy,
                        onClick = { commit(replacement, true) }) {
                        Text(stringResource(R.string.tablet_replace, destination.name), maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis)
                    }
                }
                TextButton(onClick = ::back, enabled = !busy) { Text(stringResource(R.string.cancel)) }
            }
        }
    }
}
