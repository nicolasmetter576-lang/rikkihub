package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AntigravityCliHandoffTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = "rk_" + "a".repeat(32)
    private var executions = 0
    private val tool = Tool("write", "save", needsApproval = { error("premature approval") }, execute = {
        executions++
        emptyList()
    })
    private val end = AcpPromptResult("end_turn", null)
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private val stop = obj("""{"terminationReason":"TERMINAL_CUSTOM_HOOK","fullyIdle":true,"continuationActive":false,"error":""}""")
    private fun batch() = AntigravityCliHandoff("server", listOf(tool)).apply {
        hook("PreInvocation", obj("""{"invocationNum":0}"""), 1)
    }

    private fun AntigravityCliHandoff.pre(id: String, wire: String = exposed.keys.single()): JsonObject {
        val response = hook("PreToolUse", obj("""{"toolCall":{"name":"call_mcp_tool","id":"$id",
            "args":{"ServerName":"server","ToolName":"$wire","Arguments":{"text":"!same"}}}}"""), 2)
        return buildJsonObject {
            put("name", wire)
            put("arguments", response.obj("overwrite")!!.obj("Arguments")!!)
            putJsonObject("_meta") {
                put("antigravity.google/conversation_id", "s")
                put("progressToken", "progress-$id")
            }
        }
    }

    private fun AntigravityCliHandoff.post(id: String) {
        hook("PostToolUse", obj("""{"toolCall":{"id":"$id"},"error":""}"""), 5)
    }

    private fun AntigravityCliHandoff.card(id: String) =
        observe(obj("""{"sessionUpdate":"tool_call","toolCallId":"$id","status":"in_progress"}"""))

    private fun AntigravityCliHandoff.boundary() =
        hook("PreInvocation", obj("""{"invocationNum":1}"""), 6)

    @Test fun providerHandsFreehandCommandsAndContactsBackToTheAppInTheirOriginalOrder() = runTest {
        val names = listOf("bash", "invoke_specialist", "coordinate")
        val batch = AntigravityCliHandoff("server", names.map { tool.copy(name = it) })
        batch.hook("PreInvocation", obj("""{"invocationNum":0}"""), 1)
        names.forEach { batch.card("call_$it") }
        for ((index, entry) in batch.exposed.entries.reversed().withIndex()) {
            val id = "call_${entry.value.rawName}"
            assertTrue(batch.receive(JsonPrimitive(index + 1), batch.pre(id, entry.key), "s"))
            batch.acknowledged()
            batch.post(id)
        }
        assertEquals("terminate", batch.boundary().str("terminationBehavior"))
        batch.hook("Stop", stop, 7)
        assertEquals(names, batch.finish(end).map { it.name })
        assertEquals(0, executions)
    }

    @Test fun eagerToolUsesFlatArgumentsAndOnlyItsBoundServer() = runTest {
        val batch = batch()
        val wire = batch.exposed.keys.single()
        val name = "mcp_server_$wire"
        assertTrue(batch.owns(obj("""{"name":"$name","rawInput":{"text":"keep"}}""")))
        assertFalse(batch.owns(obj("""{"name":"mcp_other_$wire","rawInput":{"text":"keep"}}""")))
        batch.card("x")
        val response = batch.hook("PreToolUse", obj("""{"toolCall":{"name":"$name","id":"x","args":{"text":"keep"}}}"""), 2)
        val args = response.obj("overwrite")!!
        assertEquals("keep", args.str("text"))
        assertNotNull(args.str("_rk_handoff"))
        val params = obj("""{"name":"$wire","arguments":$args,"_meta":{"antigravity.google/conversation_id":"s"}}""")
        assertTrue(batch.receive(JsonPrimitive(12), params, "s"))
        batch.acknowledged()
        batch.post("x")
        batch.boundary()
        batch.hook("Stop", stop, 7)
        assertEquals(obj("""{"text":"keep"}"""), batch.finish(end).single().arguments)
        assertEquals("deny", batch().hook("PreToolUse", obj("""{"toolCall":{"name":"mcp_other_$wire","id":"x","args":{}}}"""), 2).str("decision"))
    }

    @Test fun identicalCallsRemainDistinctInModelOrderAndReceiptsNeverExecute() = runTest {
        val batch = batch()
        batch.card("a")
        batch.card("b")
        val b = batch.pre("b")
        val a = batch.pre("a")
        assertNotEquals(a.obj("arguments"), b.obj("arguments"))
        listOf(10 to b, 11 to a, 11 to a).forEach { (rpc, args) ->
            assertTrue(batch.receive(JsonPrimitive(rpc), args, "s"))
            batch.acknowledged()
        }
        batch.post("a")
        batch.post("b")
        batch.post("b")
        assertEquals("terminate", batch.boundary().str("terminationBehavior"))
        val result = async(start = CoroutineStart.UNDISPATCHED) { batch.finish(end) }
        assertFalse(result.isCompleted)
        batch.hook("Stop", stop, 7)
        assertEquals(listOf("a", "b"), result.await().map { it.id })
        assertTrue(result.await().all { it.arguments == obj("""{"text":"!same"}""") && it.name == "write" })
        assertEquals(0, executions)
    }

    @Test fun qualifiedNamesKeepTheExactLimitAndDistinguishIdenticalSuffixes() {
        val tools = listOf(tool.copy(name = "get_time_info"), tool.copy(name = "x".repeat(19))) +
            List(10) { tool.copy(name = "mcp__server_${it}__shared_long_tool_name") }
        val batch = AntigravityCliHandoff(server, tools)
        assertEquals(tools.map { it.name }, batch.exposed.values.map { it.rawName })
        assertEquals("rk_0_get_time_info", batch.exposed.keys.first())
        assertEquals("rk_1_" + "x".repeat(19), batch.exposed.keys.elementAt(1))
        for (wire in batch.exposed.keys) {
            assertTrue(wire, "mcp_${server}_$wire".length <= 64)
        }
    }

    private suspend fun externalCalls(name: String, args: JsonObject, vararg ids: String): List<AntigravityCliHandoff.Intent> {
        val batch = AntigravityCliHandoff(server, listOf(tool.copy(name = "subagent"), tool.copy(name = name)))
        val wire = batch.exposed.entries.single { it.value.rawName == name }.key
        assertTrue("agy 1.5.31 cannot declare permissions for $wire", "mcp_${server}_$wire".length <= 64)
        assertTrue(batch.owns(obj("""{"name":"mcp_${server}_$wire"}""")))
        val input = obj("""{"ServerName":"$server","ToolName":"$wire","Arguments":$args}""")
        batch.hook("PreInvocation", obj("""{"invocationNum":0}"""), 1)
        ids.forEachIndexed { index, id ->
            fun update(kind: String, status: String) = obj("""{"sessionUpdate":"$kind","toolCallId":"$id",
                "name":"call_mcp_tool","status":"$status","rawInput":$input}""")
            batch.observe(update("tool_call", "in_progress"))
            val pre = batch.hook("PreToolUse", obj("""{"toolCall":{"name":"call_mcp_tool","id":"$id","args":$input}}"""), 2)
            assertEquals("allow", pre.str("decision"))
            val stamped = pre.obj("overwrite")!!.obj("Arguments")!!
            batch.observe(update("tool_call_update", "pending"))
            assertTrue(batch.owns(update("tool_call", "pending")))
            batch.observe(update("tool_call_update", "in_progress"))
            val params = obj("""{"name":"$wire","arguments":$stamped,
                "_meta":{"antigravity.google/conversation_id":"s","progressToken":"run:${index + 2}"}}""")
            assertTrue(batch.receive(JsonPrimitive(index + 4), params, "s"))
            batch.acknowledged()
            val posted = JsonObject(input + ("Arguments" to stamped))
            batch.hook("PostToolUse", obj("""{"toolCall":{"name":"call_mcp_tool","id":"$id","args":$posted},"error":""}"""), 5)
            batch.observe(update("tool_call_update", "completed"))
        }
        assertEquals("terminate", batch.boundary().str("terminationBehavior"))
        batch.hook("Stop", stop, 7)
        return batch.finish(end).also { calls ->
            assertEquals(ids.map { AntigravityCliHandoff.Intent(it, name, args) }, calls)
            assertEquals(0, executions)
        }
    }

    private suspend fun decide(calls: List<AntigravityCliHandoff.Intent>, decision: ToolApprovalState): List<UIMessagePart.Tool> {
        val step = ScriptedAttempt(buildList {
            for (call in calls) {
                add(StreamChunk.ToolCallStart(call.id, call.name, toolCallId = call.id))
                add(StreamChunk.ToolCallDelta(call.id, inputDelta = call.arguments.toString()))
                add(StreamChunk.ToolCallEnd(call.id))
            }
            add(StreamChunk.Finish("tool_calls"))
        })
        val provider = ScriptedProvider(ArrayDeque(listOf(step, textStepScript("done"))))
        val loop = testGenerationLoop(provider, FakeContext(temp.newFolder()))
        val model = testChatModel()
        val write = tool.copy(name = calls.first().name, needsApproval = { true }, execute = {
            executions++
            listOf(UIMessagePart.Text("receipt $executions"))
        })
        suspend fun run(messages: List<UIMessage>) = loop.generateText(
            testSettings(model), model, messages, assistant = testAssistant(), tools = listOf(write),
        ).toList().filterIsInstance<GenerationChunk.Messages>().last().messages
        val waiting = run(listOf(UIMessage.user("write")))
        val pending = waiting.last().getTools()
        assertEquals(calls.map { it.id }, pending.map { it.toolCallId })
        assertTrue(pending.all { it.isPending && it.output.isEmpty() })
        assertEquals(0, executions)
        val decided = waiting.last().copy(parts = waiting.last().parts.map {
            if (it is UIMessagePart.Tool) it.copy(approvalState = decision) else it
        })
        return run(waiting.dropLast(1) + decided).flatMap { it.getTools() }
    }

    @Test fun agy1531IdenticalExternalWritesWaitForApprovalAndRetainTheirIds() = runBlocking {
        val calls = externalCalls("mcp__riverjournal__append_note", obj("""{"text":"JOURNAL_MARK"}"""), "a", "b")
        val results = decide(calls, ToolApprovalState.Approved)
        assertEquals(2, executions)
        assertEquals(listOf("a", "b"), results.map { it.toolCallId })
        assertEquals(listOf("receipt 1", "receipt 2"), results.map { (it.output.single() as UIMessagePart.Text).text })
    }

    @Test fun agy1531DeniedExternalWriteNeverRuns() = runBlocking {
        val calls = externalCalls("mcp__fieldnotes__annotate", obj("{}"), "a")
        val result = decide(calls, ToolApprovalState.Denied("取消写入")).single()
        assertEquals(0, executions)
        assertNull(result.startedAt)
        assertTrue((result.output.single() as UIMessagePart.Text).text.contains("取消写入"))
    }

    @Test fun agy1531PermissionAndWrapperFailuresStayFailedEvenAfterCleanStop() = runTest {
        for (summary in listOf(false, true)) {
            val batch = batch()
            if (!summary) {
                batch.card("a")
                batch.pre("a")
            }
            val kind = if (summary) "tool_call" else "tool_call_update"
            val failure = if (summary) "invalid arguments:\n- additional properties 'toolSummary' not allowed"
                else "declaring permissions: model output error: invalid tool call error (invalid_args) tool rk_0_write is not enabled for server server"
            batch.observe(obj("""{"sessionUpdate":"$kind","toolCallId":"a","status":"failed","rawOutput":${JsonPrimitive(failure)}}"""))
            assertEquals("terminate", batch.boundary().str("terminationBehavior"))
            batch.hook("Stop", stop, 7)
            val error = runCatching { batch.finish(end) }.exceptionOrNull() as CliHandoffException
            assertEquals("ACP tool failed", error.diagnostic)
            assertEquals(0, executions)
        }
    }

    @Test fun incompleteOrConflictingBatchIssuesNothing() = runTest {
        for (missing in listOf("post", "stop", "end", "busy", "late", "rpc", "session", "order", "idle", "error")) {
            val batch = batch()
            val call = batch.pre("t")
            if (missing != "order") batch.card("t")
            batch.receive(JsonPrimitive(7), call, if (missing == "session") "other" else "s")
            if (missing != "busy") batch.acknowledged()
            if (missing == "rpc") batch.receive(JsonPrimitive(8), call, "s")
            if (missing != "post") batch.post("t")
            batch.boundary()
            if (missing != "stop") batch.hook("Stop",
                when (missing) {
                    "idle" -> JsonObject(stop + ("fullyIdle" to JsonPrimitive(false)))
                    "error" -> JsonObject(stop + ("error" to obj("""{"code":1}""")))
                    else -> stop
                }, 8)
            if (missing == "late") batch.hook("PreInvocation", obj("""{"invocationNum":2}"""), 9)
            val outcome = runCatching { batch.finish(end.copy(hasExplicitStopReason = missing != "end")) }
            if (missing == "stop") {
                assertEquals(listOf("t"), outcome.getOrThrow().map { it.id })
            } else {
                val failure = outcome.exceptionOrNull()
                assertTrue(missing, failure is CliHandoffException)
                assertEquals("工具调用未完整交接（未执行任何修改）", failure?.message)
            }
            assertEquals(0, executions)
        }
    }

    @Test fun newRuntimeUsesProtocolAndOptionalChatDoesNotDisableRequiredTools() {
        val agent = AcpAgentInfo("agy", "1.9.88", false, false, true, true, emptyList(), true, mcpHttp = true)
        val hooks = setOf("PreInvocation", "Stop", "PreToolUse", "PostToolUse")
        assertTrue(agent.canHandoff(hooks))
        assertFalse(agent.canHandoff(hooks - "PostToolUse"))
        assertFalse(agent.copy(mcpHttp = false).canHandoff(hooks))
        val params = TextGenerationParams(Model(), tools = listOf(tool), cliOptionalTools = true)
        val prompt = runCatching { cliTools(params, false) }.exceptionOrNull() as CliToolsUnavailableException
        assertTrue(prompt.canSendWithoutTools)
        val plain = params.copy(pureTextWithoutTools = true)
        assertEquals(emptyList<Tool>(), cliTools(plain, false))
        assertEquals(listOf(tool), cliTools(plain, true))
        val required = runCatching { cliTools(plain.copy(cliOptionalTools = false), false) }.exceptionOrNull()
        assertFalse((required as CliToolsUnavailableException).canSendWithoutTools)
    }

    @Test fun actualLoopbackRouteConsumesStampedIntentWithoutApprovalOrExecution() = runBlocking {
        val bridge = AcpLocalBridge(ActiveTurnContext(allowExecution = false)).start()
        val batch = AntigravityCliHandoff("only-here", listOf(tool))
        val route = bridge.openRoute("only-here", ActiveTurnContext(batch.exposed,
            owner = currentCoroutineContext()[Job], sessionId = { "s" }))
        route.turn.intentions = batch
        bridge.bindHooks("s", route)
        val target = route.toAcpMcpServerJson()
        fun post(url: String, authorization: String, body: String): JsonObject {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.readTimeout = 5000
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", authorization)
            connection.outputStream.use { it.write(body.encodeToByteArray()) }
            return obj(connection.inputStream.bufferedReader().use { it.readText() })
        }
        fun hook(event: String, fields: String) = post(bridge.hookEndpointUrl, "Bearer ${bridge.hookToken}",
            """{"conversationId":"s","hookEventName":"$event",$fields}""")
        fun mcp(body: String) = post(target.str("url")!!, target.arr("headers").first().jsonObject.str("value")!!, body)
        try {
            val tools = mcp("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").obj("result")!!.arr("tools")
            val wire = tools.single().jsonObject.str("name")
            assertEquals(batch.exposed.keys.single(), wire)
            batch.card("a")
            hook("PreInvocation", """"invocationNum":0""")
            val pre = hook("PreToolUse", """"toolCall":{"name":"call_mcp_tool","id":"a","args":{
                "ServerName":"only-here","ToolName":"$wire","Arguments":{"text":"payload"}}}""")
            val args = pre.obj("overwrite")!!.obj("Arguments")
            val ack = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"$wire",
                "arguments":$args,"_meta":{"antigravity.google/conversation_id":"s","progressToken":91}}}""")
            assertTrue(ack.obj("result")!!.arr("content").isNotEmpty())
            hook("PostToolUse", """"toolCall":{"id":"a"},"error":""""")
            assertEquals("terminate", hook("PreInvocation", """"invocationNum":1""").str("terminationBehavior"))
            hook("Stop", stop.toString().drop(1).dropLast(1))
            assertEquals(obj("""{"text":"payload"}"""), batch.finish(end).single().arguments)
            assertEquals(0, executions)
        } finally {
            route.close()
            bridge.close()
        }
    }

    @Test fun noBusinessServerMeansNoPlatformActions() {
        val guard = AntigravityCliHandoff("none", emptyList())
        for (name in listOf("run_command", "read_file", "manage_task", "invoke_subagent", "read_mcp_resource")) {
            val result = guard.hook("PreToolUse", obj("""{"toolCall":{"id":"a","name":"$name","args":{}}}"""), 1)
            assertEquals(name, "deny", result.str("decision"))
        }
    }

    @Test fun emptyRetryWithoutToolsTerminatesWithCliSourceExceptionInsteadOfHandoffError() = runTest {
        val guard = AntigravityCliHandoff("none", emptyList())
        guard.hook("PreInvocation", obj("""{"invocationNum":0}"""), 1)
        assertEquals("terminate", guard.hook("PreInvocation", obj("""{"invocationNum":1}"""), 2).str("terminationBehavior"))
        guard.hook("Stop", stop, 3)
        assertFalse(guard.hasCalls)
        val failure = runCatching { guard.finish(end) }.exceptionOrNull()
        assertTrue("Expected CliSourceException, got $failure", failure is CliSourceException)
        assertEquals("本机 CLI 未返回完整答复", failure?.message)
    }

    @Test fun foregroundPassesBackgroundAndPreemptionOnlyCancelsOneRunningBackground() = runTest {
        val queue = AntigravityCliQueue(2)
        val release = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val active = async { queue.run("chat", false) { started -> started(); release.await() } }
        val victim = async { queue.run("old", true) { started -> started(); awaitCancellation() } }
        runCurrent()
        val background = async { queue.run("later", true) { order += "later" } }
        val foreground = async { queue.run("screen", false) { order += "screen" } }
        val queuedSameChat = async { queue.run("chat", false) { order += "chat-next" } }
        val removed = async { queue.run("chat", false) { fail("Cancelled task started") } }
        runCurrent()
        removed.cancelAndJoin()
        foreground.await()
        assertEquals(listOf("screen"), order)
        queue.preempt(queue.states.value.single { it.owner == "chat" && it.stage == AntigravityCliQueue.Stage.WAITING }.id)
        background.await()
        assertTrue(victim.isCancelled)
        assertTrue(active.isActive)
        assertEquals(listOf("screen", "later"), order)
        release.complete(Unit)
        active.await()
        queuedSameChat.await()
        assertEquals(listOf("screen", "later", "chat-next"), order)
        assertTrue(queue.states.value.isEmpty())
    }

    @Test fun noToolStopEarlyLateTimeoutAndCapabilityBehavior() = runTest {
        // 1. Early arrival before finish returns immediately with stopOutcome and hasCalls=false
        val early = AntigravityCliHandoff("none", emptyList()).apply { expectStop(true) }
        early.hook("PreInvocation", obj("""{"invocationNum":0}"""), 1)
        early.hook(
            "Stop",
            obj("""{"terminationReason":"ERROR","error":"generating and executing: A response attempt was blocked by content safety filters: PROHIBITED_CONTENT\nOutput retries exhausted"}"""),
            2,
        )
        assertEquals(emptyList<AntigravityCliHandoff.Intent>(), early.finish(end))
        assertFalse(early.hasCalls)
        assertEquals(AgyStop("ERROR", AgyCause.FILTER), early.stopOutcome)

        // 2. Late arrival at virtual 249ms is captured before 250ms grace expires
        val at249 = AntigravityCliHandoff("none", emptyList()).apply { expectStop(true) }
        val deferred249 = async(start = CoroutineStart.UNDISPATCHED) { at249.finish(end) }
        assertFalse(deferred249.isCompleted)
        advanceTimeBy(249)
        runCurrent()
        assertFalse(deferred249.isCompleted)
        at249.hook(
            "Stop",
            obj("""{"terminationReason":"ERROR","error":"generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit"}"""),
            3,
        )
        runCurrent()
        assertTrue(deferred249.isCompleted)
        assertEquals(emptyList<AntigravityCliHandoff.Intent>(), deferred249.await())
        assertEquals(AgyStop("ERROR", AgyCause.OUTPUT), at249.stopOutcome)
        assertFalse(at249.hasCalls)

        // 3. Timeout at 250ms leaves stopOutcome null, and Stop arriving at 251ms is ignored after seal
        val at251 = AntigravityCliHandoff("none", emptyList()).apply { expectStop(true) }
        val deferred251 = async(start = CoroutineStart.UNDISPATCHED) { at251.finish(end) }
        advanceTimeBy(251)
        runCurrent()
        assertTrue(deferred251.isCompleted)
        assertEquals(emptyList<AntigravityCliHandoff.Intent>(), deferred251.await())
        assertNull(at251.stopOutcome)
        at251.hook("Stop", obj("""{"terminationReason":"ERROR","error":"late after seal"}"""), 4)
        assertNull(at251.stopOutcome)
        assertFalse(at251.hasCalls)

        // 4. Without Stop capability (expectStop=false): finish does NOT wait, yet genuine prior Stop is still recorded
        val noCap = AntigravityCliHandoff("none", emptyList()).apply { expectStop(false) }
        val immediate = async(start = CoroutineStart.UNDISPATCHED) { noCap.finish(end) }
        assertTrue(immediate.isCompleted)
        assertNull(noCap.stopOutcome)

        val noCapArrived = AntigravityCliHandoff("none", emptyList()).apply { expectStop(false) }
        noCapArrived.hook("Stop", obj("""{"terminationReason":"NO_TOOL_CALL","error":""}"""), 1)
        assertEquals(emptyList<AntigravityCliHandoff.Intent>(), noCapArrived.finish(end))
        assertEquals(AgyStop("NO_TOOL_CALL", null), noCapArrived.stopOutcome)

        // 5. Explicit cancelled stopReason does not wait for Stop grace
        val cancelled = AntigravityCliHandoff("none", emptyList()).apply { expectStop(true) }
        val cancelFinish = async(start = CoroutineStart.UNDISPATCHED) { cancelled.finish(AcpPromptResult("cancelled", null)) }
        assertTrue(cancelFinish.isCompleted)
        assertNull(cancelled.stopOutcome)
    }

    @Test fun noToolStopHandlesDuplicatesObjectErrorsEmptyErrorsAndNeverInvalidates() = runTest {
        // Duplicate: non-failure followed by failure -> failure wins
        val upgrade = AntigravityCliHandoff("none", emptyList()).apply { expectStop(true) }
        upgrade.hook("Stop", obj("""{"terminationReason":"NO_TOOL_CALL","error":""}"""), 1)
        upgrade.hook("Stop", obj("""{"terminationReason":"ERROR","error":{"reason":"PROHIBITED_CONTENT"}}"""), 2)
        assertFalse(upgrade.hasCalls)
        assertEquals(emptyList<AntigravityCliHandoff.Intent>(), upgrade.finish(end))
        assertEquals(AgyStop("ERROR", AgyCause.FILTER), upgrade.stopOutcome)

        // Duplicate: specific failure followed by non-failure -> earlier failure kept
        val keepFailure = AntigravityCliHandoff("none", emptyList()).apply { expectStop(true) }
        keepFailure.hook("Stop", obj("""{"terminationReason":"ERROR","error":{"code":"CONTEXT_BUDGET_EXCEEDED"}}"""), 1)
        keepFailure.hook("Stop", obj("""{"terminationReason":"NO_TOOL_CALL","error":null}"""), 2)
        assertFalse(keepFailure.hasCalls)
        assertEquals(emptyList<AntigravityCliHandoff.Intent>(), keepFailure.finish(end))
        assertEquals(AgyStop("ERROR", AgyCause.INPUT), keepFailure.stopOutcome)

        // Duplicate: generic OTHER followed by specific FILTER -> refines to FILTER
        val refine = AntigravityCliHandoff("none", emptyList()).apply { expectStop(true) }
        refine.hook("Stop", obj("""{"terminationReason":"ERROR","error":{"code":1}}"""), 1)
        refine.hook("Stop", obj("""{"terminationReason":"ERROR","error":{"reason":"SAFETY"}}"""), 2)
        assertFalse(refine.hasCalls)
        assertEquals(emptyList<AntigravityCliHandoff.Intent>(), refine.finish(end))
        assertEquals(AgyStop("ERROR", AgyCause.FILTER), refine.stopOutcome)

        // Object error {"code":1} -> OTHER without invalidating or setting hasCalls
        val objErr = AntigravityCliHandoff("none", emptyList()).apply { expectStop(true) }
        objErr.hook("Stop", obj("""{"terminationReason":"NO_TOOL_CALL","error":{"code":1}}"""), 1)
        assertFalse(objErr.hasCalls)
        assertEquals(emptyList<AntigravityCliHandoff.Intent>(), objErr.finish(end))
        assertEquals(AgyStop("NO_TOOL_CALL", AgyCause.OTHER), objErr.stopOutcome)

        // Empty/null errors with normal reason -> null failure
        for (payload in listOf(
            """{"terminationReason":"NO_TOOL_CALL"}""",
            """{"terminationReason":"NO_TOOL_CALL","error":null}""",
            """{"terminationReason":"NO_TOOL_CALL","error":""}""",
        )) {
            val clean = AntigravityCliHandoff("none", emptyList())
            clean.hook("Stop", obj(payload), 1)
            assertEquals(emptyList<AntigravityCliHandoff.Intent>(), clean.finish(end))
            assertEquals(payload, AgyStop("NO_TOOL_CALL", null), clean.stopOutcome)
            assertFalse(clean.hasCalls)
        }
    }
}
