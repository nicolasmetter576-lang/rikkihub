package me.rerere.rikkihub.ui.pages.chat.board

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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Bot
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import coil3.compose.AsyncImage
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkihub.data.book.history.TurnRecord
import me.rerere.rikkihub.ui.pages.extensions.workspace.book.TurnCard
import me.rerere.rikkihub.ui.pages.extensions.workspace.book.TurnSmallLine
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.BoardStewardMessageEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.message.ChatMessageContextCheckpoint
import me.rerere.rikkihub.ui.components.message.MessagePartsBlock
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.pages.chat.materialStatus
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.plus
import kotlin.uuid.Uuid
import me.rerere.rikkihub.service.CompressState
import me.rerere.rikkihub.ui.components.ai.CompressReviewDialog

internal sealed interface StewardDisplayItem {
    val key: String
    val nodeId: Uuid?

    data class Feed(val seq: Long, val message: UIMessage) : StewardDisplayItem {
        override val key: String get() = "feed:$seq"
        override val nodeId: Uuid get() = message.id
    }

    data class UserRequest(val seq: Long, val message: UIMessage, val source: String?) : StewardDisplayItem {
        override val key: String get() = "user:$seq"
        override val nodeId: Uuid get() = message.id
    }

    data class Reply(val seq: Long, val status: String?, val message: UIMessage) : StewardDisplayItem {
        override val key: String get() = "steward:$seq"
        override val nodeId: Uuid get() = message.id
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

/**
 * Builds the Steward View display list in the exact logical order as [CompanionEngine.toVirtualConversation] (checkpoints
 * positioned at `cutSeq`), overlaying [liveReply] only while the Room row is still `RUNNING`.
 */
internal fun buildStewardDisplayItems(
    rows: List<BoardStewardMessageEntity>,
    inbox: List<CompanionRoute.InboxItem>,
    liveReply: Pair<Long, UIMessage>?,
): List<StewardDisplayItem> {
    val regulars = rows.filter { it.kind != CompanionEngine.KIND_CHECKPOINT }.sortedBy { it.seq }
    val checkpoints = rows.filter { it.kind == CompanionEngine.KIND_CHECKPOINT }.sortedWith(
        compareBy<BoardStewardMessageEntity> { it.cutSeq ?: Long.MAX_VALUE }.thenBy { it.seq },
    )
    val out = mutableListOf<StewardDisplayItem>()
    var cpIdx = 0

    fun decodeRow(json: String): UIMessage? =
        runCatching { JsonInstant.decodeFromString(UIMessage.serializer(), json) }.getOrNull()

    fun emitCheckpoint(cp: BoardStewardMessageEntity) {
        val raw = decodeRow(cp.message) ?: UIMessage(role = MessageRole.USER, parts = emptyList())
        val normalized = if (raw.isContextCheckpoint) {
            raw
        } else if (raw.toText().isBlank()) {
            raw.copy(
                role = MessageRole.USER,
                parts = emptyList(),
                isContextCheckpoint = true,
                checkpointMeta = ContextCheckpointMetadata(kind = ContextCheckpointKind.CLEAR),
            )
        } else {
            raw.copy(
                role = MessageRole.USER,
                isContextCheckpoint = true,
                checkpointMeta = ContextCheckpointMetadata(kind = ContextCheckpointKind.MANUAL),
            )
        }
        out += StewardDisplayItem.Checkpoint(cp.seq, normalized)
    }

    for (row in regulars) {
        while (cpIdx < checkpoints.size && (checkpoints[cpIdx].cutSeq ?: Long.MAX_VALUE) <= row.seq) {
            emitCheckpoint(checkpoints[cpIdx++])
        }
        val decoded = decodeRow(row.message) ?: continue
        when (row.kind) {
            CompanionEngine.KIND_FEED -> out += StewardDisplayItem.Feed(row.seq, decoded)
            CompanionEngine.KIND_USER -> {
                val firstText = decoded.parts.firstOrNull() as? UIMessagePart.Text
                val source = (firstText?.metadata?.get(CompanionEngine.SOURCE_KEY) as? JsonPrimitive)?.contentOrNull
                out += StewardDisplayItem.UserRequest(row.seq, decoded, source)
            }
            CompanionEngine.KIND_STEWARD -> {
                // Terminal DB status always wins over a stale streaming overlay.
                val effective = if (row.status == CompanionEngine.STATUS_RUNNING && liveReply != null && liveReply.first == row.seq) {
                    liveReply.second
                } else {
                    decoded
                }
                out += StewardDisplayItem.Reply(row.seq, row.status, effective)
            }
        }
    }
    while (cpIdx < checkpoints.size) {
        emitCheckpoint(checkpoints[cpIdx++])
    }
    inbox.forEach { item ->
        out += StewardDisplayItem.PendingInbox(item)
    }
    return out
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
    stewardRunning: Boolean,
    backend: CompanionEngine.StewardBackend,
    problem: String?,
    modelWarning: String?,
    onOpenBoardSettings: () -> Unit,
    onRevokeCheckpoint: (Uuid) -> Unit,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
    companionTitle: String = stringResource(R.string.board_steward_title),
    legacyBoard: Boolean = true,
    onOpenInbox: (String) -> Unit = {},
    reviewCards: Map<String, TurnCard> = emptyMap(),
    onReview: (TurnRecord) -> Unit = {},
    onContinue: (() -> Unit)? = null,
) {
    val isAgy = backend is CompanionEngine.StewardBackend.Agy
    val apiModel = (backend as? CompanionEngine.StewardBackend.Api)?.model
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().testTag("steward_pane_list"),
        contentPadding = innerPadding + PaddingValues(horizontal = 12.dp, vertical = 10.dp),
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
                        Icon(
                            imageVector = HugeIcons.Bot,
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                        Text(
                            text = if (legacyBoard) stringResource(R.string.board_steward_empty) else stringResource(R.string.collab_empty, companionTitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            items(items, key = { it.key }) { item ->
                when (item) {
                    is StewardDisplayItem.Feed -> StewardFeedRow(
                        item.message.toText(), onCopy = onCopy,
                        roleChange = (item.message.parts.firstOrNull() as? UIMessagePart.Text)?.metadata
                            ?.get(CompanionEngine.ROLE_CHANGE_KEY) == JsonPrimitive(true),
                    )
                    is StewardDisplayItem.UserRequest -> StewardUserRow(
                        text = item.message.toText(),
                        source = item.source,
                        images = item.message.parts.filterIsInstance<UIMessagePart.Image>().map { it.url },
                        onCopy = onCopy,
                    )
                    is StewardDisplayItem.PendingInbox -> StewardUserRow(
                        text = item.item.row.text,
                        source = item.item.row.source,
                        inboxItem = item.item,
                        onOpenInbox = { onOpenInbox(item.item.blockedBy ?: item.item.row.id) },
                        onCopy = onCopy,
                    )
                    is StewardDisplayItem.Checkpoint -> ChatMessageContextCheckpoint(
                        message = item.message,
                        onEdit = {},
                        onDelete = { onRevokeCheckpoint(item.message.id) },
                        allowEdit = false,
                    )
                    is StewardDisplayItem.Reply -> {
                        StewardReplyRow(
                            item = item,
                            assistant = assistant,
                            settings = settings,
                            model = apiModel,
                            isAgy = isAgy,
                            companionTitle = companionTitle,
                            loading = item.status == CompanionEngine.STATUS_RUNNING && stewardRunning,
                            onCopy = onCopy,
                            onContinue = if (item === items.lastOrNull { it !is StewardDisplayItem.PendingInbox }) onContinue else null,
                        )
                        reviewCards[item.message.id.toString()]?.let { card ->
                            TurnSmallLine(card) { onReview(card.record) }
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
                        text = snippet,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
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
                            text = text,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        IconButton(onClick = { onCopy(text) }, modifier = Modifier.size(28.dp)) {
                            Icon(
                                imageVector = HugeIcons.Copy01,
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

@Composable
private fun StewardUserRow(
    text: String,
    source: String?,
    onCopy: (String) -> Unit,
    images: List<String> = emptyList(),
    inboxItem: CompanionRoute.InboxItem? = null,
    onOpenInbox: () -> Unit = {},
) {
    val pending = inboxItem != null
    val status = inboxItem?.materialStatus()
    val sourceLabel = when (source) {
        CompanionEngine.Source.DIRECT_ROUTE.name -> stringResource(R.string.collab_material_tag)
        CompanionEngine.Source.MAIN_TOOL.name -> stringResource(R.string.board_steward_source_main)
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
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            Text(
                text = sourceLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Surface(
            shape = RoundedCornerShape(14.dp, 4.dp, 14.dp, 14.dp),
            color = if (pending) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.widthIn(max = 310.dp),
        ) {
            SelectionContainer {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (pending) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
        if (status != null) Text(
            "$status · ${stringResource(R.string.collab_inbox)}",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary,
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
        if (text.isNotBlank()) {
            IconButton(onClick = { onCopy(text) }, modifier = Modifier.size(26.dp)) {
                Icon(
                    imageVector = HugeIcons.Copy01,
                    contentDescription = stringResource(R.string.copy),
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StewardReplyRow(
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
        CompanionEngine.STATUS_STOPPED -> stringResource(R.string.board_steward_status_stopped) to false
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
            Icon(
                imageVector = HugeIcons.Bot,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = if (loading) companionTitle else CompanionEngine.companionName(item.message)
                    ?: stringResource(R.string.board_steward_title),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
            MessagePartsBlock(
                assistant = assistant,
                role = MessageRole.ASSISTANT,
                model = model,
                parts = item.message.parts,
                annotations = item.message.annotations,
                loading = loading,
                isCliSession = isAgy,
            )
        }
        val copyable = remember(item.message) { item.message.toText().trim() }
        if (!loading && (copyable.isNotEmpty() || onContinue != null)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (copyable.isNotEmpty()) {
                    IconButton(onClick = { onCopy(copyable) }, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = HugeIcons.Copy01,
                            contentDescription = stringResource(R.string.copy),
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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

/** Compact input bar dedicated to Steward View: separate draft, `+` drawer trigger, send & stop. */
@Composable
fun StewardInputBar(
    state: ChatInputState,
    running: Boolean,
    isAgy: Boolean,
    onMoreClick: () -> Unit,
    collaborationButton: @Composable () -> Unit,
    onSendClick: () -> Unit,
    onStopClick: () -> Unit,
    modifier: Modifier = Modifier,
    companionTitle: String = stringResource(R.string.board_steward_title),
    sending: Boolean = false,
) {
    val shape = RoundedCornerShape(22.dp)
    val hasText = state.textContent.text.isNotBlank()
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.xs, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = onMoreClick,
                modifier = Modifier.size(40.dp).testTag("steward_more_button"),
            ) {
                Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.more_options), modifier = Modifier.size(20.dp))
            }
            Surface(
                shape = shape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .amoledOutline(shape),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    if (state.textContent.text.isEmpty()) {
                        Text(
                            text = stringResource(
                                if (isAgy) R.string.board_steward_input_placeholder_agy else R.string.collab_send_to,
                                companionTitle,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        state = state.textContent,
                        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 5),
                        textStyle = LocalTextStyle.current.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth().testTag("steward_input_field"),
                    )
                }
            }
            collaborationButton()
            if (running) {
                FilledIconButton(
                    onClick = onStopClick,
                    shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier.size(40.dp).testTag("steward_stop_button"),
                ) {
                    Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.stop), modifier = Modifier.size(18.dp))
                }
            }
            if (!running || hasText) {
                FilledIconButton(
                    onClick = onSendClick,
                    enabled = hasText && !sending,
                    shape = CircleShape,
                    modifier = Modifier.size(40.dp).testTag("steward_send_button"),
                ) {
                    Icon(HugeIcons.ArrowUp02, contentDescription = stringResource(R.string.send), modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
