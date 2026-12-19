package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.rikkihub.service.applyCliChoices
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI

class AcpRevisedSessionTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val empty = JsonArray(emptyList())
    private val expected = listOf(false to "系统段\n\n改稿🍋", true to "修订答复")
    private val meta = buildJsonObject { put("fixture", "appended") }

    @After fun cleanup() { scope.cancel() }

    private fun fixture(version: String = "1.6.0", load: Boolean = true) =
        AcpSessionChannelTest.FakeAgent(buildJsonObject {
            putJsonObject("agentInfo") { put("version", version) }
            putJsonObject("agentCapabilities") {
                put("loadSession", load)
                putJsonObject("sessionCapabilities") { putJsonObject("resume") {} }
                putJsonObject("mcpCapabilities") { put("http", true) }
            }
        }).apply { replyToNew = false }

    private fun AcpSessionChannelTest.FakeAgent.chunk(text: String, assistant: Boolean = false, sid: String = "same", step: String = "step-1") =
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sid)
                putJsonObject("update") {
                    put("sessionUpdate", if (assistant) "agent_message_chunk" else "user_message_chunk")
                    if (assistant) put("messageId", step)
                    putJsonObject("content") { put("type", "text"); put("text", text) }
                }
            }
        })

    private fun AcpSessionChannelTest.FakeAgent.load(): JsonObject {
        val frame = next { true }
        assertEquals("session/load", frame.str("method"))
        val params = checkNotNull(frame.obj("params"))
        assertEquals("same", params.str("sessionId"))
        assertEquals("/workspace", params.str("cwd"))
        assertEquals(meta, params.obj("_meta"))
        return frame
    }

    private fun AcpSessionChannelTest.FakeAgent.finish(frame: JsonObject, sid: String = "same") =
        reply(frame.getValue("id"), buildJsonObject { put("sessionId", sid) })

    private val selection = ConversationCliSession(
        agentId = CliAgent.AGY, acpSessionId = "same", agyRevision = "sealed",
        agyVersion = "1.6.0", configValues = mapOf("model" to "chosen"), profileMode = AgyProfileMode.FREEHAND,
    )

    private fun choices(model: String? = null, level: String = "low") = buildJsonArray {
        fun option(id: String, current: String, vararg available: String) = buildJsonObject {
            put("id", id)
            put("category", id)
            put("type", "select")
            put("currentValue", current)
            putJsonArray("options") { available.forEach { id -> add(buildJsonObject { put("value", id) }) } }
        }
        add(option("mode", "default", "default", "plan", "auto"))
        if (model != null) {
            add(option("model", model, model))
            add(option("thought_level", level, "low", "high"))
        }
    }

    private suspend fun AcpSessionChannelTest.FakeAgent.restoreWith(options: JsonArray): AcpSession.Channel {
        val acp = session(scope)
        acp.initialize()
        val job = scope.async { acp.openRevised("same", "/workspace", empty, meta, emptyList()) }
        val call = load()
        reply(call.getValue("id"), buildJsonObject {
            put("sessionId", "same")
            put("configOptions", options)
        })
        return withTimeout(5_000L) { job.await().channel }
    }

    private fun AcpSessionChannelTest.FakeAgent.notifyOptions(options: JsonArray) = send(buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", "session/update")
        putJsonObject("params") {
            put("sessionId", "same")
            putJsonObject("update") {
                put("sessionUpdate", "config_option_update")
                put("configOptions", options)
            }
        }
    })

    private fun AcpSessionChannelTest.FakeAgent.configCall(id: String, value: String) = next { true }.also {
        assertEquals("session/set_config_option", it.str("method"))
        val params = checkNotNull(it.obj("params"))
        assertEquals("same", params.str("sessionId"))
        assertEquals(id, params.str("configId"))
        assertEquals(value, params.str("value"))
    }

    @Test fun modeOnlyLoadRecoversTheSelectedModelAndSendsExactlyOnePrompt() = runBlocking {
        val agent = fixture()
        val channel = agent.restoreWith(choices())
        val attempt = AgyRevisionSend("same")
        val job = scope.async(attempt) { applyCliChoices(channel, selection) }
        val config = agent.configCall("model", "chosen")
        assertFalse(attempt.attempted)
        agent.reply(config.getValue("id"), buildJsonObject { put("configOptions", choices("chosen")) })
        assertTrue(withTimeout(5_000L) { job.await() }.isEmpty())
        assertEquals("chosen", channel.runtime.value.effectiveModelId)
        val blocks = listOf(buildJsonObject { put("type", "text"); put("text", "next") })
        val send = scope.async(attempt) { channel.prompt(blocks, {}) { AcpPermissionOutcome.Cancelled } }
        val prompt = agent.next { true }
        assertTrue(attempt.attempted)
        assertEquals("session/prompt", prompt.str("method"))
        assertEquals("same", prompt.obj("params")?.str("sessionId"))
        agent.reply(prompt.getValue("id"), buildJsonObject { put("stopReason", "end_turn") })
        assertEquals("end_turn", withTimeout(5_000L) { send.await().stopReason })
        assertTrue(agent.received.isEmpty())
    }

    @Test fun aLateCatalogIsUsedWithoutWritingAndDriftStopsTheActualWrite() = runBlocking {
        val agent = fixture()
        val channel = agent.restoreWith(choices())
        val attempt = AgyRevisionSend("same")
        val applying = scope.async(attempt, start = CoroutineStart.UNDISPATCHED) { applyCliChoices(channel, selection) }
        agent.notifyOptions(choices("chosen"))
        assertTrue(withTimeout(5_000L) { applying.await() }.isEmpty())
        agent.notifyOptions(choices("another"))
        withTimeout(5_000L) { channel.runtime.first { it.effectiveModelId == "another" } }
        val rejected = runCatching {
            withContext(attempt) { channel.prompt(emptyList(), {}) { AcpPermissionOutcome.Cancelled } }
        }
        assertTrue(rejected.exceptionOrNull() is IllegalStateException)
        assertFalse(attempt.attempted)
        assertTrue(agent.received.isEmpty())
    }

    @Test fun missingModelCannotOverrideAnExplicitRejectionOrUseAnUnconfirmedValue() = runBlocking {
        for (variant in listOf("rejected", "wrong-session", "empty", "late")) {
            val agent = fixture()
            val channel = agent.restoreWith(choices())
            val attempt = AgyRevisionSend("same")
            val job = scope.async(attempt) { applyCliChoices(channel, selection) }
            val requestId = agent.configCall("model", "chosen").getValue("id")
            when (variant) {
                "rejected" -> {
                    agent.notifyOptions(choices("chosen"))
                    agent.send(buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", requestId)
                        putJsonObject("error") { put("code", -32602); put("message", "rejected") }
                    })
                }
                "wrong-session" -> agent.reply(requestId, buildJsonObject {
                    put("sessionId", "other")
                    put("configOptions", choices("chosen"))
                })
                else -> {
                    agent.reply(requestId)
                    if (variant == "late") agent.notifyOptions(choices("chosen"))
                }
            }
            assertEquals(variant, variant == "late", withTimeout(6_000L) { job.await() }.isEmpty())
            assertFalse(attempt.attempted)
            assertTrue(agent.received.isEmpty())
            if (variant == "rejected") {
                val retry = scope.async { applyCliChoices(channel, selection) }
                val next = agent.configCall("model", "chosen")
                agent.reply(next.getValue("id"), buildJsonObject { put("configOptions", choices("chosen")) })
                assertTrue(withTimeout(5_000L) { retry.await() }.isEmpty())
                assertFalse(channel.modelUnconfirmed)
                assertTrue(agent.received.isEmpty())
            }
        }
    }

    @Test fun aModeOnlyLoadCannotDropAnExplicitThoughtLevel() = runBlocking {
        val agent = fixture()
        val channel = agent.restoreWith(choices())
        val cli = selection.copy(configValues = selection.configValues + ("thought_level" to "high"))
        val job = scope.async { applyCliChoices(channel, cli) }
        val model = agent.configCall("model", "chosen")
        agent.reply(model.getValue("id"), buildJsonObject { put("configOptions", choices("chosen")) })
        val level = agent.configCall("thought_level", "high")
        agent.reply(level.getValue("id"), buildJsonObject { put("configOptions", choices("chosen", "high")) })
        assertTrue(withTimeout(5_000L) { job.await() }.isEmpty())
        assertTrue(agent.received.isEmpty())
    }

    @Test fun cancellationAndUnsupportedModelsCannotInitiateRecoveryOnAnotherSession() = runBlocking {
        val agent = fixture()
        val channel = agent.restoreWith(choices())
        val app = scope.async(start = CoroutineStart.UNDISPATCHED) { applyCliChoices(channel, selection) }
        app.cancelAndJoin()
        assertTrue(app.isCancelled)
        assertFalse(applyCliChoices(channel, selection.copy(acpSessionId = "another")).isEmpty())
        val independent = scope.async { applyCliChoices(channel, selection.copy(agyRevision = null)) }
        val model = agent.configCall("model", "chosen")
        agent.reply(model.getValue("id"), buildJsonObject { put("configOptions", choices("chosen")) })
        assertTrue(withTimeout(5_000L) { independent.await() }.isEmpty())
        agent.notifyOptions(choices("other"))
        withTimeout(5_000L) { channel.runtime.first { it.effectiveModelId == "other" } }
        assertFalse(applyCliChoices(channel, selection).isEmpty())
        assertTrue(agent.received.isEmpty())
    }

    @Test fun strictLoadVerifiesAllPartsWithoutSendingOrCreating() = runBlocking {
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        val loading = scope.async { session.openRevised("same", "/workspace", empty, meta, expected) }
        val frame = agent.load()
        assertNull(session.channel("same"))
        agent.chunk("系统段\n\n")
        agent.chunk("改稿🍋")
        agent.chunk("修订", true)
        agent.chunk("答复", true)
        agent.finish(frame)
        val opened = withTimeout(5_000L) { loading.await() }
        assertEquals(AcpOpenResult.Resumed("same"), opened.result)
        assertTrue(opened.channel.isOpen)
        assertTrue(runCatching { session.openRevised("same", "/workspace", empty, meta, expected) }.isFailure)
        assertTrue(agent.received.isEmpty())
    }

    @Test fun anyMismatchAbortsWithoutImplicitNewOrFork() = runBlocking {
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        for (problem in listOf("no-history", "other-channel", "old", "role", "short", "extra", "wrong-id", "no-id", "error", "split-step")) {
            val opening = scope.async { runCatching { session.openRevised("same", "/workspace", empty, meta, expected) } }
            val frame = agent.load()
            if (problem !in setOf("no-history", "error")) {
                agent.chunk(if (problem == "old") "旧段\n\n改稿🍋" else expected[0].second,
                    problem == "role", if (problem == "other-channel") "other" else "same")
                if (problem == "split-step") {
                    agent.chunk("修订", true)
                    agent.chunk("答复", true, step = "step-2")
                } else agent.chunk(if (problem == "short") "修订" else expected[1].second, true)
            }
            when (problem) {
                "extra" -> agent.chunk("stale")
                "error" -> agent.send(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", frame.getValue("id"))
                    putJsonObject("error") { put("code", -32000); put("message", "test") }
                })
            }
            when (problem) {
                "error" -> Unit
                "wrong-id" -> agent.finish(frame, "other")
                "no-id" -> agent.reply(frame.getValue("id"))
                else -> agent.finish(frame)
            }
            val failure = withTimeout(5_000L) { opening.await() }.exceptionOrNull()
            assertTrue(problem, failure != null)
            if (problem == "error") assertEquals(-32000, (failure as AcpException).code)
            assertNull(session.channel("same"))
            assertTrue(agent.received.isEmpty())
        }
    }

    @Test fun emptyWindowAndUnavailableProofAreDifferent() = runBlocking {
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        for (additional in listOf(false, true)) {
            assertTrue(runCatching {
                session.openRevised("same", "/workspace", empty, meta, null, additional)
            }.isFailure)
            assertTrue(agent.received.isEmpty())
        }
        val blank = scope.async { session.openRevised("same", "/workspace", empty, meta, emptyList()) }
        agent.finish(agent.load())
        assertTrue(blank.await().channel.isOpen)
        session.closeSession("same")
        for (variant in listOf("empty", "blank", "zero", "assistant", "tool", "other", "valid")) {
            val opening = scope.async {
                runCatching { session.openRevised("same", "/workspace", empty, meta, emptyList(), allowAdditional = true) }
            }
            val frame = agent.load()
            when (variant) {
                "blank" -> agent.chunk("　")
                "zero" -> agent.chunk("\u200B\u2060")
                "assistant" -> agent.chunk("unattributed", true)
                "tool" -> agent.tool("tool_call")
                "other" -> agent.chunk("wrong", sid = "other")
                "valid" -> {
                    agent.chunk("late user")
                    agent.tool("tool_call")
                    agent.tool("tool_call_update")
                    agent.chunk("answer", true)
                }
            }
            agent.finish(frame)
            val result = withTimeout(5_000L) { opening.await() }
            assertEquals(variant, variant == "valid", result.isSuccess)
            assertEquals(variant, variant == "valid", session.channel("same")?.isOpen == true)
            assertTrue(agent.received.isEmpty())
        }
    }

    @Test fun emptyPrefixRequiresAnActualUserPayloadForMediaAndResources() = runBlocking {
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        for (type in listOf("image", "audio", "resource", "unknown")) for (valid in listOf(true, false)) {
            val opening = scope.async {
                runCatching { session.openRevised("same", "/workspace", empty, meta, emptyList(), allowAdditional = true) }
            }
            val frame = agent.load()
            agent.send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "session/update")
                putJsonObject("params") {
                    put("sessionId", "same")
                    putJsonObject("update") {
                        put("sessionUpdate", "user_message_chunk")
                        putJsonObject("content") {
                            put("type", type)
                            if (type == "resource") putJsonObject("resource") {
                                put("uri", if (valid) "fixture:note" else "")
                            } else put("data", if (valid) "AA==" else "")
                        }
                    }
                }
            })
            agent.finish(frame)
            val result = withTimeout(5_000L) { opening.await() }
            assertEquals("type=$type payload=$valid", valid && type != "unknown", result.isSuccess)
            if (result.isSuccess) session.closeSession("same")
            assertTrue(agent.received.isEmpty())
        }
    }

    private fun AcpSessionChannelTest.FakeAgent.tool(kind: String) = send(buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", "session/update")
        putJsonObject("params") {
            put("sessionId", "same")
            putJsonObject("update") {
                put("sessionUpdate", kind)
                put("toolCallId", "fixture")
                put("name", "record")
            }
        }
    })

    @Test fun historicalToolsAndMediaDoNotGrantExecutionOrChangeTheTextBeingVerified() = runBlocking {
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        for (variant in listOf("extra", "missing", "changed", "ordinary", "future")) {
            val opening = scope.async { runCatching { session.openRevised("same", "/workspace", empty, meta, expected) } }
            val frame = agent.load()
            agent.chunk(expected.first().second)
            agent.send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "session/update")
                putJsonObject("params") {
                    put("sessionId", "same")
                    putJsonObject("update") {
                        put("sessionUpdate", "user_message_chunk")
                        putJsonObject("content") {
                            put("type", "resource_link")
                            put("uri", "file:///workspace/outline.txt")
                        }
                    }
                }
            })
            agent.tool("tool_call")
            agent.tool("tool_call_update")
            if (variant == "future") agent.tool("another_event")
            if (variant != "missing") agent.chunk(if (variant == "changed") "stale" else expected.last().second, true)
            if (variant == "extra") agent.chunk("unexpected", true)
            agent.finish(frame)
            val result = withTimeout(5_000L) { opening.await() }
            assertEquals(variant, variant in setOf("ordinary", "future"), result.isSuccess)
            if (result.isSuccess) session.closeSession("same")
            assertTrue(agent.received.isEmpty())
        }
    }

    @Test fun aVisibleTransportNoticeAndASilentRetryDoNotDisplaceTheNextSelectedTurn() = runBlocking {
        fun field(n: Int, bytes: ByteArray) =
            AgyProto.varint(n * 8 + 2) + AgyProto.varint(bytes.size) + bytes
        fun step(i: Int, kind: Int, data: ByteArray) =
            AgyHistoryRewriter.Step(i, kind, JsonObject(emptyMap()), AgyProto(data))
        fun part(text: String) = field(3, field(1, text.encodeToByteArray()))
        val history = AgyRevisionStore.Replay.mixed(listOf(
            step(0, 14, field(19, part("第一问"))),
            step(1, 17, field(24, field(3, field(1, "网络中断".encodeToByteArray())))),
            step(2, 14, field(19, part("!别开门") + part("[File: notes]"))),
            step(3, 17, field(24, field(3, field(2, "EOF".encodeToByteArray())))),
            step(4, 15, field(20, field(1, "选中的回答".encodeToByteArray()))),
        ))
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        for (notice in listOf(null, "step-1", "step-4", "step-7")) {
            val opening = scope.async { runCatching { session.openRevised("same", "/workspace", empty, meta, history) } }
            val frame = agent.load()
            agent.chunk("第一问")
            if (notice != null) agent.chunk("\n⚠ network unavailable\n", true, step = notice)
            agent.chunk("!别开门")
            agent.chunk("[File: notes]")
            agent.chunk("选中的回答", true, step = "step-4")
            agent.finish(frame)
            val result = withTimeout(5_000L) { opening.await() }
            assertEquals(notice, notice == null || notice == "step-1", result.isSuccess)
            if (result.isSuccess) session.closeSession("same")
            assertTrue(agent.received.isEmpty())
        }
    }

    @Test fun anImageOnlyFollowupCanOnlyResumeItsOwnAnswerWhenTheUserChunkIsOmitted() = runBlocking {
        fun field(n: Int, bytes: ByteArray) =
            AgyProto.varint(n * 8 + 2) + AgyProto.varint(bytes.size) + bytes
        fun text(n: Int, value: String) = field(n, value.encodeToByteArray())
        val steps = listOf(
            14 to field(19, field(3, text(1, "question"))),
            15 to field(20, text(1, "first")),
            14 to field(19, field(9, byteArrayOf(8, 1))),
            15 to field(20, text(1, "after image")),
        ).mapIndexed { i, (kind, data) ->
            AgyHistoryRewriter.Step(i, kind, JsonObject(emptyMap()), AgyProto(data))
        }
        val history = AgyRevisionStore.Replay.mixed(steps, physical = 2)
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        for (answer in listOf(null, "stale continuation", "\n\nafter image")) {
            val opening = scope.async { runCatching {
                session.openRevised("same", "/workspace", empty, meta, history, allowAdditional = true)
            } }
            val frame = agent.load()
            agent.chunk("question")
            agent.chunk("first", true)
            if (answer != null) agent.chunk(answer, true, step = "step-3")
            agent.finish(frame)
            val result = withTimeout(5_000L) { opening.await() }
            assertEquals(answer == "\n\nafter image", result.isSuccess)
            if (result.isSuccess) session.closeSession("same")
            assertTrue(agent.received.isEmpty())
        }
    }

    @Test fun additionalTurnsCannotReplaceOrExtendAnySealedMessage() = runBlocking {
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        val cases = listOf("missing", "short", "stale", "wrong-role", "tool-in-prefix", "continued", "before-prompt",
            "pending", "exact", "invisible", "appended", "multiple")
        for (variant in cases) {
            val opening = scope.async {
                runCatching { session.openRevised("same", "/workspace", empty, meta, expected, allowAdditional = variant != "pending") }
            }
            val frame = agent.load()
            if (variant != "missing") {
                agent.chunk(if (variant == "stale") "旧段\n\n" else "系统段\n\n")
                agent.chunk("改稿🍋")
                if (variant == "tool-in-prefix") agent.tool("tool_call")
                agent.chunk("修订", true)
                if (variant != "short") agent.chunk("答复", variant != "wrong-role")
            }
            if (variant == "continued") agent.chunk("stale continuation", true)
            if (variant == "before-prompt") agent.tool("tool_call_update")
            if (variant != "exact") {
                agent.chunk(if (variant == "invisible") "\u200B\u2060" else "new user")
                agent.tool("tool_call")
                agent.tool("tool_call_update")
                agent.chunk("new answer", true, step = "step-5")
                if (variant == "multiple") {
                    agent.chunk("another user")
                    agent.chunk("last answer", true, step = "step-7")
                }
            }
            agent.finish(frame)
            val result = withTimeout(5_000L) { opening.await() }
            assertEquals(variant, variant in setOf("appended", "multiple", "tool-in-prefix", "before-prompt"), result.isSuccess)
            assertEquals(variant, result.isSuccess, session.channel("same")?.isOpen == true)
            if (result.isSuccess) session.closeSession("same")
            assertTrue(agent.received.isEmpty())
        }
    }

    @Test fun cancellationWhileCatalogIsUnverifiedLeavesNoUsableChannel() = runBlocking {
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        val awaitingCatalog = CompletableDeferred<Unit>()
        val blocker = CompletableDeferred<Unit>()
        val loading = scope.async {
            session.openRevised("same", "/workspace", empty, meta, AgyRevisionStore.Replay.plain(expected)) {
                awaitingCatalog.complete(Unit)
                blocker.await()
            }
        }
        val frame = agent.load()
        agent.chunk(expected[0].second)
        agent.chunk(expected[1].second, true)
        agent.finish(frame)
        withTimeout(5_000L) { awaitingCatalog.await() }
        assertNull(session.channel("same"))
        loading.cancel()
        withTimeout(5_000L) { loading.join() }
        assertNull(session.channel("same"))
        assertTrue(agent.received.isEmpty())
    }

    @Test fun loadingDependsOnTheSessionCapabilityAndReplayInsteadOfTheVersionLabel() = runBlocking {
        val unavailable = fixture(load = false)
        val blocked = unavailable.session(scope)
        blocked.initialize()
        assertTrue(runCatching { blocked.openRevised("same", "/workspace", empty, meta, expected) }.isFailure)
        assertTrue(unavailable.received.isEmpty())
        for (version in listOf("1.5.31", "1.6.1", "preview")) {
            val agent = fixture(version)
            val session = agent.session(scope)
            session.initialize()
            val opening = scope.async { session.openRevised("same", "/workspace", empty, meta, expected) }
            val frame = agent.load()
            agent.chunk(expected[0].second)
            agent.chunk(expected[1].second, true)
            agent.finish(frame)
            assertEquals(AcpOpenResult.Resumed("same"), withTimeout(5_000L) { opening.await() }.result)
            assertTrue(agent.received.isEmpty())
        }
    }

    private fun listTools(server: JsonObject): Int {
        val conn = URI(checkNotNull(server.str("url"))).toURL().openConnection() as HttpURLConnection
        val auth = server.getValue("headers").jsonArray.single().jsonObject.str("value")
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.requestMethod = "POST"
        conn.setRequestProperty("Authorization", auth)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        return try {
            conn.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""".toByteArray()) }
            if (conn.responseCode != 200) return -conn.responseCode
            val response = Json.parseToJsonElement(conn.inputStream.bufferedReader().use { it.readText() }).jsonObject
            response.getValue("result").jsonObject.getValue("tools").jsonArray.size
        } finally {
            conn.disconnect()
        }
    }

    @Test fun freshAuthenticatedListMustMatchThisTurnsNamesAndSchemas() = checkCatalog(managed = true)

    @Test fun rawCatalogStillRequiresTheBoundSessionAndCurrentToolSet() = checkCatalog(managed = false)

    private fun checkCatalog(managed: Boolean) = runBlocking {
        val agent = fixture()
        val session = agent.session(scope)
        session.initialize()
        val owner = Job()
        var executed = false
        fun tool(type: String) = BridgeTool.Native(
            "echo", "echo", InputSchema.Obj(buildJsonObject { putJsonObject("x") { put("type", type) } }),
            false,
        ) { executed = true; emptyList() }
        val tools = mutableMapOf<String, BridgeTool>("rk__echo" to tool("string"))
        val context = ActiveTurnContext(
            exposedTools = tools, owner = owner, sessionId = { "same" }, allowExecution = false,
            guardContext = if (managed) AgyGuardEvalContext("ws", null, allowedMcpToolNames = setOf("rk__echo")) else null,
        )
        val bridge = AcpLocalBridge(context).start()
        try {
            val invalid = listOf(
                context.copy(owner = null),
                context.copy(sessionId = null),
                context.copy(sessionId = { "not-ours" }),
                context.copy(allowExecution = true),
                context.copy(guardContext = AgyGuardEvalContext("ws", null, freehand = true)),
                context.copy(guardContext = AgyGuardEvalContext("ws", null, allowedMcpToolNames = setOf("other"))),
            )
            for (bad in invalid) {
                bridge.updateTurnContext(bad)
                assertTrue(runCatching {
                    withTimeout(1_000L) { bridge.openRevisedMcp(session, "same", "/workspace", meta, AgyRevisionStore.Replay.plain(expected)) }
                }.isFailure)
                assertTrue(agent.received.isEmpty())
            }
            var prior: JsonObject? = null
            for (variant in listOf("schema", "missing", "replaced", "stale-turn", "wrong-endpoint", "stale-prefix", "missing-followup", "valid")) {
                tools.clear()
                tools["rk__echo"] = tool("string")
                bridge.updateTurnContext(context)
                val opening = scope.async { runCatching {
                    bridge.openRevisedMcp(session, "same", "/workspace", meta, AgyRevisionStore.Replay.plain(expected),
                        allowAdditional = variant in setOf("stale-prefix", "missing-followup", "valid"))
                } }
                val frame = agent.load()
                val server = frame.getValue("params").jsonObject.getValue("mcpServers").jsonArray.single().jsonObject
                assertEquals(AcpLocalBridge.SERVER_NAME, server.str("name"))
                prior?.let { assertEquals(-401, listTools(it)) }
                prior = server
                when (variant) {
                    "schema" -> tools["rk__echo"] = tool("integer")
                    "missing" -> tools.clear()
                    "replaced" -> tools["rk__other"] = tools.remove("rk__echo")!!
                }
                if (variant == "wrong-endpoint") {
                    assertEquals(1, listTools(bridge.toAcpMcpServerJson()))
                } else {
                    assertEquals(if (variant == "missing") 0 else 1, listTools(server))
                }
                if (variant == "stale-turn") bridge.updateTurnContext(context)
                agent.chunk(if (variant == "stale-prefix") "stale" else expected[0].second)
                agent.chunk(expected[1].second, true)
                if (variant == "valid" || variant == "stale-prefix") {
                    agent.chunk("follow-up")
                    agent.tool("tool_call")
                    agent.tool("tool_call_update")
                    agent.chunk("answer", true, step = "step-5")
                }
                agent.finish(frame)
                val result = withTimeout(7_000L) { opening.await() }
                assertEquals(variant, variant == "valid", result.isSuccess)
                assertEquals(variant, variant == "valid", session.channel("same")?.isOpen == true)
                assertFalse(executed)
            }
        } finally {
            bridge.close()
            owner.cancel()
        }
    }
}
