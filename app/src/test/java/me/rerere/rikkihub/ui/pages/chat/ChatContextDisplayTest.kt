package me.rerere.rikkihub.ui.pages.chat

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.message.MessagePartBlock
import me.rerere.rikkihub.ui.components.message.groupMessageParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatContextDisplayTest {

    private fun userNode(text: String, id: Uuid = Uuid.random()): MessageNode =
        MessageNode(messages = listOf(UIMessage(id = id, role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))))

    private fun assistantNode(parts: List<UIMessagePart>, id: Uuid = Uuid.random()): MessageNode =
        MessageNode(messages = listOf(UIMessage(id = id, role = MessageRole.ASSISTANT, parts = parts)))

    private fun noticeNode(text: String = "notice"): MessageNode =
        MessageNode(messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Notice("notice", text)))))

    private fun toolPart(name: String, output: String = "ok"): UIMessagePart.Tool =
        UIMessagePart.Tool(
            toolCallId = Uuid.random().toString(),
            toolName = name,
            input = "{}",
            output = listOf(UIMessagePart.Text(output)),
        )

    @Test
    fun consecutiveCollapsedMessagesMergeAndKeepNotesInOrder() {
        val n0 = userNode("u0")
        val n1 = assistantNode(listOf(UIMessagePart.Text("a1")))
        val notice = noticeNode()
        val n2 = userNode("u2")
        val n3 = assistantNode(listOf(UIMessagePart.Text("a3")))
        val n4 = userNode("u4")
        val allNodes = listOf(n0, n1, notice, n2, n3, n4)

        val noteTop = ContextDisplay.Note(id = "note-top", after = null, text = "置顶笔记")
        val noteInGroup1 = ContextDisplay.Note(id = "note-g1", after = n1.currentMessage.id.toString(), text = "组内笔记1")
        val noteInGroup2 = ContextDisplay.Note(id = "note-g2", after = n2.currentMessage.id.toString(), text = "组内笔记2")
        val noteAfter3 = ContextDisplay.Note(id = "note-3", after = n3.currentMessage.id.toString(), text = "第3条后笔记")

        val display = ContextDisplay(
            collapsed = setOf(n1.currentMessage.id.toString(), n2.currentMessage.id.toString()),
            notes = listOf(noteTop, noteInGroup1, noteInGroup2, noteAfter3),
        )

        // 收起态：noteTop(0), n0(1), collapsed[n1,n2](2), noteG1(3), noteG2(4), n3(5), note3(6), n4(7)
        val collapsed = buildChatDisplayProjection(
            allNodes = allNodes,
            historyCount = allNodes.size,
            display = display,
            expandedGroups = emptySet(),
        )
        assertEquals(8, collapsed.historyRows.size)
        assertEquals(ChatDisplayRow.Note(noteTop), collapsed.historyRows[0])
        assertEquals(n0.id, (collapsed.historyRows[1] as ChatDisplayRow.Message).node.id)
        val header = collapsed.historyRows[2] as ChatDisplayRow.CollapsedGroupHeader
        assertEquals(n1.id, header.anchorNodeId)
        assertEquals(2, header.count)
        assertFalse(header.expanded)
        assertEquals(ChatDisplayRow.Note(noteInGroup1), collapsed.historyRows[3])
        assertEquals(ChatDisplayRow.Note(noteInGroup2), collapsed.historyRows[4])
        assertEquals(n3.id, (collapsed.historyRows[5] as ChatDisplayRow.Message).node.id)
        assertEquals(ChatDisplayRow.Note(noteAfter3), collapsed.historyRows[6])
        assertEquals(n4.id, (collapsed.historyRows[7] as ChatDisplayRow.Message).node.id)

        // 映射：组内两条都指向收起条（行 2）
        assertEquals(1, collapsed.rowIndexByOriginalIndex[0])
        assertEquals(2, collapsed.rowIndexByOriginalIndex[1])
        assertNull(collapsed.rowIndexByOriginalIndex[2]) // notice-only
        assertEquals(2, collapsed.rowIndexByOriginalIndex[3])
        assertEquals(5, collapsed.rowIndexByOriginalIndex[4])
        assertEquals(7, collapsed.rowIndexByOriginalIndex[5])
        assertEquals(n1.id, collapsed.collapsedGroupByNodeId[n1.id])
        assertEquals(n1.id, collapsed.collapsedGroupByNodeId[n2.id])

        // 展开态：noteTop(0), n0(1), header(2), n1(3), n2(4), noteG1(5), noteG2(6), n3(7), note3(8), n4(9)
        val expanded = buildChatDisplayProjection(
            allNodes = allNodes,
            historyCount = allNodes.size,
            display = display,
            expandedGroups = setOf(n1.id),
        )
        assertEquals(10, expanded.historyRows.size)
        assertTrue((expanded.historyRows[2] as ChatDisplayRow.CollapsedGroupHeader).expanded)
        val expandedN1 = expanded.historyRows[3] as ChatDisplayRow.Message
        val expandedN2 = expanded.historyRows[4] as ChatDisplayRow.Message
        assertEquals(n1.id, expandedN1.node.id)
        assertTrue(expandedN1.inExpandedGroup)
        assertEquals(n2.id, expandedN2.node.id)
        assertTrue(expandedN2.inExpandedGroup)
        assertEquals(3, expanded.rowIndexByOriginalIndex[1])
        assertEquals(4, expanded.rowIndexByOriginalIndex[3])
        assertEquals(5, expanded.noteRowIndexById["note-g1"])
        assertEquals(7, expanded.rowIndexByOriginalIndex[4])
    }

    @Test
    fun segmentMessagePartsCountsToolStepsAndHandlesNonToolCollapse() {
        val parts = listOf(
            UIMessagePart.Reasoning("think 1"),
            toolPart("read_file"),
            UIMessagePart.Notice("notice", "internal"),
            toolPart("search"),
            UIMessagePart.Text("kept text"),
            UIMessagePart.Text("collapsed text without tool"),
            toolPart("edit_file", output = "full log"),
            UIMessagePart.Text("original long"),
        )
        val marks = listOf(
            ContextDisplay.Part(ContextDisplay.Kind.COLLAPSE),
            ContextDisplay.Part(ContextDisplay.Kind.COLLAPSE),
            ContextDisplay.Part(ContextDisplay.Kind.KEEP), // Notice is hidden, must not split COLLAPSE run
            ContextDisplay.Part(ContextDisplay.Kind.COLLAPSE),
            ContextDisplay.Part(ContextDisplay.Kind.KEEP),
            ContextDisplay.Part(ContextDisplay.Kind.COLLAPSE),
            ContextDisplay.Part(ContextDisplay.Kind.TOOL_OUTPUT, "short output"),
            ContextDisplay.Part(ContextDisplay.Kind.TEXT, "shortened"),
        )

        val segments = segmentMessageParts(parts, marks)
        assertEquals(4, segments.size)

        val firstCollapsed = segments[0] as PartDisplaySegment.Collapsed
        assertEquals(0, firstCollapsed.firstPartIndex)
        assertEquals(2, firstCollapsed.stepCount)
        assertEquals(listOf(0, 1, 3), firstCollapsed.entries.map { it.partIndex })

        val kept = segments[1] as PartDisplaySegment.Visible
        assertEquals(listOf(4), kept.entries.map { it.partIndex })

        val noToolCollapsed = segments[2] as PartDisplaySegment.Collapsed
        assertEquals(5, noToolCollapsed.firstPartIndex)
        assertEquals(0, noToolCollapsed.stepCount)

        val tail = segments[3] as PartDisplaySegment.Visible
        assertEquals(listOf(6, 7), tail.entries.map { it.partIndex })
        assertEquals(ContextDisplay.Kind.TOOL_OUTPUT, tail.entries[0].mark.kind)
        assertEquals("short output", tail.entries[0].mark.text)
        assertEquals(ContextDisplay.Kind.TEXT, tail.entries[1].mark.kind)
        assertEquals("shortened", tail.entries[1].mark.text)
    }

    @Test
    fun segmentMessagePartsFallsBackToKeepWhenMarksShorterThanParts() {
        val parts = listOf(UIMessagePart.Text("a"), UIMessagePart.Text("b"))
        val marks = listOf(ContextDisplay.Part(ContextDisplay.Kind.TEXT, "short a"))
        val segments = segmentMessageParts(parts, marks)
        assertEquals(1, segments.size)
        val vis = segments[0] as PartDisplaySegment.Visible
        assertEquals(ContextDisplay.Kind.TEXT, vis.entries[0].mark.kind)
        assertEquals(ContextDisplay.Kind.KEEP, vis.entries[1].mark.kind)
    }

    @Test
    fun resolvePartRevealForJumpRevealsShortenedTextOrCollapsedRun() {
        val parts = listOf(
            UIMessagePart.Reasoning("r"),
            UIMessagePart.Text("hidden text"),
            UIMessagePart.Text("shortened original"),
            UIMessagePart.Text("kept"),
        )
        val marks = listOf(
            ContextDisplay.Part(ContextDisplay.Kind.COLLAPSE),
            ContextDisplay.Part(ContextDisplay.Kind.COLLAPSE),
            ContextDisplay.Part(ContextDisplay.Kind.TEXT, "short"),
            ContextDisplay.Part(ContextDisplay.Kind.KEEP),
        )

        val hitCollapsed = resolvePartRevealForJump(parts, marks, targetPartIndex = 1)
        assertEquals(setOf(0), hitCollapsed.collapsedRuns)
        assertTrue(hitCollapsed.originalTextParts.isEmpty())

        val hitShortened = resolvePartRevealForJump(parts, marks, targetPartIndex = 2)
        assertTrue(hitShortened.collapsedRuns.isEmpty())
        assertEquals(setOf(2), hitShortened.originalTextParts)

        val hitKept = resolvePartRevealForJump(parts, marks, targetPartIndex = 3)
        assertTrue(hitKept.originalTextParts.isEmpty())
        assertTrue(hitKept.collapsedRuns.isEmpty())

        val revealAll = resolvePartRevealForJump(parts, marks, revealAll = true)
        assertEquals(setOf(0), revealAll.collapsedRuns)
        assertEquals(setOf(2), revealAll.originalTextParts)
    }

    @Test
    fun visibleMessageTextFollowsCurrentRenderedState() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("collapsed part"),
                UIMessagePart.Text("original body"),
                UIMessagePart.Text("untouched tail"),
            ),
        )
        val marks = listOf(
            ContextDisplay.Part(ContextDisplay.Kind.COLLAPSE),
            ContextDisplay.Part(ContextDisplay.Kind.TEXT, "short body"),
            ContextDisplay.Part(ContextDisplay.Kind.KEEP),
        )

        // 默认态：收起段不复制，改短段复制精简文本
        assertEquals("short body\nuntouched tail", visibleMessageText(message, marks))

        // 切回原文后复制原文
        assertEquals(
            "original body\nuntouched tail",
            visibleMessageText(message, marks, expandedOriginalParts = setOf(1)),
        )

        // 展开收起段后包含收起段原文
        assertEquals(
            "collapsed part\nshort body\nuntouched tail",
            visibleMessageText(message, marks, expandedCollapsedRuns = setOf(0)),
        )

        // 无变化走原始 toText()
        assertEquals(message.toText(), visibleMessageText(message, partMarks = null))

        // 助手精简正文同样剥离尾部 <rk-title> 标记，用户消息保持原样
        val titledAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("original")),
        )
        val titledMarks = listOf(
            ContextDisplay.Part(ContextDisplay.Kind.TEXT, "精简结论\n<rk-title>标题</rk-title>"),
        )
        assertEquals("精简结论", visibleMessageText(titledAssistant, titledMarks))

        val titledUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("original")),
        )
        assertEquals("精简结论\n<rk-title>标题</rk-title>", visibleMessageText(titledUser, titledMarks))
    }

    @Test
    fun anchorNodeForRowSavesCollapsedFirstMessageAndPrecedingMessageForNote() {
        val n0 = userNode("u0")
        val n1 = assistantNode(listOf(UIMessagePart.Text("a1")))
        val n2 = userNode("u2")
        val n3 = assistantNode(listOf(UIMessagePart.Text("a3")))
        val allNodes = listOf(n0, n1, n2, n3)
        val topNote = ContextDisplay.Note(id = "n-top", after = null, text = "置顶")
        val midNote = ContextDisplay.Note(id = "n-mid", after = n2.currentMessage.id.toString(), text = "中段")
        val display = ContextDisplay(
            collapsed = setOf(n1.currentMessage.id.toString(), n2.currentMessage.id.toString()),
            notes = listOf(topNote, midNote),
        )
        // rows: topNote(0), n0(1), collapsed[n1,n2](2), midNote(3), n3(4)
        val proj = buildChatDisplayProjection(allNodes, allNodes.size, display, emptySet())

        // 普通消息保留偏移
        assertEquals(n0 to true, proj.anchorNodeForRow(1, n0.id, null))
        // 收起行存组内第一条 n1，偏移归 0
        assertEquals(
            n1 to false,
            proj.anchorNodeForRow(2, "$CONTEXT_COLLAPSED_ROW_KEY_PREFIX${n1.id}", null),
        )
        // 笔记存前面那条（收起行的组内第一条 n1），偏移归 0
        assertEquals(
            n1 to false,
            proj.anchorNodeForRow(3, "${CONTEXT_NOTE_ROW_KEY_PREFIX}n-mid", null),
        )
        // 置顶笔记前面没有消息，退回后面第一条 n0，偏移归 0
        assertEquals(
            n0 to false,
            proj.anchorNodeForRow(0, "${CONTEXT_NOTE_ROW_KEY_PREFIX}n-top", null),
        )
        // key 不匹配或列表尚未排版（expectedKey == null）均返回 null，不覆写已存阅读位置
        assertNull(proj.anchorNodeForRow(2, n1.id, null))
        assertNull(proj.anchorNodeForRow(0, null, null))
        assertNull(proj.anchorNodeForRow(1, null, null))
        assertNull(proj.anchorNodeForRow(2, null, null))
        assertNull(proj.anchorNodeForRow(3, null, null))

        // 阅读设置取样例允许不传 key，消息行 / 收起行 / 笔记行均能解析出样例节点
        assertEquals(n0, proj.sampleNodeAtRow(0, null))
        assertEquals(n0, proj.sampleNodeAtRow(1, null))
        assertEquals(n1, proj.sampleNodeAtRow(2, null))
        assertEquals(n1, proj.sampleNodeAtRow(3, null))
        assertEquals(n3, proj.sampleNodeAtRow(4, null))

        // 没整理过的对话（displayProjection == null）未排版时也必须返回 null，与 2.166.1 一致
        val plainRows = ChatRows(
            initial = me.rerere.rikkihub.data.model.Conversation(
                assistantId = Uuid.random(),
                messageNodes = listOf(n0, n1),
            ),
        )
        assertNull(plainRows.anchorForSave(0, null))
        assertNull(plainRows.anchorForSave(0, n1.id))
        assertEquals(n0 to true, plainRows.anchorForSave(0, n0.id))
        assertEquals(n0, plainRows.sampleNodeAtRow(0))
    }

    @Test
    fun groupMessagePartsMatchesDelegatedVisiblePartGrouping() {
        val parts = listOf(
            UIMessagePart.Reasoning("step 1"),
            UIMessagePart.Reasoning("step 2"),
            toolPart("search", "ok"),
            UIMessagePart.Notice("n", "hidden"),
            UIMessagePart.Text("answer"),
        )
        val blocks = parts.groupMessageParts()
        assertEquals(2, blocks.size)
        val thinking = blocks[0] as MessagePartBlock.ThinkingBlock
        assertEquals(2, thinking.steps.size)
        val content = blocks[1] as MessagePartBlock.ContentBlock
        assertEquals(4, content.index)
        assertNull(content.shortenedText)
    }

    @Test
    fun scrollAnchorPreservesBottomCurrentMessageAndCollapsedReplacement() {
        val n0 = userNode("u0")
        val n1 = assistantNode(listOf(UIMessagePart.Text("a1")))
        val n2 = userNode("u2")
        val n3 = assistantNode(listOf(UIMessagePart.Text("a3")))
        val allNodes = listOf(n0, n1, n2, n3)
        val note = ContextDisplay.Note(id = "n-after-2", after = n2.currentMessage.id.toString(), text = "笔记")
        val display = ContextDisplay(
            collapsed = setOf(n1.currentMessage.id.toString(), n2.currentMessage.id.toString()),
            notes = listOf(note),
        )
        val projection = buildChatDisplayProjection(allNodes, allNodes.size, display, emptySet())
        // projection rows: n0(0), collapsed[n1,n2](1), note(2), n3(3)

        // 1. 原本停在底部 -> 仍停在底部
        val bottomAnchor = captureChatScrollAnchor(
            atBottom = true,
            canScrollBackward = true,
            firstVisibleKey = n3.id,
            firstVisibleOffset = 40,
            oldProjection = null,
        )
        val bottomTarget = resolveScrollTargetAfterDisplayChange(bottomAnchor, projection, allNodes)
        assertNotNull(bottomTarget)
        assertTrue(bottomTarget!!.toBottom)
        assertEquals(3, bottomTarget.rowIndex)

        // 2. 正在看 n3（未收起）-> 移到新行 3，保留 offset 55
        val msgAnchor = captureChatScrollAnchor(
            atBottom = false,
            canScrollBackward = true,
            firstVisibleKey = n3.id,
            firstVisibleOffset = 55,
            oldProjection = null,
        )
        val msgTarget = resolveScrollTargetAfterDisplayChange(msgAnchor, projection, allNodes)
        assertEquals(ChatScrollTarget(rowIndex = 3, offset = 55), msgTarget)

        // 3. 正在看 n2（正好被收起）-> 停在收起条（行 1），offset 归 0
        val collapsedAnchor = captureChatScrollAnchor(
            atBottom = false,
            canScrollBackward = true,
            firstVisibleKey = n2.id,
            firstVisibleOffset = 120,
            oldProjection = null,
        )
        val collapsedTarget = resolveScrollTargetAfterDisplayChange(collapsedAnchor, projection, allNodes)
        assertEquals(ChatScrollTarget(rowIndex = 1, offset = 0), collapsedTarget)

        // 4. 正在看收起条，切回原文（newProjection = null）-> 停在组内第一条原消息 n1（行 1）
        val headerAnchor = captureChatScrollAnchor(
            atBottom = false,
            canScrollBackward = true,
            firstVisibleKey = "$CONTEXT_COLLAPSED_ROW_KEY_PREFIX${n1.id}",
            firstVisibleOffset = 10,
            oldProjection = projection,
        )
        val backToOrigTarget = resolveScrollTargetAfterDisplayChange(headerAnchor, null, allNodes)
        assertEquals(ChatScrollTarget(rowIndex = 1, offset = 0), backToOrigTarget)

        // 5. 正在看笔记，切回原文（笔记消失）-> 停在 after 指向的 n2（行 2）
        val noteAnchor = captureChatScrollAnchor(
            atBottom = false,
            canScrollBackward = true,
            firstVisibleKey = "$CONTEXT_NOTE_ROW_KEY_PREFIX${note.id}",
            firstVisibleOffset = 20,
            oldProjection = projection,
        )
        val noteBackTarget = resolveScrollTargetAfterDisplayChange(noteAnchor, null, allNodes)
        assertEquals(ChatScrollTarget(rowIndex = 2, offset = 0), noteBackTarget)
    }
}
