package me.rerere.rikkihub.web.routes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.ScriptedProvider
import me.rerere.rikkihub.data.ai.TranslationHandler
import me.rerere.rikkihub.data.ai.textStepScript
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.installWebApiStatusPages
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.CliEffortOption
import me.rerere.ai.provider.CliModelInfo
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.ai.transformers.OcrRecovery
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoConfig
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoRole
import me.rerere.rikkihub.data.cli.CliHandoffException
import me.rerere.rikkihub.data.cli.CliInputTooLargeException
import me.rerere.rikkihub.data.cli.CliToolsUnavailableException
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import org.junit.Assert.*
import org.junit.Test

class AntigravityCliLongTextRoutesTest {
    private val local = Model(modelId = "local")
    private val remote = Model(modelId = "remote")
    private val settings = Settings(
        providers = listOf(
            ProviderSetting.AntigravityCli(hostId = "phone", models = listOf(local), catalog = mapOf(
                "local" to CliModelInfo(efforts = listOf(CliEffortOption("high", "高"))))),
            ProviderSetting.OpenAI(apiKey = "", baseUrl = "http://localhost", models = listOf(remote)),
        ),
        chatModelId = remote.id, translateModeId = remote.id,
    )

    @Test fun reconnectAt14999ReplaysAndCompletesOnce() = runTest {
        val streams = LongTextStreams(backgroundScope)
        var runs = 0
        val progress = JsonInstant.encodeToString(me.rerere.rikkihub.data.ai.LongTextProgress("task", "翻译", 1, 2, ""))
        val finish = CompletableDeferred<Unit>()
        val first = launch {
            streams.collect("owner/task", "sig", { _, _ -> }) { emit ->
                runs++
                emit("progress", progress)
                emit("text", "稿")
                finish.await()
                emit("done", "稿")
            }
        }
        runCurrent()
        first.cancelAndJoin()
        advanceTimeBy(14_999)
        val seen = mutableListOf<String>()
        val second = launch {
            streams.collect("owner/task", "sig", { name, data -> seen += "$name=$data" }) { error("duplicate") }
        }
        runCurrent()
        assertEquals(listOf("progress=$progress", "text=稿"), seen)
        assertTrue(runCatching { streams.collect("owner/task", "different", { _, _ -> }) {} }.exceptionOrNull() is ConflictException)
        advanceTimeBy(20_000)
        finish.complete(Unit)
        second.join()
        assertEquals(1, runs)
        assertEquals("done=稿", seen.last())
    }

    @Test fun explicitResumeReplacesFailedStreamBeforeGraceExpires() = runTest {
        val streams = LongTextStreams(backgroundScope)
        val received = mutableListOf<String>()
        val writer: EventWriter = { name, _ -> received += name }
        streams.collect("work", "original", writer) { it("error", "超时") }
        streams.collect("work", "original", writer) { error("must replay instead of rerunning") }
        streams.collect("work", "resume", writer, resume = true) { it("done", "全文") }
        assertEquals(listOf("error", "error", "done"), received)
    }

