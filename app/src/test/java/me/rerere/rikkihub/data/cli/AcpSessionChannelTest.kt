package me.rerere.rikkihub.data.cli

import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.dice.DiceResult
import me.rerere.rikkihub.data.board.WorkAttempt
import me.rerere.rikkihub.data.board.WorkBlock
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.WorkDAO
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.WorkTarget
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

/** Several sessions in one [AcpSession]: routing by session id, and a cancel one session's agent ignores. */
class AcpSessionChannelTest {
    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun cleanup() { scope.cancel() }

    /** A fake agent: answers `initialize` and `session/new` (s1, s2, …); everything else is queued for the test. */
    internal class FakeAgent(private val initialization: JsonObject? = null) {
        @Volatile var replyToNew = true
        private val agentIn = PipedInputStream(1 shl 16)
        private val appOut = PipedOutputStream(agentIn)
        private val appIn = PipedInputStream(1 shl 16)
        private val agentOut = PipedOutputStream(appIn)
        val received = LinkedBlockingQueue<JsonObject>()
        val closes = AtomicInteger()
        private var sessions = 0

        fun session(scope: CoroutineScope) = AcpSession(
            stdout = appIn,
            stdin = appOut,
            stderr = ByteArrayInputStream(ByteArray(0)),
            scope = scope,
            closeProcess = { closes.incrementAndGet() },
        ).also { Thread(::run).apply { isDaemon = true }.start() }

        fun send(frame: JsonObject) = synchronized(agentOut) {
            agentOut.write((JsonInstant.encodeToString(JsonObject.serializer(), frame) + "\n").toByteArray())
            agentOut.flush()
        }

