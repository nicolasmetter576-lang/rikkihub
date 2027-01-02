package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.ai.ui.stripMessageTitle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.local.PseudoIo
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.richtext.ChatMessageBody
import me.rerere.rikkihub.ui.components.richtext.LocalBodyMarks
import me.rerere.rikkihub.ui.components.richtext.LocalMessageTextLayout
import me.rerere.rikkihub.ui.components.richtext.LocalSelectionActions
import me.rerere.rikkihub.ui.components.richtext.LocalTextPath
import me.rerere.rikkihub.ui.components.richtext.MessageTextTheme
import me.rerere.rikkihub.ui.context.LocalHomeTwoPaneDetail
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalChatFontFamily
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.rikkihub.ui.theme.rememberChatFontFamily
import me.rerere.rikkihub.utils.writeClipboardText
import kotlin.uuid.Uuid

internal const val CONTEXT_COLLAPSED_ROW_KEY_PREFIX = "ctx_collapsed_"
internal const val CONTEXT_NOTE_ROW_KEY_PREFIX = "ctx_note_"

internal sealed interface ChatDisplayRow {
    val key: Any

    data class Message(
        val node: MessageNode,
        val originalIndex: Int,
        val visibleMessageIndex: Int,
        val partMarks: List<ContextDisplay.Part>? = null,
        val inExpandedGroup: Boolean = false,
    ) : ChatDisplayRow {
        override val key: Any get() = node.id
    }

    data class CollapsedGroupHeader(
        val anchorNodeId: Uuid,
        val anchorNode: MessageNode,
        val count: Int,
        val expanded: Boolean,
    ) : ChatDisplayRow {
        override val key: Any get() = "$CONTEXT_COLLAPSED_ROW_KEY_PREFIX$anchorNodeId"
    }

    data class Note(
        val note: ContextDisplay.Note,
    ) : ChatDisplayRow {
        override val key: Any get() = "$CONTEXT_NOTE_ROW_KEY_PREFIX${note.id}"
    }
}

/**
 * 将原始消息列表 + [ContextDisplay] + 展开状态投影为 LazyColumn 屏幕行与索引映射。
 * 仅在有效 [ContextDisplay] 非空时构建；无变化时走原有零开销快路径。
 */
