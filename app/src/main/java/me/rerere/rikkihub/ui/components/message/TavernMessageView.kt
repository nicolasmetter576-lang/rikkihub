package me.rerere.rikkihub.ui.components.message

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tavern.TavernScriptPage
import me.rerere.rikkihub.ui.components.ai.TavernPanel
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.richtext.ChatMessageBody
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal val LocalTavernViewEnabled = compositionLocalOf { false }

private val htmlBlock = Regex("(?ims)^[ \\t]*```(?:html|htm)?[ \\t]*\\r?\\n(.*?)^[ \\t]*```[ \\t]*\\r?$")
private val interactive = Regex("""(?i)<(?:!doctype\s+html|html|body|script)\b[^>]*>|<[a-z][a-z0-9:.-]*\b[^<>]*\son[a-z]+\s*=""")

internal fun messageViews(text: String) =
    htmlBlock.findAll(text).filter { interactive.containsMatchIn(it.groupValues[1]) }.toList()

@Composable
internal fun TavernMessageView(
    conversationId: Uuid,
    messageId: Uuid,
    part: Int,
    text: String,
    blocks: List<MatchResult>,
    onClickCitation: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        var start = 0
        for ((index, block) in blocks.withIndex()) {
            val before = text.substring(start, block.range.first)
            if (before.isNotBlank()) ChatMessageBody(before, onClickCitation = onClickCitation)
            key(messageId, part, index, block.value) {
                var original by remember { mutableStateOf(false) }
                var open by remember { mutableStateOf(false) }
                FlowRow {
                    TextButton(onClick = { open = true }) { Text(stringResource(R.string.tavern_message_open)) }
                    TextButton(onClick = { original = !original }) {
                        Text(stringResource(if (original) R.string.prompt_layout_collapse else R.string.tablet_original_text))
                    }
                }
                if (original) ChatMessageBody(block.value, onClickCitation = onClickCitation)
                if (open) MessagePanel(conversationId, messageId, "$part-$index", block.groupValues[1]) { open = false }
            }
            start = block.range.last + 1
        }
        val tail = text.substring(start)
        if (tail.isNotBlank()) ChatMessageBody(tail, onClickCitation = onClickCitation)
    }
}

@Composable
private fun MessagePanel(conversationId: Uuid, messageId: Uuid, slot: String, html: String, close: () -> Unit) {
    val service = koinInject<ChatService>()
    var page by remember { mutableStateOf<TavernScriptPage?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    val ticket = remember(revision) { Uuid.random().toString() }
    DisposableEffect(ticket) {
        onDispose { page?.signal("dismissMessage", JsonPrimitive(ticket)) }
    }
    LaunchedEffect(ticket) {
        try {
            problem = null
            val chat = checkNotNull(service.getTavernChat(conversationId, messageView = true)) { "No active script source" }
            page = chat.page
            chat.page.call("displayMessage", buildJsonObject {
                put("id", messageId.toString())
                put("ticket", ticket)
                put("slot", slot)
                put("html", html)
            })
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            problem = error.message ?: error.javaClass.simpleName
        }
    }
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        sheetGesturesEnabled = false,
        dragHandle = null,
    ) {
        Column(Modifier.fillMaxSize().imePadding()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (problem != null) TextButton(onClick = { revision++ }) { Text(stringResource(R.string.tavern_message_retry)) }
                TextButton(onClick = close) { Text(stringResource(R.string.back)) }
            }
            val error = problem
            if (error != null) {
                SelectionContainer { Text(error, modifier = Modifier.padding(16.dp)) }
            } else page?.view?.let { view ->
                TavernPanel(view, Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}
