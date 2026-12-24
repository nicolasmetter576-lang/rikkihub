package me.rerere.rikkihub.data.codex

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.TextRequestCapture
import me.rerere.ai.provider.providers.openai.CodexEvents
import me.rerere.ai.provider.stream.SseEvent
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class CodexSocketsTest {
    private val first = Json.parseToJsonElement("""{"model":"m","input":[{"role":"user","content":"hello"}]}""").jsonObject
    private val follow = Json.parseToJsonElement("""{"model":"m","input":[{"role":"user","content":"hello"},{"type":"message","role":"assistant","phase":"final_answer","content":"hi"},{"role":"user","content":"next"}]}""").jsonObject
    private val output = """{"type":"message","role":"assistant","id":"msg","phase":"final_answer","status":"completed","content":[{"type":"output_text","text":"hi"}]}"""

    @Test fun editedHistoryAndChangedTierAlwaysUseFullInput() {
        val previous = CodexSockets.Continuation(first, listOf(Json.parseToJsonElement(output).jsonObject), "r")
        val edited = Json.parseToJsonElement(follow.toString().replace("hello", "different")).jsonObject
        val priority = JsonObject(follow + ("service_tier" to JsonPrimitive("priority")))
        for (input in listOf(edited, priority, first)) {
            assertEquals(input["input"], CodexSockets.frame(input, previous)["input"])
            assertNull(CodexSockets.frame(input, previous)["previous_response_id"])
        }
    }

    @Test fun localSocketReusesOnlyMatchingSessionAndNeverReplaysAmbiguousDelivery() = runBlocking {
        val opened = AtomicInteger()
        val frames = CopyOnWriteArrayList<JsonObject>()
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                get("/reject") { call.respondText("no upgrade", status = HttpStatusCode.UpgradeRequired) }
                webSocket("/drop") {
                    incoming.receive()
                    close()
                }
                webSocket("/responses") {
                    opened.incrementAndGet()
                    for (frame in incoming) {
                        frames.add(Json.parseToJsonElement((frame as Frame.Text).readText()).jsonObject)
                        send("""{"type":"response.completed","response":{"id":"r","status":"completed","output":[$output]}}""")
                    }
                }
            }
        }.start(wait = false)
        val sockets = CodexSockets(OkHttpClient(), this)
        val url = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
        suspend fun send(body: JsonObject, account: String = "a", path: String = "/responses"): String? {
            val request = Request.Builder().url(url + path).header("Authorization", "Bearer $account").build()
            val decoder = CodexEvents(account) { it }
            return sockets.send("session", account, request, body, decoder) { raw ->
                !decoder.accept(SseEvent(data = raw)).completed
            }
        }
        try {
            withTimeout(15_000) {
                assertNull(send(first))
                assertNull(send(follow))
                assertEquals(1, opened.get())
                assertEquals(JsonPrimitive("r"), frames[1]["previous_response_id"])
                assertEquals(1, frames[1].getValue("input").jsonArray.size)
                assertNull(send(first, "b"))
                assertEquals(2, opened.get())
                assertNull(frames[2]["previous_response_id"])
                sockets.foreground(false)
                assertNull(send(first, "b"))
                assertEquals(3, opened.get())
                assertEquals("HTTP 426", send(first, path = "/reject"))
                val error = runCatching { send(first, path = "/drop") }.exceptionOrNull()
                assertTrue(error.toString(), error is CodexProvider.DeliveryUncertain)
            }
        } finally {
            sockets.clearIdle()
            server.stop(0, 500)
        }
    }

    @Test fun imageGenerationTurnSkipsContinuationReusesSocketWithFullSendAndAccurateCapture() = runBlocking {
        val opened = AtomicInteger()
        val frames = CopyOnWriteArrayList<JsonObject>()
        val imageCompleted = """{"type":"response.completed","response":{"id":"r-img","status":"completed","output":[{"type":"image_generation_call","id":"img1","status":"completed","result":"QQ=="}]}}"""
        val partialFailedCompleted = """{"type":"response.completed","response":{"id":"r-part","status":"completed","output":[{"type":"image_generation_call","id":"img1","status":"completed","result":"QQ=="},{"type":"image_generation_call","id":"img2","status":"failed"}]}}"""
        val textCompleted = """{"type":"response.completed","response":{"id":"r-txt","status":"completed","output":[$output]}}"""
        val replies = ArrayDeque(listOf(imageCompleted, textCompleted, textCompleted, partialFailedCompleted, textCompleted))
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                webSocket("/responses") {
                    opened.incrementAndGet()
                    for (frame in incoming) {
                        frames.add(Json.parseToJsonElement((frame as Frame.Text).readText()).jsonObject)
                        send(replies.removeFirst())
                    }
                }
            }
        }.start(wait = false)
        val sockets = CodexSockets(OkHttpClient(), this)
        val url = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
        val captureSources = CopyOnWriteArrayList<String>()
        val capture = TextRequestCapture("m", 1, emptyList()) { kind, _, _, source, _ ->
            if (kind == "status") captureSources += source
        }
        suspend fun send(body: JsonObject): String? {
            val request = Request.Builder().url("$url/responses").header("Authorization", "Bearer a").build()
            val decoder = CodexEvents("a") { it }
            return sockets.send("session-img", "a", request, body, decoder, capture) { raw ->
                !decoder.accept(SseEvent(data = raw)).completed
            }
        }
        try {
            withTimeout(15_000) {
                // 1. Image generation turn -> opens socket #1, does NOT build Continuation
                assertNull(send(first))
                assertEquals(1, opened.get())
                assertTrue(captureSources[0].contains("new"))
                assertTrue(captureSources[0].contains("full"))

                // 2. Follow-up after image generation -> reuses socket #1, sends FULL input (no previous_response_id), capture says reused + full!
                assertNull(send(first))
                assertEquals(1, opened.get())
                assertNull(frames[1]["previous_response_id"])
                assertEquals(first["input"], frames[1]["input"])
                assertTrue(captureSources[1], captureSources[1].contains("reused"))
                assertTrue(captureSources[1], captureSources[1].contains("full"))

                // 3. Follow-up after pure text turn -> reuses socket #1 AND uses incremental delta!
                assertNull(send(follow))
                assertEquals(1, opened.get())
                assertEquals(JsonPrimitive("r-txt"), frames[2]["previous_response_id"])
                assertEquals(1, frames[2].getValue("input").jsonArray.size)
                assertTrue(captureSources[2], captureSources[2].contains("reused"))
                assertTrue(captureSources[2], captureSources[2].contains("delta"))

                // 4. Partial image failure -> closes socket (no reuse on next turn)
                assertNull(send(first))
                assertEquals(1, opened.get())
                assertNull(send(first))
                assertEquals(2, opened.get())
                assertTrue(captureSources[4], captureSources[4].contains("new"))
            }
        } finally {
            sockets.clearIdle()
            server.stop(0, 500)
        }
    }
}
