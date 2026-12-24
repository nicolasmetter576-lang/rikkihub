package me.rerere.rikkihub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ResultCoverage
import me.rerere.rikkihub.service.ResultPage
import me.rerere.rikkihub.service.ResultRange
import me.rerere.rikkihub.service.ResultRequest
import me.rerere.rikkihub.service.workspaceTarget
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.LocalInsertionDraft
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun ToolResultDetail(
    chat: Uuid,
    message: Uuid,
    index: Int,
    toolCall: String,
    receipt: Uuid,
    command: Boolean,
    onInsertDraft: ((String) -> Boolean)?,
    preview: () -> Unit,
) {
    val service = koinInject<ChatService>()
    val settings = LocalSettings.current
    val target = remember(chat, receipt) { service.getConversationIfLoaded(chat)?.workspaceTarget(settings) }
    val changes by ContextJournal.changes.collectAsStateWithLifecycle()
    var active by remember(receipt) { mutableStateOf(true) }
    LifecycleResumeEffect(receipt) {
        active = true
        onPauseOrDispose { active = false }
    }
    if (!active) return
    Column(
        Modifier.fillMaxWidth().imePadding().padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (target == null) {
            Text(stringResource(if (command) R.string.tool_result_unavailable else R.string.tool_result_unverified))
            if (command) TextButton(onClick = preview) { Text(stringResource(R.string.code_block_preview)) }
            return@Column
        }
        val initial = ResultRequest(message, index, toolCall, receipt, target, action = if (command) "page" else "inspect")
        key(initial, settings, changes) {
            if (command) {
                CommandOutput(service, chat, initial, onInsertDraft, preview)
            } else {
                var result by remember { mutableStateOf<ResultPage?>(null) }
                LaunchedEffect(initial) { result = readPage(service, chat, initial) }
                val coverage = result?.coverage
                when {
                    result == null -> Text(stringResource(R.string.cli_loading_options))
                    coverage != null -> Coverage(coverage)
                    else -> Text(stringResource(R.string.tool_result_unverified), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private suspend fun readPage(service: ChatService, chat: Uuid, request: ResultRequest): ResultPage =
    try {
        service.toolResults.query(chat, request)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        ResultPage("unavailable")
    }

@Composable
private fun Coverage(coverage: ResultCoverage) {
    fun ranges(items: List<ResultRange>) = items.joinToString(", ") {
        if (it.start + 1 == it.endExclusive) it.start.toString() else "${it.start}–${it.endExclusive - 1}"
    }
    val details = listOfNotNull(
        if (coverage.complete) stringResource(R.string.tool_result_complete)
        else if (coverage.lines.isNotEmpty()) stringResource(R.string.tool_result_lines, ranges(coverage.lines)) else null,
        if (coverage.partial.isNotEmpty()) stringResource(R.string.tool_result_partial_lines, ranges(coverage.partial)) else null,
        if (coverage.gaps.isNotEmpty()) stringResource(R.string.tool_result_unread, ranges(coverage.gaps)) else null,
        coverage.nextOffset?.let { offset ->
            val unit = if (coverage.unit == "utf16") "UTF-16" else "UTF-8"
            stringResource(R.string.tool_result_continue, "$offset ($unit)")
        },
    )
    SelectionContainer {
        Text(
            text = details.joinToString("\n").ifBlank { stringResource(R.string.tool_result_unverified) },
            modifier = Modifier.heightIn(max = 124.dp).verticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun CommandOutput(
    service: ChatService,
    chat: Uuid,
    initial: ResultRequest,
    onInsertDraft: ((String) -> Boolean)?,
    preview: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val draft = LocalInsertionDraft.current
    var request by remember { mutableStateOf(initial) }
    var shown by remember { mutableStateOf(initial) }
    var page by remember { mutableStateOf<ResultPage?>(null) }
    var value by remember { mutableStateOf(TextFieldValue()) }
    var needle by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(true) }
    var hint by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(request, retry) {
        busy = true
        val answer = readPage(service, chat, request)
        if (answer.available && request.needle != null && request.needle != needle) {
            busy = false
            return@LaunchedEffect
        }
        hint = when (answer.reason) {
            "not_found" -> R.string.workspace_find_none
            "invalid_query" -> R.string.tool_result_query_invalid
            "empty" -> R.string.tool_result_empty
            else -> null
        }
        if (answer.text != null || !answer.available) {
            shown = request
            page = answer
            val text = answer.text.orEmpty()
            val match = answer.match
            val selection = if (match != null && answer.start != null && request.needle != null) {
                val start = text.encodeToByteArray().decodeToString(endIndex = (match - answer.start).toInt()).length
                TextRange(start, start + request.needle.orEmpty().length)
            } else TextRange.Zero
            value = TextFieldValue(text, selection)
        } else {
            value = value.copy(selection = TextRange.Zero)
        }
        busy = false
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.tool_result_output), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = preview) { Text(stringResource(R.string.code_block_preview)) }
    }
    val result = page
    if (result == null) {
        Text(stringResource(R.string.cli_loading_options))
        return
    }
    if (!result.available) {
        val reason = when (result.status) {
            "expired" -> R.string.tool_result_expired
            "preview" -> R.string.tool_result_preview
            else -> R.string.tool_result_unavailable
        }
        Text(stringResource(reason), style = MaterialTheme.typography.bodySmall)
        if (result.status == "unavailable") TextButton(enabled = !busy, onClick = { retry++ }) {
            Text(stringResource(R.string.workspace_editor_retry))
        }
        return
    }
    val stream = shown.stream ?: result.streams.firstOrNull()
    if (result.streams.size > 1) Row {
        result.streams.forEach { name ->
            TextButton(enabled = !busy && stream != name, onClick = { request = initial.copy(stream = name) }) {
                Text(name)
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = needle,
            onValueChange = { needle = it; hint = null },
            singleLine = true,
            placeholder = { Text(stringResource(R.string.workspace_find_hint)) },
            modifier = Modifier.weight(1f),
        )
        val previous = result.match?.takeIf { shown.needle == needle && hint == null }
        TextButton(enabled = !busy && needle.isNotEmpty(), onClick = {
            val offset = previous?.plus(needle.encodeToByteArray().size) ?: 0L
            request = initial.copy(stream = stream, action = "find", needle = needle, offset = offset)
            retry++
        }) { Text(stringResource(if (previous == null) R.string.workspace_editor_find else R.string.workspace_find_next)) }
    }
    if (busy) Text(stringResource(R.string.cli_loading_options))
    else hint?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
    if (result.status == "partial") Text(stringResource(R.string.tool_result_partial), style = MaterialTheme.typography.bodySmall)
    val start = result.start ?: 0L
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = !busy && start > 0, onClick = {
            request = initial.copy(stream = stream, offset = (start - initial.limit + 3).coerceAtLeast(0L))
        }) { Text(stringResource(R.string.chart_display_previous_page)) }
        Text("${if (result.total == 0L) 0L else start + 1}–${result.endExclusive} / ${result.total} B",
            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(enabled = !busy && result.nextOffset != null, onClick = {
            request = initial.copy(stream = stream, offset = checkNotNull(result.nextOffset))
        }) { Text(stringResource(R.string.chart_display_next_page)) }
    }
    val selected = value.selection
    Row(Modifier.fillMaxWidth()) {
        TextButton(enabled = !selected.collapsed && !busy, onClick = {
            context.writeClipboardText(value.text.substring(selected.min, selected.max))
        }) { Text(stringResource(R.string.copy)) }
        if (onInsertDraft != null) TextButton(enabled = !selected.collapsed && !busy, onClick = {
            val before = draft?.draftValue()
            val original = value
            busy = true
            scope.launch {
                try {
                    val verified = readPage(service, chat, shown)
                    if (verified != result) {
                        page = if (!verified.available) verified else ResultPage("unavailable")
                        value = TextFieldValue()
                    } else if (draft?.draftValue() != before || value != original) {
                        toaster.show(context.getString(R.string.cli_delivery_changed))
                    } else onInsertDraft(original.text.substring(selected.min, selected.max))
                } finally {
                    busy = false
                }
            }
        }) { Text(stringResource(R.string.tool_result_insert)) }
    }
    key(shown) {
        val scroll = rememberScrollState()
        var top by remember { mutableIntStateOf(-1) }
        LaunchedEffect(top) { if (top >= 0) scroll.scrollTo(top) }
        BasicTextField(
            value = value,
            onValueChange = { value = it },
            readOnly = true,
            modifier = Modifier.fillMaxWidth().heightIn(max = 292.dp).verticalScroll(scroll),
            textStyle = MaterialTheme.typography.bodySmall.copy(
                color = MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Monospace,
            ),
            onTextLayout = { layout ->
                if (top < 0 && result.match != null && !value.selection.collapsed) {
                    top = layout.getLineTop(layout.getLineForOffset(value.selection.min)).toInt()
                }
            },
        )
    }
}
