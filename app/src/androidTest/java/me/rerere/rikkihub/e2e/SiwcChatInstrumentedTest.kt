package me.rerere.rikkihub.e2e

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.datastore.DEFAULT_SIWC_PROVIDER_ID
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.siwc.*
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

@RunWith(AndroidJUnit4::class)
class SiwcChatInstrumentedTest {
    @Test fun encryptedRegistrationIsStableOutsideSettings() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = GlobalContext.get().get<SettingsStore>()
        val directory = File(app.cacheDir, "siwc-${Uuid.random()}").also { it.mkdirs() }
        val sandbox = object : ContextWrapper(app) { override fun getNoBackupFilesDir() = directory }
        try {
            val saved = SiwcAccounts.create(sandbox, settings).load()
            assertTrue(saved.host.startsWith("urn:uuid:"))
            val file = File(directory, "siwc_accounts.enc")
            assertFalse(file.readText().contains(saved.host))
            assertEquals(saved, SiwcAccounts.create(sandbox, settings).load())
            val corrupt = file.readBytes().also { it[15] = (it[15].toInt() xor 1).toByte() }
            file.writeBytes(corrupt)
            assertTrue(runCatching { SiwcAccounts.create(sandbox, settings).load() }.isFailure)
            assertArrayEquals(corrupt, file.readBytes())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun phoneStreamIsDelivered() = chat(stream = true, local = true)
    @Test fun nonStreamingUiUsesTheStream() = chat(stream = false, local = true)
    @Test fun untrustedSendDoesNotReachSubscription() = chat(stream = true, local = false)
    @Test fun usageFailureStopsBeforeAutomaticRetry() = chat(stream = true, local = true, limited = true)

    private fun chat(stream: Boolean, local: Boolean, limited: Boolean = false) = runBlocking {
        val koin = GlobalContext.get()
        val manager = koin.get<ProviderManager>()
        val original = manager.getProvider("siwc")
        val settings = koin.get<SettingsStore>()
        val before = settings.settingsSnapshot()
        val service = koin.get<ChatService>()
        val repository = koin.get<ConversationRepository>()
        val id = Uuid.random()
        val model = Model(modelId = "mock-siwc", displayName = "Offline")
        val account = SiwcAccount(
            "local", "subject",
            tokens = SiwcTokens("mock", null, "identity", listOf(SIWC_DIRECT, "resource.invoke"), Long.MAX_VALUE, 0, 0),
            catalog = listOf(model.modelId),
        )
        var stored = SiwcState(accounts = listOf(account), active = account.clientId)
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            val request = chain.request()
            assertEquals("https://api.openai.com/v1/responses", request.url.toString())
            assertEquals("Bearer mock", request.header("Authorization"))
            val terminal = if (limited) {
                """{"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}}"""
            } else """{"type":"response.completed","response":{"id":"r","status":"completed","model":"mock-siwc"}}"""
            val wire = """data: {"type":"response.output_text.delta","item_id":"a","delta":"offline answer"}

data: $terminal

"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(wire.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val accounts = SiwcAccounts(SiwcProtocol(client), { stored }, { stored = it }) { listOf(model) }
        val config = ProviderSetting.Siwc(DEFAULT_SIWC_PROVIDER_ID, enabled = true, models = listOf(model))
        val assistant = Assistant(name = "SIWC", chatModelId = model.id, streamOutput = stream)
        manager.registerProvider("siwc", SiwcProvider(accounts))
        service.addConversationReference(id)
        try {
            settings.update { s ->
                s.copy(providers = s.providers.map { if (it.id == config.id) config else it },
                    assistantId = assistant.id, assistants = s.assistants + assistant, chatModelId = model.id,
                    enableAutoTitle = false, enableSuggestion = false,
                    networkSetting = s.networkSetting.copy(enableAutoRetry = true, enableRateLimitRetry = true))
            }
            settings.settingsFlow.first { it.assistantId == assistant.id }
            service.initializeConversation(id)
            val permit = if (local) service.phoneChatPermit(model) else null
            service.sendMessage(id, listOf(UIMessagePart.Text("local")), siwcPermit = permit)
            withTimeout(20_000) {
                do { delay(100) } while (service.getGenerationJobStateFlow(id).first() != null)
            }
            val error = service.errors.value.lastOrNull { it.conversationId == id && it.affectsReply }
            assertEquals("error=${error?.error?.message}", if (local) 1 else 0, calls.get())
            if (local && !limited) {
                assertNull(error)
                val last = repository.getConversationById(id)!!.currentMessages.last()
                assertEquals(MessageRole.ASSISTANT, last.role)
                assertEquals("offline answer", last.parts.filterIsInstance<UIMessagePart.Text>().single().text)
            } else {
                assertNotNull(error)
                assertEquals(limited, stored.selected!!.limited)
            }
        } finally {
            service.removeConversationReference(id)
            manager.registerProvider("siwc", original)
            settings.update { before }
            repository.getConversationById(id)?.let { repository.deleteConversation(it) }
        }
    }
}