internal data class ChatDisplayProjection(
    val historyRows: List<ChatDisplayRow>,
    val rowIndexByOriginalIndex: Map<Int, Int>,
    val rowIndexByNodeId: Map<Uuid, Int>,
    val rowIndexByMessageId: Map<Uuid, Int>,
    val collapsedGroupByNodeId: Map<Uuid, Uuid>,
    val collapsedGroupByMessageId: Map<Uuid, Uuid>,
    val noteRowIndexById: Map<String, Int>,
    val noteAfterMessageIdById: Map<String, String?>,
    val totalVisibleMessages: Int,
    val hasLiveRow: Boolean,
    val liveNodeId: Uuid?,
) {
    val totalRowCount: Int get() = historyRows.size + if (hasLiveRow) 1 else 0

    val lastMessageRowIndex: Int
        get() = when {
            hasLiveRow -> historyRows.size
            else -> historyRows.indexOfLast { it is ChatDisplayRow.Message }
                .takeIf { it >= 0 } ?: (historyRows.size - 1)
        }

    fun nodeAtRowIndex(rowIndex: Int, liveNode: MessageNode?): MessageNode? {
        if (rowIndex < 0) return null
        if (rowIndex < historyRows.size) {
            return (historyRows[rowIndex] as? ChatDisplayRow.Message)?.node
        }
        return if (hasLiveRow && rowIndex == historyRows.size) liveNode else null
    }

    private fun resolveAnchorNodeForRow(rowIndex: Int, liveNode: MessageNode?): Pair<MessageNode, Boolean>? {
        if (rowIndex < 0) return null
        if (rowIndex < historyRows.size) {
            return when (val row = historyRows[rowIndex]) {
                is ChatDisplayRow.Message -> row.node to true
                is ChatDisplayRow.CollapsedGroupHeader -> row.anchorNode to false
                is ChatDisplayRow.Note -> {
                    val prev = ((rowIndex - 1) downTo 0).firstNotNullOfOrNull { idx ->
                        when (val candidate = historyRows[idx]) {
                            is ChatDisplayRow.Message -> candidate.node
                            is ChatDisplayRow.CollapsedGroupHeader -> candidate.anchorNode
                            is ChatDisplayRow.Note -> null
                        }
                    }
                    val resolved = prev ?: ((rowIndex + 1) until historyRows.size).firstNotNullOfOrNull { idx ->
                        when (val candidate = historyRows[idx]) {
                            is ChatDisplayRow.Message -> candidate.node
                            is ChatDisplayRow.CollapsedGroupHeader -> candidate.anchorNode
                            is ChatDisplayRow.Note -> null
                        }
                    } ?: if (hasLiveRow) liveNode else null
                    resolved?.let { it to false }
                }
            }
        }
        return if (hasLiveRow && rowIndex == historyRows.size) {
            liveNode?.let { it to true }
        } else null
    }

    /**
     * 解析离开页面时保存位置用的锚点节点及是否沿用像素偏移：
     * - 仅当列表已完成排版且 [expectedKey] 与该行 key 一致时才返回，避免未排版离开时误存开头
     * - 消息行：保存该消息，沿用原偏移
     * - 收起行：保存组内第一条消息，偏移归 0
     * - 笔记卡：保存它前面那条消息（若笔记置顶前面无消息，则退回其后第一条消息），偏移归 0
     */
    fun anchorNodeForRow(rowIndex: Int, expectedKey: Any?, liveNode: MessageNode?): Pair<MessageNode, Boolean>? {
        if (expectedKey == null || rowIndex < 0) return null
        if (rowIndex < historyRows.size) {
            if (historyRows[rowIndex].key != expectedKey) return null
            return resolveAnchorNodeForRow(rowIndex, liveNode)
        }
        return if (hasLiveRow && rowIndex == historyRows.size && liveNode?.id == expectedKey) {
            liveNode to true
        } else null
    }

    /** 阅读设置取样例消息时允许不核对排版 key，收起行和笔记卡回退到对应锚点消息。 */
    fun sampleNodeAtRow(rowIndex: Int, liveNode: MessageNode?): MessageNode? =
        resolveAnchorNodeForRow(rowIndex, liveNode)?.first
}