    @Test fun abandonedStreamCancelsAt15000() = runTest {
        val streams = LongTextStreams(backgroundScope)
        var cancelled = false
        val client = launch {
            streams.collect("task", "sig", { _, _ -> }) {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        runCurrent()
        client.cancelAndJoin()
        advanceTimeBy(14_999)
        assertFalse(cancelled)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(cancelled)
    }

    @Test fun temporaryCliChoiceAloneLiftsLimitsAndDoesNotChangeSettings() {
        val text = "中".repeat(65_000)
        val localId = local.id.toString()
        val remoteId = remote.id.toString()
        val request = ZaizaoHttpRequest(source = text, start = 0, end = text.length, type = "MODIFY", requirement = "简洁",
            avoid = listOf(text), modelId = localId)
        assertEquals(text, prepareZaizaoRequest(settings, request).original)
        assertThrows(BadRequestException::class.java) { prepareZaizaoRequest(settings, request.copy(modelId = remoteId)) }
        val body = TuiqiaoHttpRequest(source = text, start = 0, end = text.length, modelId = localId, cliEffort = "high")
        assertEquals("high", prepareTuiqiaoRequest(settings, body).cliEffort)
        assertThrows(BadRequestException::class.java) { prepareTuiqiaoRequest(settings, body.copy(modelId = remoteId)) }
        assertEquals(text, validateTranslatorText(text, settings.isCli(resolveTranslatorRequestModel(settings, localId))))
        assertThrows(BadRequestException::class.java) { validateTranslatorText(text) }
        assertEquals(text, parsePromptPolishRequest(PromptPolishHttpRequest(text), true).first)
        assertThrows(BadRequestException::class.java) { parsePromptPolishRequest(PromptPolishHttpRequest(text)) }
        assertEquals(remote.id, settings.translateModeId)
    }

    @Test fun slotRetryPreservesPersonalityAndExplicitResetLeavesOtherSlotsAlone() {
        val role = TuiqiaoRole(name = "旁白", prompt = "口语", modelId = remote.id)
        val current = settings.copy(tuiqiao = TuiqiaoConfig(defaultModelId = local.id, roles = listOf(role)),
            titleModelId = local.id, titleCliEffort = "gone", translateModeId = local.id, translateCliEffort = "high")
        val body = TuiqiaoHttpRequest(source = "长。".repeat(2000), start = 0, end = 4000, slot = role.id.toString(),
            slotModelId = local.id.toString(), slotCliEffort = "high")
        val prepared = prepareTuiqiaoRequest(current, body)
        assertEquals(local.id, prepared.modelId)
        assertEquals(role, prepared.slots.single().role)
        val reset = current.withCliSlot("title", null, Json.parseToJsonElement("{}").jsonObject, reset = true)
        assertNull(reset.titleCliEffort)
        assertEquals("high", reset.translateCliEffort)
        assertEquals(local.id, reset.titleModelId)
    }

    @Test fun recoveryAndErrorPayloadsRetainActionableDetails() {
        val options = Json.parseToJsonElement("""{"ocrRecovery":{"modelId":"${local.id}","effort":"high"},
            "pureTextWithoutTools":true,"recentOnly":true,"skipQubaguRefine":true}""").jsonObject.chatRecovery()
        assertEquals(OcrRecovery.Model(local.id, "high"), options.ocr)
        assertTrue(options.pureTextWithoutTools && options.recentOnly && options.skipQubaguRefine)
        val size = CliInputTooLargeException(220_001, 190_000).cliError("a")!!
        assertEquals("CLI_INPUT_TOO_LARGE", size.code)
        assertEquals(220_001L, size.actualBytes)
        assertEquals(190_000, size.limitBytes)
        assertEquals("CLI_HANDOFF_FAILED", CliHandoffException("hidden").cliError("b")?.code)
        assertEquals("CLI_TOOLS_UNAVAILABLE", CliToolsUnavailableException(3, true).cliError("c")?.code)
    }

    @get:Rule val temp = TemporaryFolder()

    @Test fun ktorTranslationResolvesOverrideBeforeCheckingBytesAndReplaysFinalEvent() = testApplication {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val root = temp.newFolder()
        val data = PreferenceDataStoreFactory.create(scope = scope) { root.resolve("store.preferences_pb") }
        val store = SettingsStore.forTesting(data, MutationRuntime(root.resolve("runtime"), root.resolve("restore")), scope)
        val provider = ScriptedProvider(ArrayDeque(listOf(textStepScript("译文", finishReason = "end_turn"))))
        val manager = ProviderManager(OkHttpClient(), FakeContext(root)).apply { registerProvider("antigravity_cli", provider) }
        try {
            store.update { settings }
            application {
                install(Authentication)
                install(SSE)
                install(ContentNegotiation) { json(JsonInstant) }
                installWebApiStatusPages()
                routing { translatorRoutes(store, TranslationHandler(manager)) }
            }
            suspend fun request(model: Model) = client.post("/translator/translate") {
                contentType(ContentType.Application.Json)
                setBody(JsonInstant.encodeToString(TranslatorTranslateRequest(text = "词".repeat(12_000), language = "zh",
                    taskId = "browser", modelId = model.id.toString(), cliEffort = "high")))
            }
            assertEquals(HttpStatusCode.BadRequest, request(remote).status)
            repeat(2) {
                val response = request(local)
                val body = response.bodyAsText()
                assertEquals(body, HttpStatusCode.OK, response.status)
                assertTrue(body, "progress" in body && "done" in body && "译文" in body)
            }
            assertEquals("high", provider.streamParams.single().cliEffort)
            assertEquals(remote.id, store.settingsSnapshot().translateModeId)
        } finally {
            scope.cancel()
        }
    }
}
