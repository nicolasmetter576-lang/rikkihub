package me.rerere.rikkihub.data.cli

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.WorkTarget
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

@RunWith(AndroidJUnit4::class)
class AcpTextContinuationInstrumentedTest {
    private val draft = "  末行🌙  \n"

    private fun checkContinuation(reason: String?, candidate: String?, expected: String, tool: Boolean = false) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
        val ledger = WorkLedger(db)
        val task = ledger.enqueueStarted(WorkLedger.Spec("chat", "anchor", "main", "write"), "operation")!!
        val work = WorkRun(ledger, task, WorkTarget("branch", "authorization"),
            CollaborationConfig(autoContinue = true), emptyList(), null, false) { true }
        val input = PipedInputStream(65536)
        val output = PipedInputStream(65536)
        val reader = output.bufferedReader()
        val writer = PipedOutputStream(input).bufferedWriter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val requestsOut = PipedOutputStream(output)
        val session = AcpSession(input, requestsOut, ByteArrayInputStream(byteArrayOf()), scope) {}
        val requests = mutableListOf<JsonObject>()
        fun send(frame: JsonObject) {
            writer.write(frame.toString())
            writer.newLine()
            writer.flush()
        }
        fun update(kind: String, text: String) = send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", "one")
                putJsonObject("update") {
                    put("sessionUpdate", kind)
                    putJsonObject("content") { put("type", "text"); put("text", text) }
                }
            }
        })
        val server = scope.async {
            while (true) {
                val line = reader.readLine() ?: break
                val request = JsonInstant.parseToJsonElement(line).jsonObject
                val result = buildJsonObject {
                    when (request.str("method")) {
                        "initialize" -> putJsonObject("agentCapabilities") {
                            putJsonObject("promptCapabilities") { put("embeddedContext", true) }
                        }
                        "session/new" -> put("sessionId", "one")
                        "session/prompt" -> {
                            requests += request.getValue("params").jsonObject
                            val first = requests.size == 1
                            if (tool) update("tool_call", "write_file")
                            send(buildJsonObject {
                                put("jsonrpc", "2.0")
                                put("method", "session/update")
                                putJsonObject("params") {
                                    put("sessionId", "one")
                                    putJsonObject("update") {
                                        put("sessionUpdate", "usage_update")
                                        put("used", 84)
                                        put("size", 32768)
                                    }
                                }
                            })
                            update("agent_message_chunk", if (first) draft else candidate.orEmpty())
                            if (!first) put("stopReason", "end_turn") else reason?.let { put("stopReason", it) }
                            putJsonObject("usage") { put("inputTokens", 20); put("outputTokens", 64); put("totalTokens", 84) }
                        }
                    }
                }
                send(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", request.getValue("id"))
                    put("result", result)
                })
            }
        }
        try {
            val seen = StringBuilder()
            val result = withTimeout(10_000) {
                session.initialize()
                val channel = session.open(null, "/workspace", null).channel
                withContext(work) {
                    channel.prompt(
                        listOf(buildJsonObject { put("type", "text"); put("text", "write") }),
                        onUpdate = { if (it.str("sessionUpdate") == "agent_message_chunk") seen.append(it.obj("content")?.str("text")) },
                        onPermission = { error("Unexpected approval") },
                    )
                }
            }
            assertEquals(expected, seen.toString())
            assertFalse(work.continuingText)
            assertEquals(if (candidate == null) 1 else 2, requests.size)
            assertEquals(84 * requests.size, result.tokenUsage()?.totalTokens)
            if (candidate != null) {
                val continuation = requests.last().getValue("prompt").jsonArray.single().jsonObject
                assertEquals("resource", continuation.str("type"))
                assertTrue(continuation.obj("resource")!!.str("text")!!.contains("continue_truncated_text"))
                assertEquals(draft, ledger.text(ledger.get(task.id)!!.draftId!!))
            }
        } finally {
            try {
                session.close()
                requestsOut.close()
                withTimeout(5_000) {
                    server.await()
                    writer.close()
                    session.awaitReaders()
                }
            } finally {
                scope.cancel()
                input.close()
                output.close()
                db.close()
            }
        }
    }

    @Test fun verifiedContinuationUsesOneInternalResource() = checkContinuation("max_tokens", draft + "正文", draft + "正文")
    @Test fun rejectedOverlapKeepsCheckpoint() = checkContinuation("max_tokens", "wrong boundary", draft)
    @Test fun missingReasonCannotTriggerAutomaticContinuation() = checkContinuation(null, null, draft)
    @Test fun aToolInTheInterruptedTurnPreventsContinuation() = checkContinuation("max_tokens", null, draft, tool = true)
}
