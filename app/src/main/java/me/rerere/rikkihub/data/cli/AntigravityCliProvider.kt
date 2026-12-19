package me.rerere.rikkihub.data.cli

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.UsageAccumulator
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.CliVision
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageAccountSlot
import kotlin.uuid.Uuid

internal class CliDeliveryGuard(private val valid: suspend () -> Boolean) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<CliDeliveryGuard>

    suspend fun verify() {
        if (!valid()) throw CancellationException("Screen selection expired")
    }
}

internal fun JsonObject.cliUsage(): UsageUpdate? {
    fun count(key: String) = (get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
    val input = count("inputTokens")
    val output = count("outputTokens")
    val cached = count("cachedReadTokens")
    val total = count("totalTokens")
    if (input == null && output == null && cached == null && total == null) return null
    return UsageUpdate(input, output, cached, total)
}

internal fun cliTools(params: TextGenerationParams, supported: Boolean) = when {
    params.tools.isEmpty() || supported -> params.tools
    params.cliOptionalTools && params.pureTextWithoutTools -> emptyList()
    else -> throw CliToolsUnavailableException(params.tools.size, params.cliOptionalTools)
}

class AntigravityCliProvider(val runtime: AntigravityCliRuntime) : Provider<AntigravityCli> {
    override suspend fun listModels(providerSetting: AntigravityCli): List<Model> =
        runtime.refresh().models

    override suspend fun generateText(
        providerSetting: AntigravityCli, messages: List<UIMessage>, params: TextGenerationParams,
    ): TextGenerationResult {
        val handler = StreamChunkHandler(params.model)
        val usage = UsageAccumulator()
        var finish: StreamChunk.Finish? = null
        var reply = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        streamText(providerSetting, messages, params).collect {
            if (it is StreamChunk.Usage) usage.update(it.update)
            if (it is StreamChunk.Finish) finish = it
            reply = handler.handle(reply, it)
        }
        val end = checkNotNull(finish)
        return TextGenerationResult(checkNotNull(end.responseId), params.model.modelId, reply.last(), end.finishReason,
            usage.snapshot, usage.hasCompleteUsage)
    }

    override suspend fun streamText(
        providerSetting: AntigravityCli, messages: List<UIMessage>, params: TextGenerationParams,
    ): Flow<StreamChunk> = channelFlow {
        val model = params.model
        val id = model.modelId
        require(providerSetting.id == AntigravityCli.ID && providerSetting.models.any { it.id == model.id && it.modelId == id })
        providerSetting.unavailableReason(id, params.cliEffort)?.let { throw CliSourceException(it) }
        val info = providerSetting.catalog.getValue(id)
        val agent = runtime.requireCurrent(providerSetting)
        val received = UsageAccumulator()
        val request = Uuid.random().toHexString()
        val server = "rk_$request"
        val events = CliResponse { trySend(it) }
        val guard = currentCoroutineContext()[CliDeliveryGuard]
        val tools = cliTools(params, info.toolHandoff)
        val batch = runtime.queue.run(params.sessionId, params.cliBackground) { started ->
            guard?.verify()
            val handoff = AntigravityCliHandoff(server, tools)
            val input = AntigravityCliInput.prepare(messages, server, handoff.exposed, params.cliRecentOnly)
            try {
                runtime.process(providerSetting, agent, params.sensitiveContent) { session, bridge, hooks ->
                    if (input.images > 0 && (!session.agent.imagePrompts || info.vision == CliVision.UNSUPPORTED)) throw CliImageException()
                    val effective = cliTools(params, info.toolHandoff && session.agent.canHandoff(hooks))
                    val turn = if (effective.size == tools.size) handoff else AntigravityCliHandoff(server, effective)
                    val material = if (turn === handoff) input else
                        AntigravityCliInput.prepare(messages, server, turn.exposed, params.cliRecentOnly)
                    val meta = buildJsonObject {
                        putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", material.system) } }
                    }
                    val route = bridge.openRoute(server, ActiveTurnContext(turn.exposed, allowExecution = false))
                    try {
                        val servers = if (effective.isEmpty()) emptyList() else listOf(route.toAcpMcpServerJson())
                        val channel = open(meta, JsonArray(servers))
                        try {
                            channel.selectCliModel(id, params.cliEffort)
                            route.context = ActiveTurnContext(turn.exposed, owner = currentCoroutineContext()[Job],
                                sessionId = { channel.sessionId })
                            route.turn.intentions = turn
                            bridge.bindHooks(channel.sessionId, route)
                            check(runtime.requireCurrent(providerSetting) == agent) { "本机 CLI 登录配置已变更" }
                            guard?.verify()
                            started()
                            currentCoroutineContext()[UsageAccountSlot]?.cliUsage = received
                            val result = channel.providerPrompt(material.blocks, onUpdate = {
                                turn.observe(it)
                                events.update(it)
                            }, onUsage = { raw ->
                                raw.cliUsage()?.let {
                                    received.update(it)
                                    trySend(StreamChunk.Usage(it))
                                }
                            }) { permission ->
                                val own = turn.owns(permission.toolCall)
                                permission.options.firstOrNull { it.kind == if (own) "allow_once" else "reject_once" }
                                    ?.let { AcpPermissionOutcome.Selected(it.optionId) } ?: AcpPermissionOutcome.Cancelled
                            }
                            val calls = turn.finish(result)
                            events.checkEnd(result, calls.isNotEmpty())
                            calls to result.stopReason
                        } finally {
                            withContext(NonCancellable) {
                                route.endTurn()
                            }
                        }
                    } finally {
                        route.close()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is CliInputTooLargeException) throw error
                if (error is CliHandoffException || handoff.hasCalls) {
                    val failure = error as? CliHandoffException ?: CliHandoffException("ACP interrupted")
                    Log.w("AntigravityCliProvider", failure.diagnostic)
                    throw failure
                }
                if (error is CliSourceException || error is CliToolsUnavailableException || error is CliImageException) throw error
                if (error is IllegalStateException && !error.message.isNullOrBlank()) throw CliSourceException(error.message!!)
                if (error is AcpException && error.code == -32000) throw CliSourceException("请登录 Antigravity CLI")
                throw CliSourceException("本机 CLI 请求未完成，请检查登录、型号和档位")
            }
        }
        runtime.requireCurrent(providerSetting)
        guard?.verify()
        currentCoroutineContext().ensureActive()
        for (intent in batch.first) {
            send(StreamChunk.ToolCallStart(intent.id, intent.name, toolCallId = intent.id))
            send(StreamChunk.ToolCallDelta(intent.id, inputDelta = intent.arguments.toString()))
            send(StreamChunk.ToolCallEnd(intent.id))
        }
        send(StreamChunk.Finish(if (batch.first.isEmpty()) batch.second else "tool_calls", request, id))
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
}

internal class CliResponse(private val emit: (StreamChunk) -> Unit) {
    private var part = 0
    private var reasoning: Boolean? = null
    private var visible = false
    private var warning = ""
    private var failed = false

    fun update(update: JsonObject) {
        val thought = when (update.str("sessionUpdate")) {
            "agent_message_chunk" -> false
            "agent_thought_chunk" -> true
            else -> return
        }
        val text = update.obj("content")?.str("text") ?: return
        if (!thought) {
            val combined = warning + text
            if (combined.hasAgyExecutorError()) failed = true
            warning = combined.endingAgyErrorPrefix()
            visible = visible || text.hasVisibleAgyText()
        }
        if (failed) return
        if (thought != reasoning) {
            closePart()
            reasoning = thought
            part++
            emit(if (thought) StreamChunk.ReasoningStart("$part") else StreamChunk.TextStart("$part"))
        }
        emit(if (thought) StreamChunk.ReasoningDelta("$part", text) else StreamChunk.TextDelta("$part", text))
    }

    private fun closePart() {
        reasoning?.let { emit(if (it) StreamChunk.ReasoningEnd("$part") else StreamChunk.TextEnd("$part")) }
    }

    fun checkEnd(result: AcpPromptResult, tools: Boolean) {
        closePart()
        if (failed || !result.hasExplicitStopReason || result.stopReason !in setOf("end_turn", "max_tokens") ||
            !visible && !tools
        ) throw CliSourceException("本机 CLI 未返回完整答复")
    }
}
