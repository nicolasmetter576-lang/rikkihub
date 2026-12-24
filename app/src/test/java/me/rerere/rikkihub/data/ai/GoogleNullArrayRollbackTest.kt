package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class GoogleNullArrayRollbackTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val empty = """{"content":{"parts":null}}"""
    private val text = """{"content":{"parts":[{"text":"preview"}]}}"""
    private val call = """{"content":{"parts":[{"functionCall":{"id":"a","name":"echo_tool","args":{}}}]},"finishReason":"STOP"}"""
    private val rejected = """{"finishReason":"MALFORMED_FUNCTION_CALL"}"""

    @Test
    fun `a late null cannot commit a complete client call`() = checkConflict(text, call, empty)

    @Test
    fun `a call after a null is rejected before tool scheduling`() = checkConflict(empty, text, call)

    @Test
    fun `an earlier rejection does not trigger an automatic retry`() = checkConflict(rejected, empty)

    @Test
    fun `Vertex rejection after null bypasses streamed argument fallback`() =
        checkConflict(text, empty, rejected, vertex = true)

    private fun checkConflict(vararg candidates: String, vertex: Boolean = false) = runBlocking {
        val body = candidates.joinToString("") { "data: {\"candidates\":[$it]}\n\n" }
        val requests = AtomicInteger()
        val executions = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        try {
            val context = FakeContext(temp.newFolder())
            val model = testChatModel().copy(modelId = "gemini-3-pro")
            val provider = ProviderSetting.Google(apiKey = "test", models = listOf(model), vertexAI = vertex)
            val tool = echoTool().copy(execute = { executions.incrementAndGet(); listOf(UIMessagePart.Text("ran")) })
            val loop = GenerationLoop(context, ProviderManager(http, context.cacheDir, context.filesDir), JsonInstant).apply {
                statusStrings = StatusStringResolver { id, _ -> "status:$id" }
            }
            val chunks = mutableListOf<GenerationChunk>()
            val failure = try {
                withTimeout(5000) {
                    loop.generateText(
                        settings = Settings(providers = listOf(provider)), model = model,
                        messages = listOf(UIMessage.user("hi")), assistant = testAssistant(),
                        tools = listOf(tool), maxSteps = 2,
                    ).toList(chunks)
                }
                throw AssertionError("expected protocol failure")
            } catch (e: GenerationAttemptProtocolException) {
                e
            }
            assertEquals("google_null_array_tool_conflict", failure.protocolCode)
            assertNull(failure.protocolError.rawFinishReason)
            assertEquals(1, requests.get())
            assertEquals(0, executions.get())
            assertTrue(failure.baseMessage.parts.isEmpty())
            assertTrue(chunks.none { it is GenerationChunk.StepFinished || it is GenerationChunk.GenerationEnd })
        } finally {
            http.dispatcher.executorService.shutdownNow()
            http.connectionPool.evictAll()
        }
    }
}
