package me.rerere.rikkihub.data.board

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.CompressionSummaryTruncatedException
import me.rerere.rikkihub.data.ai.CompressionToolCallException
import me.rerere.rikkihub.data.cli.AGY_CONTENT_SAFETY_ERROR
import me.rerere.rikkihub.data.cli.AGY_EXECUTOR_ERROR
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpSessionChannelTest.FakeAgent
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.service.CompressErrorCodes
import me.rerere.rikkihub.service.CompressRejectedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class AgySummaryTest {
    @get:Rule val temp = TemporaryFolder()
    private val cli = ConversationCliSession(agentId = CliAgent.AGY)
    private val target = BoardAgyHost.Target("host", null,
        CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }.copy(maxMessageBytes = 36_000), cli)
    private val conversation = Conversation(
        assistantId = Uuid.random(),
        cliSession = cli,
        messageNodes = listOf(UIMessage.user("正文🙂".repeat(7_500)), UIMessage.assistant("尾声")).map { it.toMessageNode() },
    )
    private val shortConversation = conversation.copy(messageNodes = listOf(UIMessage.user("请保留这段材料及其约束").toMessageNode()))

    private fun plan(input: Conversation): AgySummary {
        val config = CompressionConfig(summaryTokens = 256)
        return AgySummary(target, input.messageNodes, null, config, config.templateId, "", CollaborationStatus(null))
    }

    @Test fun stagedSummaryUsesDistinctSessionsAndHonorsFinalByteBudget() = runBlocking {
        val plan = plan(conversation)
        assertTrue("UTF-8 size alone must require more than one call", plan.estimate > 1)
        val host = BoardAgyHost(temp.newFolder(), InMemoryBoardStewardDAO(), this) { _, _ ->
            error("unconfirmed costs must not launch a process")
        }
        val denied = runCatching {
            plan.generate(conversation, host, null, false, { target }) { _, _, _, _ -> }
        }.exceptionOrNull()
        assertEquals("CLI_MULTIPLE_REQUESTS", (denied as CompressRejectedException).code)
        val sessions = linkedSetOf<String>()
        val result = runAgent(plan) { agent, prompt, id ->
            assertTrue("each stage gets a clean channel", sessions.add(id))
            target.agent.maxMessageBytes?.let { cap ->
                assertTrue("stage fits wire cap", prompt.toByteArray().size <= cap)
            }
            assertFalse("split must preserve code points", '\uFFFD' in prompt)
            if (sessions.size > 1) assertTrue("previous stage summary", "短摘要" in prompt)
            agent.update(id, "短摘要")
            stop()
        }.getOrThrow()
        assertEquals("短摘要", result.summary)
        assertEquals(sessions.size, result.requestCount)
        assertEquals(12 * sessions.size, result.totalUsage?.totalTokens)
    }

    @Test fun deniedPermissionThenPlausibleSummaryCannotBeCommitted() = runBlocking {
        val plan = plan(shortConversation)
        val result = runAgent(plan) { agent, _, id ->
            agent.askPermission(913, id)
            val denied = agent.next { it["id"] == JsonPrimitive(913) }
            assertTrue("unexpected permission refused", "cancelled" in denied.toString())
            agent.update(id, "看似成功")
            stop()
        }
        assertTrue("even a later end_turn does not undo the permission attempt",
            result.exceptionOrNull() is CompressionToolCallException)
    }

    @Test fun missingStopDoesNotAcceptPartialText() = runBlocking {
        val result = runAgent(plan(shortConversation)) { agent, _, id ->
            agent.update(id, "消息中途截断")
            JsonObject(emptyMap())
        }
        assertEquals(CompressErrorCodes.SUMMARY_INCOMPLETE, (result.exceptionOrNull() as CompressRejectedException).code)
    }

    @Test fun embeddedSlashCommandsRemainMaterialInASeparateBlock() = runBlocking {
        val original = "旧聊天\n/plan 接着完成\n/learn 记录结论\n仍需保留原文"
        val input = conversation.copy(messageNodes = listOf(UIMessage.user(original).toMessageNode()))
        val summary = runAgent(plan(input)) { agent, prompt, id ->
            assertTrue("no character or byte appended between blocks", original in prompt)
            agent.update(id, "摘要")
            stop()
        }.getOrThrow()
        assertEquals("摘要", summary.summary)
    }

    @Test fun switchingMessageIdKeepsOnlyFinalSegmentSummary() = runBlocking {
        val summary = runAgent(plan(shortConversation)) { agent, _, id ->
            agent.update(id, "第一版中断草稿", messageId = "step-1")
            agent.update(id, "最终干净摘要", messageId = "step-3")
            stop()
        }.getOrThrow()
        assertEquals("最终干净摘要", summary.summary)
    }

    @Test fun safetyOutputLimitAndStepLimitThrowCompressionSummaryTruncatedException() = runBlocking {
        val safety = runAgent(plan(shortConversation)) { agent, _, id ->
            agent.update(id, "前段草稿", messageId = "step-1")
            agent.update(id, "$AGY_CONTENT_SAFETY_ERROR.", messageId = "step-2")
            stop()
        }.exceptionOrNull() as CompressionSummaryTruncatedException
        assertEquals(MessageStopReason.CONTENT_FILTER, safety.stopReason)
        assertEquals("content_filter", safety.rawFinishReason)

        val outputLimit = runAgent(plan(shortConversation)) { agent, _, id ->
            agent.update(id, "$AGY_EXECUTOR_ERROR exceeded the output token limit", messageId = "step-1")
            stop()
        }.exceptionOrNull() as CompressionSummaryTruncatedException
        assertEquals(MessageStopReason.MAX_TOKENS, outputLimit.stopReason)
        assertEquals("max_tokens", outputLimit.rawFinishReason)

        val stepLimit = runAgent(plan(shortConversation)) { agent, _, id ->
            agent.update(id, "未完摘要", messageId = "step-1")
            buildJsonObject {
                put("stopReason", "max_turn_requests")
                putJsonObject("usage") { put("totalTokens", 12) }
            }
        }.exceptionOrNull() as CompressionSummaryTruncatedException
        assertEquals(MessageStopReason.STEP_LIMIT, stepLimit.stopReason)
        assertEquals("max_turn_requests", stepLimit.rawFinishReason)

        val internalError = runAgent(plan(shortConversation)) { agent, _, id ->
            agent.update(id, "$AGY_EXECUTOR_ERROR unexpected internal failure", messageId = "step-1")
            stop()
        }.exceptionOrNull() as CompressRejectedException
        assertEquals(CompressErrorCodes.SUMMARY_INCOMPLETE, internalError.code)
    }

    @Test fun safetyWarningFollowedByNewMessageIdThoughtIsRejectedAndBlankSegmentDoesNotEraseSummary() = runBlocking {
        val safetyThenThought = runAgent(plan(shortConversation)) { agent, _, id ->
            agent.update(id, "$AGY_CONTENT_SAFETY_ERROR.", messageId = "m1")
            agent.rawUpdate(
                id,
                buildJsonObject {
                    put("sessionUpdate", "agent_thought_chunk")
                    put("messageId", "m2")
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", "retrying")
                    }
                },
            )
            stop()
        }.exceptionOrNull() as CompressionSummaryTruncatedException
        assertEquals(MessageStopReason.CONTENT_FILTER, safetyThenThought.stopReason)
        assertEquals("content_filter", safetyThenThought.rawFinishReason)

        val validThenBlank = runAgent(plan(shortConversation)) { agent, _, id ->
            agent.update(id, "保留摘要", messageId = "m1")
            agent.update(id, "   \n", messageId = "m2")
            stop()
        }.getOrThrow()
        assertEquals("保留摘要", validThenBlank.summary)
    }

    private fun stop() = buildJsonObject {
        put("stopReason", "end_turn")
        putJsonObject("usage") { put("totalTokens", 12) }
    }

    private suspend fun runAgent(
        plan: AgySummary,
        reply: (FakeAgent, String, String) -> JsonObject,
    ) = withTimeout(30_000L) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agent = FakeAgent()
        val acp = agent.session(scope)
        val local = AcpLocalBridge().start()
        val host = BoardAgyHost(temp.newFolder(), InMemoryBoardStewardDAO(), scope) { _, _ ->
            object : BoardAgyHost.Process {
                override val session = acp
                override val bridge = local
                override val isAlive = true
                override suspend fun <T> operation(block: suspend () -> T): T = block()
                override suspend fun close() { session.close() }
            }
        }
        try {
            acp.initialize(isBuiltInAgy = true)
            val result = async(Dispatchers.Default) {
                runCatching { plan.generate(conversation, host, null, true, { target }) { _, _, _, _ -> } }
            }
            do {
                val call = agent.next { it["method"] == JsonPrimitive("session/prompt") }
                val params = call.getValue("params").jsonObject
                val id = params.getValue("sessionId").jsonPrimitive.content
                val pieces = params.getValue("prompt").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content }
                assertFalse("historical slash words never occupy the command-parsed block", "/plan" in pieces.first())
                val text = pieces.joinToString("")
                val end = reply(agent, text, id)
                agent.reply(call.getValue("id"), end)
                val close = agent.next { it["method"] == JsonPrimitive("session/close") }
                assertEquals(id, close.getValue("params").jsonObject.getValue("sessionId").jsonPrimitive.content)
                agent.reply(close.getValue("id"))
            } while (text.startsWith("Write an updated running summary") && end.containsKey("stopReason") && !result.isCompleted)
            result.await()
        } finally {
            acp.close()
            local.close()
            scope.cancel()
        }
    }
}
