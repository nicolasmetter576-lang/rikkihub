package me.rerere.ai.provider.providers.google

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VertexStreamedArgumentsConcurrencyReproTest {
    private val writeFile = Tool(
        name = "workspace_write_file",
        description = "write",
        parameters = { InputSchema.Obj(JsonObject(emptyMap()), required = emptyList()) },
        execute = { emptyList() },
    )

    private fun frame(part: String, finish: String? = null): String {
        val reason = if (finish != null) ",\"finishReason\":\"$finish\"" else ""
        return "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[$part]}$reason}]}"
    }

    private fun JsonObject?.streamedArguments() =
        (this?.get("functionCallingConfig") as? JsonObject)
            ?.get("streamFunctionCallArguments")

    @Test
    fun `concurrent session keeps streamed tool arguments after sibling fallback`() = runBlocking {
        val start = frame("""{"functionCall":{"name":"workspace_write_file","id":"call1","willContinue":true}}""")
        val piece = frame(
            """{"functionCall":{"partialArgs":[{"jsonPath":"$.path","stringValue":"/a","willContinue":false}],"willContinue":true}}""",
        )
        val malformed = frame("""{"text":""}""", "MALFORMED_FUNCTION_CALL")
        val stop = frame("""{"text":""}""", "STOP")

        val recorded = ConcurrentHashMap<String, CopyOnWriteArrayList<JsonObject?>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val session = chain.request().header("X-Test-Session") ?: "unknown"
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val toolConfig = json.parseToJsonElement(body).jsonObject["toolConfig"] as? JsonObject
            val attempts = recorded.computeIfAbsent(session) { CopyOnWriteArrayList() }
            attempts.add(toolConfig)
            val frames = if (session == "A" && attempts.size == 1) listOf(start, piece, malformed) else listOf(stop)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(frames.joinToString("") { "data: $it\n\n" }.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()

        val provider = GoogleProvider(client)
        val vertex = ProviderSetting.Google(vertexAI = true, useServiceAccount = false, apiKey = "k")
        val model = Model(modelId = "gemini-4-argon", abilities = listOf(ModelAbility.TOOL))
        val sessionAFailed = CompletableDeferred<Unit>()
        val sessionBFinished = CompletableDeferred<Unit>()

        try {
            withTimeout(10_000) {
                val jobA = async {
                    val paramsA = TextGenerationParams(
                        model = model,
                        tools = listOf(writeFile),
                        customHeaders = listOf(CustomHeader("X-Test-Session", "A")),
                    )
                    val failure = runCatching {
                        provider.streamText(vertex, listOf(UIMessage.user("session A")), paramsA).collect {}
                    }.exceptionOrNull()
                    assertTrue("Expected StreamedArgumentsFallbackException, got $failure", failure is StreamedArgumentsFallbackException)
                    sessionAFailed.complete(Unit)
                    sessionBFinished.await()
                    val messages = listOf(UIMessage.user("session A"))
                    provider.streamText(vertex, messages, paramsA.copy(allowStreamedToolArguments = false)).collect {}
                    provider.streamText(vertex, messages, paramsA).collect {}
                }
                val jobB = async {
                    sessionAFailed.await()
                    val paramsB = TextGenerationParams(
                        model = model,
                        tools = listOf(writeFile),
                        customHeaders = listOf(CustomHeader("X-Test-Session", "B")),
                    )
                    provider.streamText(vertex, listOf(UIMessage.user("session B")), paramsB).collect {}
                    sessionBFinished.complete(Unit)
                }
                jobA.await()
                jobB.await()
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }

        val sessionA = recorded.getValue("A").map { it.streamedArguments() }
        assertEquals(3, sessionA.size)
        assertEquals(JsonPrimitive(true), sessionA.first())
        assertNull(sessionA[1])
        assertEquals(JsonPrimitive(true), sessionA.last())
        assertEquals(
            "Sibling session B must keep its streamed arguments while session A awaits retry",
            listOf(JsonPrimitive(true)),
            recorded["B"]?.map { it.streamedArguments() },
        )
    }
}
