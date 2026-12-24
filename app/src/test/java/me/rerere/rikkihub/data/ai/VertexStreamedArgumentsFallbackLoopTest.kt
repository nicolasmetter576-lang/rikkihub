package me.rerere.rikkihub.data.ai

import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VertexStreamedArgumentsFallbackLoopTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `malformed streamed arguments disable only the current step in the affected session`() = runBlocking {
        exerciseFallback("MALFORMED_FUNCTION_CALL")
    }

    @Test
    fun `unterminated streamed arguments disable only the current step in the affected session`() = runBlocking {
        exerciseFallback("STOP")
    }

    @Test
    fun `network timeout after fallback keeps streamed arguments disabled for the next retry`() = runBlocking {
        exerciseFallback("MALFORMED_FUNCTION_CALL", timeoutOnFirstRetry = true)
    }

    private suspend fun exerciseFallback(finishReason: String, timeoutOnFirstRetry: Boolean = false) {
        val sessionA = Uuid.random()
        val sessionB = Uuid.random()
        val requestsA = AtomicInteger()
        val networkTimeouts = AtomicInteger()
        val previousEffects = AtomicInteger()
        val nextEffects = AtomicInteger()
        val aWaitingToRetry = CompletableDeferred<Unit>()
        val bCompleted = CompletableDeferred<Unit>()
        val wireFlags = CopyOnWriteArrayList<Pair<String, JsonElement?>>()
        val observedFlags = CopyOnWriteArrayList<Pair<String?, Boolean>>()
        val previousTool = echoTool("previous_tool").copy(execute = {
            previousEffects.incrementAndGet()
            listOf(UIMessagePart.Text("previous result"))
        })
        val nextTool = echoTool("next_tool").copy(execute = {
            nextEffects.incrementAndGet()
            listOf(UIMessagePart.Text("next result"))
        })
        val tools = listOf(previousTool, nextTool)
        val snapshot = fixedToolsSnapshot(tools)
        val successfulRetry = if (timeoutOnFirstRetry) 4 else 3
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val session = request.header("X-Session-ID").orEmpty()
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val config = JsonInstant.parseToJsonElement(body).jsonObject["toolConfig"] as? JsonObject
            val functionConfig = config?.get("functionCallingConfig") as? JsonObject
            wireFlags += session to functionConfig?.get("streamFunctionCallArguments")

            val frames = if (session == sessionA.toString()) {
                when (requestsA.incrementAndGet()) {
                    1 -> listOf(toolCall(previousTool.name, "previous_call"), finish("STOP"))
                    2 -> listOf(
                        frame("""{"functionCall":{"name":"next_tool","id":"next_call","willContinue":true}}"""),
                        frame("""{"functionCall":{"partialArgs":[{"jsonPath":"$.value","stringValue":"partial"}],"willContinue":true}}"""),
                        finish(finishReason),
                    )
                    successfulRetry -> listOf(toolCall(nextTool.name, "next_call"), finish("STOP"))
                    3 -> throw SocketTimeoutException("synthetic timeout")
                    else -> listOf(frame("""{"text":"session A finished"}""", "STOP"))
                }
            } else {
                listOf(frame("""{"text":"session B finished"}""", "STOP"))
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(frames.joinToString("") { "data: $it\n\n" }.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()

        try {
            val context = FakeContext(temp.newFolder())
            val model = testChatModel().copy(modelId = "gemini-4-argon")
            val settings = Settings(
                providers = listOf(ProviderSetting.Google(vertexAI = true, apiKey = "test", models = listOf(model))),
            )
            val manager = ProviderManager(client, context.cacheDir, context.filesDir).apply { registerProvider("google", GoogleProvider(client)) }
            val loop = GenerationLoop(context, manager, JsonInstant).apply {
                statusStrings = StatusStringResolver { resId, _ ->
                    if (resId == R.string.chat_generation_network_retrying) aWaitingToRetry.complete(Unit)
                    if (resId == R.string.chat_generation_network_timeout) networkTimeouts.incrementAndGet()
                    "status"
                }
            }
            val observer = ProviderRequestObserver { _, _, params, _ ->
                observedFlags += params.sessionId to params.allowStreamedToolArguments
            }
            withTimeout(20_000) {
                val a = async {
                    loop.generateTextObserved(
                        settings = settings,
                        model = model,
                        messages = listOf(UIMessage.user("session A")),
                        assistant = testAssistant(),
                        conversationId = sessionA,
                        requestObserver = observer,
                        toolSnapshotProvider = {
                            // Keep A suspended before its retry request is built, even on a slow test runner.
                            if (aWaitingToRetry.isCompleted) bCompleted.await()
                            snapshot
                        },
                    ).toList()
                }
                val b = async {
                    aWaitingToRetry.await()
                    loop.generateTextObserved(
                        settings = settings,
                        model = model,
                        messages = listOf(UIMessage.user("session B")),
                        assistant = testAssistant(),
                        tools = tools,
                        conversationId = sessionB,
                        requestObserver = observer,
                    ).toList().also { bCompleted.complete(Unit) }
                }
                val aChunks = a.await()
                val bChunks = b.await()
                assertTrue(aChunks.any { it is GenerationChunk.GenerationEnd })
                assertTrue(bChunks.any { it is GenerationChunk.GenerationEnd })
                val aMessage = aChunks.filterIsInstance<GenerationChunk.Messages>().last().messages.last()
                assertTrue(aMessage.toText().contains("session A finished"))
                assertEquals(
                    listOf("previous result", "next result"),
                    aMessage.getTools().map { (it.output.single() as UIMessagePart.Text).text },
                )
            }
            assertEquals(1, previousEffects.get())
            assertEquals(1, nextEffects.get())
            assertEquals(if (timeoutOnFirstRetry) 1 else 0, networkTimeouts.get())
            val expectedFlags = buildList {
                add(sessionA.toString() to true)
                add(sessionA.toString() to true)
                add(sessionB.toString() to true)
                add(sessionA.toString() to false)
                if (timeoutOnFirstRetry) add(sessionA.toString() to false)
                add(sessionA.toString() to true)
            }
            assertEquals(expectedFlags, observedFlags.toList())
            assertEquals(expectedFlags.map { (session, allowed) ->
                session to JsonPrimitive(true).takeIf { allowed }
            }, wireFlags.toList())
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    private fun toolCall(name: String, id: String) =
        frame("""{"functionCall":{"name":"$name","id":"$id","args":{}}}""")

    private fun finish(reason: String) = """{"candidates":[{"finishReason":"$reason"}]}"""

    private fun frame(part: String, reason: String? = null): String {
        val finishReason = reason?.let { ",\"finishReason\":\"$it\"" }.orEmpty()
        return """{"candidates":[{"content":{"parts":[$part]}$finishReason}]}"""
    }
}
