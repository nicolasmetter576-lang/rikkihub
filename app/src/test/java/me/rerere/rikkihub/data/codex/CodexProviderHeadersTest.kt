package me.rerere.rikkihub.data.codex

import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CodexProviderHeadersTest {
    private val account = CodexAccount("id", name = "test", chatgptAccountId = "account", accessToken = "token",
        refreshToken = "unused", expiresAt = Long.MAX_VALUE, catalogAt = System.currentTimeMillis(),
        models = listOf(CodexCapability("m", "M", listOf("low", "high"))))
    private val setting = ProviderSetting.Codex(customHeaders = listOf(
        CustomHeader("X-Provider", "provider"), CustomHeader("X-Override", "provider"),
        CustomHeader("Authorization", "wrong"), CustomHeader("ChatGPT-Account-Id", "wrong"),
        CustomHeader("originator", "wrong"), CustomHeader("OpenAI-Beta", "wrong"), CustomHeader("User-Agent", "wrong"),
    ))
    private val scope = AppScope()
    private val captured = mutableListOf<Request>()
    private val answer = """{"type":"message","id":"a","phase":"final_answer","role":"assistant","status":"completed","content":[{"type":"output_text","text":"abc","annotations":[{"type":"url_citation","url":"https://example.org","title":"Source"}]}]}"""
    private val terminal = """{"type":"response.completed","response":{"id":"r","model":"m","status":"completed","output":[$answer]}}"""
    private val delta = """{"type":"response.output_text.delta","item_id":"a","delta":"ab"}"""
    private val done = """{"type":"response.output_item.done","output_index":0,"item":$answer}"""
    private var frames = listOf(delta, done, terminal)
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        captured += chain.request()
        val catalog = chain.request().url.encodedPath.endsWith("/models")
        val data = if (catalog) """{"models":[{"slug":"m","visibility":"list"}]}"""
            else frames.joinToString("") { "data: $it\n\n" }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(data.toResponseBody((if (catalog) "application/json" else "text/event-stream").toMediaType())).build()
    }.build()
    private val repo = CodexAccountRepository(CodexAccountState(listOf(account)), client, Json) {}
    private val provider = CodexProvider(client, repo, Json, scope)
    private val params = TextGenerationParams(Model("m"), reasoningLevel = ReasoningLevel.MAX,
        customHeaders = listOf(CustomHeader("x-override", "request"), CustomHeader("authorization", "bad")))

    @After fun close() = scope.cancel()

    private fun assertAuth(request: Request) {
        assertEquals("provider", request.header("X-Provider"))
        assertEquals(listOf("Bearer token"), request.headers.values("Authorization"))
        assertEquals(listOf("account"), request.headers.values("ChatGPT-Account-Id"))
        assertEquals(listOf("codex_cli_rs"), request.headers.values("originator"))
        assertEquals(listOf("responses=experimental"), request.headers.values("OpenAI-Beta"))
        assertTrue(request.header("User-Agent")!!.contains(CodexProvider.CLIENT_VERSION))
    }

    @Test fun catalogDoesNotMoveCursorAndOwnsAuthentication() = runBlocking {
        assertEquals("m", provider.listModels(setting).single().modelId)
        assertAuth(captured.single())
        assertEquals(CodexProvider.CLIENT_VERSION, captured.single().url.queryParameter("client_version"))
        assertEquals(0, repo.preferences.value.nextAccountIndex)
    }

    @Test fun bothInterfacesUseOneStreamAndKeepPhaseAndCitation() = runBlocking {
        val input = listOf(UIMessage.user("test"))
        val result = provider.generateText(setting, input, params)
        val text = result.message.parts.filterIsInstance<UIMessagePart.Text>().single()
        assertEquals("abc", text.text)
        assertEquals(JsonPrimitive("final_answer"), text.metadata?.get("phase"))
        assertEquals(1, result.message.annotations.size)
        provider.streamText(setting, input, params).toList()
        assertEquals(2, captured.size)
        for (request in captured) {
            assertAuth(request)
            assertEquals(listOf("request"), request.headers.values("X-Override"))
            assertEquals(params.sessionId, request.header("X-Session-ID"))
            assertEquals("text/event-stream", request.header("Accept"))
        }
        val body = provider.buildCodexBody(setting, account, input + result.message, params, false)
        assertTrue(body["input"].toString().contains("final_answer"))
        assertEquals(JsonPrimitive("high"), body["reasoning"]!!.jsonObject["effort"])
    }

    @Test fun terminalOnlyAndEarlyEofAreDistinct() = runBlocking {
        frames = listOf(terminal)
        val input = listOf(UIMessage.user("test"))
        assertEquals("r", provider.generateText(setting, input, params).id)
        frames = listOf(delta)
        val error = runCatching { provider.generateText(setting, input, params) }.exceptionOrNull()
        assertTrue(error.toString(), error is CodexProvider.DeliveryUncertain)
        assertEquals(2, captured.size)
    }

    @Test fun originalImageAndAudioStayInOneUserItem() {
        val image = UIMessagePart.Image("data:image/png;base64,QQ==", originalDetail = true)
        val audio = UIMessagePart.Audio("data:audio/wav;base64,Qg==")
        val message = UIMessage.user("hello").copy(parts = listOf(UIMessagePart.Text("hello"), image, audio))
        val body = provider.buildCodexBody(setting, account, listOf(message), params, true)
        val input = body["input"].toString()
        assertTrue(input.contains("data:audio/wav;base64,Qg=="))
        assertTrue(input.contains("original"))
        assertTrue(input.contains("hello"))
        assertEquals(JsonPrimitive("priority"), body["service_tier"])
    }

    @Test fun devinAdapterStillPropagatesHeaders() {
        val path = "app/src/main/java/me/rerere/rikkihub/data/devin/DevinProvider.kt"
        val devin = sequenceOf(File(path), File("../$path")).first { it.isFile }.readText()
        assertTrue(devin.contains("customHeaders = providerSetting.mergeCustomHeaders(),"))
        assertTrue(devin.contains("customHeaders = providerSetting.mergeCustomHeaders(params.customHeaders),"))
    }
}
