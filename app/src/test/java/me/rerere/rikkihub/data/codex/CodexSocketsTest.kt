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
}
