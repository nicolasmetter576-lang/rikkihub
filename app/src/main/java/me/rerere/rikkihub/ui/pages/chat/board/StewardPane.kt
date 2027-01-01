package me.rerere.rikkihub.ui.pages.chat.board

import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import coil3.compose.AsyncImage
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.message.CliDeliveryStatusSection
import me.rerere.rikkihub.ui.components.message.LocalTurnSource
import me.rerere.rikkihub.ui.components.message.MutableTurnSource
import me.rerere.rikkihub.ui.components.message.hasCliDeliveryStatus
import me.rerere.rikkihub.ui.components.message.ChatMessageContextCheckpoint
import me.rerere.rikkihub.ui.pages.chat.ChatVolumePaging
import me.rerere.rikkihub.ui.pages.chat.CompanionOriginal
import me.rerere.rikkihub.ui.pages.chat.FollowChatTail
import me.rerere.rikkihub.ui.pages.chat.chatViewport
import me.rerere.rikkihub.ui.components.message.MessagePartsBlock
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.pages.chat.materialStatus
import me.rerere.rikkihub.ui.theme.AppSpacing
import kotlin.uuid.Uuid
import me.rerere.rikkihub.service.CompressState
import me.rerere.rikkihub.ui.components.ai.ChatComposerField
import me.rerere.rikkihub.ui.components.ai.ChatInputPanel
import me.rerere.rikkihub.ui.components.ai.ChatInputTools
import me.rerere.rikkihub.ui.components.ai.ChatModelButton
import me.rerere.rikkihub.ui.components.ai.ChatSendButton
import me.rerere.rikkihub.ui.components.ai.CompressReviewDialog
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.ReadingTheme

internal sealed interface StewardDisplayItem {
    val key: String
    val nodeId: Uuid?

    data class Feed(val seq: Long, val message: UIMessage) : StewardDisplayItem {
        override val key: String get() = "feed:$seq"
        override val nodeId: Uuid get() = message.id
    }

    class UserRequest(row: BoardStewardMessageEntity, message: UIMessage) : StewardDisplayItem {
        private val turn = row.turnSeq
        private val parts = mutableListOf(message)
        val source = CompanionEngine.requestSource(message)
        val seq = row.seq
        override val key: String get() = "user:$seq"
        override val nodeId: Uuid get() = parts.first().id
        fun contains(id: Uuid) = parts.any { it.id == id }
        fun append(row: BoardStewardMessageEntity, message: UIMessage): Boolean {
            if (turn == null || row.turnSeq != turn || !CompanionEngine.continuedRequest(message) ||
                CompanionEngine.requestSource(message) != source) return false
            parts += message
            return true
        }

        val images get() = parts.flatMap { it.parts.filterIsInstance<UIMessagePart.Image>() }.map { it.url }
        val original get() = parts.joinToString("") { message ->
            message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        }
        val excerpt: String?
            get() {
                if (source != CompanionEngine.Source.DIRECT_ROUTE.name && source != CompanionEngine.Source.STEWARD_VIEW.name) return null
                val first = (parts.first().parts.firstOrNull() as? UIMessagePart.Text)?.text ?: return null
                if (parts.size == 1 && first.length <= CompanionRoute.INBOX_PREVIEW_CHARS) return null
                return first.take(CompanionRoute.INBOX_PREVIEW_CHARS).dropLastWhile { it.isHighSurrogate() } + "…"
            }
    }

    data class Reply(val seq: Long, val status: String?, val message: UIMessage) : StewardDisplayItem {
        override val key: String get() = "steward:$seq"
        override val nodeId: Uuid get() = message.id

        fun withLiveReply(current: () -> Pair<Long, UIMessage>?): Reply {
            if (status != CompanionEngine.STATUS_RUNNING) return this
            val live = current() ?: return this
            return if (seq == live.first) copy(message = live.second) else this
        }
    }

    data class Checkpoint(val seq: Long, val message: UIMessage) : StewardDisplayItem {
        override val key: String get() = "checkpoint:$seq:${message.id}"
        override val nodeId: Uuid get() = message.id
    }

