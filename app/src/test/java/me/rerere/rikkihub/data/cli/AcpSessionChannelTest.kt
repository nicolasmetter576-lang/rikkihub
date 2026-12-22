package me.rerere.rikkihub.data.cli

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
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Several sessions in one [AcpSession]: routing by session id, and a cancel one session's agent ignores. */
class AcpSessionChannelTest {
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

        fun update(sessionId: String, text: String) = send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", sessionId)
                putJsonObject("update") {
                    put("sessionUpdate", "agent_message_chunk")
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", text)
                    }
                }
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

    private companion object {
        const val TIMEOUT = 30_000L

        fun JsonObject.method(): String? = this["method"]?.jsonPrimitive?.contentOrNull
        fun JsonObject.sessionId(): String? = this["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.contentOrNull
    }
}