internal fun buildChatDisplayProjection(
    allNodes: List<MessageNode>,
    historyCount: Int,
    display: ContextDisplay,
    expandedGroups: Set<Uuid>,
    liveNode: MessageNode? = null,
    liveOriginalIndex: Int = -1,
): ChatDisplayProjection {
    val notesByAfter = LinkedHashMap<String?, MutableList<ContextDisplay.Note>>(display.notes.size)
    for (note in display.notes) {
        notesByAfter.getOrPut(note.after) { mutableListOf() }.add(note)
    }

    val historyRows = ArrayList<ChatDisplayRow>(historyCount + display.notes.size)
    val rowIndexByOriginalIndex = HashMap<Int, Int>(allNodes.size)
    val rowIndexByNodeId = HashMap<Uuid, Int>(allNodes.size)
    val rowIndexByMessageId = HashMap<Uuid, Int>(allNodes.size)
    val collapsedGroupByNodeId = HashMap<Uuid, Uuid>()
    val collapsedGroupByMessageId = HashMap<Uuid, Uuid>()
    val noteRowIndexById = HashMap<String, Int>(display.notes.size)
    val noteAfterMessageIdById = HashMap<String, String?>(display.notes.size)

    fun appendNotes(notes: List<ContextDisplay.Note>?) {
        if (notes.isNullOrEmpty()) return
        for (note in notes) {
            val idx = historyRows.size
            historyRows.add(ChatDisplayRow.Note(note))
            noteRowIndexById[note.id] = idx
            noteAfterMessageIdById[note.id] = note.after
        }
    }

    // after == null 的笔记放在最前面
    appendNotes(notesByAfter[null])

    data class PendingCollapsed(val node: MessageNode, val originalIndex: Int, val visibleMessageIndex: Int)
    val pendingCollapsed = mutableListOf<PendingCollapsed>()
    val pendingGroupNotes = mutableListOf<ContextDisplay.Note>()

    fun flushCollapsed() {
        if (pendingCollapsed.isEmpty()) return
        val anchor = pendingCollapsed.first()
        val anchorNodeId = anchor.node.id
        val expanded = anchorNodeId in expandedGroups
        val headerRowIndex = historyRows.size
        historyRows.add(
            ChatDisplayRow.CollapsedGroupHeader(
                anchorNodeId = anchorNodeId,
                anchorNode = anchor.node,
                count = pendingCollapsed.size,
                expanded = expanded,
            )
        )
        for (entry in pendingCollapsed) {
            val nodeId = entry.node.id
            val msgId = entry.node.currentMessage.id
            collapsedGroupByNodeId[nodeId] = anchorNodeId
            collapsedGroupByMessageId[msgId] = anchorNodeId
            if (expanded) {
                val msgRowIndex = historyRows.size
                historyRows.add(
                    ChatDisplayRow.Message(
                        node = entry.node,
                        originalIndex = entry.originalIndex,
                        visibleMessageIndex = entry.visibleMessageIndex,
                        partMarks = null,
                        inExpandedGroup = true,
                    )
                )
                rowIndexByOriginalIndex[entry.originalIndex] = msgRowIndex
                rowIndexByNodeId[nodeId] = msgRowIndex
                rowIndexByMessageId[msgId] = msgRowIndex
            } else {
                rowIndexByOriginalIndex[entry.originalIndex] = headerRowIndex
                rowIndexByNodeId[nodeId] = headerRowIndex
                rowIndexByMessageId[msgId] = headerRowIndex
            }
        }
        appendNotes(pendingGroupNotes)
        pendingCollapsed.clear()
        pendingGroupNotes.clear()
    }

    var visibleMessageIndex = 0
    val safeHistoryCount = historyCount.coerceIn(0, allNodes.size)
    for (i in 0 until safeHistoryCount) {
        val node = allNodes[i]
        val message = node.currentMessage
        if (message.isNoticeOnly()) continue
        val currentVisibleIdx = visibleMessageIndex++
        val msgIdStr = message.id.toString()
        if (msgIdStr in display.collapsed) {
            pendingCollapsed.add(PendingCollapsed(node, i, currentVisibleIdx))
            notesByAfter[msgIdStr]?.let { pendingGroupNotes.addAll(it) }
        } else {
            flushCollapsed()
            val msgRowIndex = historyRows.size
            historyRows.add(
                ChatDisplayRow.Message(
                    node = node,
                    originalIndex = i,
                    visibleMessageIndex = currentVisibleIdx,
                    partMarks = display.parts[msgIdStr],
                    inExpandedGroup = false,
                )
            )
            rowIndexByOriginalIndex[i] = msgRowIndex
            rowIndexByNodeId[node.id] = msgRowIndex
            rowIndexByMessageId[message.id] = msgRowIndex
            appendNotes(notesByAfter[msgIdStr])
        }
    }
    flushCollapsed()

    val hasLive = liveNode != null && !liveNode.currentMessage.isNoticeOnly() && liveOriginalIndex >= 0
    if (hasLive) {
        visibleMessageIndex++
        val liveRowIndex = historyRows.size
        rowIndexByOriginalIndex[liveOriginalIndex] = liveRowIndex
        rowIndexByNodeId[liveNode.id] = liveRowIndex
        rowIndexByMessageId[liveNode.currentMessage.id] = liveRowIndex
    }

    return ChatDisplayProjection(
        historyRows = historyRows,
        rowIndexByOriginalIndex = rowIndexByOriginalIndex,
        rowIndexByNodeId = rowIndexByNodeId,
        rowIndexByMessageId = rowIndexByMessageId,
        collapsedGroupByNodeId = collapsedGroupByNodeId,
        collapsedGroupByMessageId = collapsedGroupByMessageId,
        noteRowIndexById = noteRowIndexById,
        noteAfterMessageIdById = noteAfterMessageIdById,
        totalVisibleMessages = visibleMessageIndex,
        hasLiveRow = hasLive,
        liveNodeId = if (hasLive) liveNode.id else null,
    )
}

