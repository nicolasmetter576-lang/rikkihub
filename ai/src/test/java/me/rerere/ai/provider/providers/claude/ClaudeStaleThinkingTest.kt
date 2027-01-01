package me.rerere.ai.provider.providers.claude

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest

/** 本地 HTTP 服务按官方规则给每个思考块签上它的前文，前文变过或中间少了思考块就以官方报错拒收。 */
class ClaudeStaleThinkingTest {
    private val requests = mutableListOf<JsonObject>()
    private val statuses = mutableListOf<Int>()
    /** 签名到它产生时的上一个思考块。 */
    private val previous = mutableMapOf<String, String?>()
    private var rejection: (position: String) -> String = { "$it: Invalid `signature` in `thinking` block. $BOUND Remove the block, or set `x` to \"drop_block\"." }
    private var alwaysReject: String? = null
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { answer(it) }
        start()
    }
    private val model = Model(modelId = "claude-opus-5-6")
    private val setting = ProviderSetting.Claude(
        apiKey = "test", baseUrl = "http://127.0.0.1:${server.address.port}/v1", promptCaching = true,
    )
    private var provider = ClaudeProvider(OkHttpClient())

    @After
    fun close() = server.stop(0)

    private fun clean(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject((value - "cache_control").mapValues { clean(it.value) })
        is JsonArray -> JsonArray(value.map(::clean))
        else -> value
    }

    private fun answer(exchange: HttpExchange) {
        val body = clean(Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString())).jsonObject
        requests += body
        val prefix = StringBuilder().append(body["system"]).append(body["tools"])
        var rejected = alwaysReject
        var last: String? = null
        fun signature() = MessageDigest.getInstance("SHA-256").digest(prefix.toString().toByteArray()).toHexString()
        body.getValue("messages").jsonArray.forEachIndexed { i, message ->
            val content = message.jsonObject.getValue("content").jsonArray
            if (content.isEmpty()) rejected = "messages.$i: content must not be empty"
            content.forEachIndexed { j, block ->
                if (block.jsonObject["type"]!!.jsonPrimitive.content != "thinking") prefix.append(message.jsonObject["role"]).append(block)
                else {
                    val signature = block.jsonObject["signature"]?.jsonPrimitive?.content
                    if (rejected == null && (signature != signature() || last != null && previous[signature] != last)) {
                        rejected = rejection("messages.$i.content.$j")
                    }
                    last = signature
                }
            }
        }
        val stream = body["stream"]!!.jsonPrimitive.boolean
        val thinking = buildJsonObject { put("type", "thinking"); put("thinking", "thought ${requests.size}"); put("signature", signature()) }
        val text = buildJsonObject { put("type", "text"); put("text", "reply ${requests.size}") }
        val reply = when {
            rejected != null -> buildJsonObject {
                put("type", "error")
                putJsonObject("error") { put("type", "invalid_request_error"); put("message", rejected) }
            }.toString()
            stream -> sse(thinking, text)
            else -> buildJsonObject {
                put("id", "m"); put("model", model.modelId); put("stop_reason", "end_turn")
                put("content", JsonArray(listOf(thinking, text)))
                putJsonObject("usage") { put("input_tokens", 1); put("output_tokens", 1) }
            }.toString()
        }.toByteArray()
        val status = if (rejected == null) 200 else 400
        if (rejected == null) previous[signature()] = last
        statuses += status
        exchange.responseHeaders.add("Content-Type", if (stream && status == 200) "text/event-stream" else "application/json")
        exchange.sendResponseHeaders(status, reply.size.toLong())
        exchange.responseBody.use { it.write(reply) }
    }

    private fun sse(thinking: JsonObject, text: JsonObject) = buildString {
        fun event(name: String, build: JsonObjectBuilder.() -> Unit) {
            append("event: $name\ndata: ${buildJsonObject { put("type", name); build() }}\n\n")
        }
        event("message_start") { putJsonObject("message") { put("id", "m"); put("model", model.modelId) } }
        listOf(
            listOf("thinking_delta" to thinking["thinking"]!!, "signature_delta" to thinking["signature"]!!),
            listOf("text_delta" to text["text"]!!),
        ).forEachIndexed { index, deltas ->
            event("content_block_start") {
                put("index", index)
                putJsonObject("content_block") { put("type", if (index == 0) "thinking" else "text"); put(if (index == 0) "thinking" else "text", "") }
            }
            deltas.forEach { (type, value) ->
                event("content_block_delta") {
                    put("index", index)
                    putJsonObject("delta") { put("type", type); put(type.removeSuffix("_delta"), value) }
                }
            }
            event("content_block_stop") { put("index", index) }
        }
        event("message_delta") { putJsonObject("delta") { put("stop_reason", "end_turn") } }
        event("message_stop") {}
    }

    private suspend fun ask(history: List<UIMessage>, stream: Boolean, system: String = "A"): List<UIMessage> {
        val messages = listOf(UIMessage.system(system)) + history
        val params = TextGenerationParams(model = model)
        if (!stream) return history + provider.generateText(setting, messages, params).message
        val handler = StreamChunkHandler(model)
        var current = history
        provider.streamText(setting, messages, params).collect { current = handler.handle(current, it) }
        return current
    }

    private suspend fun chat(stream: Boolean, turns: Int = 3): List<UIMessage> {
        // 同样的对话会得到同样的签名，换新实例才不受上一段记住的失效签名影响。
        provider = ClaudeProvider(OkHttpClient())
        requests.clear()
        statuses.clear()
        var history = emptyList<UIMessage>()
        repeat(turns) { history = ask(history + UIMessage.user("q$it"), stream) }
        assertEquals("unchanged history is never rejected", List(turns) { 200 }, statuses)
        requests.clear()
        statuses.clear()
        return history
    }

    private fun JsonObject.thoughts() = getValue("messages").jsonArray.flatMap { it.jsonObject.getValue("content").jsonArray }
        .mapNotNull { it.jsonObject["thinking"]?.jsonPrimitive?.content }

    private fun JsonObject.withoutThoughts() = getValue("messages").jsonArray.map { message ->
        message.jsonObject.getValue("role") to message.jsonObject.getValue("content").jsonArray.filter { "thinking" !in it.jsonObject }
    }

    private fun both(test: suspend (stream: Boolean) -> Unit) = runBlocking {
        for (stream in listOf(true, false)) test(stream)
    }

    @Test
    fun `an edited turn drops only the thinking after it and the edit is kept`() = both { stream ->
        val history = chat(stream)
        val edited = history.toMutableList().apply { this[2] = UIMessage.user("short") }
        val next = ask(edited + UIMessage.user("next"), stream)
        assertEquals("stream=$stream", listOf(400, 200), statuses)
        assertEquals(listOf("thought 1", "thought 2", "thought 3"), requests[0].thoughts())
        assertEquals(listOf("thought 1"), requests[1].thoughts())
        assertEquals(requests[0].withoutThoughts(), requests[1].withoutThoughts())
        assertTrue("short" in requests[1].toString())

        // 之后的请求直接去掉已知失效的部分，新的思考照常保留。
        ask(next + UIMessage.user("again"), stream)
        assertEquals(listOf(400, 200, 200), statuses)
        assertEquals(2, requests[2].thoughts().size)
        assertEquals("thought 1", requests[2].thoughts().first())
    }

    @Test
    fun `a changed system prompt and a removed first turn both continue`() = both { stream ->
        val history = chat(stream)
        ask(history + UIMessage.user("next"), stream, system = "B")
        assertEquals("stream=$stream", listOf(400, 200), statuses)
        assertEquals(emptyList<String>(), requests[1].thoughts())
        val other = chat(stream)
        ask(other.drop(2) + UIMessage.user("next"), stream)
        assertEquals("stream=$stream", listOf(400, 200), statuses)
    }

    @Test
    fun `the original branch keeps its thinking after another branch was repaired`() = both { stream ->
        val original = chat(stream)
        val edited = original.toMutableList().apply { this[2] = UIMessage.user("short") }
        ask(edited + UIMessage.user("next"), stream)
        assertEquals("stream=$stream", listOf(400, 200), statuses)
        ask(original + UIMessage.user("next"), stream)
        assertEquals(listOf(400, 200, 200), statuses)
        assertEquals(3, requests.last().thoughts().size)
    }

    @Test
    fun `thinking missing from the middle does not cost the complete chat its thinking`() = both { stream ->
        val original = chat(stream)
        val gap = original.toMutableList()
        gap[3] = gap[3].copy(parts = gap[3].parts.filterNot { it is UIMessagePart.Reasoning })
        ask(gap + UIMessage.user("next"), stream)
        assertEquals("stream=$stream", listOf(400, 200), statuses)
        assertEquals(listOf("thought 1"), requests.last().thoughts())
        ask(original + UIMessage.user("next"), stream)
        assertEquals(listOf(400, 200, 200), statuses)
        assertEquals(3, requests.last().thoughts().size)
    }

    @Test
    fun `later repairs add to earlier ones`() = both { stream ->
        val first = chat(stream).toMutableList().apply { this[4] = UIMessage.user("short") }
        val grown = ask(ask(first + UIMessage.user("next"), stream) + UIMessage.user("more"), stream)
        assertEquals("stream=$stream", listOf(400, 200, 200), statuses)
        val second = grown.toMutableList().apply { this[6] = UIMessage.user("shorter") }
        val continued = ask(second + UIMessage.user("again"), stream)
        ask(continued + UIMessage.user("last"), stream)
        assertEquals("stream=$stream", listOf(400, 200, 200, 400, 200, 200), statuses)
        assertEquals(3, requests.last().thoughts().size)
    }

    @Test
    fun `a rejected resend is not repeated and teaches the next request to drop all thinking`() = both { stream ->
        val history = chat(stream)
        val edited = history.toMutableList().apply { this[2] = UIMessage.user("short") } + UIMessage.user("next")
        val official = rejection
        // 网关改动过消息，报出的位置比真正失效的思考块靠后。
        rejection = { "messages.5.content.0: $BOUND" }
        val failure = runCatching { ask(edited, stream) }.exceptionOrNull()
        assertTrue("$failure", generateSequence(failure) { it.cause }.any { it is HttpException && it.statusCode == 400 })
        assertEquals("stream=$stream", listOf(400, 400), statuses)
        ask(edited, stream)
        assertEquals("stream=$stream", listOf(400, 400, 400, 200), statuses)
        assertEquals(emptyList<String>(), requests.last().thoughts())

        // 失败的补救没有留下记录，原稿仍带着全部思考。
        rejection = official
        ask(history + UIMessage.user("next"), stream)
        assertEquals(3, requests.last().thoughts().size)
    }

    @Test
    fun `a position that names no thinking drops all of it`() = both { stream ->
        val history = chat(stream)
        rejection = { "messages.99.content.0: $BOUND" }
        ask(history.toMutableList().apply { this[2] = UIMessage.user("short") } + UIMessage.user("next"), stream)
        rejection = { "$it: Invalid `signature` in `thinking` block. $BOUND" }
        assertEquals("stream=$stream", listOf(400, 200), statuses)
        assertEquals(emptyList<String>(), requests[1].thoughts())
    }

    @Test
    fun `other rejections are reported without a resend`() = both { stream ->
        val history = chat(stream)
        for (message in listOf("messages.1.content.0: Invalid `signature` in `thinking` block.", "max_tokens: too large")) {
            statuses.clear()
            alwaysReject = message
            val failure = runCatching { ask(history + UIMessage.user("next"), stream) }.exceptionOrNull()
            alwaysReject = null
            assertTrue("$failure", failure?.message.orEmpty().contains(message.substringBefore(':')))
            assertEquals("stream=$stream", listOf(400), statuses)
        }
    }

    @Test
    fun `a reply holding nothing but stale thinking is left out`() = both { stream ->
        val history = chat(stream)
        val edited = history.toMutableList()
        edited[2] = UIMessage.user("short")
        edited[3] = edited[3].copy(parts = edited[3].parts.filterIsInstance<UIMessagePart.Reasoning>())
        ask(edited + UIMessage.user("next"), stream)
        assertEquals("stream=$stream", listOf(400, 200), statuses)
        assertTrue(requests[1].getValue("messages").jsonArray.none { it.jsonObject.getValue("content").jsonArray.isEmpty() })
    }

    @Test
    fun `unrelated requests skip full prefix hashing via lightweight bad-block index and recover clones once`() = runBlocking {
        val stale = ClaudeStaleThinking()

        fun requestBody(
            modelId: String = "claude-opus-5-6",
            userText: String,
            thinkingSig: String,
            extraUserBlock: JsonObject? = null,
            withCacheControl: Boolean = false,
        ) = buildJsonObject {
            put("model", modelId)
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", userText)
                            if (withCacheControl) {
                                putJsonObject("cache_control") { put("type", "ephemeral") }
                            }
                        })
                        if (extraUserBlock != null) add(extraUserBlock)
                    }
                })
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") {
                        add(buildJsonObject {
                            put("type", "thinking")
                            put("thinking", "t")
                            put("signature", thinkingSig)
                        })
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "ok")
                        })
                    }
                })
            }
        }

        // First conversation triggers a 400 repair.
        val badReq = requestBody(userText = "edited", thinkingSig = "sig-bad-1")
        var attempts = 0
        val repairedSent = stale.execute("svc-a", badReq) { current ->
            attempts++
            if (attempts == 1) {
                throw HttpException("messages.1.content.0: $BOUND", statusCode = 400)
            }
            current
        }
        assertEquals(2, attempts)
        assertEquals(emptyList<String>(), repairedSent.thoughts())
        assertEquals(1, stale.keyComputationsForTest)
        assertEquals(1, stale.renderCallsForTest)

        // Unrelated conversations (including large base64 attachments, other signatures, other service/model)
        // must hit the O(1) bad-block index miss and completely skip thinkingKeys hashing.
        val largeImageBlock = buildJsonObject {
            put("type", "image")
            putJsonObject("source") {
                put("type", "base64")
                put("media_type", "image/png")
                put("data", "A".repeat(256 * 1024))
            }
        }
        for ((svc, body) in listOf(
            "svc-a" to requestBody(userText = "other-1", thinkingSig = "sig-other-1", extraUserBlock = largeImageBlock),
            "svc-a" to requestBody(userText = "other-2", thinkingSig = "sig-other-2"),
            "svc-b" to requestBody(userText = "edited", thinkingSig = "sig-bad-1"),
            "svc-a" to requestBody(modelId = "claude-sonnet-4-6", userText = "edited", thinkingSig = "sig-bad-1"),
        )) {
            val sent = stale.execute(svc, body) { it }
            assertEquals(listOf("t"), sent.thoughts())
        }
        assertEquals(1, stale.keyComputationsForTest)

        // Same conversation with moved cache_control hits the lightweight index and strips proactively on first try.
        val followUp = stale.execute("svc-a", requestBody(userText = "edited", thinkingSig = "sig-bad-1", withCacheControl = true)) { it }
        assertEquals(emptyList<String>(), followUp.thoughts())
        assertEquals(2, stale.keyComputationsForTest)
    }

    @Test
    fun `streaming digest binds large base64 payloads accurately and evicts old index entries`() = runBlocking {
        val stale = ClaudeStaleThinking()

        fun imageRequest(imageData: String, sig: String, cacheMark: Boolean = false) = buildJsonObject {
            put("model", "claude-opus-5-6")
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        add(buildJsonObject {
                            put("type", "image")
                            putJsonObject("source") {
                                put("type", "base64")
                                put("media_type", "image/png")
                                put("data", imageData)
                            }
                            if (cacheMark) {
                                putJsonObject("cache_control") { put("type", "ephemeral") }
                            }
                        })
                    }
                })
                add(buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") {
                        add(buildJsonObject {
                            put("type", "thinking")
                            put("thinking", "img-thought")
                            put("signature", sig)
                        })
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "seen")
                        })
                    }
                })
            }
        }

        val payloadA = "A".repeat(128 * 1024) + "X" + "B".repeat(128 * 1024)
        val payloadB = "A".repeat(128 * 1024) + "Y" + "B".repeat(128 * 1024)

        var first = true
        stale.execute("svc-img", imageRequest(payloadA, "sig-img-0")) { current ->
            if (first) {
                first = false
                throw HttpException("messages.1.content.0: $BOUND", statusCode = 400)
            }
            current
        }

        // Identical large image with cache_control moved still matches and strips proactively.
        val matched = stale.execute("svc-img", imageRequest(payloadA, "sig-img-0", cacheMark = true)) { it }
        assertEquals(emptyList<String>(), matched.thoughts())

        // Single byte change in the middle of the 256 KiB image changes the streamed digest and preserves thinking.
        val modified = stale.execute("svc-img", imageRequest(payloadB, "sig-img-0")) { it }
        assertEquals(listOf("img-thought"), modified.thoughts())

        // Fill past MAX_REMEMBERED (500) so sig-img-0 is evicted from both repairs and the lightweight index.
        repeat(501) { idx ->
            var failOnce = true
            stale.execute("svc-evict", imageRequest("small-$idx", "sig-evict-$idx")) { current ->
                if (failOnce) {
                    failOnce = false
                    throw HttpException("messages.1.content.0: $BOUND", statusCode = 400)
                }
                current
            }
        }
        val hashesBefore = stale.keyComputationsForTest
        val evicted = stale.execute("svc-img", imageRequest(payloadA, "sig-img-0")) { it }
        assertEquals(listOf("img-thought"), evicted.thoughts())
        assertEquals(hashesBefore, stale.keyComputationsForTest)
    }

    private companion object {
        const val BOUND = "The block is bound to a different conversation."
    }
}