    data class PendingInbox(val item: CompanionRoute.InboxItem) : StewardDisplayItem {
        override val key: String get() = "inbox:${item.row.id}"
        override val nodeId: Uuid? get() = null
    }
}

internal class StewardHistory(rows: List<BoardStewardMessageEntity>) {
    val lastRow = rows.lastOrNull()
    private val items = ArrayList<StewardDisplayItem>(rows.size)
    private var request: StewardDisplayItem.UserRequest? = null
    val nodes = CompanionEngine.historyNodes(rows) { row, message ->
        when (row.kind) {
            CompanionEngine.KIND_FEED -> items += StewardDisplayItem.Feed(row.seq, message)
            CompanionEngine.KIND_USER -> {
                if (request?.append(row, message) != true) {
                    request = StewardDisplayItem.UserRequest(row, message).also { items += it }
                }
            }
            CompanionEngine.KIND_STEWARD -> items += StewardDisplayItem.Reply(row.seq, row.status, message)
            CompanionEngine.KIND_CHECKPOINT -> items += StewardDisplayItem.Checkpoint(row.seq, message)
        }
    }

    fun displayItems(inbox: List<CompanionRoute.InboxItem>): List<StewardDisplayItem> =
        if (inbox.isEmpty()) items else items + inbox.map { StewardDisplayItem.PendingInbox(it) }
}

/**
 * Steward View message list: collapsible feed updates, request bubbles with source tag,
 * steward replies with dispatch cards, checkpoints, pending inbox items, and problem/model-warning banners.
 */