internal data class VisiblePartEntry(
    val partIndex: Int,
    val part: UIMessagePart,
    val mark: ContextDisplay.Part = KEEP_MARK,
)

internal sealed interface PartDisplaySegment {
    data class Visible(val entries: List<VisiblePartEntry>) : PartDisplaySegment
    data class Collapsed(
        val firstPartIndex: Int,
        val entries: List<VisiblePartEntry>,
        val stepCount: Int,
    ) : PartDisplaySegment
}

private val KEEP_MARK = ContextDisplay.Part(ContextDisplay.Kind.KEEP)

private fun UIMessagePart.isHiddenFromDisplay(): Boolean =
    this is UIMessagePart.Notice || (this is UIMessagePart.Tool && PseudoIo.isRead(this))

private fun UIMessagePart.countsAsToolStep(): Boolean = when (this) {
    is UIMessagePart.Tool -> !PseudoIo.isRead(this)
    is UIMessagePart.ServerTool -> true
    else -> false
}

/**
 * 按 part 下标和 [partMarks] 将单条消息的 parts 切分为可见段与连续折叠段。
 * 忽略 [UIMessagePart.Notice] 与 [PseudoIo.isRead]，不打断连续收起，也不产生空折叠段。
 */
internal fun segmentMessageParts(
    parts: List<UIMessagePart>,
    partMarks: List<ContextDisplay.Part>?,
): List<PartDisplaySegment> {
    if (parts.isEmpty()) return emptyList()
    val segments = mutableListOf<PartDisplaySegment>()
    val visibleBuf = mutableListOf<VisiblePartEntry>()
    val collapsedBuf = mutableListOf<VisiblePartEntry>()

    fun flushVisible() {
        if (visibleBuf.isNotEmpty()) {
            segments.add(PartDisplaySegment.Visible(visibleBuf.toList()))
            visibleBuf.clear()
        }
    }

    fun flushCollapsed() {
        if (collapsedBuf.isNotEmpty()) {
            val steps = collapsedBuf.count { it.part.countsAsToolStep() }
            segments.add(
                PartDisplaySegment.Collapsed(
                    firstPartIndex = collapsedBuf.first().partIndex,
                    entries = collapsedBuf.toList(),
                    stepCount = steps,
                )
            )
            collapsedBuf.clear()
        }
    }

    parts.forEachIndexed { index, part ->
        if (part.isHiddenFromDisplay()) return@forEachIndexed
        val mark = partMarks?.getOrNull(index) ?: KEEP_MARK
        if (mark.kind == ContextDisplay.Kind.COLLAPSE) {
            flushVisible()
            collapsedBuf.add(VisiblePartEntry(index, part, mark))
        } else {
            flushCollapsed()
            visibleBuf.add(VisiblePartEntry(index, part, mark))
        }
    }
    flushVisible()
    flushCollapsed()
    return segments
}

internal data class PartRevealDecision(
    val originalTextParts: Set<Int> = emptySet(),
    val collapsedRuns: Set<Int> = emptySet(),
)

