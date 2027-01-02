package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.board.completedAgyTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyReplyTest {
    private val ended = AcpPromptResult("end_turn", null)

    private fun reply(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    private fun tool(
        status: String,
        name: String = "acp_run_command",
        approval: ToolApprovalState = ToolApprovalState.Auto,
    ) = UIMessagePart.Tool(
        toolCallId = "t",
        toolName = name,
        input = "{}",
        approvalState = approval,
        output = if (status == "pending") emptyList() else listOf(UIMessagePart.Text("result")),
        metadata = buildJsonObject { putJsonObject(AcpParts.META_KEY) { put("status", status) } },
    )

    @Test fun invisibleCharactersAndOnlyTitleAreNotAnswers() {
        val cases = listOf(
            "", "\t\r\n\u00a0　", "\u200b\u200d\ufeff", "\u2060\u200e\ufe0f", "\u061c", "\u202a\u202e",
            "\u115f\u1160", "\u3164", "\u2800", "\uffa0", "\u034f", "\u00ad", "\u180e", "\u0308",
            "\udb40\udd00", "\ud800", "\udc00", "<rk-title>题目</rk-title>",
        )
        cases.forEachIndexed { i, text ->
            val message = UIMessage.assistant(text)
            assertEquals("case $i", AgyDelivery.EMPTY, message.agyDelivery(ended))
            assertNull("case $i", message.agyNotificationPreview())
            assertFalse("case $i", completedAgyTurn(ended, message))
        }
    }

    @Test fun bodyMustFollowTheLastToolEvenWhenWorkProtocolAcceptsItsReceipt() {
        val finished = tool("completed")
        val onlyTool = reply(finished)
        assertTrue(completedAgyTurn(ended, onlyTool))
        assertEquals(AgyDelivery.EMPTY, onlyTool.agyDelivery(ended))
        val thought = UIMessagePart.Reasoning("thinking")
        val plan = tool("completed", AcpParts.PLAN_TOOL)
        assertEquals(AgyDelivery.EMPTY, reply(plan).agyDelivery(ended))
        assertEquals(AgyDelivery.EMPTY, reply(thought).agyDelivery(ended))
        val oldText = UIMessagePart.Text("先检查。")
        val empty = reply(oldText, finished, thought, UIMessagePart.Text("　\u2060"))
        assertEquals(AgyDelivery.EMPTY, empty.agyDelivery(ended))
        assertNull(empty.agyNotificationPreview())
        val done = reply(oldText, finished, thought, UIMessagePart.Text("已核查。\n<rk-title>题目</rk-title>"))
        assertEquals(AgyDelivery.ANSWER, done.agyDelivery(ended))
        assertEquals("已核查。", done.agyNotificationPreview())
    }

    @Test fun waitingForAnActionIsNeitherAnEmptyReplyNorACompletedAnswer() {
        val awaiting = listOf(
            tool("pending", approval = ToolApprovalState.Pending),
            tool("pending", AcpParts.ASK_QUESTION),
            tool("background"),
        )
        for (card in awaiting) {
            val message = reply(UIMessagePart.Text("准备工作"), card)
            assertEquals(AgyDelivery.WAITING, message.agyDelivery(ended))
            assertNull(message.agyNotificationPreview())
        }
        assertEquals(AgyDelivery.WAITING, reply().agyDelivery(ended.copy(parked = true)))
        assertEquals(AgyDelivery.INCOMPLETE, reply().agyDelivery(ended.copy(handoffUncertain = true)))
        assertEquals(AgyDelivery.EMPTY, reply(tool("failed")).agyDelivery(ended))
    }

    @Test fun executorFailuresIncludeConstructingAnExecutorThatStillEndsNormally() {
        for (warning in listOf(
            "\n⚠ agent executor error: cause",
            "\n⚠ failed to construct executor: missing tool",
            "\n⚠ agent executor error: generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted after 4 attempts\n",
        )) {
            val message = UIMessage.assistant(warning)
            assertEquals(AgyDelivery.INTERNAL_ERROR, message.agyDelivery(ended))
            assertNull(message.agyNotificationPreview())
            assertFalse(completedAgyTurn(ended, message))
        }
        assertTrue(
            "\n⚠ agent executor error: generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted after 4 attempts\n"
                .isAgyOutputLimitError(),
        )
        assertFalse("\n⚠ agent executor error: generic failure".isAgyOutputLimitError())
        assertEquals(AgyDelivery.ANSWER, UIMessage.assistant("⚠ 正常提醒").agyDelivery(ended))
        assertEquals(AgyDelivery.ANSWER, UIMessage.assistant("正文\n⚠ failed to construct executor: missing tool").agyDelivery(ended))
        assertEquals(AgyDelivery.ANSWER, UIMessage.assistant("举例 ⚠ agent executor error: 说明").agyDelivery(ended))
        assertEquals(AgyDelivery.ANSWER, UIMessage.assistant("举例 ⚠ failed to construct executor: 说明").agyDelivery(ended))
    }

    @Test fun splitWarningsSurviveChunkBoundariesWithoutRetainingTheWholeReply() {
        for (warning in listOf("⚠ agent executor error:", "⚠ failed to construct executor:")) {
            for (position in 1 until warning.length) {
                val prefix = ("earlier text\n" + warning.take(position)).endingAgyErrorPrefix()
                assertEquals(warning.take(position), prefix)
                assertTrue((prefix + warning.drop(position) + " detail").hasAgyExecutorError())
            }
        }
        assertEquals("", "⚠ 正常提醒".endingAgyErrorPrefix())
    }

    @Test fun cancelledUncertainAndUnconfirmedRepliesDoNotQualify() {
        val message = UIMessage.assistant("部分内容")
        assertEquals(AgyDelivery.INCOMPLETE, message.agyDelivery(ended.copy(hasExplicitStopReason = false)))
        assertEquals(AgyDelivery.INCOMPLETE, message.agyDelivery(ended.copy(stopReason = "cancelled")))
        assertNull(message.copy(stopReason = MessageStopReason.INCOMPLETE).agyNotificationPreview())
        assertNull(message.copy(cliHistoryStatus = "uncertain").agyNotificationPreview())
    }

    @Test fun previewsPreserveVisibleUnicodeAndNeverSplitEmoji() {
        for (word in listOf("中", "👩‍💻", "👍🏽", "🇫🇷", "𠮷", "a\u0308", "פ", "😀", "❤︎", "1️⃣", "。", "…", "0", "؟")) {
            val message = UIMessage.assistant("\u200b".repeat(80) + word.repeat(51))
            assertEquals(AgyDelivery.ANSWER, message.agyDelivery(ended))
            assertEquals(word.repeat(50), message.agyNotificationPreview())
        }
        assertEquals("例子 <rk-title>标题</rk-title> 结尾",
            UIMessage.assistant("例子 <rk-title>标题</rk-title> 结尾").agyNotificationPreview())
    }

    @Test fun contentSafetyWarningAndExplicitAgyEndFollowUnifiedDeliveryRules() {
        val safety = UIMessage.assistant("\n$AGY_CONTENT_SAFETY_ERROR.\n")
        assertEquals(AgyDelivery.INTERNAL_ERROR, safety.agyDelivery(ended))
        assertNull(safety.agyNotificationPreview())
        assertEquals(AgyDelivery.ANSWER, safety.agyDelivery(ended, verifiedModelText = true))
        assertEquals(AGY_CONTENT_SAFETY_ERROR.take(50), safety.agyNotificationPreview(verifiedModelText = true))

        // Online agyEnd dispatches BEFORE stopReason check
        val blocked = UIMessage.assistant("先前部分正文").copy(stopReason = MessageStopReason.CONTENT_FILTER)
        assertEquals(
            AgyDelivery.INTERNAL_ERROR,
            blocked.agyDelivery(ended.copy(agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER))),
        )
        assertEquals(
            AgyDelivery.INCOMPLETE,
            blocked.agyDelivery(ended.copy(agyEnd = AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE))),
        )
    }
}
