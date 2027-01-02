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
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageAccumulator
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.stream.StreamAttemptCollector
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageAccountSlot
import me.rerere.rikkihub.data.ai.channelFlowDeliveringFailure
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.withProviderQueue
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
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
    @Volatile private var prepared = false
    @Volatile var origins: AntigravityCliInput.Origins? = null
    @Volatile var requestId: String? = null
        private set
    @Volatile var pending: StreamAttemptCollector.Pending? = null
    @Volatile var finalUsage: TokenUsage? = null
    @Volatile var finalUsageComplete: Boolean = false
    @Volatile var requireEvidence = requestedEvidence
        private set
    @Volatile var attempted = false
        private set
    @Volatile var input: List<UIMessage.CliInput> = emptyList()
    @Volatile var cliNotices: List<UIMessage.CliNotice> = emptyList()
    @Volatile var verifyChoices: (() -> Unit)? = null
    @Volatile var source: AgyPromptSource? = null
    @Volatile var material: List<AgyPromptInput.Part> = emptyList()
    @Volatile var proof: AgyProof = AgyProof()
    @Volatile var tailProvider: (() -> AgyTail)? = null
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
        proof = AgyProof()
        tailProvider = null
        delivery = null
        historyOnlyClipped = false
        finalUsage = null
        finalUsageComplete = false
    }

    @Synchronized
    fun prepareRequest(id: String, pending: StreamAttemptCollector.Pending? = null) {
        resetBeforeRetry()
        requestId = id
        this.pending = pending
        prepared = true
    }

    @Synchronized
    fun beginRequest(): String {
        check(!attempted) { "本次请求已经开始发送，请核对原操作。" }
        if (prepared) {
            prepared = false
            return checkNotNull(requestId)
        }
        resetBeforeRetry()
        val id = Uuid.random().toHexString()
        requestId = id
        pending = null
        return id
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
    ): Flow<StreamChunk> = channelFlowDeliveringFailure<StreamChunk> {
        val model = params.model
        val id = model.modelId
        require(providerSetting.id == AntigravityCli.ID && providerSetting.models.any { it.id == model.id && it.modelId == id })
        if (providerSetting.hostId == null) throw CliSourceException("请绑定本机 CLI 环境")
        val agent = runtime.requireCurrent(providerSetting)
        val received = UsageAccumulator()
        val attempt = currentCoroutineContext()[AgyProviderAttempt] ?: AgyProviderAttempt()
        val request = attempt.beginRequest()
        val server = "rk_$request"
        val firstSendFailure = AtomicReference<Throwable?>(null)
        fun emitTracked(chunk: StreamChunk) {
            attempt.pending?.offered(chunk)
            val sent = trySend(chunk)
            if (sent.isFailure) {
                val failure = sent.exceptionOrNull()
                    ?: IllegalStateException("Stream channel rejected ${chunk::class.simpleName}")
                firstSendFailure.compareAndSet(null, failure)
            }
        }
        val events = CliResponse(::emitTracked)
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
                    val available = hooks()
                    val effective = cliTools(params, params.tools.isNotEmpty() && session.agent.canHandoff(available))
                    val turn = if (effective.size == params.tools.size) handoff else AntigravityCliHandoff(server, effective)
                    turn.expectStop("Stop" in available)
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
                        var completedEnd = false
                        try {
                            attempt.tailProvider = events::currentTail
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
                                raw.cliUsage()?.let { usage ->
                                    received.update(usage)
                                    events.emitUsage(usage)
                                }
                            }) { permission ->
                                val own = turn.owns(permission.toolCall)
                                permission.options.firstOrNull { it.kind == if (own) "allow_once" else "reject_once" }
                                    ?.let { AcpPermissionOutcome.Selected(it.optionId) } ?: AcpPermissionOutcome.Cancelled
                            }
                            currentCoroutineContext().ensureActive()
                            firstSendFailure.get()?.let { throw it }
                            val calls = turn.finish(result)
                            val end = events.checkEnd(
                                result,
                                calls.isNotEmpty(),
                                answerHash = attempt.proof.modelHash,
                                stop = turn.stopOutcome,
                                terminal = attempt.proof.terminal,
                            )
                            completedEnd = true
                            val work = attempt.work
                            if (work != null && work.deliveryParts.isNotEmpty() &&
                                (attempt.delivery != null || work.receivingParts) &&
                                end.kind != AcpPromptResult.AgyEnd.Kind.COMPLETE
                            ) {
                                throw CliSourceException("本段资料未确认送达，原稿已保留。")
                            }
                            currentCoroutineContext().ensureActive()
                            firstSendFailure.get()?.let { throw it }
                            val finishReason = when (end.kind) {
                                AcpPromptResult.AgyEnd.Kind.MAX_TOKENS -> "max_tokens"
                                AcpPromptResult.AgyEnd.Kind.STEP_LIMIT -> "max_turn_requests"
                                AcpPromptResult.AgyEnd.Kind.COMPLETE -> "end_turn"
                                else -> throw CliSourceException("本机 CLI 未返回完整答复")
                            }
                            calls to finishReason
                        } finally {
                            if (!completedEnd) {
                                events.abortAndFlushPending(attempt.proof.modelHash)
                            }
                            events.close()
                            if (attempt.attempted) {
                                attempt.finalUsage = received.snapshot
                                attempt.finalUsageComplete = received.hasCompleteUsage
                                attempt.dispatch?.recordProviderInput(attempt.input)
                                attempt.dispatch?.recordNotices(attempt.cliNotices)
                            }
                            attempt.tailProvider = null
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
                if (error is CliInputTooLargeException ||
                    error is CliContentSafetyException ||
                    error is CliOutputTruncatedException ||
                    error is CliContextBudgetException ||
                    error is CliStepLimitException
                ) throw error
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
class CliContentSafetyException(message: String = "回复受到内容安全限制") : CliSourceException(message)
class CliContextBudgetException(message: String = "本次内容无法放入模型的上下文，未收到答复。请精简前文或减少本次材料后再试。") : CliSourceException(message)
class CliStepLimitException(message: String = "已达到本轮步骤上限") : CliSourceException(message)

internal class CliResponse(private val emit: (StreamChunk) -> Unit) {
    private data class HeldThought(
        val strippedOffset: Int,
        val pendingOffset: Int,
        val text: String,
    )

    private class Segment(var messageId: String?, retry: Boolean) {
        val head = AgyTextHead()
        var started = false
        var visible = false
        var emittedText = false
        var receivedMessagePayload = false
        var separatorLeft = if (retry) 2 else 0
        val stripped = StringBuilder()
        val heldThoughts = ArrayList<HeldThought>()
        var pendingVisible = false
        var trailingHighSurrogate = '\u0000'

        fun observeVisible(text: String) {
            if (pendingVisible || text.isEmpty()) return
            var start = 0
            if (trailingHighSurrogate != '\u0000') {
                val lead = trailingHighSurrogate
                trailingHighSurrogate = '\u0000'
                if (Character.isLowSurrogate(text[0])) {
                    if (Character.toCodePoint(lead, text[0]).isVisibleAgyCodePoint()) {
                        pendingVisible = true
                        return
                    }
                    start = 1
                }
            }
            if (start < text.length) {
                if (text.hasVisibleAgyText(start)) {
                    pendingVisible = true
                    return
                }
                val last = text[text.lastIndex]
                if (Character.isHighSurrogate(last)) {
                    trailingHighSurrogate = last
                }
            }
        }
    }

    private data class CommittedCandidate(
        val tail: AgyTail,
        val heldThoughts: List<HeldThought>,
        val needsResetBeforeCandidate: Boolean,
    )

    private val lock = Any()
    private var closed = false
    private var part = 0
    private var reasoning: Boolean? = null
    private var needsReset = false
    private var prevEmittedText = false
    private var segment = Segment(messageId = null, retry = false)
    private var lastCommittedCandidate: CommittedCandidate? = null
    private var activeVersionVisible = false

    fun update(update: JsonObject) = synchronized(lock) {
        if (closed) return
        val thought = when (update.str("sessionUpdate")) {
            "agent_message_chunk" -> false
            "agent_thought_chunk" -> true
            else -> return
        }
        val content = update.obj("content") ?: return
        val rawText = content.takeIf { it.str("type") == "text" }?.str("text") ?: return
        val messageId = update.str("messageId")?.takeIf { it.isNotEmpty() }
        if (messageId != null) {
            val currentId = segment.messageId
            if (currentId == null) {
                segment.messageId = messageId
            } else if (messageId != currentId) {
                val switchingCandidate = currentSegmentTailLocked()
                val switchingThoughts = if (switchingCandidate.candidate != null && segment.heldThoughts.isNotEmpty()) {
                    ArrayList(segment.heldThoughts)
                } else {
                    emptyList()
                }
                val needsResetBeforeCandidate = needsReset
                finishSegment()
                if (switchingCandidate.candidate != null) {
                    lastCommittedCandidate = CommittedCandidate(
                        tail = switchingCandidate,
                        heldThoughts = switchingThoughts,
                        needsResetBeforeCandidate = needsResetBeforeCandidate,
                    )
                } else if (segment.visible) {
                    lastCommittedCandidate = null
                }
                closePart()
                needsReset = needsReset || segment.started
                prevEmittedText = prevEmittedText || segment.emittedText
                segment = Segment(messageId = messageId, retry = prevEmittedText)
            }
        }

        if (thought) {
            if (rawText.isEmpty()) return
            if (!needsReset && segment.stripped.isEmpty() && segment.head.pending.isEmpty()) {
                emitChunk(thought = true, text = rawText)
            } else {
                segment.heldThoughts.add(
                    HeldThought(
                        strippedOffset = segment.stripped.length,
                        pendingOffset = segment.head.pending.length,
                        text = rawText,
                    ),
                )
            }
            return
        }

        val text = stripRetrySeparator(rawText)
        if (text.isEmpty()) return
        segment.receivedMessagePayload = true

        if (segment.emittedText) {
            emitChunk(thought = false, text = text)
            return
        }

        segment.head.accept(text)
        segment.observeVisible(text)
        if (segment.head.state == AgyTextHead.State.PROSE && segment.pendingVisible) {
            flushPending()
        }
    }

    fun emitUsage(usage: UsageUpdate) = synchronized(lock) {
        if (closed) return
        emit(StreamChunk.Usage(usage))
    }

    private fun currentSegmentTailLocked(): AgyTail =
        if (segment.head.state == AgyTextHead.State.CANDIDATE && segment.head.pending.isNotEmpty()) {
            AgyTail(segment.head.pending.toString(), segment.stripped.toString())
        } else {
            AgyTail(candidate = null)
        }

    private fun currentTailLocked(): AgyTail {
        val current = currentSegmentTailLocked()
        if (current.candidate != null) return current
        if (segment.visible || (segment.head.state != AgyTextHead.State.CANDIDATE && segment.pendingVisible)) {
            return AgyTail(candidate = null)
        }
        return lastCommittedCandidate?.tail ?: AgyTail(candidate = null)
    }

    fun currentTail(): AgyTail = synchronized(lock) {
        currentTailLocked()
    }

    fun close() = synchronized(lock) {
        closed = true
    }

    fun abortAndFlushPending(answerHash: String? = null): Unit = synchronized(lock) {
        if (closed) return
        closed = true
        val verifiedQuote = currentTailLocked().matches(answerHash)
        consumeCandidateOrPendingLocked(verifiedQuote = verifiedQuote, answerHash = answerHash)
        closePart()
    }

    private fun stripRetrySeparator(raw: String): String {
        if (segment.separatorLeft <= 0 || raw.isEmpty()) return raw
        var index = 0
        while (index < raw.length && segment.separatorLeft > 0 && raw[index] == '\n') {
            index++
            segment.separatorLeft--
        }
        if (index > 0) segment.stripped.append(raw, 0, index)
        if (index < raw.length) segment.separatorLeft = 0
        return if (index == 0) raw else raw.substring(index)
    }

    private fun beginSegment() {
        if (needsReset) {
            closePart()
            emit(StreamChunk.Reset)
            activeVersionVisible = false
            needsReset = false
        }
        segment.started = true
    }

    private fun flushPending() {
        val text = segment.head.pending.toString()
        val thoughts = if (segment.heldThoughts.isEmpty()) emptyList() else ArrayList(segment.heldThoughts)
        segment.head.pending.clear()
        segment.heldThoughts.clear()
        segment.stripped.clear()
        segment.trailingHighSurrogate = '\u0000'
        segment.pendingVisible = false
        if (text.isEmpty()) return
        beginSegment()
        emitInterleaved(text, thoughts, restoreStripped = false)
        segment.visible = true
        activeVersionVisible = true
        lastCommittedCandidate = null
    }

    private fun finishSegment() {
        if (segment.head.state != AgyTextHead.State.CANDIDATE && segment.pendingVisible) {
            flushPending()
        } else {
            segment.head.pending.clear()
            segment.heldThoughts.clear()
            segment.stripped.clear()
            segment.trailingHighSurrogate = '\u0000'
            segment.pendingVisible = false
        }
    }

    private fun consumeCandidateOrPendingLocked(verifiedQuote: Boolean, answerHash: String?) {
        val isCandidate = segment.head.state == AgyTextHead.State.CANDIDATE && segment.head.pending.isNotEmpty()
        if (isCandidate) {
            lastCommittedCandidate = null
            val candidate = segment.head.pending.toString()
            val stripped = segment.stripped.toString()
            val thoughts = if (segment.heldThoughts.isEmpty()) emptyList() else ArrayList(segment.heldThoughts)
            segment.head.pending.clear()
            segment.heldThoughts.clear()
            segment.stripped.clear()
            segment.trailingHighSurrogate = '\u0000'
            segment.pendingVisible = false
            if (verifiedQuote) {
                val matchesPayload = answerHash != null && CliPrompts.hash(candidate) == answerHash
                val restoreStripped = !matchesPayload
                val releaseText = if (restoreStripped) stripped + candidate else candidate
                beginSegment()
                emitInterleaved(releaseText, thoughts, restoreStripped = restoreStripped)
                segment.visible = true
                activeVersionVisible = true
            }
        } else if (segment.head.state != AgyTextHead.State.CANDIDATE && segment.pendingVisible) {
            lastCommittedCandidate = null
            finishSegment()
        } else {
            val committed = lastCommittedCandidate
            lastCommittedCandidate = null
            finishSegment()
            if (committed != null && verifiedQuote) {
                val candidateText = committed.tail.candidate!!
                val matchesPayload = answerHash != null && CliPrompts.hash(candidateText) == answerHash
                val restoreStripped = !matchesPayload
                val releaseText = if (restoreStripped) committed.tail.stripped + candidateText else candidateText
                if (committed.needsResetBeforeCandidate) {
                    closePart()
                    emit(StreamChunk.Reset)
                    activeVersionVisible = false
                }
                needsReset = false
                prevEmittedText = true
                emitInterleaved(releaseText, committed.heldThoughts, restoreStripped = restoreStripped)
                segment.visible = true
                activeVersionVisible = true
            }
        }
    }

    private fun emitInterleaved(text: String, thoughts: List<HeldThought>, restoreStripped: Boolean) {
        var cursor = 0
        for (held in thoughts) {
            val rawOffset = if (restoreStripped) held.strippedOffset + held.pendingOffset else held.pendingOffset
            var offset = rawOffset.coerceIn(cursor, text.length)
            if (offset in 1 until text.length &&
                Character.isHighSurrogate(text[offset - 1]) &&
                Character.isLowSurrogate(text[offset])
            ) {
                offset++
            }
            if (offset > cursor) {
                emitChunk(thought = false, text = text.substring(cursor, offset))
                cursor = offset
            }
            if (held.text.isNotEmpty()) {
                emitChunk(thought = true, text = held.text)
            }
        }
        if (cursor < text.length) {
            emitChunk(thought = false, text = text.substring(cursor))
        }
    }

    private fun emitChunk(thought: Boolean, text: String) {
        if (!thought) {
            val becameVisible = text.hasVisibleAgyText()
            segment.visible = segment.visible || becameVisible
            if (becameVisible) {
                activeVersionVisible = true
                lastCommittedCandidate = null
            }
            segment.emittedText = true
        }
        segment.started = true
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

    fun checkEnd(
        result: AcpPromptResult,
        tools: Boolean,
        answerHash: String? = null,
        stop: AgyStop? = null,
        terminal: AgyCause? = null,
    ): AcpPromptResult.AgyEnd = synchronized(lock) {
        val tail = currentTailLocked()
        val end = decideAgyEnd(
            result = result,
            tail = tail,
            stop = stop,
            proof = AgyProof(modelHash = answerHash, terminal = terminal),
            handedOff = tools,
        )

        consumeCandidateOrPendingLocked(verifiedQuote = end.verifiedQuote, answerHash = answerHash)
        lastCommittedCandidate = null

        if (end.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE && tools && needsReset) {
            beginSegment()
        }
        closePart()
        val hasVisible = if (segment.receivedMessagePayload) segment.visible else activeVersionVisible

        when (end.kind) {
            AcpPromptResult.AgyEnd.Kind.COMPLETE -> {
                if (!hasVisible && !tools) throw CliSourceException("本机 CLI 未返回完整答复")
                end
            }
            AcpPromptResult.AgyEnd.Kind.MAX_TOKENS -> {
                if (!hasVisible) throw CliOutputTruncatedException()
                end
            }
            AcpPromptResult.AgyEnd.Kind.OUTPUT_LIMIT -> throw CliOutputTruncatedException()
            AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER -> throw CliContentSafetyException()
            AcpPromptResult.AgyEnd.Kind.INPUT_BUDGET -> throw CliContextBudgetException()
            AcpPromptResult.AgyEnd.Kind.STEP_LIMIT -> {
                if (!hasVisible) throw CliStepLimitException()
                end
            }
            AcpPromptResult.AgyEnd.Kind.INTERNAL_ERROR,
            AcpPromptResult.AgyEnd.Kind.INCOMPLETE,
            AcpPromptResult.AgyEnd.Kind.CANCELLED -> throw CliSourceException("本机 CLI 未返回完整答复")
        }
    }
}