/**
 * 搜索命中、目录、引用跳转落到部分变化的消息里时，算出需要自动切到原文的 part 和需要展开的折叠段。
 */
internal fun resolvePartRevealForJump(
    parts: List<UIMessagePart>,
    partMarks: List<ContextDisplay.Part>?,
    targetPartIndex: Int? = null,
    revealAll: Boolean = false,
): PartRevealDecision {
    if (partMarks.isNullOrEmpty()) return PartRevealDecision()
    val segments = segmentMessageParts(parts, partMarks)
    val textParts = mutableSetOf<Int>()
    val collapsedRuns = mutableSetOf<Int>()
    for (segment in segments) {
        when (segment) {
            is PartDisplaySegment.Collapsed -> {
                if (revealAll || (targetPartIndex != null && segment.entries.any { it.partIndex == targetPartIndex })) {
                    collapsedRuns += segment.firstPartIndex
                }
            }
            is PartDisplaySegment.Visible -> {
                for (entry in segment.entries) {
                    if (entry.mark.kind == ContextDisplay.Kind.TEXT &&
                        (revealAll || targetPartIndex == entry.partIndex)
                    ) {
                        textParts += entry.partIndex
                    }
                }
            }
        }
    }
    return PartRevealDecision(textParts, collapsedRuns)
}

/**
 * 单条消息「当前看到的文本」，用于单条复制。
 * 无变化时直接走原 [UIMessage.toText]；有变化时按当前展开/切原文状态拼接可见正文。
 */
internal fun visibleMessageText(
    message: UIMessage,
    partMarks: List<ContextDisplay.Part>?,
    expandedOriginalParts: Set<Int> = emptySet(),
    expandedCollapsedRuns: Set<Int> = emptySet(),
): String {
    if (partMarks == null) return message.toText()
    val segments = segmentMessageParts(message.parts, partMarks)
    val collapsedPartToRun = HashMap<Int, Int>()
    for (segment in segments) {
        if (segment is PartDisplaySegment.Collapsed) {
            for (entry in segment.entries) {
                collapsedPartToRun[entry.partIndex] = segment.firstPartIndex
            }
        }
    }
    return message.parts.mapIndexedNotNull { index, part ->
        if (part !is UIMessagePart.Text) return@mapIndexedNotNull null
        val mark = partMarks.getOrNull(index) ?: KEEP_MARK
        when (mark.kind) {
            ContextDisplay.Kind.COLLAPSE -> {
                val runKey = collapsedPartToRun[index]
                if (runKey != null && runKey in expandedCollapsedRuns) message.displayTextOf(part) else null
            }
            ContextDisplay.Kind.TEXT -> {
                if (index in expandedOriginalParts) {
                    message.displayTextOf(part)
                } else {
                    val shortened = mark.text.orEmpty()
                    if (message.role == MessageRole.ASSISTANT) shortened.stripMessageTitle() else shortened
                }
            }
            ContextDisplay.Kind.KEEP, ContextDisplay.Kind.TOOL_OUTPUT -> message.displayTextOf(part)
        }
    }.joinToString(separator = "\n")
}

internal sealed interface ChatScrollAnchor {
    data object Bottom : ChatScrollAnchor
    data class Message(val nodeId: Uuid, val offset: Int) : ChatScrollAnchor
    data class CollapsedHeader(val anchorNodeId: Uuid, val offset: Int) : ChatScrollAnchor
    data class Note(val noteId: String, val afterMessageId: String?, val nextNodeId: Uuid?, val offset: Int) : ChatScrollAnchor
}

internal data class ChatScrollTarget(
    val rowIndex: Int,
    val offset: Int,
    val toBottom: Boolean = false,
)

/**
 * 捕获显示变化前的屏幕锚点。
 */
