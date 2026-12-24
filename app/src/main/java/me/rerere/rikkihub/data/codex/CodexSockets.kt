package me.rerere.rikkihub.data.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.TextRequestCapture
import me.rerere.ai.provider.providers.openai.CodexEvents
import me.rerere.ai.util.HttpException
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class CodexSockets(
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
    private val idleMillis: Long = 300_000,
) {
    private val heartbeatClient = client.newBuilder()
        .pingInterval(GenerationTrace.PING_SECONDS, TimeUnit.SECONDS)
        .build()
    private val idle = mutableMapOf<String, Connection>()
    private val active = mutableSetOf<Connection>()
    private var foreground = true

    @Synchronized
    fun foreground(value: Boolean) {
        foreground = value
        if (!value) clearIdle()
    }

    @Synchronized
    fun clearIdle(session: String? = null) {
        active.filter { session == null || it.session == session }.forEach { it.reusable = false }
        idle.keys.toList().filter { session == null || it == session }.forEach { idle.remove(it)?.dispose() }
    }

    @Synchronized
    fun accountsChanged(accounts: List<CodexAccount>) {
        val connections = idle.values.toList() + active
        connections.forEach { connection ->
            val account = accounts.find { it.key == connection.account }
            if (account == null || !account.enabled || account.tokenStatus == CodexTokenStatus.INVALID ||
                connection.headers["Authorization"] != "Bearer ${account.accessToken}"
            ) {
                connection.reusable = false
                if (idle.remove(connection.session, connection)) connection.dispose()
                else if (account == null || !account.enabled) connection.dispose()
            }
        }
    }

    private class Connection(
        val session: String,
        val account: String,
        val headers: Headers,
        val heartbeat: Boolean,
    ) : WebSocketListener() {
        val opened = CompletableDeferred<Int>()
        val incoming = Channel<String>(64)
        var next: Continuation? = null
        var timer: Job? = null
        @Volatile var closed = false
        var reusable = true
        lateinit var socket: WebSocket

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.complete(101)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            incoming.trySendBlocking(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closed = true
            incoming.close()
            webSocket.close(1000, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            closed = true
            opened.complete(response?.code ?: 0)
            incoming.close(IOException("Codex WebSocket closed", t))
        }

        fun dispose() {
            closed = true
            timer?.cancel()
            incoming.cancel()
            opened.complete(0)
            socket.cancel()
            next = null
        }
    }

    @Synchronized
    private fun acquire(session: String, account: String, request: Request): Pair<Connection, Boolean> {
        val heartbeat = request.tag(GenerationTrace::class.java)?.withoutPings == false
        val previous = idle.remove(session)
        previous?.timer?.cancel()
        val reused = previous != null && previous.account == account && previous.headers == request.headers &&
            previous.heartbeat == heartbeat && !previous.closed
        val connection = if (reused) previous else {
            previous?.dispose()
            val factory = if (heartbeat) heartbeatClient else client
            Connection(session, account, request.headers, heartbeat).apply { socket = factory.newWebSocket(request, this) }
        }
        active += connection
        return connection to reused
    }

    @Synchronized
    private fun release(connection: Connection, complete: Boolean) {
        active.remove(connection)
        if (!complete || !foreground || !connection.reusable || connection.closed) {
            connection.dispose()
            return
        }
        idle.put(connection.session, connection)?.dispose()
        connection.timer = scope.launch(Dispatchers.IO) {
            delay(idleMillis)
            synchronized(this@CodexSockets) {
                if (idle.remove(connection.session, connection)) connection.dispose()
            }
        }
    }

    // A fallback reason is returned only before the create frame is accepted by OkHttp.
    suspend fun send(
        session: String,
        account: String,
        request: Request,
        body: JsonObject,
        decoder: CodexEvents,
        capture: TextRequestCapture? = null,
        receive: suspend (String) -> Boolean,
    ): String? {
        if ((request.body?.contentLength() ?: 0) > 12 * 1024 * 1024) return "payload"
        val trace = request.tag(GenerationTrace::class.java)?.startWebSocket()
        val upgrade = request.newBuilder().get()
            .removeHeader("Accept")
            .header("OpenAI-Beta", "responses_websockets=2026-02-06")
            .build()
        val (connection, reused) = acquire(session, account, upgrade)
        var complete = false
        try {
            val status = withTimeoutOrNull(20_000) { connection.opened.await() } ?: 0
            if (status in setOf(401, 403, 429)) throw HttpException("Codex HTTP $status", status)
            if (status != 101) return if (status == 0) "handshake" else "HTTP $status"
            trace?.webSocketOpen()
            val previous = connection.next
            val create = frame(body, previous)
            if (!connection.socket.send(create.toString())) return "closed"
            try {
                coroutineScope {
                    // The connection outlives this attempt. Only the current accepted frame belongs in its journal.
                    if (capture != null) launch(start = CoroutineStart.UNDISPATCHED) {
                        capture.webSocketFrame(create, reused = reused)
                    }
                    while (true) {
                        val message = withTimeoutOrNull(600_000) { connection.incoming.receiveCatching() }
                        if (message == null) trace?.timedOut()
                        val raw = message?.getOrNull() ?: throw IOException("WebSocket closed before response.completed")
                        trace?.received()
                        if (!receive(raw)) break
                    }
                }
            } catch (error: IOException) {
                throw CodexProvider.DeliveryUncertain(error)
            }
            val id = decoder.responseId
            if (!id.isNullOrEmpty() && !decoder.partialImageFailure) {
                if (decoder.hasImageGeneration) {
                    connection.next = null
                    complete = true
                } else if (decoder.completedOutput.isNotEmpty()) {
                    connection.next = Continuation(body, decoder.completedOutput, id)
                    complete = true
                }
            } else {
                connection.next = null
            }
            return null
        } finally {
            release(connection, complete)
        }
    }

    internal class Continuation(body: JsonObject, output: List<JsonObject>, val id: String) {
        private val config = body - "input"
        private val prefix = (body["input"] as? JsonArray).orEmpty() + output.map(::replayed)

        fun delta(body: JsonObject): JsonArray? {
            if (config != body - "input") return null
            val input = body["input"] as? JsonArray ?: return null
            if (prefix.size >= input.size || prefix.indices.any { prefix[it] != input[it] }) return null
            return JsonArray(input.drop(prefix.size))
        }

        // Compare the exact shapes replayed by ResponseAPI. Unknown fields must still force a full send.
        private fun replayed(item: JsonObject): JsonElement? {
            val type = (item["type"] as? JsonPrimitive)?.contentOrNull
            if ("status" in item && item["status"] != JsonPrimitive("completed")) return null
            if (type == "reasoning" && (item["content"] as? JsonArray)?.isEmpty() == true &&
                !(item["id"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank() &&
                !(item["encrypted_content"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
            ) return JsonObject(item - "content")
            if (type == "function_call") return JsonObject(item - "id" - "status")
            if (type != "message" || item["role"] != JsonPrimitive("assistant")) return item
            if (item.keys.any { it !in messageFields }) return null
            val part = (item["content"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return null
            if (part["type"] != JsonPrimitive("output_text")) return null
            if (part.keys.any { it !in textFields } || (part["text"] as? JsonPrimitive)?.isString != true) return null
            return buildJsonObject {
                put("role", "assistant")
                item["phase"]?.let {
                    put("type", "message")
                    put("phase", it)
                }
                put("content", part.getValue("text"))
            }
        }
    }

    internal companion object {
        private val messageFields = setOf("type", "role", "phase", "content", "id", "status")
        private val textFields = setOf("type", "text", "annotations", "logprobs")

        fun frame(body: JsonObject, previous: Continuation?) = buildJsonObject {
            put("type", "response.create")
            val delta = previous?.delta(body)
            for ((key, value) in body) {
                if (key != "previous_response_id" && key != "type") put(key, if (key == "input" && delta != null) delta else value)
            }
            if (delta != null) put("previous_response_id", previous.id)
        }
    }
}
