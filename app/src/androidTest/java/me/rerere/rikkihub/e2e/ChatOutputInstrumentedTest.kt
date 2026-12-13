package me.rerere.rikkihub.e2e

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ChatOutputInstrumentedTest {
    @Test fun chatCompletionsTextAndReasoning() = exercise(false, true)
    @Test fun responsesTextWithPreviewAndFinalImage() = exercise(true, true)
    @Test fun responsesNonStreamImageAndText() = exercise(true, false)

    private fun exercise(responses: Boolean, streaming: Boolean) = runBlocking {
        val koin = GlobalContext.get()
        val manager = koin.get<ProviderManager>()
        val original = manager.getProvider("openai")
        val store = koin.get<SettingsStore>()
        val settings = store.settingsSnapshot()
        val chat = koin.get<ChatService>()
        val repo = koin.get<ConversationRepository>()
        val id = Uuid.random()
        val model = Model(modelId = "offline-output", displayName = "Local",
            abilities = listOf(ModelAbility.REASONING),
            tools = if (responses) setOf(BuiltInTools.ImageGeneration) else emptySet())
        val assistant = Assistant(name = "Offline", chatModelId = model.id, streamOutput = streaming)
        val provider = ProviderSetting.OpenAI(name = "Mock", apiKey = "fake",
            baseUrl = "https://offline.invalid/v1", useResponseApi = responses, models = listOf(model))
        val calls = AtomicInteger()
        fun png(size: Int): String {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            val bytes = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
            bitmap.recycle()
            return Base64.getEncoder().encodeToString(bytes.toByteArray())
        }
        val item = """{"type":"image_generation_call","id":"i","status":"completed","result":"${png(20)}","output_format":"png"}"""
        val thought = """{"type":"reasoning","id":"r","summary":[{"type":"summary_text","text":"核对颜色"}]}"""
        val text = """{"type":"message","id":"m","role":"assistant","content":[{"type":"output_text","text":"蓝色"}]}"""
        val complete = """{"status":"completed","id":"mock","output":[$thought,$text,$item]}"""
        val raw = if (!streaming) complete else buildString {
            fun event(data: String) { append("data: $data\n\n") }
            if (responses) {
                event("""{"type":"response.reasoning_summary_text.delta","item_id":"r","delta":"核对"}""")
                event("""{"type":"response.output_item.done","item":$thought}""")
                event("""{"type":"response.output_text.delta","item_id":"m","delta":"蓝"}""")
                event("""{"type":"response.output_text.done","item_id":"m","text":"蓝色"}""")
                event("""{"type":"response.image_generation_call.partial_image","item_id":"i","partial_image_b64":"${png(5)}"}""")
                event("""{"type":"response.completed","response":$complete}""")
            } else {
                event("""{"choices":[{"delta":{"reasoning_content":"核对"}}]}""")
                event("""{"choices":[{"delta":{"reasoning_content":"颜色","content":"蓝"}}]}""")
                event("""{"choices":[{"delta":{"content":"色"},"finish_reason":"stop"}]}""")
                event("[DONE]")
            }
        }
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            val mime = if (streaming) "text/event-stream" else "application/json"
            Response.Builder().code(200).protocol(Protocol.HTTP_1_1).message("OK")
                .request(chain.request()).header("Content-Type", mime).body(raw.toResponseBody(mime.toMediaType())).build()
        }.build()
        manager.registerProvider("openai", OpenAIProvider(fake))
        chat.addConversationReference(id)
        try {
            store.update { it.copy(providers = it.providers + provider,
                assistants = it.assistants + assistant, assistantId = assistant.id, chatModelId = model.id,
                enableSuggestion = false, enableAutoTitle = false) }
            chat.initializeConversation(id)
            chat.sendMessage(id, listOf(UIMessagePart.Text("test")))
            withTimeout(20_000) {
                while (calls.get() == 0 || chat.getGenerationJobStateFlow(id).first() != null) delay(50)
            }
            val reply = repo.getConversationById(id)!!.currentMessages.last()
            assertEquals(1, calls.get())
            assertEquals(MessageRole.ASSISTANT, reply.role)
            assertEquals("蓝色", reply.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
            assertEquals("核对颜色", reply.parts.filterIsInstance<UIMessagePart.Reasoning>().joinToString("") { it.reasoning })
            if (responses) {
                val url = reply.parts.filterIsInstance<UIMessagePart.Image>().single().url
                assertTrue(url.startsWith("file:"))
                val decoded = BitmapFactory.decodeFile(Uri.parse(url).path)
                assertEquals(20, decoded.width)
                assertEquals(android.graphics.Color.BLUE, decoded.getPixel(0, 0))
                decoded.recycle()
            }
        } finally {
            chat.removeConversationReference(id)
            manager.registerProvider("openai", original)
            store.update { settings }
        }
    }
}