@Composable
internal fun StewardPane(
    innerPadding: PaddingValues,
    listState: LazyListState,
    assistant: Assistant,
    settings: Settings,
    items: List<StewardDisplayItem>,
    liveReply: () -> Pair<Long, UIMessage>?,
    stewardRunning: Boolean,
    backend: CompanionEngine.StewardBackend,
    problem: String?,
    modelWarning: String?,
    onOpenBoardSettings: () -> Unit,
    onRevokeCheckpoint: (Uuid) -> Unit,
    onCopy: (String) -> Unit,
    onCopyOriginal: (String) -> Unit,
    modifier: Modifier = Modifier,
    companionTitle: String = stringResource(R.string.board_steward_title),
    legacyBoard: Boolean = true,
    onOpenInbox: (String) -> Unit = {},
    conversationId: Uuid? = null,
    turnNodes: List<MessageNode> = emptyList(),
    onInsertDraft: ((String) -> Boolean)? = null,
    onContinue: (() -> Unit)? = null,
) {
    val isAgy = backend is CompanionEngine.StewardBackend.Agy
    val apiModel = (backend as? CompanionEngine.StewardBackend.Api)?.model
    val stewardTurnSource = remember(conversationId) {
        MutableTurnSource(conversationId = conversationId, generation = 0L, initialNodes = turnNodes, sourceKind = "steward")
    }
    SideEffect {
        stewardTurnSource.update(turnNodes)
    }
    if (conversationId != null) ChatVolumePaging(listState, settings, conversationId)
    if (settings.displaySetting.resolvedChatScrollMode() != me.rerere.rikkihub.data.datastore.ChatScrollMode.MANUAL) {
        FollowChatTail(listState, stewardRunning)
    }
    CompositionLocalProvider(LocalTurnSource provides stewardTurnSource) {
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().chatViewport(innerPadding).testTag("steward_pane_list"),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (problem != null) {
            item(key = "steward_problem") {
                StewardNoticeBanner(
                    text = problem,
                    isError = true,
                    actionLabel = stringResource(if (legacyBoard) R.string.board_settings else R.string.collab_title),
                    onAction = onOpenBoardSettings,
                )
            }
        }
        if (modelWarning != null) {
            item(key = "steward_model_warning") {
                StewardNoticeBanner(
                    text = modelWarning,
                    isError = false,
                    actionLabel = null,
                    onAction = null,
                )
            }
        }
        if (items.isEmpty()) {
            item(key = "steward_empty") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlyphIcon(
                            icon = Glyphs.Companion,
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                            tint = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                        Text(
                            text = if (legacyBoard) stringResource(R.string.board_steward_empty) else stringResource(R.string.collab_empty, companionTitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            items(items, key = { it.key }) { item ->
                when (item) {
                    is StewardDisplayItem.Feed -> ReadingTheme(LocalReadingColors.current) {
                        StewardFeedRow(
                            item.message.toText(), onCopy = onCopy,
                            roleChange = (item.message.parts.firstOrNull() as? UIMessagePart.Text)?.metadata
                                ?.get(CompanionEngine.ROLE_CHANGE_KEY) == JsonPrimitive(true),
                        )
                    }
                    is StewardDisplayItem.UserRequest -> {
                        val excerpt = item.excerpt
                        StewardUserRow(
                            text = excerpt ?: item.original,
                            source = item.source,
                            images = item.images,
                            original = if (excerpt != null) ({ item.original }) else null,
                            onCopy = onCopy,
                        )
                    }
                    is StewardDisplayItem.PendingInbox -> StewardUserRow(
                        text = if (item.item.needsOriginal) item.item.row.text + "…" else item.item.row.text,
                        source = item.item.row.source,
                        inboxItem = item.item,
                        onOpenInbox = { onOpenInbox(item.item.blockedBy ?: item.item.row.id) },
                        onCopy = { if (item.item.needsOriginal) onCopyOriginal(item.item.row.id) else onCopy(it) },
                    )
                    is StewardDisplayItem.Checkpoint -> ChatMessageContextCheckpoint(
                        message = item.message,
                        onEdit = {},
                        onDelete = { onRevokeCheckpoint(item.message.id) },
                        allowEdit = false,
                    )
                    is StewardDisplayItem.Reply -> {
                        val reply = item.withLiveReply(liveReply)
                        StewardReplyRow(
                            onInsertDraft = onInsertDraft,
                            item = reply,
                            conversationId = conversationId,
                            assistant = assistant,
                            settings = settings,
                            model = apiModel,
                            isAgy = isAgy,
                            companionTitle = companionTitle,
                            loading = item.status == CompanionEngine.STATUS_RUNNING && stewardRunning,
                            onCopy = onCopy,
                            onContinue = if (item === items.lastOrNull { it !is StewardDisplayItem.PendingInbox }) onContinue else null,
                        )
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun StewardNoticeBanner(
    text: String,
    isError: Boolean,
    actionLabel: String?,
    onAction: (() -> Unit)?,
) {
    val container = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
    val content = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = container,
        modifier = Modifier.fillMaxWidth().testTag(if (isError) "steward_problem_banner" else "steward_model_warning_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Alert01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = content,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = content,
                modifier = Modifier.weight(1f),
            )
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                    Text(actionLabel, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun StewardFeedRow(text: String, onCopy: (String) -> Unit, roleChange: Boolean) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val snippet = remember(text) {
        text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth().testTag("steward_feed_row"),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(if (roleChange) R.string.review_switch else R.string.board_steward_feed_title),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (!expanded && snippet.isNotEmpty()) {
                    Text(
                        text = snippet.take(512),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                GlyphIcon(
                    icon = if (expanded) Glyphs.Collapse else Glyphs.Expand,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(
                    modifier = Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SelectionContainer {
                        Text(
                            text = rememberLongLineText(text),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        IconButton(onClick = { onCopy(text) }, modifier = Modifier.size(28.dp)) {
                            GlyphIcon(
                                icon = Glyphs.Copy,
                                contentDescription = stringResource(R.string.copy),
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private val boardErrorCode = Regex("""(?i)\b(?:HTTP(?:/\d(?:\.\d)?)?\s*|status[ :=]+)([45]\d\d)\b""")

@Composable
internal fun boardFailureText(error: String, expanded: Boolean): String {
    val status = boardErrorCode.find(error)?.groupValues?.get(1)
    val reason = when {
        status == "401" || status == "403" -> R.string.board_error_auth
        status == "429" -> R.string.board_error_limit
        error.contains("timeout", true) || error.contains("timed out", true) -> R.string.chat_generation_network_timeout
        error.contains("ConnectException") || error.contains("UnknownHostException") ||
            error.contains("failed to connect", true) || error.contains("SocketException") -> R.string.board_error_connect
        else -> R.string.board_steward_status_failed
    }
    val heading = stringResource(reason)
    if (!expanded) return heading
    val suggestion = when (reason) {
        R.string.board_error_auth -> R.string.board_error_auth_help
        R.string.board_error_connect, R.string.chat_generation_network_timeout -> R.string.board_error_network_help
        R.string.board_error_limit -> null
        else -> R.string.collab_status_reply_failed
    }
    return listOfNotNull(heading, status?.let { "HTTP $it" }, suggestion?.let { stringResource(it) }).joinToString(" · ")
}

@Composable
private fun StewardUserRow(
    text: String,
    source: String?,
    onCopy: (String) -> Unit,
    images: List<String> = emptyList(),
    original: (() -> String)? = null,
    inboxItem: CompanionRoute.InboxItem? = null,
    onOpenInbox: () -> Unit = {},
) {
    val pending = inboxItem != null
    val button = source == CompanionEngine.Source.BUTTON.name && !pending
    var reveal by rememberSaveable(text) { mutableStateOf(false) }
    val expanded = if (original != null && reveal) remember(original) { original() } else null
    val status = inboxItem?.materialStatus()
    val sourceLabel = when (source) {
        CompanionEngine.Source.DIRECT_ROUTE.name -> stringResource(R.string.collab_material_tag)
        CompanionEngine.Source.MAIN_TOOL.name -> stringResource(R.string.board_steward_source_main)
        CompanionEngine.Source.MAIN_SYNC.name -> stringResource(R.string.companion_source_sync)
        CompanionEngine.Source.BUTTON.name -> stringResource(R.string.board_steward_source_button)
        else -> stringResource(R.string.board_steward_source_user)
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (pending) {
                Text(
                    text = if (status == null) stringResource(R.string.board_steward_pending) + " · " + stringResource(R.string.collab_inbox)
                        else stringResource(R.string.collab_inbox),
                    modifier = Modifier.clickable(onClick = onOpenInbox).padding(vertical = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalReadingColors.current?.quote ?: MaterialTheme.colorScheme.tertiary,
                )
            }
            Text(
                text = sourceLabel,
                style = MaterialTheme.typography.labelSmall,
                color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ReadingTheme(LocalReadingColors.current) {
            val colors = MaterialTheme.colorScheme
            val paper = LocalReadingColors.current
            Surface(
                shape = RoundedCornerShape(14.dp, 4.dp, 14.dp, 14.dp),
                color = when {
                    pending -> colors.surfaceContainerHigh
                    paper != null -> colors.secondaryContainer
                    else -> colors.primaryContainer
                },
                modifier = Modifier.widthIn(max = 310.dp),
            ) {
                if (expanded != null) {
                    CompanionOriginal(expanded, Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                } else SelectionContainer {
                    Text(
                        text = rememberLongLineText(if (!button || reveal) text else stringResource(
                            if (text.contains("设计看板")) R.string.board_request_design else R.string.board_request_update
                        ) + " ›"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = paper?.ink ?: if (pending) colors.onSurface else colors.onPrimaryContainer,
                        modifier = Modifier.then(if (button) Modifier.clickable { reveal = !reveal } else Modifier)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
        if (status != null) Text(
            "$status · ${stringResource(R.string.collab_inbox)}",
            style = MaterialTheme.typography.bodySmall, color = LocalReadingColors.current?.quote ?: MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.clickable(onClick = onOpenInbox).padding(vertical = AppSpacing.xs),
        )
        if (inboxItem?.row?.images != null) Text(stringResource(R.string.collab_contains_images), style = MaterialTheme.typography.labelSmall)
        if (images.isNotEmpty()) {
            var preview by remember(images) { mutableStateOf<Int?>(null) }
            images.chunked(4).forEachIndexed { row, urls ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    urls.forEachIndexed { index, url ->
                        AsyncImage(
                            model = url,
                            contentDescription = stringResource(R.string.photo),
                            modifier = Modifier.size(66.dp).clip(RoundedCornerShape(8.dp)).clickable { preview = row * 4 + index },
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        )
                    }
                }
            }
            preview?.let { ImagePreviewDialog(images = images, initialPage = it, onDismissRequest = { preview = null }) }
        }
        if (original != null) TextButton(onClick = { reveal = !reveal }) {
            Text(stringResource(if (reveal) R.string.collab_inbox_collapse else R.string.collab_inbox_expand))
        }
        if (text.isNotBlank()) {
            IconButton(onClick = { onCopy(expanded ?: original?.invoke() ?: text) }, modifier = Modifier.size(26.dp)) {
                GlyphIcon(
                    icon = Glyphs.Copy,
                    contentDescription = stringResource(R.string.copy),
                    modifier = Modifier.size(14.dp),
                    tint = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StewardReplyRow(
    conversationId: Uuid?,
    onInsertDraft: ((String) -> Boolean)?,
    item: StewardDisplayItem.Reply,
    assistant: Assistant,
    settings: Settings,
    model: me.rerere.ai.provider.Model?,
    isAgy: Boolean,
    loading: Boolean,
    companionTitle: String,
    onCopy: (String) -> Unit,
    onContinue: (() -> Unit)?,
) {
    val statusBadge = when (item.status) {
        CompanionEngine.STATUS_INTERRUPTED -> stringResource(R.string.board_steward_status_interrupted) to true
        CompanionEngine.STATUS_FAILED -> stringResource(R.string.board_steward_status_failed) to true
        CompanionEngine.STATUS_STOPPED -> if (item.message.stopped == null)
            stringResource(R.string.board_steward_status_stopped) to false else null
        CompanionEngine.STATUS_PARTIAL -> stringResource(R.string.companion_partial_reply) to false
        else -> null
    }
    Column(
        modifier = Modifier.fillMaxWidth().testTag("steward_reply_row"),
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GlyphIcon(
                icon = Glyphs.Companion,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = LocalReadingColors.current?.link ?: MaterialTheme.colorScheme.primary,
            )
            Text(
                text = if (loading) companionTitle else CompanionEngine.companionName(item.message)
                    ?: stringResource(if (item.message.parts.isEmpty()) R.string.companion_history_reply else R.string.board_steward_title),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelMedium,
                color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (loading) {
                UpdatingMark()
            }
            statusBadge?.let { (label, isErr) ->
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isErr) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isErr) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
        val (errors, parts) = remember(item.message) {
            item.message.parts.partition { it is UIMessagePart.Text && it.metadata?.get("steward_error") == JsonPrimitive(true) }
        }
        if (parts.isNotEmpty()) ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
            MessagePartsBlock(
                assistant = assistant,
                role = MessageRole.ASSISTANT,
                model = model,
                parts = parts,
                annotations = item.message.annotations,
                loading = loading,
                isCliSession = isAgy,
                conversationId = conversationId,
            )
        }
        if (!loading && hasCliDeliveryStatus(item.message)) {
            CliDeliveryStatusSection(
                message = item.message,
                turnNodes = emptyList(),
                conversationId = null,
                onInsertDraft = onInsertDraft,
                onEditUserMessage = null,
                onOpenContextBreakdown = null,
            )
        }
        val problem = errors.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
        val incomplete = item.status == CompanionEngine.STATUS_STOPPED || item.status == CompanionEngine.STATUS_INTERRUPTED
        val diagnostic = when {
            problem.isEmpty() -> ""
            incomplete -> statusBadge?.first.orEmpty()
            else -> boardFailureText(problem, expanded = true)
        }
        if (problem.isNotEmpty() && !incomplete) {
            Text(
                boardFailureText(problem, expanded = false) + " · " + stringResource(R.string.board_label_details),
                modifier = Modifier.clickable { expanded = !expanded }.padding(vertical = 6.dp),
                color = MaterialTheme.colorScheme.error,
            )
            if (expanded) SelectionContainer { Text(diagnostic, style = MaterialTheme.typography.bodySmall) }
        }
        val reply = remember(item.message) { item.message.copy(parts = parts) }
        val copyable = remember(reply, diagnostic) {
            listOf(reply.toText().trim(), diagnostic).filter { it.isNotBlank() }.joinToString("\n")
        }
        if (!loading && (copyable.isNotEmpty() || onContinue != null)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (copyable.isNotEmpty()) {
                    IconButton(onClick = { onCopy(copyable) }, modifier = Modifier.size(28.dp)) {
                        GlyphIcon(
                            icon = Glyphs.Copy,
                            contentDescription = stringResource(R.string.copy),
                            modifier = Modifier.size(15.dp),
                            tint = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val tablet = me.rerere.rikkihub.ui.context.LocalTablet.current
                if (tablet?.editor != null && item.status != CompanionEngine.STATUS_RUNNING && reply.toText().isNotBlank()) {
                    var selecting by remember(item.message.id) { mutableStateOf(false) }
                    TextButton(onClick = { selecting = true }) { Text(stringResource(R.string.tablet_write)) }
                    if (selecting) me.rerere.rikkihub.ui.components.message.ReplySelection(
                        tablet, reply, assistant,
                    ) { selecting = false }
                }
                if (onContinue != null && statusBadge != null) {
                    TextButton(onClick = onContinue) { Text(stringResource(R.string.companion_continue)) }
                }
            }
        }
    }
}

@Composable
internal fun StewardCompressionReview(conversationId: Uuid, state: CompressState?, engine: CompanionEngine) {
    val summary = state?.reviewSummary ?: return
    CompressReviewDialog(
        summary = summary,
        compressState = state,
        onApply = { engine.reviewCompression(conversationId, state.startedAt, it) },
        onDiscard = { engine.reviewCompression(conversationId, state.startedAt, null) },
        onDismiss = { engine.reviewCompression(conversationId, state.startedAt, null) },
    )
}

@Composable
internal fun StewardInputBar(
    state: ChatInputState,
    running: Boolean,
    isAgy: Boolean,
    onMoreClick: () -> Unit,
    collaborationButton: @Composable () -> Unit,
    onSendClick: () -> Unit,
    onStopClick: () -> Unit,
    onLongStopClick: (() -> Unit)? = null,
    stopTarget: Any? = null,
    tools: ChatInputTools,
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    companionTitle: String = stringResource(R.string.board_steward_title),
    modelLabel: String? = null,
    modelId: String? = null,
    onOpenModel: (() -> Unit)? = null,
    assistant: Assistant? = null,
    sending: Boolean = false,
) {
    val hasText = state.textContent.text.isNotBlank()
    val placeholder = stringResource(
        if (isAgy) R.string.board_steward_input_placeholder_agy else R.string.collab_send_to,
        companionTitle,
    )
    ChatInputPanel(
        state = state,
        assistant = assistant,
        modifier = modifier,
        hazeState = hazeState,
        tools = tools,
        placeholder = placeholder,
        onMoreClick = onMoreClick,
        beforePanel = if (state.canUndoDraftInsert) ({
            TextButton(onClick = { state.undoLastDraftInsert() }) {
                Text(stringResource(R.string.draft_undo_insert))
            }
        }) else null,
        moreTag = "steward_more_button",
        collaborationButton = collaborationButton,
        model = {
            ChatModelButton(
                modelId = modelId,
                label = modelLabel?.takeIf { it.isNotBlank() } ?: companionTitle,
                onClick = onOpenModel,
            )
        },
        editor = { onOpenFullScreen ->
            ChatComposerField(
                state = state.textContent,
                modifier = Modifier.testTag("steward_input_field"),
                placeholder = placeholder,
                onOpenFullScreen = onOpenFullScreen,
            )
        },
        actions = {
            if (running) androidx.compose.runtime.key(stopTarget) {
                ChatSendButton(
                    showStop = true,
                    enabled = true,
                    tag = "steward_stop_button",
                    onClick = onStopClick,
                    onLongClick = onLongStopClick,
                )
            }
            if (!running || hasText) {
                ChatSendButton(
                    showStop = false,
                    enabled = hasText && !sending,
                    tag = "steward_send_button",
                    onClick = onSendClick,
                )
            }
        },
    )
}