internal fun captureChatScrollAnchor(
    atBottom: Boolean,
    canScrollBackward: Boolean,
    firstVisibleKey: Any?,
    firstVisibleOffset: Int,
    oldProjection: ChatDisplayProjection?,
): ChatScrollAnchor? {
    if (atBottom && canScrollBackward) return ChatScrollAnchor.Bottom
    val key = firstVisibleKey ?: return null
    if (key is Uuid) {
        return ChatScrollAnchor.Message(key, firstVisibleOffset)
    }
    if (key is String) {
        if (key.startsWith(CONTEXT_COLLAPSED_ROW_KEY_PREFIX)) {
            val anchorId = Uuid.parseOrNull(key.removePrefix(CONTEXT_COLLAPSED_ROW_KEY_PREFIX)) ?: return null
            return ChatScrollAnchor.CollapsedHeader(anchorId, firstVisibleOffset)
        }
        if (key.startsWith(CONTEXT_NOTE_ROW_KEY_PREFIX)) {
            val noteId = key.removePrefix(CONTEXT_NOTE_ROW_KEY_PREFIX)
            val after = oldProjection?.noteAfterMessageIdById?.get(noteId)
            val noteRowIdx = oldProjection?.noteRowIndexById?.get(noteId)
            val nextNodeId = if (oldProjection != null && noteRowIdx != null) {
                ((noteRowIdx + 1) until oldProjection.historyRows.size).firstNotNullOfOrNull { idx ->
                    when (val row = oldProjection.historyRows[idx]) {
                        is ChatDisplayRow.Message -> row.node.id
                        is ChatDisplayRow.CollapsedGroupHeader -> row.anchorNodeId
                        is ChatDisplayRow.Note -> null
                    }
                } ?: oldProjection.liveNodeId
            } else null
            return ChatScrollAnchor.Note(noteId, after, nextNodeId, firstVisibleOffset)
        }
    }
    return null
}

/**
 * 根据变化前的 [anchor] 与变化后的行布局，算出新的滚动目标：
 * - 正停在底部时仍停在底部
 * - 正在看的消息未收起时保持原 offset；正好被收起时停在收起条顶部（offset = 0）
 * - 正在看的收起条展开或切回原文时停在第一条原消息顶部（offset = 0）
 * - 正在看的笔记在切回原文后消失时，停在它原本跟着的消息或紧邻的下一条消息顶部
 */
internal fun resolveScrollTargetAfterDisplayChange(
    anchor: ChatScrollAnchor?,
    newProjection: ChatDisplayProjection?,
    plainVisibleNodes: List<MessageNode>,
): ChatScrollTarget? {
    if (anchor == null) return null
    val totalRows = newProjection?.totalRowCount ?: plainVisibleNodes.size
    if (totalRows <= 0) return null

    fun rowIndexOfNode(nodeId: Uuid): Int? =
        if (newProjection != null) newProjection.rowIndexByNodeId[nodeId]
        else plainVisibleNodes.indexOfFirst { it.id == nodeId }.takeIf { it >= 0 }

    fun isCollapsedHeaderTarget(nodeId: Uuid): Boolean {
        val proj = newProjection ?: return false
        val rowIdx = proj.rowIndexByNodeId[nodeId] ?: return false
        return proj.historyRows.getOrNull(rowIdx) is ChatDisplayRow.CollapsedGroupHeader
    }

    return when (anchor) {
        ChatScrollAnchor.Bottom -> ChatScrollTarget(
            rowIndex = (totalRows - 1).coerceAtLeast(0),
            offset = 0,
            toBottom = true,
        )

        is ChatScrollAnchor.Message -> {
            val rowIdx = rowIndexOfNode(anchor.nodeId) ?: return null
            val offset = if (isCollapsedHeaderTarget(anchor.nodeId)) 0 else anchor.offset
            ChatScrollTarget(rowIndex = rowIdx, offset = offset)
        }

        is ChatScrollAnchor.CollapsedHeader -> {
            val proj = newProjection
            if (proj != null) {
                val headerIdx = proj.historyRows.indexOfFirst {
                    it is ChatDisplayRow.CollapsedGroupHeader && it.anchorNodeId == anchor.anchorNodeId
                }
                if (headerIdx >= 0) {
                    return ChatScrollTarget(rowIndex = headerIdx, offset = anchor.offset)
                }
            }
            val rowIdx = rowIndexOfNode(anchor.anchorNodeId) ?: return null
            ChatScrollTarget(rowIndex = rowIdx, offset = 0)
        }

        is ChatScrollAnchor.Note -> {
            val proj = newProjection
            if (proj != null) {
                val sameNoteIdx = proj.noteRowIndexById[anchor.noteId]
                if (sameNoteIdx != null) {
                    return ChatScrollTarget(rowIndex = sameNoteIdx, offset = anchor.offset)
                }
            }
            val afterUuid = anchor.afterMessageId?.let(Uuid::parseOrNull)
            val afterRow = afterUuid?.let { msgId ->
                if (proj != null) proj.rowIndexByMessageId[msgId]
                else plainVisibleNodes.indexOfFirst { it.currentMessage.id == msgId }.takeIf { it >= 0 }
            }
            if (afterRow != null) {
                return ChatScrollTarget(rowIndex = afterRow, offset = 0)
            }
            val nextRow = anchor.nextNodeId?.let(::rowIndexOfNode)
            if (nextRow != null) {
                return ChatScrollTarget(rowIndex = nextRow, offset = 0)
            }
            ChatScrollTarget(rowIndex = 0, offset = 0)
        }
    }
}

