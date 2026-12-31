package me.rerere.rikkihub.data.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.OkHttpClient
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest

/** Signs each thinking block with everything before it and rejects a request whose prefix changed, as the API documents. */
internal class PrefixCheckingClaude(vararg replies: List<JsonObject>) : Closeable {
    private val replies = ArrayDeque(replies.toList())
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { answer(it) }
        start()
    }
    val statuses = mutableListOf<Int>()
    val requests = mutableListOf<JsonObject>()
    val model = Model(modelId = "claude-opus-5-6", contextLength = 200_000,
        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))
    val settings = Settings(providers = listOf(ProviderSetting.Claude(
        apiKey = "test", baseUrl = "http://127.0.0.1:${server.address.port}/v1", models = listOf(model), promptCaching = true)))

    // One instance per server, as in the app: it remembers which signatures were rejected.
    private val provider = ClaudeProvider(OkHttpClient())

    override fun close() = server.stop(0)

    fun loop(context: FakeContext) = GenerationLoop(
        context = context,
        providerManager = ProviderManager(OkHttpClient(), context.cacheDir, context.filesDir).apply {
            registerProvider("claude", provider)
        },
        json = JsonInstant,
    ).apply { statusStrings = StatusStringResolver { id, args -> "status:$id:" + args.joinToString(",") } }

    private fun clean(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.filterKeys { it != "cache_control" }.toSortedMap().mapValues { clean(it.value) })
        is JsonArray -> JsonArray(value.map(::clean))
        else -> value
    }

    private fun sign(prefix: CharSequence) = MessageDigest.getInstance("SHA-256").digest(prefix.toString().toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun respond(exchange: HttpExchange, status: Int, type: String, body: String) {
        statuses += status
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", type)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun answer(exchange: HttpExchange) {
        val raw = exchange.requestBody.readBytes().decodeToString()
        val body = clean(Json.parseToJsonElement(raw)).jsonObject
        requests += body
        val prefix = StringBuilder().append(body["system"]).append(body["tools"])
        var rejected: String? = null
        body.getValue("messages").jsonArray.forEachIndexed { i, message ->
            val role = message.jsonObject.getValue("role").jsonPrimitive.content
            message.jsonObject.getValue("content").jsonArray.forEachIndexed { j, block ->
                if (block.jsonObject["type"]?.jsonPrimitive?.content == "thinking") {
                    if (rejected == null && block.jsonObject["signature"]?.jsonPrimitive?.content != sign(prefix)) {
                        rejected = "messages.$i.content.$j"
                    }
                } else prefix.append(role).append(block)
            }
        }
        if (rejected != null) {
            val error = buildJsonObject {
                put("type", "error")
                putJsonObject("error") {
                    put("type", "invalid_request_error")
                    put("message", "$rejected: Invalid `signature` in `thinking` block. The block is bound to a different " +
                        "conversation. Remove the block, or set `thinking.block_binding.prefix_mismatch_behavior` to \"drop_block\".")
                }
            }
            return respond(exchange, 400, "application/json", error.toString())
        }
        val number = statuses.size + 1
        val events = StringBuilder()
        fun event(name: String, build: JsonObjectBuilder.() -> Unit) {
            events.append("event: $name\ndata: ${buildJsonObject { put("type", name); build() }}\n\n")
        }
        event("message_start") { putJsonObject("message") {
            put("id", "m$number"); put("model", "claude-opus-5-6"); put("role", "assistant")
            putJsonObject("usage") { put("input_tokens", 10); put("output_tokens", 1) }
        } }
        fun block(index: Int, start: JsonObject, vararg deltas: JsonObject) {
            event("content_block_start") { put("index", index); put("content_block", start) }
            deltas.forEach { delta -> event("content_block_delta") { put("index", index); put("delta", delta) } }
            event("content_block_stop") { put("index", index) }
        }
        fun json(vararg pairs: Pair<String, JsonElement>) = JsonObject(pairs.toMap())
        fun s(value: String) = JsonPrimitive(value)
        block(0, json("type" to s("thinking"), "thinking" to s(""), "signature" to s("")),
            json("type" to s("thinking_delta"), "thinking" to s("thought $number")),
            json("type" to s("signature_delta"), "signature" to s(sign(prefix))))
        val reply = replies.removeFirst()
        reply.forEachIndexed { k, item ->
            if (item["type"] == s("text")) {
                block(k + 1, json("type" to s("text"), "text" to s("")), json("type" to s("text_delta"), "text" to item.getValue("text")))
            } else {
                block(k + 1, JsonObject(item + ("input" to JsonObject(emptyMap()))),
                    json("type" to s("input_json_delta"), "partial_json" to s(item.getValue("input").toString())))
            }
        }
        val tools = reply.any { it["type"] == s("tool_use") }
        event("message_delta") {
            putJsonObject("delta") { put("stop_reason", if (tools) "tool_use" else "end_turn") }
            putJsonObject("usage") { put("output_tokens", 5) }
        }
        event("message_stop") {}
        respond(exchange, 200, "text/event-stream", events.toString())
    }

    companion object {
        fun text(value: String) = listOf(buildJsonObject { put("type", "text"); put("text", value) })
        fun call(id: String, name: String, input: JsonObject) = listOf(buildJsonObject {
            put("type", "tool_use"); put("id", id); put("name", name); put("input", input)
        })
    }
}
