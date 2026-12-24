package me.rerere.rikkihub.desktop.web

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight zero-dependency OpenAI-compatible mock server built on JDK [HttpServer].
 * Supports `/v1/models` and `/v1/chat/completions` (streaming SSE & non-streaming JSON),
 * programmable 429 `Retry-After` responses, slow streams for cancellation testing, and
 * full request header/body capture.
 */
class MockOpenAiServer : Closeable {
    data class CapturedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: String,
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

        fun bodyJson(): JsonObject = Json.parseToJsonElement(body).jsonObject
    }

    sealed interface ChatScript {
        data class StreamingChunks(
            val chunks: List<String>,
            val delayPerChunkMs: Long = 0L,
            val onFirstChunkSent: (() -> Unit)? = null,
            val promptTokens: Int = 12,
            val completionTokens: Int = 8,
        ) : ChatScript

        data class RateLimit(
            val retryAfterSeconds: Int = 1,
            val body: String = """{"error":{"message":"Rate limit exceeded"}}""",
        ) : ChatScript

        data class HttpError(
            val statusCode: Int,
            val body: String,
        ) : ChatScript

        data class NonStreamingText(
            val text: String,
        ) : ChatScript
    }

    private val executor = Executors.newCachedThreadPool()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = this@MockOpenAiServer.executor
        createContext("/v1/models") { exchange -> handleModels(exchange) }
        createContext("/v1/chat/completions") { exchange -> handleChat(exchange) }
        start()
    }

    val port: Int get() = server.address.port
    val baseUrl: String get() = "http://127.0.0.1:$port/v1"

    val capturedModelRequests = CopyOnWriteArrayList<CapturedRequest>()
    val capturedChatRequests = CopyOnWriteArrayList<CapturedRequest>()

    @Volatile
    var advertisedModels: List<String> = listOf("mock-gpt-4o", "mock-deepseek-r1")

    @Volatile
    var defaultNonStreamReply: String = "自动生成标题"

    private val scriptQueue = ArrayDeque<ChatScript>()
    private val scriptLock = Any()
    private val completionIdCounter = AtomicInteger(1)

    fun enqueueChatScript(vararg scripts: ChatScript) {
        synchronized(scriptLock) {
            scripts.forEach { scriptQueue.addLast(it) }
        }
    }

    fun clearHistory() {
        capturedModelRequests.clear()
        capturedChatRequests.clear()
        synchronized(scriptLock) { scriptQueue.clear() }
    }

    private fun nextScript(isStream: Boolean): ChatScript {
        synchronized(scriptLock) {
            if (scriptQueue.isNotEmpty()) return scriptQueue.removeFirst()
        }
        return if (isStream) {
            ChatScript.StreamingChunks(chunks = listOf("默认流式回复"))
        } else {
            ChatScript.NonStreamingText(defaultNonStreamReply)
        }
    }

    private fun handleModels(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        capturedModelRequests.add(
            CapturedRequest(
                method = exchange.requestMethod,
                path = exchange.requestURI.rawPath,
                headers = exchange.requestHeaders.mapValues { it.value.toList() },
                body = body,
            ),
        )
        val payload = buildJsonObject {
            put("object", "list")
            put("data", buildJsonArray {
                for (id in advertisedModels) {
                    add(buildJsonObject {
                        put("id", id)
                        put("object", "model")
                        put("owned_by", "mock")
                    })
                }
            })
        }.toString().toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(200, payload.size.toLong())
        exchange.responseBody.use { it.write(payload) }
    }

    private fun handleChat(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        val captured = CapturedRequest(
            method = exchange.requestMethod,
            path = exchange.requestURI.rawPath,
            headers = exchange.requestHeaders.mapValues { it.value.toList() },
            body = body,
        )
        capturedChatRequests.add(captured)
        val isStream = runCatching {
            captured.bodyJson()["stream"]?.toString()?.equals("true", ignoreCase = true) == true
        }.getOrDefault(false)

        when (val script = nextScript(isStream)) {
            is ChatScript.RateLimit -> {
                val bytes = script.body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.responseHeaders.add("Retry-After", script.retryAfterSeconds.toString())
                exchange.sendResponseHeaders(429, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }

            is ChatScript.HttpError -> {
                val bytes = script.body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(script.statusCode, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }

            is ChatScript.NonStreamingText -> {
                val id = "chatcmpl-${completionIdCounter.getAndIncrement()}"
                val payload = buildJsonObject {
                    put("id", id)
                    put("object", "chat.completion")
                    put("model", "mock-gpt-4o")
                    put("choices", buildJsonArray {
                        add(buildJsonObject {
                            put("index", 0)
                            put("message", buildJsonObject {
                                put("role", "assistant")
                                put("content", script.text)
                            })
                            put("finish_reason", "stop")
                        })
                    })
                    put("usage", buildJsonObject {
                        put("prompt_tokens", 10)
                        put("completion_tokens", 5)
                        put("total_tokens", 15)
                    })
                }.toString().toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }

            is ChatScript.StreamingChunks -> {
                val id = "chatcmpl-${completionIdCounter.getAndIncrement()}"
                exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                exchange.responseHeaders.add("Cache-Control", "no-cache")
                exchange.sendResponseHeaders(200, 0)
                try {
                    exchange.responseBody.use { out ->
                        script.chunks.forEachIndexed { idx, chunk ->
                            val frame = buildJsonObject {
                                put("id", id)
                                put("object", "chat.completion.chunk")
                                put("model", "mock-gpt-4o")
                                put("choices", buildJsonArray {
                                    add(buildJsonObject {
                                        put("index", 0)
                                        put("delta", buildJsonObject {
                                            put("content", chunk)
                                        })
                                        put("finish_reason", null as String?)
                                    })
                                })
                            }.toString()
                            out.write("data: $frame\n\n".toByteArray(Charsets.UTF_8))
                            out.flush()
                            if (idx == 0) {
                                script.onFirstChunkSent?.invoke()
                            }
                            if (script.delayPerChunkMs > 0) {
                                Thread.sleep(script.delayPerChunkMs)
                            }
                        }
                        val finishFrame = buildJsonObject {
                            put("id", id)
                            put("object", "chat.completion.chunk")
                            put("model", "mock-gpt-4o")
                            put("choices", buildJsonArray {
                                add(buildJsonObject {
                                    put("index", 0)
                                    put("delta", buildJsonObject {})
                                    put("finish_reason", "stop")
                                })
                            })
                            put("usage", buildJsonObject {
                                put("prompt_tokens", script.promptTokens)
                                put("completion_tokens", script.completionTokens)
                                put("total_tokens", script.promptTokens + script.completionTokens)
                            })
                        }.toString()
                        out.write("data: $finishFrame\n\n".toByteArray(Charsets.UTF_8))
                        out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                } catch (_: Throwable) {
                    // Client disconnected (e.g. cancelled stream)
                }
            }
        }
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}

internal fun awaitLatch(latch: CountDownLatch, timeoutSeconds: Long = 10L): Boolean =
    latch.await(timeoutSeconds, TimeUnit.SECONDS)