internal fun Modifier.expandedCollapsedOriginBorder(color: Color): Modifier =
    this
        .drawBehind {
            val strokePx = 2.dp.toPx()
            val x = if (layoutDirection == LayoutDirection.Rtl) size.width - strokePx else 0f
            drawRect(
                color = color,
                topLeft = Offset(x, 0f),
                size = Size(strokePx, size.height),
            )
        }
        .padding(start = 12.dp)

@Composable
internal fun ContextCollapsedMessagesRow(
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tablet = LocalTablet.current
    val homeTwoPane = LocalHomeTwoPaneDetail.current
    val readingColors = LocalReadingColors.current
    val lineColor = readingColors?.ink?.copy(alpha = 0.22f) ?: MaterialTheme.colorScheme.outlineVariant
    val mutedColor = readingColors?.ink?.copy(alpha = 0.72f) ?: MaterialTheme.colorScheme.onSurfaceVariant
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
    )
    val label = if (expanded) {
        pluralStringResource(R.plurals.chat_context_expanded_messages, count, count)
    } else {
        pluralStringResource(R.plurals.chat_context_collapsed_messages, count, count)
    }
    val a11yDescription = if (expanded) {
        pluralStringResource(R.plurals.chat_context_expanded_messages_a11y, count, count)
    } else {
        pluralStringResource(R.plurals.chat_context_collapsed_messages_a11y, count, count)
    }
    val widthMod = if (tablet?.permanentList == true || homeTwoPane) Modifier.widthIn(max = 680.dp) else Modifier

    Column(
        modifier = modifier
            .then(widthMod)
            .fillMaxWidth()
            .testTag(if (expanded) "context_collapsed_row_expanded" else "context_collapsed_row"),
    ) {
        HorizontalDivider(thickness = 0.75.dp, color = lineColor)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(onClick = onToggle)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = a11yDescription
                }
                .padding(horizontal = 4.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = null,
                modifier = Modifier
                    .size(14.dp)
                    .rotate(rotation),
                tint = mutedColor,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = mutedColor,
            )
        }
        HorizontalDivider(thickness = 0.75.dp, color = lineColor)
    }
}

