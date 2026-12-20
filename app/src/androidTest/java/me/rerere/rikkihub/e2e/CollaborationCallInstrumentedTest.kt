package me.rerere.rikkihub.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.WorkTarget
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.withTestCleanup
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

/** The production chat, worker, scheduler and persistence run on Android. Only HTTP responses are scripted. */
@RunWith(AndroidJUnit4::class)
class CollaborationCallInstrumentedTest {
    private enum class Dispatch { SYNC, BACKGROUND, WAIT_LATER }

    @Test fun fusionAnswersTheOnlyQuestionWithoutAnyIds() = exercise(CollaborationMode.FUSION, Dispatch.SYNC)
    @Test fun trineRepliesUsingJustTheQuestionFromItsInbox() = exercise(CollaborationMode.TRINE, Dispatch.SYNC)
    @Test fun fusionCanWaitAfterDispatchAndUseBothOriginalReplyFields() =
        exercise(CollaborationMode.FUSION, Dispatch.WAIT_LATER)
    @Test fun trineCanWaitAfterDispatchAndReadTheEntireLongList() =
        exercise(CollaborationMode.TRINE, Dispatch.WAIT_LATER)
    @Test fun fusionDefaultDispatchFinishesInTheBackground() = exercise(CollaborationMode.FUSION, Dispatch.BACKGROUND)
    @Test fun trineDefaultDispatchFinishesInTheBackground() = exercise(CollaborationMode.TRINE, Dispatch.BACKGROUND)

