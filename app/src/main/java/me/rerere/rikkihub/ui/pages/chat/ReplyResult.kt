package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.dao.MessageNodeDAO
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.decodeNodeOrSkip
import me.rerere.rikkihub.service.ChatService
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private data class ReplyLocation(val message: Uuid, val epoch: Long, val version: Int, val following: Boolean)

@Composable
internal fun ReplyResult(
    chat: Uuid,
    node: Uuid,
    message: Uuid?,
    open: (Uuid?) -> Unit,
    content: @Composable (() -> Unit) -> Unit,
) {
    val dao = koinInject<MessageNodeDAO>()
    val repo = koinInject<ConversationRepository>()
    val service = koinInject<ChatService>()
    val scope = rememberCoroutineScope()
    var location by remember(chat, node, message) { mutableStateOf<ReplyLocation?>(null) }
    var failure by remember(chat, node, message) { mutableStateOf<Int?>(null) }
    var loading by remember(chat, node, message) { mutableStateOf(true) }
    var requested by remember(chat, node, message) { mutableStateOf(false) }
    var switching by remember(chat, node, message) { mutableStateOf(false) }
    var refresh by remember(chat, node, message) { mutableStateOf(0) }
    LaunchedEffect(chat, node, message, refresh) {
        loading = true
        failure = null
        try {
            location = withContext(Dispatchers.IO) {
                val loaded = service.getConversationIfLoaded(chat)
                val row = loaded?.messageNodes?.firstOrNull { it.id == node }
                if (row != null && (message == null || row.currentMessage.id == message)) return@withContext null
                if (loaded == null) {
                    val active = dao.getNodeById(chat.toString(), node.toString())
                    if (active != null && (message == null || decodeNodeOrSkip(active, emptySet()) {}?.currentMessage?.id == message)) {
                        return@withContext null
                    }
                }
                val target = repo.replyPath(chat, node, message) ?: error("Missing reply")
                val current = repo.getConversationById(chat, seedBaseline = false) ?: error("Missing conversation")
                if (target.generation != current.generation || target.replyEpoch != current.replyEpoch) error("Selection changed")
                val visible = current.messageNodes.associateBy { it.id }
                val changed = target.messageNodes.filter { item ->
                    visible[item.id]?.let { it.currentMessage.id != item.currentMessage.id } == true
                }
                val hit = target.messageNodes.first { it.id == node }.currentMessage
                val anchor = changed.firstOrNull { it.id in target.replyAnchorIds } ?: changed.firstOrNull()
                    ?: return@withContext null
                ReplyLocation(hit.id, target.replyEpoch, anchor.selectIndex + 1, anchor.id != node)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failure = R.string.tablet_missing_message
        } finally {
            loading = false
        }
        if (requested && failure == null && location == null) open(message)
        requested = false
    }
    val target = location
    val select: () -> Unit = {
        when {
            loading -> requested = true
            switching -> Unit
            failure != null -> refresh++
            target == null -> open(message)
            else -> {
                switching = true
                scope.launch {
                    try {
                        service.selectReplyPath(chat, node, target.message, expectedReplyEpoch = target.epoch)
                        open(target.message)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        failure = R.string.history_edit_changed
                    } finally {
                        switching = false
                    }
                }
            }
        }
    }
    content(select)
    if (target != null || failure != null) {
        TextButton(enabled = !switching && !loading, onClick = select) {
            val label = when {
                target == null || failure != null -> stringResource(failure ?: R.string.tablet_missing_message)
                target.following -> stringResource(R.string.history_result_following, target.version)
                else -> stringResource(R.string.history_result_version, target.version)
            }
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}