@Composable
internal fun ContextAssistantNoteCard(
    note: ContextDisplay.Note,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val tablet = LocalTablet.current
    val homeTwoPane = LocalHomeTwoPaneDetail.current
    val settings = LocalSettings.current.displaySetting
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle = LocalTextStyle.current.copy(
        fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
        lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
        fontFamily = chatFontFamily,
    )
    val paper = LocalReadingColors.current
    val dark = LocalDarkMode.current
    val containerColor = when {
        paper != null -> lerp(paper.bg, paper.link, 0.10f)
        LocalAmoledStrong.current -> MaterialTheme.colorScheme.surfaceContainerLow
        else -> lerp(
            MaterialTheme.colorScheme.surfaceContainerLow,
            MaterialTheme.colorScheme.primaryContainer,
            if (dark) 0.35f else 0.55f,
        )
    }
    val titleColor = paper?.link ?: MaterialTheme.colorScheme.primary
    val widthMod = if (tablet?.permanentList == true || homeTwoPane) Modifier.widthIn(max = 680.dp) else Modifier

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = amoledOutlineBorder(),
        modifier = modifier
            .then(widthMod)
            .fillMaxWidth()
            .testTag("context_note_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.chat_context_note_title),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = titleColor,
                    modifier = Modifier.weight(1f),
                )
                GlyphIcon(
                    icon = Glyphs.Copy,
                    contentDescription = stringResource(R.string.copy),
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { context.writeClipboardText(note.text) }
                        .padding(6.dp)
                        .size(15.dp)
                        .testTag("context_note_copy"),
                    tint = titleColor,
                )
            }
            ProvideTextStyle(textStyle) {
                MessageTextTheme(paper) {
                    CompositionLocalProvider(
                        LocalSelectionActions provides null,
                        LocalBodyMarks provides null,
                        LocalTextPath provides null,
                        LocalMessageTextLayout provides null,
                    ) {
                        SelectionContainer {
                            ChatMessageBody(
                                content = note.text,
                                onClickCitation = {},
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ContextCollapsedStepsRow(
    stepCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val readingColors = LocalReadingColors.current
    val mutedColor = readingColors?.ink?.copy(alpha = 0.72f) ?: MaterialTheme.colorScheme.onSurfaceVariant
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
    )
    val label = when {
        stepCount <= 0 && expanded -> stringResource(R.string.chat_context_collapse_part)
        stepCount <= 0 -> stringResource(R.string.chat_context_collapsed_part)
        expanded -> pluralStringResource(R.plurals.chat_context_expanded_steps, stepCount, stepCount)
        else -> pluralStringResource(R.plurals.chat_context_collapsed_steps, stepCount, stepCount)
    }
    val a11yDescription = when {
        stepCount <= 0 && expanded -> stringResource(R.string.chat_context_expanded_part_a11y)
        stepCount <= 0 -> stringResource(R.string.chat_context_collapsed_part_a11y)
        expanded -> pluralStringResource(R.plurals.chat_context_expanded_steps_a11y, stepCount, stepCount)
        else -> pluralStringResource(R.plurals.chat_context_collapsed_steps_a11y, stepCount, stepCount)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onToggle)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = a11yDescription
            }
            .padding(horizontal = 2.dp, vertical = 6.dp)
            .testTag(if (expanded) "context_collapsed_steps_expanded" else "context_collapsed_steps"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = HugeIcons.ArrowRight01,
            contentDescription = null,
            modifier = Modifier
                .size(14.dp)
                .rotate(rotation),
            tint = mutedColor,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = mutedColor,
        )
    }
}

@Composable
internal fun ContextShortenedTag(
    showingOriginal: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accentColor = LocalReadingColors.current?.link ?: MaterialTheme.colorScheme.primary
    val label = stringResource(
        if (showingOriginal) R.string.chat_context_original_view_shortened
        else R.string.chat_context_shortened_view_original
    )
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = accentColor,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(role = Role.Button, onClick = onToggle)
            .padding(horizontal = 2.dp, vertical = 4.dp)
            .testTag(if (showingOriginal) "context_shortened_tag_original" else "context_shortened_tag"),
    )
}