        fun reply(id: JsonElement, result: JsonObject = JsonObject(emptyMap())) = send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        })

        fun commands(sessionId: String, vararg names: String) = send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("update") {
                    put("sessionUpdate", "available_commands_update")
                    put("availableCommands", buildJsonArray {
                        names.forEach { name -> add(buildJsonObject { put("name", name) }) }
                    })
                }
            }
        })

        fun update(sessionId: String, text: String, messageId: String? = null) = send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("update") {
                    put("sessionUpdate", "agent_message_chunk")
                    messageId?.let { put("messageId", it) }
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", text)
                    }
                }
            }
        })

        fun rawUpdate(sessionId: String, update: JsonObject) = send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sessionId)
                put("update", update)
            }
        })

        fun askPermission(requestId: Int, sessionId: String) = send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("method", "session/request_permission")
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("toolCall") { put("toolCallId", "t-$requestId") }
                put("options", buildJsonArray {
                    add(buildJsonObject {
                        put("optionId", "allow")
                        put("name", "Allow")
                        put("kind", "allow_once")
                    })
                })
            }
        })

        /** The next frame from the app matching [predicate]; others are skipped. */
        fun next(predicate: (JsonObject) -> Boolean): JsonObject {
            while (true) {
                val frame = received.poll(10, TimeUnit.SECONDS) ?: error("no matching frame from the app")
                if (predicate(frame)) return frame
            }
        }

        private fun run() {
            val reader = agentIn.bufferedReader()
            while (true) {
                val line = runCatching { reader.readLine() }.getOrNull() ?: break
                val frame = JsonInstant.parseToJsonElement(line).jsonObject
                when (frame.method()) {
                    "initialize" -> reply(frame["id"]!!, initialization ?: buildJsonObject {
                        putJsonObject("agentCapabilities") {
                            putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                        }
                    })
                    "session/new" -> if (replyToNew) {
                        reply(frame["id"]!!, buildJsonObject { put("sessionId", "s${++sessions}") })
                    } else received.put(frame)
                    else -> received.put(frame)
                }
            }
        }
    }

    @Test fun newSessionCommandFrameCanArriveBeforeOpenResumes() = runBlocking {
        withTimeout(TIMEOUT) {
            val agent = FakeAgent()
            val session = agent.session(scope)
            session.initialize()
            val previous = session.open(null, "/w", null).channel
            val dispatched = CountDownLatch(1)
            scope.launch {
                previous.runtime.first { it.commands.any { cmd -> cmd.name == "done" } }
                dispatched.countDown()
            }
            agent.replyToNew = false
            val opening = async(start = CoroutineStart.UNDISPATCHED) { session.open(null, "/w", null) }
            val request = agent.next { it.method() == "session/new" }
            agent.reply(request["id"]!!, buildJsonObject { put("sessionId", "early") })
            agent.commands("early", "plan", "learn")
            // The previous channel acts as a barrier while the opener is suspended on this thread.
            agent.commands(previous.sessionId, "done")
            assertTrue(dispatched.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("plan", "learn"), opening.await().channel.runtime.value.commands.map { it.name })
        }
    }

    @Test fun commandsDistinguishUnknownMalformedAndExplicitlyEmpty() = runBlocking {
        val session = FakeAgent().session(scope)
        session.initialize()
        val channel = session.open(null, "/w", null).channel
        assertFalse(channel.runtime.value.commandsReady)
        fun update(vararg names: String) = channel.onUpdate(buildJsonObject {
            put("sessionUpdate", "available_commands_update")
            put("availableCommands", buildJsonArray {
                names.forEach { name ->
                    add(buildJsonObject {
                        put("name", name)
                        putJsonObject("input") { put("hint", "topic") }
                    })
                }
            })
        })
        val first = async(start = CoroutineStart.UNDISPATCHED) { channel.awaitCommands() }
        update("plan", "/plan", "bad\nname", "bad name", "//invalid", "learn")
        assertEquals(listOf("plan", "learn"), first.await().commands.map { it.name })
        channel.onUpdate(buildJsonObject {
            put("sessionUpdate", "available_commands_update")
            put("availableCommands", JsonPrimitive("invalid"))
        })
        assertEquals("topic", channel.runtime.value.commands.first().inputHint)
        update()
        assertTrue(channel.awaitCommands().commandsReady)
        assertTrue(channel.runtime.value.commands.isEmpty())
        update("new.command")
        assertEquals("new.command", channel.awaitCommands().commands.single().name)
    }

    @Test fun onlyValidatedUserCommandsMoveAheadOfGeneratedContext() = runBlocking {
        val agent = FakeAgent()
        val session = agent.session(scope)
        session.initialize()
        val channel = session.open(null, "/w", null).channel
        agent.commands(channel.sessionId, "plan", "learn", "compact")
        val original = UIMessage.user("  /plan　第一段\n   第二段")
        val marked = original.copy(parts = CliInput.markAgyCommand(original.parts, original.parts))
        assertTrue(CliInput.isDirectCommand(marked))
        assertFalse(CliInput.isDirectCommand(original))
        val custom = UIMessage.user("/custom:tool help")
        assertFalse(CliInput.isDirectCommand(custom))
        assertTrue(CliInput.isDirectCommand(custom.copy(parts = CliInput.markAgyCommand(custom.parts, custom.parts))))
        assertFalse(CliInput.isDirectCommand(UIMessage.user("/compact")))
        assertEquals("/plan", CliInput.routeAgyCommand(marked, channel, true).head)
        assertEquals("第一段\n   第二段", CliInput.routeAgyCommand(marked, channel, true).message.toText())
        assertEquals(original.toText(), marked.toText())
        assertEquals(marked, CliInput.routeAgyCommand(marked, channel, false).message)
        val dice = DiceResult("1", "name", "weather", DicePosition.USER_TOP, "1–6", 5, text = "rain")
        val rolled = marked.copy(parts = DiceRecord.attach(marked.parts, listOf(dice)))
        assertFalse(CliInput.sameLeadingCommand(rolled, DiceRecord.withUserBlocks(rolled)))
        assertTrue(CliInput.sameLeadingCommand(marked, marked))
        val routed = CliInput.routeAgyCommand(rolled, channel, false)
        assertEquals("/plan", routed.head)
        assertEquals(listOf(dice), DiceRecord.of(routed.message))
        assertEquals("<weather>\nrain\n</weather>\n\n第一段\n   第二段", DiceRecord.withUserBlocks(routed.message).toText())
        val injected = CliInput.markAgyCommand(UIMessage.user("macro").parts, marked.parts)
        assertEquals(null, CliInput.routeAgyCommand(original.copy(parts = injected), channel, true).head)
        val withImage = listOf(UIMessagePart.Image("file:///example.png")) + original.parts
        assertEquals(withImage, CliInput.markAgyCommand(withImage, withImage))
        assertEquals(null, CliInput.routeAgyCommand(rolled.copy(literalInput = true), channel, true).head)
        assertEquals(null, CliInput.routeAgyCommand(rolled.copy(isSynthetic = true), channel, true).head)
        val bare = UIMessage.user("/compact ")
        assertEquals(bare.parts, CliInput.markAgyCommand(bare.parts, bare.parts))
        val task = UIMessage.user("/compact write\n   more")
        val compact = task.copy(parts = CliInput.markAgyCommand(task.parts, task.parts))
        assertTrue(CliInput.isDirectCommand(compact))
        assertEquals("/compact", CliInput.routeAgyCommand(compact, channel, true).head)
        assertEquals(task, CliInput.onlyContinuationOnRetry(task))
        val retry = CliInput.onlyContinuationOnRetry(compact)
        assertEquals("write\n   more", retry.toText())
        assertEquals(compact.id, retry.id)
        assertEquals(null, CliInput.routeAgyCommand(retry, channel, true).head)
        assertEquals(task.toText(), compact.toText())
        channel.onUpdate(buildJsonObject {
            put("sessionUpdate", "available_commands_update")
            put("availableCommands", buildJsonArray {})
        })
        assertEquals(null, CliInput.routeAgyCommand(rolled, channel, true).head)
    }

    @Test fun historySlashWordsAreSplitWithoutChangingTheJoinedPrompt() {
        fun text(value: String) = buildJsonObject {
            put("type", "text")
            put("text", value)
        }
        val image = buildJsonObject { put("type", "image") }
        val history = "旧内容🧩\n/plan 提纲\n/learn\n/compact"
        val input = listOf(image, text(""), text(history), text("\n\n继续"))
        val routed = CliInput.neutralizeAgyContext(input)
        assertEquals(listOf(image, text(""), text("旧内容🧩\n/"), text("plan 提纲\n/learn\n/compact"), input.last()), routed)
        assertEquals(history, input[2].str("text"))
        assertEquals(listOf(text("/"), text("compact")), CliInput.neutralizeAgyContext(listOf(text("/compact"))))
        val paths = listOf(text("https://example.org/plan /workspace/sub/file x/plan /"), text("/plan"))
        assertTrue(CliInput.neutralizeAgyContext(paths) === paths)
        val explicit = listOf(text("/learn 当前目标\n/plan 旧材料"))
        assertEquals(listOf(text("/learn"), text(" 当前目标\n/plan 旧材料")), CliInput.isolateAgyCommand(explicit))
        val ordinary = listOf(text("/plan 正文"), text("/learn 已隔离"))
        assertTrue(CliInput.isolateAgyCommand(ordinary) === ordinary)
    }

    @Test fun updatesAndPermissionsReachOnlyTheirOwnSession() = runBlocking {
        withTimeout(TIMEOUT) {
            val agent = FakeAgent()
            val session = agent.session(scope)
            session.initialize()
            val s1 = session.open(null, "/w", null).channel
            val s2 = session.open(null, "/w", null).channel
            assertEquals(listOf("s1", "s2"), listOf(s1.sessionId, s2.sessionId))

            val texts1 = CopyOnWriteArrayList<String>()
            val asked1 = CopyOnWriteArrayList<String>()
            val turn = scope.async {
                s1.prompt(
                    blocks = emptyList(),
                    onUpdate = { texts1 += it["content"]!!.jsonObject["text"]!!.jsonPrimitive.content },
                    onPermission = { asked1 += it.toolCallId; AcpPermissionOutcome.Selected("allow") },
                )
            }
            val prompt = agent.next { it.method() == "session/prompt" }
            agent.update("s2", "for s2")
            agent.update("s1", "for s1")
            agent.update("unknown", "for nobody")
            agent.askPermission(100, "s2")
            agent.askPermission(101, "s1")
            val answers = (1..2).map { agent.next { frame -> frame.method() == null && frame["id"] != null } }
            agent.reply(prompt["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            turn.await()

            assertEquals(listOf("for s1"), texts1)
            assertEquals(listOf("t-101"), asked1)
            val outcomes = answers.associate { it["id"]!!.jsonPrimitive.content to it["result"]!!.jsonObject["outcome"]!!.jsonObject }
            assertEquals("cancelled", outcomes["100"]!!["outcome"]!!.jsonPrimitive.content)
            assertEquals("allow", outcomes["101"]!!["optionId"]!!.jsonPrimitive.content)
        }
    }

    @Test fun anUnansweredCancelGivesUpTheSessionAndKeepsTheProcessWhileAnotherTurnRuns() = runBlocking {
        withTimeout(TIMEOUT) {
            val agent = FakeAgent()
            val session = agent.session(scope)
            session.initialize()
            val s1 = session.open(null, "/w", null).channel
            val s2 = session.open(null, "/w", null).channel

            val texts2 = CopyOnWriteArrayList<String>()
            val asked = CompletableDeferred<Unit>()
            val turn2 = scope.async {
                s2.prompt(
                    blocks = emptyList(),
                    onUpdate = { texts2 += it["content"]!!.jsonObject["text"]!!.jsonPrimitive.content },
                    onPermission = { asked.complete(Unit); awaitCancellation() },
                )
            }
            agent.next { it.method() == "session/prompt" && it.sessionId() == "s2" }
            val turn1 = scope.async { s1.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled }) }
            agent.next { it.method() == "session/prompt" && it.sessionId() == "s1" }

            // The agent never ends s1's turn after session/cancel.
            turn1.cancel()
            assertTrue(agent.next { it.method() == "session/cancel" }.sessionId() == "s1")
            try {
                turn1.await()
            } catch (_: CancellationException) {
            }
            assertFalse("s1 given up", s1.isOpen)
            assertEquals("process kept: s2 is in a turn", 0, agent.closes.get())

            // s2 still works; late updates of s1 go nowhere.
            agent.update("s1", "late for s1")
            agent.update("s2", "for s2")
            agent.askPermission(200, "s2")
            asked.await()
            assertEquals(listOf("for s2"), texts2)

            // Giving up s2 as well leaves no session in a turn: the process goes.
            turn2.cancel()
            try {
                turn2.await()
            } catch (_: CancellationException) {
            }
            assertEquals(1, agent.closes.get())
        }
    }

    @Test fun closingASessionStopsItsUpdatesAndTellsTheAgent() = runBlocking {
        withTimeout(TIMEOUT) {
            val agent = FakeAgent()
            val session = agent.session(scope)
            session.initialize()
            val s1 = session.open(null, "/w", null).channel
            val closing = scope.async { s1.close() }
            val request = agent.next { it.method() == "session/close" }
            assertEquals("s1", request.sessionId())
            agent.reply(request["id"]!!)
            closing.await()
            assertFalse(s1.isOpen)
            assertEquals(null, session.channel("s1"))
            agent.update("s1", "after close")
            delay(100)
        }
    }

    @Test fun builtInAgyNativePromptsProduceAgyEndWhileThirdPartyStaysNull() = runBlocking {
        withTimeout(TIMEOUT) {
            // Third-party ACP: agyEnd remains null
            val thirdParty = FakeAgent()
            val thirdSession = thirdParty.session(scope)
            thirdSession.initialize(isBuiltInAgy = false)
            val thirdCh = thirdSession.open(null, "/w", null).channel
            val thirdTurn = scope.async {
                thirdCh.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val thirdReq = thirdParty.next { it.method() == "session/prompt" }
            thirdParty.update(thirdCh.sessionId, "$AGY_CONTENT_SAFETY_ERROR.")
            thirdParty.reply(thirdReq["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(null, thirdTurn.await().agyEnd)

            // Built-in AGY: unified AgyEnd across retry safety, output limit, max_tokens, missing stopReason, and late ask_question
            val agyInit = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                    putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                }
            }
            val agent = FakeAgent(agyInit)
            val session = agent.session(scope)
            session.initialize(isBuiltInAgy = true)
            val channel = session.open(null, "/w", null).channel

            // 1. Retry segment switches from prose to bare safety warning -> CONTENT_FILTER
            val safetyTurn = scope.async {
                channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val req1 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "第一版正文", messageId = "step-1")
            agent.update(channel.sessionId, "\n\n$AGY_CONTENT_SAFETY_ERROR.\n", messageId = "step-10")
            agent.reply(req1["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER), safetyTurn.await().agyEnd)

            // 2. Late unknown ask_question tool_call_update must NOT reset current candidate error
            val lateQTurn = scope.async {
                channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val req2 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "\n$AGY_CONTENT_SAFETY_ERROR.\n", messageId = "step-2")
            agent.rawUpdate(channel.sessionId, buildJsonObject {
                put("sessionUpdate", "tool_call_update")
                put("toolCallId", "stale-ask-q-from-previous-turn")
                put("status", "completed")
            })
            agent.reply(req2["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER), lateQTurn.await().agyEnd)

            // 3. Known tool_call resets earlier segment so subsequent clean prose completes
            val toolTurn = scope.async {
                channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val req3 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "$AGY_EXECUTOR_ERROR pre-tool noise", messageId = "step-3")
            agent.rawUpdate(channel.sessionId, buildJsonObject {
                put("sessionUpdate", "tool_call")
                put("toolCallId", "known-call-1")
                put("status", "in_progress")
            })
            agent.rawUpdate(channel.sessionId, buildJsonObject {
                put("sessionUpdate", "tool_call_update")
                put("toolCallId", "known-call-1")
                put("status", "completed")
            })
            agent.update(channel.sessionId, "工具后正常回答。", messageId = "step-4")
            agent.reply(req3["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE), toolTurn.await().agyEnd)

            // 4. Explicit max_tokens -> MAX_TOKENS; omitted stopReason -> INCOMPLETE
            val maxTurn = scope.async {
                channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val req4 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "截断正文", messageId = "step-5")
            agent.reply(req4["id"]!!, buildJsonObject { put("stopReason", "max_tokens") })
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.MAX_TOKENS), maxTurn.await().agyEnd)

            val implicitTurn = scope.async {
                channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val req5 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "正常字但无stopReason", messageId = "step-6")
            agent.reply(req5["id"]!!, buildJsonObject {})
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.INCOMPLETE), implicitTurn.await().agyEnd)
        }
    }

    @Test fun nativeRevisionConfirmQuoteVerifiesStrippedAndPayloadAndHandlesFailureSafely() = runBlocking {
        withTimeout(TIMEOUT) {
            val agyInit = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                    putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                }
            }
            val agent = FakeAgent(agyInit)
            val session = agent.session(scope)
            session.initialize(isBuiltInAgy = true)
            val channel = session.open(null, "/w", null).channel

            val quoted = "$AGY_CONTENT_SAFETY_ERROR."
            val revOk = AgyRevisionSend(channel.sessionId).apply {
                confirmQuote = { tail ->
                    assertEquals(quoted, tail.candidate)
                    assertEquals("\n\n", tail.stripped)
                    CliPrompts.hash("\n\n$quoted")
                }
            }
            val t1 = scope.async {
                withContext(revOk) {
                    channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
                }
            }
            val req1 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "前段", messageId = "step-1")
            agent.update(channel.sessionId, "\n\n$quoted", messageId = "step-2")
            agent.reply(req1["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(
                AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE, verifiedQuote = true),
                t1.await().agyEnd,
            )

            // Callback throwing non-cancellation IOException safely falls back to unverified CONTENT_FILTER
            val revFail = AgyRevisionSend(channel.sessionId).apply {
                confirmQuote = { throw java.io.IOException("disk busy") }
            }
            val t2 = scope.async {
                withContext(revFail) {
                    channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
                }
            }
            val req2 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, quoted, messageId = "step-3")
            agent.reply(req2["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(
                AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER, verifiedQuote = false),
                t2.await().agyEnd,
            )
        }
    }

    @Test fun trailingThoughtOnNewMessageIdPreservesPriorSafetyCandidateAndDoesNotWashOutToComplete() = runBlocking {
        withTimeout(TIMEOUT) {
            val agyInit = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                    putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                }
            }
            val agent = FakeAgent(agyInit)
            val session = agent.session(scope)
            session.initialize(isBuiltInAgy = true)
            val channel = session.open(null, "/w", null).channel

            fun thought(sid: String, text: String, messageId: String) = agent.rawUpdate(
                sid,
                buildJsonObject {
                    put("sessionUpdate", "agent_thought_chunk")
                    put("messageId", messageId)
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", text)
                    }
                },
            )

            // 1. m1(safety warning) -> m2(thought only) -> end_turn MUST remain CONTENT_FILTER.
            val t1 = scope.async {
                channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val req1 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "$AGY_CONTENT_SAFETY_ERROR.", messageId = "m1")
            thought(channel.sessionId, "retrying", messageId = "m2")
            agent.reply(req1["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER), t1.await().agyEnd)

            // 2. m1(prose) -> m2(safety warning) -> m3(thought) -> m4(thought) -> end_turn MUST remain CONTENT_FILTER.
            val t2 = scope.async {
                channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val req2 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "前段草稿", messageId = "m1")
            agent.update(channel.sessionId, "\n\n$AGY_CONTENT_SAFETY_ERROR.", messageId = "m2")
            thought(channel.sessionId, "retrying-1", messageId = "m3")
            thought(channel.sessionId, "retrying-2", messageId = "m4")
            agent.reply(req2["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER), t2.await().agyEnd)

            // 3. m1(safety warning) -> m2(thought) -> m2(clean prose) -> end_turn recovers cleanly to COMPLETE.
            val t3 = scope.async {
                channel.prompt(emptyList(), onUpdate = {}, onPermission = { AcpPermissionOutcome.Cancelled })
            }
            val req3 = agent.next { it.method() == "session/prompt" }
            agent.update(channel.sessionId, "$AGY_CONTENT_SAFETY_ERROR.", messageId = "m1")
            thought(channel.sessionId, "retrying", messageId = "m2")
            agent.update(channel.sessionId, "恢复后的正常正文", messageId = "m2")
            agent.reply(req3["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE), t3.await().agyEnd)
        }
    }

    @Test fun trailingThoughtAfterNormalVisibleBodyPreventsStaleTerminalCauseVeto() = runBlocking {
        withTimeout(TIMEOUT) {
            val agyInit = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                    putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                }
            }
            val agent = FakeAgent(agyInit)
            val session = agent.session(scope)
            session.initialize(isBuiltInAgy = true)
            val channel = session.open(null, "/w", null).channel

            fun thought(sid: String, text: String, messageId: String) = agent.rawUpdate(
                sid,
                buildJsonObject {
                    put("sessionUpdate", "agent_thought_chunk")
                    put("messageId", messageId)
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", text)
                    }
                },
            )

            val root = temp.newFolder("trailing-thought-visible-veto")
            val dataDir = File(root, "profile/antigravity-cli").apply { mkdirs() }
            val scratch = File(root, "scratch").apply { mkdirs() }
            val staleDbScan = AgyGenerationEvidence.Scan(
                execution = "exec-stale",
                input = 0,
                answer = null,
                checkpoints = emptyList(),
                summaryAt = emptyMap(),
                current = emptySet(),
                terminalError = 1,
                noAnswerRequest = false,
                continuations = emptyMap(),
                tools = emptyList(),
                finalModelStep = null,
                terminalCause = AgyCause.FILTER,
                lastStepIndex = 1,
            )
            val inspectCount = AtomicInteger()
            fun makeSource() = AgyPromptSource(
                root = root,
                dataDir = dataDir,
                scratch = scratch,
                fresh = true,
                cursor = null,
                conversationId = Uuid.random(),
                currentArchiveEpoch = { 10L },
                inspectDelivery = { _, _, _, _, _, _, _, _, _, _ ->
                    inspectCount.incrementAndGet()
                    staleDbScan
                },
            )

            // 1. Normal visible body on m1 followed by trailing thought on m2 MUST NOT be vetoed by stale sid.db FILTER error
            //    when JSONL hasn't flushed (finalModelStep == null), across COMPLETE / MAX_TOKENS / STEP_LIMIT.
            for ((stopReason, expectedKind) in listOf(
                "end_turn" to AcpPromptResult.AgyEnd.Kind.COMPLETE,
                "max_tokens" to AcpPromptResult.AgyEnd.Kind.MAX_TOKENS,
                "max_turn_requests" to AcpPromptResult.AgyEnd.Kind.STEP_LIMIT,
            )) {
                val turn = scope.async {
                    withContext(makeSource()) {
                        channel.prompt(
                            blocks = listOf(buildJsonObject { put("type", "text"); put("text", "normal reply $stopReason") }),
                            onUpdate = {},
                            onPermission = { AcpPermissionOutcome.Cancelled },
                        )
                    }
                }
                val req = agent.next { it.method() == "session/prompt" }
                agent.update(channel.sessionId, "Visible normal body for $stopReason", messageId = "m1-$stopReason")
                thought(channel.sessionId, "trailing thought", messageId = "m2-$stopReason")
                agent.reply(req["id"]!!, buildJsonObject { put("stopReason", stopReason) })
                assertEquals(
                    "Stale sid.db terminalCause must not veto visible m1 body on $stopReason",
                    AcpPromptResult.AgyEnd(expectedKind),
                    turn.await().agyEnd,
                )
            }

            // 2. Contrast: pure thought on m1 + thought on m2 (no visible body) STILL lets terminalCause=FILTER classify as CONTENT_FILTER.
            val emptyTurn = scope.async {
                withContext(makeSource()) {
                    channel.prompt(
                        blocks = listOf(buildJsonObject { put("type", "text"); put("text", "empty thought only") }),
                        onUpdate = {},
                        onPermission = { AcpPermissionOutcome.Cancelled },
                    )
                }
            }
            val emptyReq = agent.next { it.method() == "session/prompt" }
            thought(channel.sessionId, "only thought 1", messageId = "e1")
            thought(channel.sessionId, "only thought 2", messageId = "e2")
            agent.reply(emptyReq["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            assertEquals(
                AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER),
                emptyTurn.await().agyEnd,
            )
            assertTrue("inspectDelivery must have run for all turns, count=${inspectCount.get()}", inspectCount.get() >= 4)
        }
    }

    @Test fun revokingArchiveAuthorizationMidTurnClearsEarlyScanAndProof() = runBlocking {
        withTimeout(TIMEOUT) {
            val agyInit = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                    putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                }
            }
            val agent = FakeAgent(agyInit)
            val session = agent.session(scope)
            session.initialize(isBuiltInAgy = true)
            val channel = session.open(null, "/w", null).channel

            val root = temp.newFolder("revoke-root")
            val dataDir = File(root, "profile/antigravity-cli").apply { mkdirs() }
            val scratch = File(root, "scratch").apply { mkdirs() }
            val epoch = AtomicReference<Long?>(10L)
            val earlyDone = CompletableDeferred<Unit>()
            val inspectCount = AtomicInteger()
            val earlyScan = AgyGenerationEvidence.Scan(
                execution = "exec-revoke",
                input = 0,
                answer = AgyGenerationEvidence.Observation(1, retained = 4, answerHash = null),
                checkpoints = listOf(2),
                summaryAt = emptyMap(),
                current = emptySet(),
                terminalError = 3,
                noAnswerRequest = false,
                continuations = emptyMap(),
                tools = emptyList(),
                finalModelStep = null,
                terminalCause = AgyCause.FILTER,
                lastStepIndex = 3,
            )
            val source = AgyPromptSource(
                root = root,
                dataDir = dataDir,
                scratch = scratch,
                fresh = true,
                cursor = null,
                conversationId = Uuid.random(),
                currentArchiveEpoch = { epoch.get() },
                inspectDelivery = { _, _, _, _, _, _, _, _, _, active ->
                    inspectCount.incrementAndGet()
                    if (!active()) null else earlyScan.also { earlyDone.complete(Unit) }
                },
            )

            val turn = scope.async {
                withContext(source) {
                    channel.prompt(
                        blocks = listOf(buildJsonObject { put("type", "text"); put("text", "test") }),
                        onUpdate = {},
                        onPermission = { AcpPermissionOutcome.Cancelled },
                    )
                }
            }
            val req = agent.next { it.method() == "session/prompt" }
            // Trigger early observeBoundary() via tool_call so Turn.scan is populated before revocation.
            agent.rawUpdate(channel.sessionId, buildJsonObject {
                put("sessionUpdate", "tool_call")
                put("toolCallId", "c1")
                put("status", "in_progress")
            })
            earlyDone.await()
            assertEquals(1, inspectCount.get())

            // Revoke archive authorization BEFORE end_turn -> early scan must be cleared and NOT published!
            epoch.set(null)
            agent.rawUpdate(channel.sessionId, buildJsonObject {
                put("sessionUpdate", "tool_call_update")
                put("toolCallId", "c1")
                put("status", "completed")
            })
            agent.reply(req["id"]!!, buildJsonObject { put("stopReason", "end_turn") })
            val result = turn.await()

            assertEquals("Revocation must stop further disk inspection", 1, inspectCount.get())
            assertTrue("Revoked early scan checkpoints must not publish notices: ${result.cliNotices}", result.cliNotices.isEmpty())
            assertTrue("Revoked early scan must not leak retained receipts: ${result.cliInput}", result.cliInput.all { it.step == null && it.retainedBytes == null })
            assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE), result.agyEnd)
        }
    }

    @Test fun multiMessageIdAutoContinueRestrictionAppliesOnlyToAgyAndNotThirdPartyAcp() = runBlocking {
        withTimeout(TIMEOUT) {
            fun createWorkRun(taskId: String): Pair<WorkRun, () -> Unit> {
                val txPool = Executors.newSingleThreadExecutor()
                val tasks = ConcurrentHashMap<String, WorkTask>()
                val attempts = ConcurrentHashMap<Pair<String, Int>, WorkAttempt>()
                val versions = ConcurrentHashMap<String, WorkVersion>()
                val blocks = ConcurrentHashMap<Pair<String, Int>, WorkBlock>()
                val task = WorkTask(
                    id = taskId, conversationId = "conv-1", operationKey = taskId, requestHash = taskId,
                    anchor = "a1", role = "main", label = "main", backend = "CLI", contextKey = "",
                    payload = "", autoWake = true, independent = false, parentId = null, controlParentId = null,
                    inputId = "in-1", createdAt = 1L, status = WorkStatus.RUNNING, attempt = 1, lease = "lease-1",
                )
                tasks[task.id] = task
                attempts[task.id to 1] = WorkAttempt(task.id, 1, "lease-1", 1L)

                val workDao = Proxy.newProxyInstance(
                    WorkDAO::class.java.classLoader,
                    arrayOf(WorkDAO::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "get" -> tasks[args[0] as String]
                        "attempt" -> attempts[(args[0] as String) to (args[1] as Int)]
                        "version" -> versions[args[0] as String]
                        "update" -> {
                            when (val arg = args[0]) {
                                is WorkTask -> {
                                    tasks[arg.id] = arg
                                    Unit
                                }
                                is WorkAttempt -> {
                                    attempts[arg.taskId to arg.attempt] = arg
                                    Unit
                                }
                                is WorkVersion -> {
                                    versions[arg.id] = arg
                                    1
                                }
                                else -> Unit
                            }
                        }
                        "insert" -> {
                            when (val arg = args[0]) {
                                is WorkVersion -> versions[arg.id] = arg
                                is WorkBlock -> blocks[arg.sha256 to arg.position] = arg
                            }
                            Unit
                        }
                        "insertBlocks" -> {
                            @Suppress("UNCHECKED_CAST")
                            val list = args[0] as List<WorkBlock>
                            list.forEach { blocks[it.sha256 to it.position] = it }
                            list.indices.map { it.toLong() + 1L }
                        }
                        "removeVersion" -> {
                            versions.remove(args[0] as String)
                            Unit
                        }
                        "release", "deleteVersion", "deleteUnreferencedBlocks" -> Unit
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        "toString" -> "FakeWorkDAO"
                        else -> error("Unexpected WorkDAO.${method.name}")
                    }
                } as WorkDAO

                val dummySqlite = Proxy.newProxyInstance(
                    SupportSQLiteDatabase::class.java.classLoader,
                    arrayOf(SupportSQLiteDatabase::class.java),
                ) { _, _, _ -> null } as SupportSQLiteDatabase
                val dummyHelper = object : SupportSQLiteOpenHelper {
                    override val databaseName = "fake-acp-work"
                    override fun setWriteAheadLoggingEnabled(enabled: Boolean) = Unit
                    override val writableDatabase = dummySqlite
                    override val readableDatabase = dummySqlite
                    override fun close() = Unit
                }
                val db = object : AppDatabase() {
                    override val transactionExecutor: Executor get() = txPool
                    @Volatile private var depth = 0
                    @Suppress("OVERRIDE_DEPRECATION") override fun beginTransaction() { depth++ }
                    @Suppress("OVERRIDE_DEPRECATION") override fun setTransactionSuccessful() = Unit
                    @Suppress("OVERRIDE_DEPRECATION") override fun endTransaction() { depth = (depth - 1).coerceAtLeast(0) }
                    override fun inTransaction() = depth > 0
                    override fun clearAllTables() = Unit
                    override fun createInvalidationTracker() = InvalidationTracker(this, emptyMap(), emptyMap(), "work_task")
                    override val openHelper = dummyHelper
                    override fun codexDialogDao() = error("unused")
                    override fun conversationDao() = error("unused")
                    override fun memoryDao() = error("unused")
                    override fun memoryConsolidationDao() = error("unused")
                    override fun genMediaDao() = error("unused")
                    override fun messageNodeDao() = error("unused")
                    override fun managedFileDao() = error("unused")
                    override fun noteDao() = error("unused")
                    override fun favoriteDao() = error("unused")
                    override fun workspaceDao() = error("unused")
                    override fun workspaceDeviceMountDao() = error("unused")
                    override fun workspaceRemoteConfigDao() = error("unused")
                    override fun workspaceSandboxConfigDao() = error("unused")
                    override fun subagentPresetLibraryDao() = error("unused")
                    override fun folderDao() = error("unused")
                    override fun operationReceiptDao() = error("unused")
                    override fun attachmentRetentionDao() = error("unused")
                    override fun translationHistoryDao() = error("unused")
                    override fun mediaCreationDao() = error("unused")
                    override fun characterDao() = error("unused")
                    override fun usageRecordDao() = error("unused")
                    override fun lanSyncDao() = error("unused")
                    override fun boardDao() = error("unused")
                    override fun boardStewardDao() = error("unused")
                    override fun workDao() = workDao
                    override fun distillDao() = error("unused")
                }
                val work = WorkRun(
                    ledger = WorkLedger(db),
                    task = task,
                    target = WorkTarget(branch = "main", authorization = "auth"),
                    config = CollaborationConfig(autoContinue = true),
                    events = emptyList(),
                    delivery = null,
                    resuming = false,
                    current = { true },
                )
                return work to { txPool.shutdownNow() }
            }

            // 1. Third-party ACP with embeddedContext=true and multiple distinct messageIds MUST still auto-continue!
            val thirdInit = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "ThirdPartyAcp"); put("version", "1.0.0") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("promptCapabilities") { put("embeddedContext", true) }
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                }
            }
            val thirdAgent = FakeAgent(thirdInit)
            val thirdSession = thirdAgent.session(scope)
            thirdSession.initialize(isBuiltInAgy = false)
            val thirdChannel = thirdSession.open(null, "/w", null).channel
            val (thirdWork, closeThirdDb) = createWorkRun("third-party-continue")
            try {
                val collected = CopyOnWriteArrayList<String>()
                val turn = scope.async {
                    withContext(thirdWork) {
                        thirdChannel.prompt(
                            blocks = listOf(buildJsonObject { put("type", "text"); put("text", "write long") }),
                            onUpdate = { u ->
                                if (u.str("sessionUpdate") == "agent_message_chunk") {
                                    u.obj("content")?.str("text")?.let(collected::add)
                                }
                            },
                            onPermission = { AcpPermissionOutcome.Cancelled },
                        )
                    }
                }
                val req1 = thirdAgent.next { it.method() == "session/prompt" }
                thirdAgent.rawUpdate(thirdChannel.sessionId, buildJsonObject {
                    put("sessionUpdate", "usage_update")
                    put("used", 200)
                    put("size", 100_000)
                })
                thirdAgent.update(thirdChannel.sessionId, "First part with unique text ", messageId = "chunk-1")
                thirdAgent.update(thirdChannel.sessionId, "and second chunk anchor-end-42", messageId = "chunk-2")
                thirdAgent.reply(req1["id"]!!, buildJsonObject {
                    put("stopReason", "max_tokens")
                    putJsonObject("usage") {
                        put("inputTokens", 200)
                        put("outputTokens", 40)
                        put("totalTokens", 240)
                    }
                })

                // Third-party ACP MUST send the continuation prompt!
                val req2 = thirdAgent.next { it.method() == "session/prompt" }
                val promptJson = req2["params"]!!.jsonObject["prompt"]!!.toString()
                assertTrue("Expected continuation resource prompt: $promptJson", "continue_truncated_text" in promptJson)
                val anchor = "First part with unique text and second chunk anchor-end-42".takeLast(32)
                thirdAgent.update(thirdChannel.sessionId, anchor, messageId = "cont-1")
                thirdAgent.update(thirdChannel.sessionId, " — continued smoothly!", messageId = "cont-2")
                thirdAgent.reply(req2["id"]!!, buildJsonObject {
                    put("stopReason", "end_turn")
                    putJsonObject("usage") {
                        put("inputTokens", 250)
                        put("outputTokens", 15)
                        put("totalTokens", 265)
                    }
                })

                val res = turn.await()
                assertEquals("end_turn", res.stopReason)
                assertEquals(
                    "First part with unique text and second chunk anchor-end-42 — continued smoothly!",
                    collected.joinToString(""),
                )
            } finally {
                closeThirdDb()
            }

            // 2. Built-in AGY with multiple distinct messageIds MUST still block auto-continuation (unsafe=true).
            val agyInit = buildJsonObject {
                putJsonObject("agentInfo") { put("name", "Antigravity"); put("version", "1.6.7") }
                putJsonObject("agentCapabilities") {
                    putJsonObject("promptCapabilities") { put("embeddedContext", true) }
                    putJsonObject("sessionCapabilities") { putJsonObject("close") {} }
                    putJsonObject("_meta") { putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", true) } } }
                }
            }
            val agyAgent = FakeAgent(agyInit)
            val agySession = agyAgent.session(scope)
            agySession.initialize(isBuiltInAgy = true)
            val agyChannel = agySession.open(null, "/w", null).channel
            val (agyWork, closeAgyDb) = createWorkRun("agy-no-continue")
            try {
                val turn = scope.async {
                    withContext(agyWork) {
                        agyChannel.prompt(
                            blocks = listOf(buildJsonObject { put("type", "text"); put("text", "write long") }),
                            onUpdate = {},
                            onPermission = { AcpPermissionOutcome.Cancelled },
                        )
                    }
                }
                val req1 = agyAgent.next { it.method() == "session/prompt" }
                agyAgent.rawUpdate(agyChannel.sessionId, buildJsonObject {
                    put("sessionUpdate", "usage_update")
                    put("used", 200)
                    put("size", 100_000)
                })
                agyAgent.update(agyChannel.sessionId, "AGY attempt 1 ", messageId = "step-1")
                agyAgent.update(agyChannel.sessionId, "AGY attempt 2 anchor-99", messageId = "step-2")
                agyAgent.reply(req1["id"]!!, buildJsonObject {
                    put("stopReason", "max_tokens")
                    putJsonObject("usage") {
                        put("inputTokens", 200)
                        put("outputTokens", 40)
                        put("totalTokens", 240)
                    }
                })
                val res = turn.await()
                assertEquals("max_tokens", res.stopReason)
                assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.MAX_TOKENS), res.agyEnd)
            } finally {
                closeAgyDb()
            }
        }
    }

    private companion object {
        const val TIMEOUT = 30_000L

        fun JsonObject.method(): String? = this["method"]?.jsonPrimitive?.contentOrNull
        fun JsonObject.sessionId(): String? = this["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.contentOrNull
    }
}
