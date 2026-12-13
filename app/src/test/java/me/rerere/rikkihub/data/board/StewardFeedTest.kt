package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.dice.DiceResult
import me.rerere.rikkihub.data.cli.AcpParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StewardFeedTest {
    private fun chat(count: Int) = List(count) { if (it % 2 == 0) UIMessage.user("u$it") else UIMessage.assistant("a$it") }

    private fun fedAt(path: List<UIMessage>) = StewardFeed.feed(path, null).fedPath

    private fun text(feed: StewardFeed.Feed) = feed.chunks.joinToString("\n\n")

    @Test fun appendedMessagesAreFedAlone() {
        val path = chat(5)
        val text = text(StewardFeed.feed(path, fedAt(path.take(3))))
        assertEquals("[第 4 条 · 助手]\na3\n\n[第 5 条 · 用户]\nu4", text)
    }

    @Test fun nothingNewFeedsNothingButKeepsThePath() {
        val path = chat(4)
        val feed = StewardFeed.feed(path, fedAt(path))
        assertTrue(feed.chunks.isEmpty())
        assertEquals(fedAt(path), feed.fedPath)
    }

    @Test fun editingAMiddleMessageRefeedsFromIt() {
        val path = chat(5)
        val edited = path.toMutableList().also { it[1] = it[1].copy(parts = listOf(UIMessagePart.Text("a1 edited"))) }
        val text = text(StewardFeed.feed(edited, fedAt(path)))
        assertTrue(text, text.startsWith("主会话自第 2 条起改为：\n\n[第 2 条 · 助手]\na1 edited\n\n[第 3 条 · 用户]\nu2"))
        assertTrue(text.endsWith("[第 5 条 · 用户]\nu4"))
    }

    @Test fun regeneratingTheLastReplyRefeedsOnlyIt() {
        val path = chat(4)
        val regenerated = path.dropLast(1) + UIMessage.assistant("a3 again")
        assertEquals("主会话自第 4 条起改为：\n\n[第 4 条 · 助手]\na3 again", text(StewardFeed.feed(regenerated, fedAt(path))))
    }

    @Test fun switchingToAShorterBranchSaysWhatWasRemoved() {
        val path = chat(6)
        assertEquals("主会话删除了第 5 条起的消息，现在共 4 条。", text(StewardFeed.feed(path.take(4), fedAt(path))))
    }

    @Test fun switchingBranchesRefeedsFromTheFork() {
        val path = chat(4)
        val other = path.take(2) + UIMessage.user("other u2") + UIMessage.assistant("other a3")
        val text = text(StewardFeed.feed(other, fedAt(path)))
        assertTrue(text, text.startsWith("主会话自第 3 条起改为：\n\n[第 3 条 · 用户]\nother u2"))
    }

    @Test fun aNewCompressionPointIsFedFromItsSummary() {
        val path = chat(8)
        val checkpoint = UIMessage.user("前情摘要").copy(isContextCheckpoint = true)
        val compressed = path.take(5) + checkpoint + path.drop(5)
        val text = text(StewardFeed.feed(compressed, fedAt(path)))
        assertTrue(text, text.startsWith("主会话压缩了更早的内容：第 6 条是摘要"))
        assertTrue(text, text.contains("[第 6 条 · 压缩摘要]\n前情摘要\n\n[第 7 条 · 助手]\na5"))
    }

    @Test fun aNewClearPointIsNamed() {
        val path = chat(4)
        val clear = UIMessage(
            role = MessageRole.USER,
            parts = emptyList(),
            isContextCheckpoint = true,
            checkpointMeta = ContextCheckpointMetadata(kind = ContextCheckpointKind.CLEAR),
        )
        val text = text(StewardFeed.feed(path.take(2) + clear + path.drop(2), fedAt(path)))
        assertTrue(text, text.startsWith("主会话在第 3 条清空了上下文"))
        assertTrue(text, text.contains("[第 3 条 · 清空上下文]\n\n[第 4 条 · 用户]\nu2"))
    }

    @Test fun anEditBeforeTheLastCompressionPointIsFedFromThatPoint() {
        val path = chat(4) + UIMessage.user("摘要").copy(isContextCheckpoint = true) + chat(2)
        val edited = path.toMutableList().also { it[0] = it[0].copy(parts = listOf(UIMessagePart.Text("u0 edited"))) }
        val text = text(StewardFeed.feed(edited, fedAt(path)))
        assertTrue(text, text.startsWith("主会话自第 1 条起有改动，在最近的压缩点之前"))
        assertFalse("nothing before the compression point", text.contains("u0 edited"))
        assertTrue(text, text.contains("[第 5 条 · 压缩摘要]\n摘要"))
    }

    @Test fun reasoningAndMetadataChangesAreNotRewrites() {
        val path = chat(3)
        val changed = path.toMutableList().also {
            it[1] = it[1].copy(
                parts = listOf(UIMessagePart.Reasoning("thinking")) +
                    it[1].parts.map { part -> (part as UIMessagePart.Text).copy(metadata = buildJsonObject { put("x", 1) }) },
            )
        }
        assertTrue(StewardFeed.feed(changed, fedAt(path)).chunks.isEmpty())
    }

    @Test fun toolCallsAndResultsAreFedVerbatim() {
        val input = """{"path":"a.md","content":"第一行\n第二行 \"引号\""}"""
        val reply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("写好了"),
                UIMessagePart.Tool(
                    toolCallId = "c1",
                    toolName = "workspace_write_file",
                    input = input,
                    output = listOf(UIMessagePart.Text("ok: 2 lines")),
                ),
                UIMessagePart.Tool(toolCallId = "c2", toolName = "rm", input = "{}", approvalState = ToolApprovalState.Denied("no")),
            ),
        )
        val text = text(StewardFeed.feed(listOf(reply), emptyList()))
        assertTrue(text, text.contains("写好了\n[工具 workspace_write_file] 参数：$input\n[结果] ok: 2 lines"))
        assertTrue(text, text.contains("[工具 rm] 参数：{}\n[结果] 用户拒绝了这次调用"))
    }

    @Test fun acpToolsShowTitleDiffAndOutput() {
        val tool = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = AcpParts.TOOL_PREFIX + "edit",
            input = """{"file":"x.kt"}""",
            output = listOf(UIMessagePart.Text("edited")),
            metadata = buildJsonObject {
                putJsonObject(AcpParts.META_KEY) {
                    put("title", "Edit x.kt")
                    put("status", "completed")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "diff")
                            put("path", "x.kt")
                            put("oldText", "old line")
                            put("newText", "new line")
                        })
                    })
                }
            },
        )
        val text = text(StewardFeed.feed(listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))), emptyList()))
        assertTrue(text, text.contains("[工具 Edit x.kt] 参数：{\"file\":\"x.kt\"}"))
        assertTrue(text, text.contains("-old line") && text.contains("+new line"))
        assertTrue(text, text.contains("[结果] edited"))
    }

    @Test fun localCommandExchangesAreLeftOut() {
        val local = UIMessagePart.Tool(
            toolCallId = "l1",
            toolName = AcpParts.TOOL_PREFIX + "shell",
            input = "{}",
            output = listOf(UIMessagePart.Text("files")),
            metadata = buildJsonObject { putJsonObject(AcpParts.META_KEY) { put("local", true) } },
        )
        val path = listOf(UIMessage.user("!ls"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(local)), UIMessage.user("hi"))
        assertEquals("[第 3 条 · 用户]\nhi", text(StewardFeed.feed(path, emptyList())))
    }

    @Test fun diceResultsAreFedWithTheUserMessage() {
        val result = DiceResult(id = "d", name = "命运", tag = "fate", position = DicePosition.USER_BOTTOM, roll = "1–20", value = 17)
        val message = UIMessage(role = MessageRole.USER, parts = DiceRecord.attach(listOf(UIMessagePart.Text("我推门")), listOf(result)))
        assertEquals("[第 1 条 · 用户]\n我推门\n本轮冻结骰子结果：命运（1–20）=17", text(StewardFeed.feed(listOf(message), emptyList())))
    }

    @Test fun firstFeedTakesTheLastTwentyAfterTheCompressionPoint() {
        val long = chat(30)
        val first = StewardFeed.feed(long, null)
        val text = text(first)
        assertTrue(text, text.startsWith("此前还有 10 条消息未提供。\n\n[第 11 条 · 用户]\nu10"))
        assertEquals(30, first.fedPath.size)
        // The next feed is incremental: only the new message, not a rewrite from the start.
        val more = long + UIMessage.assistant("next")
        assertEquals("[第 31 条 · 助手]\nnext", text(StewardFeed.feed(more, first.fedPath)))

        val compressed = chat(6) + UIMessage.user("摘要").copy(isContextCheckpoint = true) + chat(3)
        assertTrue(text(StewardFeed.feed(compressed, null)).startsWith("此前还有 6 条消息未提供。\n\n[第 7 条 · 压缩摘要]\n摘要"))
    }

    @Test fun firstFeedShrinksToFitButKeepsOneMessage() {
        val path = chat(10)
        val fitted = text(StewardFeed.feed(path, null) { it.length < 40 })
        assertTrue(fitted, fitted.startsWith("此前还有 8 条消息未提供。"))
        val none = text(StewardFeed.feed(path, null) { false })
        assertEquals("此前还有 9 条消息未提供。\n\n[第 10 条 · 助手]\na9", none)
    }

    @Test fun chunksPackWholeMessagesUpToTheLimit() {
        val pieces = listOf("a".repeat(40), "b".repeat(40), "c".repeat(40))
        val chunks = StewardFeed.chunk(pieces, limit = 90)
        assertEquals(listOf("a".repeat(40) + "\n\n" + "b".repeat(40), "c".repeat(40)), chunks)
    }

    @Test fun anOversizedMessageIsSplitAtLinesThenCharacters() {
        val lines = List(30) { "行$it" + "字".repeat(10) }.joinToString("\n")
        val hugeLine = "长".repeat(200)
        val limit = 120
        val chunks = StewardFeed.chunk(listOf("head", lines + "\n" + hugeLine), limit)
        chunks.forEach { assertTrue("${it.toByteArray().size} bytes", it.toByteArray().size <= limit) }
        assertTrue(chunks.drop(1).all { it.contains("（续）\n") })
        val rejoined = chunks.joinToString("") { it.replace("head\n\n", "").replace("（续）\n", "").replace("\n\n", "") }
        assertEquals((lines + hugeLine).replace("\n", ""), rejoined.replace("\n", ""))
    }

    @Test fun boardNoticesReportSwitchesUserEditsAndFlags() {
        val panel = BoardPanel(id = "p", title = "角色", type = BoardPanelType.FREE, contentHash = "h1")
        val before = BoardSnapshot(panels = listOf(panel), state = buildJsonObject { put("hp", 10) })
        val after = BoardSnapshot(
            panels = listOf(panel.copy(contentHash = "h2"), panel.copy(id = "q", title = "地图")),
            state = buildJsonObject { put("hp", 10); put("hidden", "伏兵") },
        )
        val flags = StewardFeed.Flags()
        fun notices(
            fedBoardId: String? = "b",
            boardId: String? = "b",
            fedFlags: StewardFeed.Flags? = flags,
            now: StewardFeed.Flags = flags,
            reveal: Boolean = false,
        ) = StewardFeed.boardNotices(fedBoardId, before, fedFlags, boardId, "新板", after, now, reveal)

        assertEquals(listOf("用户手动改了看板：新增面板「地图」；改了面板「角色」。"), notices())
        assertEquals("hidden state counts only in GM view", listOf("用户手动改了看板：新增面板「地图」；改了面板「角色」；改了状态。"), notices(reveal = true))
        assertEquals(listOf("看板换成了「新板」。"), notices(fedBoardId = "a"))
        assertEquals(listOf("这个会话现在没有看板了。"), notices(boardId = null))
        assertEquals("nothing before the first feed", emptyList<String>(), notices(fedFlags = null))
        val switched = notices(now = StewardFeed.Flags(locked = true, mainAware = false))
        assertEquals(3, switched.size)
        assertTrue(switched[1], switched[1].startsWith("用户锁定了看板"))
        assertTrue(switched[2], switched[2].startsWith("用户关闭了「主会话知道看板」"))
    }
}