    private fun exercise(mode: CollaborationMode, dispatch: Dispatch) = runBlocking {
        val koin = GlobalContext.get()
        val store = koin.get<SettingsStore>()
        val before = store.settingsSnapshot()
        val service = koin.get<ChatService>()
        val work = checkNotNull(service.work)
        val repository = koin.get<ConversationRepository>()
        val library = koin.get<SubagentPresetRepository>()
        val providers = koin.get<ProviderManager>()
        val original = providers.getProvider("openai")
        val id = Uuid.random()
        val parentModel = Model(modelId = "offline-writer", abilities = listOf(ModelAbility.TOOL), contextLength = 1_000_000)
        val childModel = parentModel.copy(id = Uuid.random(), modelId = "offline-reader")
        val provider = ProviderSetting.OpenAI(
            name = "Offline handoff", apiKey = "fixture", baseUrl = "https://offline.invalid/v1",
            useResponseApi = false, models = listOf(parentModel, childModel),
        )
        val waiting = dispatch != Dispatch.BACKGROUND
        val ask = "Which volume should I check?"
        val answer = "Read volume two"
        val result = if (dispatch == Dispatch.WAIT_LATER && mode == CollaborationMode.TRINE) {
            "Scene list " + "0123456789".repeat(53_000) + " last scene 终章🌙"
        } else "Original scene list from the reader"
        val finished = if (waiting) "Finished from the scene list" else "I will leave this in the background"
        val mainCalls = AtomicInteger()
        val childCalls = AtomicInteger()
        val problem = AtomicReference<Throwable>()
        fun script(request: JsonObject): String {
            val model = request.getValue("model").jsonPrimitive.content
            val tools = request.getValue("tools").jsonArray.map {
                it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
            }
            val messages = request.getValue("messages").jsonArray.flatMap { message ->
                when (val content = message.jsonObject["content"]) {
                    is JsonPrimitive -> listOf(content.content)
                    is JsonArray -> content.mapNotNull { (it.jsonObject["text"] as? JsonPrimitive)?.content }
                    else -> emptyList()
                }
            }
            check(BuiltinToolIds.COORDINATE in tools) { "Communication missing for $model" }
            val wait = BuiltinToolIds.COORDINATE to buildJsonObject { put("action", "wait") }
            if (model == childModel.modelId) {
                val step = childCalls.incrementAndGet()
                if (step == 1) {
                    val source = if (waiting) "主会话正在等你的答复" else "主会话的后台委托"
                    check(messages.any { source in it && "Find the scenes" in it }) { "Wrong source for $mode $dispatch" }
                    if (!waiting) return response(result)
                    return response(null, BuiltinToolIds.COORDINATE to buildJsonObject {
                        put("action", "ask")
                        put("text", ask)
                    })
                }
                check(step == 2 && waiting && messages.any { answer in it }) { "Reader did not receive its answer" }
                return response(result)
            }
            check(model == parentModel.modelId)
            return when (mainCalls.incrementAndGet()) {
                1 -> {
                    check(BuiltinToolIds.COMPANION_REQUEST in tools)
                    val delegate = BuiltinToolIds.COMPANION_REQUEST to buildJsonObject {
                        put("request", "Find the scenes")
                        if (dispatch == Dispatch.SYNC) put("mode", "sync")
                    }
                    if (dispatch == Dispatch.WAIT_LATER) response(null, delegate, wait) else response(null, delegate)
                }
                2 -> {
                    if (!waiting) return response(finished)
                    val event = messages.asSequence().mapNotNull {
                        if (ask !in it) null else runCatching { JsonInstant.parseToJsonElement(it).jsonObject }.getOrNull()
                    }.flatMap { it["events"]?.jsonArray.orEmpty().asSequence() }.map { it.jsonObject }
                        .single { it["text"] == JsonPrimitive(ask) }
                    val reply = BuiltinToolIds.COORDINATE to buildJsonObject {
                        put("action", "reply")
                        put("text", answer)
                        if (mode == CollaborationMode.TRINE || dispatch == Dispatch.WAIT_LATER) {
                            put("question", event.getValue("id"))
                        }
                        if (dispatch == Dispatch.WAIT_LATER) put("to", event.getValue("task"))
                    }
                    response(null, reply, wait)
                }
                3 -> {
                    check(waiting && messages.any { result in it }) { "Writer did not receive the entire saved result" }
                    response(finished)
                }
                else -> error("Unexpected repeat of the main task")
            }
        }
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val wire = runCatching {
                check(chain.request().url.host == "offline.invalid")
                val body = Buffer()
                checkNotNull(chain.request().body).writeTo(body)
                script(JsonInstant.parseToJsonElement(body.readUtf8()).jsonObject)
            }.getOrElse { failure ->
                problem.compareAndSet(null, failure)
                response("Script did not match this request")
            }
            val type = "text/event-stream".toMediaType()
            Response.Builder().request(chain.request()).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .header("Content-Type", type.toString()).body(wire.toResponseBody(type)).build()
        }.build()
        val role = if (mode == CollaborationMode.FUSION) library.create(WorkspaceSubagentPreset(
            key = "reader_" + id.toString().take(8), name = "Offline reader", description = "Reads scenes",
            systemPrompt = "Read the requested scenes.",
        )) else null
        val actor = Assistant(name = "Offline writer", chatModelId = parentModel.id, streamOutput = true,
            collaboration = CollaborationConfig(mode = mode, fusionSpecialistId = role?.id,
                stewardModelId = childModel.id.toString(), autoFollow = false, enabledSpecialistIds = emptySet(),
                allowRedispatch = false, companionSubagents = false))
        service.addConversationReference(id)
        withTestCleanup(
            {
                service.stopGeneration(id)
                for (task in work.ledger.list(id.toString()).filterNot { it.status.terminal }) {
                    work.control(task, Uuid.random().toString(), WorkAction.STOP)
                }
            },
            { repository.getConversationById(id, seedBaseline = false)?.let { repository.deleteConversation(it) } },
            { service.removeConversationReference(id) },
            { providers.registerProvider("openai", original) },
            {
                store.update { state ->
                    state.copy(
                        assistants = state.assistants.filterNot { it.id == actor.id }, assistantId = before.assistantId,
                        providers = state.providers.filterNot { it.id == provider.id }, chatModelId = before.chatModelId,
                        fastModelId = before.fastModelId, toolExecution = before.toolExecution,
                        enableAutoTitle = before.enableAutoTitle, enableSuggestion = before.enableSuggestion,
                    )
                }
            },
            { if (role != null) library.delete(role.id, role.version) },
        ) {
            providers.registerProvider("openai", OpenAIProvider(fake))
            store.update { state ->
                state.copy(
                    providers = state.providers + provider, chatModelId = parentModel.id, fastModelId = parentModel.id,
                    assistants = state.assistants + actor, assistantId = actor.id, enableAutoTitle = false,
                    enableSuggestion = false, toolExecution = state.toolExecution.copy(maxParallel = 1),
                )
            }
            withTimeout(10_000) { store.settingsFlow.first { it.assistantId == actor.id } }
            service.initializeConversation(id)
            check(service.getConversationFlow(id).value.assistantId == actor.id)
            service.sendMessage(id, listOf(UIMessagePart.Text("Write from the researcher's list")))
            withTimeout(60_000) {
                while (true) {
                    problem.get()?.let { throw it }
                    val tasks = work.ledger.list(id.toString())
                    check(tasks.none { it.status == WorkStatus.UNKNOWN || it.status == WorkStatus.FAILED }) {
                        "Task failed for $mode $dispatch: " + tasks.map { it.role to it.status }
                    }
                    if (tasks.size >= 2 && tasks.all { it.status.terminal } && service.getGenerationJobStateFlow(id).first() == null) break
                    delay(100)
                }
            }
            val tasks = work.ledger.list(id.toString())
            assertEquals(2, tasks.size)
            val parent = tasks.single { it.role == "main" }
            val child = tasks.single { it.parentId == parent.id }
            assertTrue(tasks.all { it.status == WorkStatus.COMPLETED })
            assertEquals(dispatch == Dispatch.SYNC, JsonInstant.decodeFromString<WorkTarget>(child.payload).synchronous)
            assertEquals(if (waiting) 3 else 2, mainCalls.get())
            assertEquals(if (waiting) 2 else 1, childCalls.get())
            assertTrue(work.ledger.result(child) == result)
            val messages = repository.getConversationById(id)!!.currentMessages
            assertTrue(messages.last().toText().contains(finished))
            assertEquals(1, messages.flatMap { it.getTools() }.count { it.toolName == BuiltinToolIds.COMPANION_REQUEST })
            val letters = work.ledger.deliveries(parent.id)
            if (waiting) {
                val question = letters.single { it.kind == WorkKind.QUESTION }
                val reply = letters.single { it.kind == WorkKind.REPLY }
                assertEquals(question.id, reply.questionId)
                assertEquals(child.id, reply.targetId)
                assertEquals(child.resultId, letters.single { it.kind == WorkKind.RESULT }.versionId)
                assertTrue(letters.all { it.stage == WorkStage.PROCESSED })
            } else {
                assertTrue(letters.isEmpty())
                assertEquals(1, work.ledger.attempts(parent.id).size)
            }
        }
    }

    private fun response(text: String?, vararg calls: Pair<String, JsonObject>): String = buildString {
        fun emit(delta: JsonObject, finish: String? = null) {
            val choice = buildJsonObject {
                put("index", 0)
                put("delta", delta)
                if (finish != null) put("finish_reason", finish)
            }
            append("data: ").append(buildJsonObject { put("choices", JsonArray(listOf(choice))) }).append("\n\n")
        }
        emit(buildJsonObject { put("role", "assistant") })
        if (text != null) {
            text.chunked(32_768).forEach { part -> emit(buildJsonObject { put("content", part) }) }
        } else {
            emit(buildJsonObject {
                put("tool_calls", buildJsonArray {
                    for ((index, call) in calls.withIndex()) add(buildJsonObject {
                        put("index", index)
                        put("id", "call_${call.first}_$index")
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", call.first)
                            put("arguments", call.second.toString())
                        }
                    })
                })
            })
        }
        emit(buildJsonObject {}, if (text == null) "tool_calls" else "stop")
        append("data: [DONE]\n\n")
    }
}
