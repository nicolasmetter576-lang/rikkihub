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
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageAccountSlot
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.withProviderQueue
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid

/** Installed only around the provider call, never around title generation or a tool invocation. */
internal class AgyProviderAttempt(
    val dispatch: AgyDispatch? = null,
    val work: WorkRun? = null,
    val conversationId: Uuid? = null,
    val allowGlobalArchive: Boolean = false,
    requireEvidence: Boolean = false,
    val draftSlice: AgyDraftSlice? = null,
    private val archiveEpoch: Long? = when {
        conversationId != null -> ContextJournal.archiveEpoch(conversationId)
        allowGlobalArchive -> ContextJournal.globalArchiveEpoch()
        else -> null
    },
    // A text continuation still holds its task's slot, but must not settle its mail again.
    val queueOwner: WorkRun? = work,
) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<AgyProviderAttempt>

    private val requestedEvidence = requireEvidence
    @Volatile var origins: AntigravityCliInput.Origins? = null
    @Volatile var requireEvidence = requestedEvidence
        private set
    @Volatile var attempted = false
        private set
    @Volatile var input: List<UIMessage.CliInput> = emptyList()
    @Volatile var cliNotices: List<UIMessage.CliNotice> = emptyList()
    @Volatile var verifyChoices: (() -> Unit)? = null
    @Volatile var source: AgyPromptSource? = null
    @Volatile var material: List<AgyPromptInput.Part> = emptyList()
    @Volatile var answerHash: String? = null
    @Volatile var delivery: WorkLedger.AgyDelivery? = null
    @Volatile var historyOnlyClipped: Boolean = false

    // The queue and tool steps can outlive a stop and restart of recording.
    val archiveAuthorized: Boolean
        get() = archiveEpoch != null && when {
            conversationId != null -> ContextJournal.archiveEpoch(conversationId) == archiveEpoch
            allowGlobalArchive -> ContextJournal.globalArchiveEpoch() == archiveEpoch
            else -> false
        }

    fun resetBeforeRetry() {
        check(!attempted) { "本次请求已经开始发送，请核对原操作。" }
        requireEvidence = requestedEvidence
        input = emptyList()
        cliNotices = emptyList()
        verifyChoices = null
        source = null
        material = emptyList()
        answerHash = null
        delivery = null
        historyOnlyClipped = false
    }

    fun prepared(input: AntigravityCliInput) {
        material = AgyPromptInput.projectDraftSlice(input.parts, draftSlice)
        requireEvidence = requestedEvidence || input.requireEvidence
    }

    fun writing() {
        check(!attempted) { "本次请求已经开始发送，请核对原操作。" }
        attempted = true
        dispatch?.writing()
    }
}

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
        if (providerSetting.hostId == null) throw CliSourceException("请绑定本机 CLI 环境")
        val agent = runtime.requireCurrent(providerSetting)
        val received = UsageAccumulator()
        val request = Uuid.random().toHexString()
        val attempt = currentCoroutineContext()[AgyProviderAttempt] ?: AgyProviderAttempt()
        attempt.resetBeforeRetry()
        val server = "rk_$request"
        val events = CliResponse { trySend(it) }
        val guard = currentCoroutineContext()[CliDeliveryGuard]
        suspend fun runRequest(started: () -> Unit): Pair<List<AntigravityCliHandoff.Intent>, String> {
            guard?.verify()
            val handoff = AntigravityCliHandoff(server, params.tools)
            var activeTurn = handoff
            val prepared = AntigravityCliInput.Request(messages, attempt.origins)
            val input = prepared.prepare(server, handoff.exposed, params.cliRecentOnly)
            return try {
                runtime.process(providerSetting, agent, params.sensitiveContent) { session, bridge, hooks ->
                    if (input.images > 0 && !session.agent.imagePrompts) throw CliImageException()
                    val effective = cliTools(params, params.tools.isNotEmpty() && session.agent.canHandoff(hooks()))
                    val turn = if (effective.size == params.tools.size) handoff else AntigravityCliHandoff(server, effective)
                    activeTurn = turn
                    val material = if (turn === handoff) input else
                        prepared.prepare(server, turn.exposed, params.cliRecentOnly)
                    val meta = buildJsonObject {
                        putJsonObject("antigravity") { putJsonObject("systemPrompt") { put("append", material.system) } }
                    }
                    val route = bridge.openRoute(server, ActiveTurnContext(turn.exposed, allowExecution = false))
                    try {
                        val servers = if (effective.isEmpty()) emptyList() else listOf(route.toAcpMcpServerJson())
                        val channel = open(meta, JsonArray(servers))
                        try {
                            channel.selectCliModel(id, params.cliEffort)
                            attempt.verifyChoices = {
                                runtime.verifySource(providerSetting, agent)
                                channel.verifyCliModel(id, params.cliEffort)
                            }
                            route.context = ActiveTurnContext(turn.exposed, owner = currentCoroutineContext()[Job],
                                sessionId = { channel.sessionId })
                            route.turn.intentions = turn
                            bridge.bindHooks(channel.sessionId, route)
                            check(runtime.requireCurrent(providerSetting) == agent) { "本机 CLI 登录配置已变更" }
                            guard?.verify()
                            started()
                            currentCoroutineContext()[UsageAccountSlot]?.cliUsage = received
                            attempt.prepared(material)
                            if (!params.sensitiveContent && (attempt.conversationId != null || attempt.allowGlobalArchive)) {
                                attempt.source = AgyPromptSource(
                                    task, File(task, "profile/antigravity-cli"), task, fresh = true, cursor = null,
                                    conversationId = attempt.conversationId,
                                    allowGlobalArchive = attempt.allowGlobalArchive,
                                    transientChannel = transientChannel(request, channel),
                                ).takeIf { attempt.archiveAuthorized }
                            }
                            val result = channel.providerPrompt(material.blocks, attempt = attempt, request = request, onUpdate = {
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
                            events.checkEnd(result, calls.isNotEmpty(), attempt.answerHash)
                            calls to result.stopReason
                        } finally {
                            if (attempt.attempted) {
                                attempt.dispatch?.recordProviderInput(attempt.input)
                                attempt.dispatch?.recordNotices(attempt.cliNotices)
                            }
                            attempt.verifyChoices = null
                            attempt.source = null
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
                if (error is CliHandoffException || activeTurn.hasCalls) {
                    val failure = error as? CliHandoffException ?: CliHandoffException("ACP interrupted")
                    Log.w("AntigravityCliProvider", failure.diagnostic)
                    throw failure
                }
                if (error is CliSourceException || error is CliToolsUnavailableException || error is CliImageException) throw error
                if (error is IOException) throw error
                if (error is IllegalStateException && !error.message.isNullOrBlank()) throw CliSourceException(error.message!!)
                if (error is AcpException) {
                    if (error.code == AcpException.AUTH_REQUIRED) throw CliSourceException("请登录 Antigravity CLI")
                    val detail = error.message?.trim().orEmpty()
                    throw CliSourceException(detail.ifEmpty { "本机 CLI 请求未完成，请检查登录、型号和档位" })
                }
                throw CliSourceException(error.message?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "本机 CLI 请求未完成，请检查登录、型号和档位")
            }
        }
        try {
            val batch = attempt.queueOwner.withProviderQueue { resume ->
                runtime.queue.run(params.sessionId, params.cliBackground) { started ->
                    resume()
                    runRequest(started)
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
        } catch (failure: Throwable) {
            val lateDelivery = attempt.delivery
            if (attempt.attempted && attempt.work != null && lateDelivery != null) {
                withContext(NonCancellable) { runCatching { attempt.work.supplementAgyEvidence(lateDelivery) } }
            }
            throw failure
        }
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
}

class CliOutputTruncatedException(message: String = "本段输出已截断") : CliSourceException(message)

internal class CliResponse(private val emit: (StreamChunk) -> Unit) {
    private var part = 0
    private var reasoning: Boolean? = null
    private var visible = false
    private var emittedAny = false
    private var emittedMessageText = false
    private var currentMessageId: String? = null
    private var pendingRetryNewlines = 0
    private val body = StringBuilder()
    private val pendingPrefix = StringBuilder()
    private var prose = false
    private var executorError = false

    fun update(update: JsonObject) {
        val thought = when (update.str("sessionUpdate")) {
            "agent_message_chunk" -> false
            "agent_thought_chunk" -> true
            else -> return
        }
        val rawText = update.obj("content")?.str("text") ?: return
        val messageId = update.str("messageId")
        if (messageId != null && currentMessageId != null && messageId != currentMessageId) {
            closePart()
            if (emittedAny) emit(StreamChunk.Reset)
            pendingRetryNewlines = if (emittedMessageText) 2 else 0
            visible = false
            emittedAny = false
            emittedMessageText = false
            prose = false
            executorError = false
            body.clear()
            pendingPrefix.clear()
        }
        if (messageId != null) currentMessageId = messageId

        if (thought) {
            emitChunk(thought = true, text = rawText)
            return
        }

        val text = stripRetrySeparator(rawText)
        if (text.isEmpty()) return

        if (prose) {
            emitChunk(thought = false, text = text)
            return
        }
        if (executorError) {
            appendBounded(body, text)
            return
        }

        appendBounded(body, text)
        pendingPrefix.append(text)
        val trimmed = body.toString().trimStart()
        when {
            trimmed.hasAgyExecutorError() -> {
                executorError = true
                pendingPrefix.clear()
            }
            trimmed.isNotEmpty() && !couldBeBareExecutorError(trimmed) || body.length >= MAX_ERROR_BUFFER -> {
                prose = true
                val flushed = pendingPrefix.toString()
                pendingPrefix.clear()
                body.clear()
                emitChunk(thought = false, text = flushed)
            }
        }
    }

    private fun stripRetrySeparator(raw: String): String {
        if (pendingRetryNewlines <= 0) return raw
        var index = 0
        while (index < raw.length && pendingRetryNewlines > 0 && raw[index] == '\n') {
            index++
            pendingRetryNewlines--
        }
        if (index < raw.length) pendingRetryNewlines = 0
        return if (index == 0) raw else raw.substring(index)
    }

    private fun appendBounded(target: StringBuilder, text: String) {
        val room = MAX_ERROR_BUFFER - target.length
        if (room > 0) target.append(text, 0, minOf(text.length, room))
    }

    private fun emitChunk(thought: Boolean, text: String) {
        if (!thought) {
            visible = visible || text.hasVisibleAgyText()
            emittedMessageText = true
        }
        emittedAny = true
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
        reasoning = null
    }

    fun checkEnd(result: AcpPromptResult, tools: Boolean, answerHash: String? = null) {
        if (executorError) {
            val errorText = body.toString()
            val verifiedQuote = answerHash != null && CliPrompts.hash(errorText) == answerHash
            if (verifiedQuote) {
                emitChunk(thought = false, text = errorText)
            } else if (errorText.isAgyInputBudgetError()) {
                closePart()
                throw CliSourceException("本次内容无法放入模型的上下文，未收到答复。请精简前文或减少本次材料后再试。")
            } else if (!tools) {
                closePart()
                if (errorText.isAgyOutputLimitError()) throw CliOutputTruncatedException()
                throw CliSourceException("本机 CLI 未返回完整答复")
            }
        } else if (pendingPrefix.isNotEmpty()) {
            val flushed = pendingPrefix.toString()
            pendingPrefix.clear()
            emitChunk(thought = false, text = flushed)
        }
        closePart()
        if (!result.hasExplicitStopReason || result.stopReason !in setOf("end_turn", "max_tokens") ||
            !visible && !tools
        ) throw CliSourceException("本机 CLI 未返回完整答复")
    }

    private companion object {
        const val MAX_ERROR_BUFFER = 4096
        const val AGY_CONSTRUCTION_ERROR = "⚠ failed to construct executor:"
        val MARKERS = listOf(AGY_EXECUTOR_ERROR, AGY_CONSTRUCTION_ERROR)

        fun couldBeBareExecutorError(trimmedStart: String): Boolean =
            MARKERS.any { marker -> trimmedStart.startsWith(marker) || marker.startsWith(trimmedStart) }
    }
}
