package me.rerere.rikkihub.e2e

import android.content.ContextWrapper
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.BuiltInTools
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicReference
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.codex.*
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

@RunWith(AndroidJUnit4::class)
class CodexReplayInstrumentedTest {
    @Test fun finalAnswerEof() = scenario("eof")
    @Test fun finalAnswerDone() = scenario("done")
    @Test fun finalAnswerConnectionLoss() = scenario("io")
    @Test fun commentaryStopsBeforeReplay() = scenario("commentary")
    @Test fun completedAnswer() = scenario("completed")
    @Test fun localSearchOverridesSharedOff() = scenario("local")
    @Test fun searchOffOverridesSharedLocal() = scenario("off")
    @Test fun nativeSearchOverridesSharedLocal() = scenario("native")
    @Test fun changingAccountAfterLimitKeepsConversationAndNeverReplaysFirstRequest() = scenario("handoff")

    private fun scenario(mode: String) = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val koin = GlobalContext.get()
        val manager = koin.get<ProviderManager>()
        val original = manager.getProvider("codex")
        val settings = koin.get<SettingsStore>()
        val old = settings.settingsSnapshot()
        val chat = koin.get<ChatService>()
        val repo = koin.get<ConversationRepository>()
        val id = Uuid.random()
        val dir = File(app.cacheDir, "mock-codex-$id").also { it.mkdirs() }
        val temp = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = dir }
        val store = CodexCredentialStore(temp, Json)
        store.write(CodexAccountState(listOf(CodexAccount(
            id = "offline", name = "offline", chatgptAccountId = "test", accessToken = "fake",
            refreshToken = "fake", expiresAt = System.currentTimeMillis()+3_600_000,
            tokenStatus = CodexTokenStatus.AVAILABLE,
            catalogAt = System.currentTimeMillis(),
            models = listOf(CodexCapability("mock-codex", "Offline", fast = true)),
        ))))
        val requests = AtomicReference<String>()
        val search = mode.takeIf { it in setOf("local", "native", "off") }
        val handoff = mode == "handoff"
        val keys = java.util.concurrent.CopyOnWriteArrayList<String>()
        if (handoff) {
            val first = store.read().accounts.single()
            store.write(CodexAccountState(listOf(first, first.copy(id = "second", chatgptAccountId = "second"))))
        }
        val calls = AtomicInteger()
        val answer = "开头" + "长回复模拟内容".repeat(2300) + "结尾"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val n = calls.incrementAndGet()
            keys.add(checkNotNull(chain.request().header("ChatGPT-Account-Id")))
            if (handoff && n == 1) return@addInterceptor Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(429).message("Limit")
                .body(Buffer().writeUtf8("""{"error":{"type":"usage_limit_reached"}}""")
                    .asResponseBody("application/json".toMediaType())).build()
            val body = Buffer()
            chain.request().body!!.writeTo(body)
            requests.set(body.readUtf8())
            val phase = if (n == 1 && mode == "commentary") "commentary" else "final_answer"
            val text = if (n == 1) answer else "新分支"
            val wire = buildString {
                fun event(payload: String) { append("data: $payload\n\n") }
                text.chunked(137).forEach {
                    event("""{"type":"response.output_text.delta","item_id":"msg_1","content_index":0,"output_index":0,"delta":"$it"}""")
                }
                event("""{"type":"response.output_text.done","item_id":"msg_1","text":"$text"}""")
                event("""{"type":"response.output_item.done","item":{"type":"message","id":"msg_1","phase":"$phase","status":"completed","role":"assistant","content":[{"type":"output_text","text":"$text"}]}}""")
                if (mode == "completed" || search != null || n > 1) {
                    event("""{"type":"response.completed","response":{"id":"resp_1","status":"completed","model":"mock-codex"}}""")
                } else if (mode == "done") event("[DONE]")
            }
            val stream = object : ForwardingSource(Buffer().writeUtf8(wire)) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    val r = super.read(sink, byteCount)
                    if (r == -1L && n == 1 && mode == "io") throw IOException("mock connection reset")
                    return r
                }
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type","text/event-stream")
                .body(stream.buffer().asResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val dialogs = koin.get<CodexSessions>()
        val provider = CodexProvider(client, CodexAccountRepository(store, client, Json), Json, koin.get<AppScope>(), dialogs)
        val model = Model(modelId = "mock-codex", displayName = "Offline",
            abilities = listOf(ModelAbility.TOOL), tools = if (search == "local") setOf(BuiltInTools.Search) else emptySet())
        val assistant = Assistant(name = "Mock Codex $mode", chatModelId = model.id, streamOutput = true,
            enableWebSearch = search == "off" || search == "native")
        val config = ProviderSetting.Codex(name = "offline", enabled = true, models = listOf(model))
        manager.registerProvider("codex", provider)
        chat.addConversationReference(id)
        try {
            settings.update { s ->
                s.copy(providers = s.providers + config, assistantId = assistant.id, assistants = s.assistants + assistant,
                    chatModelId = model.id, enableAutoTitle = false, enableSuggestion = false,
                    networkSetting = s.networkSetting.copy(enableAutoRetry = true))
            }
            chat.initializeConversation(id)
            dialogs.edit(id.toString()) { it.copy(fast = setOf(model.id.toString()), search = search) }
            chat.sendMessage(id, listOf(UIMessagePart.Text("simulate $mode")))
            if (handoff) {
                withTimeout(15_000) {
                    while (dialogs.get(id.toString()).turn?.paused != true ||
                        chat.getGenerationJobStateFlow(id).first() != null) delay(50)
                }
                assertEquals(listOf("test"), keys.toList())
                val second = provider.repository.accounts.value.last().key
                chat.resumeCodex(id, second, once = false, normal = false)
                assertEquals(second, dialogs.get(id.toString()).account)
            }
            val interrupted = mode != "completed" && search == null && !handoff
            withTimeout(25_000) {
                while (true) {
                    delay(150)
                    if (chat.errors.value.any { it.conversationId == id && it.affectsReply }) break
                    val msg = repo.getConversationById(id)?.currentMessages?.lastOrNull()
                    if (msg?.role == MessageRole.ASSISTANT && msg.finishedAt != null && !interrupted) break
                }
            }
            delay(600)
            val error = chat.errors.value.lastOrNull { it.conversationId == id && it.affectsReply }
            val saved = checkNotNull(repo.getConversationById(id))
            val versions = saved.messageNodes.flatMap { it.messages }.filter { it.role == MessageRole.ASSISTANT }
            val bodies = versions.map { m -> m.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text } }
            Log.i("ReplayE2E","mode=$mode calls=$calls versions="+bodies.map { it.length }+" error="+error?.error?.message?.take(180))
            if (handoff) {
                assertEquals(listOf("test", "second"), keys.toList())
                assertEquals("新分支", bodies.last())
                assertNull(error)
                return@runBlocking
            }
            assertEquals(1, calls.get())
            val body = Json.parseToJsonElement(requests.get()).jsonObject
            assertEquals("priority", body.getValue("service_tier").jsonPrimitive.content)
            val tools = body["tools"]?.jsonArray.orEmpty().map { it.jsonObject }
            assertEquals("external search", search == "local", tools.any { it["name"]?.jsonPrimitive?.content == "search_web" })
            assertEquals("native search", search == "native", tools.any { it["type"]?.jsonPrimitive?.content == "web_search" })
            assertEquals(calls.get(), bodies.size)
            assertTrue("First answer preserved", bodies.first() == answer)
            if (interrupted) {
                assertNotNull(error)
                assertEquals(true, dialogs.get(id.toString()).turn?.paused)
            } else {
                assertNull(error)
                assertEquals(true, versions.last().codex?.fast)
                assertEquals("HTTP", versions.last().codex?.transport)
            }
        } finally {
            koin.get<me.rerere.rikkihub.data.db.AppDatabase>().codexDialogDao().remove(id.toString())
            chat.removeConversationReference(id)
            settings.update { old }
            manager.registerProvider("codex", original)
            dir.deleteRecursively()
        }
    }
}
