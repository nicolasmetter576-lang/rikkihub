package me.rerere.rikkihub.data.ai.tuiqiao

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.ai.CliLongText
import me.rerere.rikkihub.data.ai.LongTextTask
import me.rerere.rikkihub.data.ai.LongTextProgress
import me.rerere.rikkihub.data.ai.longTextKey
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.wrapOrSelf
import kotlinx.coroutines.CancellationException
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentChatModel

/** 一次推敲请求。[start]/[end] 是 [source] 里的 UTF-16 偏移；[mode] 为 null 时自动判定。 */
data class TuiqiaoRequest(
    val fileName: String,
    val source: String,
    val start: Int,
    val end: Int,
    val mode: TuiqiaoMode? = null,
)

/**
 * 一个候选位来源：常规提示词（[role] 为 null，出 [count] 条）或一个推敲角色（出 1 条）。
 * [key] 在一次推敲内唯一：常规为 [DEFAULT_KEY]，角色为角色 id。
 */
data class TuiqiaoSlot(
    val key: String,
    val role: TuiqiaoRole?,
    val count: Int,
    val prompt: String,
    val markup: Tuiqiao.MarkupPolicy,
) {
    companion object {
        const val DEFAULT_KEY = "default"
    }
}

/** 规整后的请求：实际替换的区间（两端空白已去掉）、档位、格式档和各候选位（角色在前）。 */
data class TuiqiaoPrepared(
    val start: Int,
    val end: Int,
    val original: String,
    val mode: TuiqiaoMode,
    val format: TuiqiaoFormat,
    val slots: List<TuiqiaoSlot>,
    val fileName: String = "",
    val context: TuiqiaoContext = TuiqiaoContext("", original, ""),
    val setting: String = "",
    val modelId: Uuid? = null,
    val cliEffort: String? = null,
) {
    /** 只重跑 [key] 这一个候选位；不存在时为 null。 */
    fun only(key: String): TuiqiaoPrepared? = slots.filter { it.key == key }.takeIf { it.isNotEmpty() }?.let { copy(slots = it) }
}

class TuiqiaoException(val reason: Reason, message: String? = null) : RuntimeException(message ?: reason.name) {
    enum class Reason { EMPTY_SELECTION, SELECTION_TOO_LONG, NO_MODEL, NO_CANDIDATES, MARKUP_BROKEN }
}

object TuiqiaoPreparer {
    fun prepare(
        settings: Settings, request: TuiqiaoRequest, setting: String = "",
        modelId: Uuid? = null, cliEffort: String? = null,
    ): TuiqiaoPrepared {
        val prepared = prepareSlots(settings.tuiqiao, request, setting)
        val effective = prepared.copy(modelId = modelId, cliEffort = cliEffort)
        if (effective.original.length > Tuiqiao.MAX_SELECTION_CHARS && effective.slots.none {
                TuiqiaoHandler.resolveModel(settings, it.role, modelId)?.findProvider(settings.providers) is ProviderSetting.AntigravityCli
            }) throw TuiqiaoException(TuiqiaoException.Reason.SELECTION_TOO_LONG)
        return effective
    }

    fun prepare(config: TuiqiaoConfig, request: TuiqiaoRequest, setting: String = ""): TuiqiaoPrepared {
        val range = Tuiqiao.normalizeRange(request.source, request.start, request.end)
            ?: throw TuiqiaoException(TuiqiaoException.Reason.EMPTY_SELECTION)
        if (range.last + 1 - range.first > Tuiqiao.MAX_SELECTION_CHARS) {
            throw TuiqiaoException(TuiqiaoException.Reason.SELECTION_TOO_LONG)
        }
        return prepareSlots(config, request, setting, range)
    }

    private fun prepareSlots(
        config: TuiqiaoConfig, request: TuiqiaoRequest, setting: String,
        range: IntRange = Tuiqiao.normalizeRange(request.source, request.start, request.end)
            ?: throw TuiqiaoException(TuiqiaoException.Reason.EMPTY_SELECTION),
    ): TuiqiaoPrepared {
        val context = Tuiqiao.context(request.source, range)
        val mode = request.mode ?: Tuiqiao.classify(context.selection)
        val format = TuiqiaoFormat.of(request.fileName)
        val roles = config.rolesFor(mode)
        val defaultCount = config.effectiveCandidateCount - roles.size
        val plain = format == TuiqiaoFormat.PLAIN
        val slots = roles.map { role ->
            TuiqiaoSlot(
                key = role.id.toString(),
                role = role,
                count = 1,
                prompt = TuiqiaoPrompts.buildRole(config, role, request.fileName, context, setting, format),
                markup = if (plain) Tuiqiao.MarkupPolicy.NONE else Tuiqiao.MarkupPolicy.LENIENT,
            )
        } + listOfNotNull(
            if (defaultCount <= 0) null else TuiqiaoSlot(
                key = TuiqiaoSlot.DEFAULT_KEY,
                role = null,
                count = defaultCount,
                prompt = TuiqiaoPrompts.build(config, mode, request.fileName, context, setting, format, defaultCount),
                markup = if (plain) Tuiqiao.MarkupPolicy.NONE else Tuiqiao.MarkupPolicy.STRICT,
            )
        )
        return TuiqiaoPrepared(
            start = range.first,
            end = range.last + 1,
            original = context.selection,
            mode = mode,
            format = format,
            slots = slots,
            fileName = request.fileName,
            context = context,
            setting = setting,
        )
    }
}

/** 推敲的流式事件：某个候选位出了一条候选，或某个候选位失败（其余候选位不受影响）。 */
sealed interface TuiqiaoEvent {
    val slot: String

    data class Candidate(override val slot: String, val candidate: TuiqiaoCandidate) : TuiqiaoEvent
    data class SlotFailed(
        override val slot: String,
        val reason: TuiqiaoException.Reason?,
        val message: String?,
    ) : TuiqiaoEvent
}

/**
 * 各候选位并行调模型、流式解析。模型：角色指定了且仍存在就用它，否则当前助手的对话模型
 * （助手没指定就用全局对话模型）。只发一条 user 消息：不带助手提示词、工具、温度，推理关闭。
 * 候选逐个发出；与原文相同、重复、标记不合格的丢弃；某个候选位一条都没有时发 [TuiqiaoEvent.SlotFailed]。
 */
class TuiqiaoHandler(
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder? = null,
) {
    fun retrySlotWithModel(
        settings: Settings, prepared: TuiqiaoPrepared, slot: String, modelId: Uuid,
        cliEffort: String? = null, task: LongTextTask = LongTextTask(),
    ): Flow<TuiqiaoEvent> = events(settings, requireNotNull(prepared.only(slot)).copy(modelId = modelId, cliEffort = cliEffort), task)

    fun events(settings: Settings, prepared: TuiqiaoPrepared, task: LongTextTask = LongTextTask()): Flow<TuiqiaoEvent> = channelFlow {
        val mixed = prepared.slots.any {
            resolveModel(settings, it.role, prepared.modelId)?.findProvider(settings.providers) is ProviderSetting.AntigravityCli
        }
        for (slot in prepared.slots) {
            launch {
                try {
                    val cli = resolveModel(settings, slot.role, prepared.modelId)?.findProvider(settings.providers) is ProviderSetting.AntigravityCli
                    val generate: suspend () -> Unit = {
                        runSlot(settings, prepared, slot, task) { send(TuiqiaoEvent.Candidate(slot.key, it)) }
                    }
                    if (mixed && !cli) withTimeoutOrNull(180_000) { generate() } ?: error("推敲超时")
                    else generate()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: TuiqiaoException) {
                    send(TuiqiaoEvent.SlotFailed(slot.key, e.reason, null))
                } catch (e: Exception) {
                    send(TuiqiaoEvent.SlotFailed(slot.key, null, e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun runSlot(
        settings: Settings,
        prepared: TuiqiaoPrepared,
        slot: TuiqiaoSlot,
        task: LongTextTask,
        emit: suspend (TuiqiaoCandidate) -> Unit,
    ) {
        val model = resolveModel(settings, slot.role, prepared.modelId) ?: throw TuiqiaoException(TuiqiaoException.Reason.NO_MODEL)
        val provider = model.findProvider(settings.providers) ?: throw TuiqiaoException(TuiqiaoException.Reason.NO_MODEL)
        if (prepared.original.length > Tuiqiao.MAX_SELECTION_CHARS && provider !is ProviderSetting.AntigravityCli) {
            throw TuiqiaoException(TuiqiaoException.Reason.SELECTION_TOO_LONG)
        }
        val parser = Tuiqiao.StreamParser()
        val collector = TuiqiaoCollector(prepared.original, slot.count, settings.tuiqiao.explanation, slot.markup,
            keepTone = slot.role == null)
        val params = TextGenerationParams(model = model, cliEffort = when {
            prepared.modelId != null || prepared.cliEffort != null -> prepared.cliEffort
            slot.role?.modelId == model.id -> slot.role.cliEffort
            settings.tuiqiao.defaultModelId == model.id -> settings.tuiqiao.defaultCliEffort
            else -> settings.chatEffort()
        })
        if (provider is ProviderSetting.AntigravityCli) {
            val cli = CliLongText.create(providerManager, usageRecorder, UsageTag(UsageSource.TUIQIAO), provider, params, task, 180_000)
            val messages = listOf(UIMessage.user(slot.prompt))
            val single = CliLongText.fits(messages, prepared.original, slot.count)
            if (single && task.resumeFromTaskId == null) {
                val state = LongTextProgress(task.taskId, "改写", 1, 1, "", slot = slot.key)
                task.onProgress(state)
                try {
                    val output = cli.ask(messages) { task.onProgress(state.copy(preview = it)) }
                    val body = output.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                    val found = parser.feed(body)
                    if (body.startsWith('{') && !body.endsWith('}')) throw me.rerere.rikkihub.data.ai.CliTruncated()
                    check(found.isNotEmpty() && (body.endsWith('}') || body.endsWith(']'))) { "候选格式不完整" }
                    collector.offer(found).forEach {
                        task.onProgress(state.copy(completedText = it.text))
                        emit(it)
                    }
                    collector.failure()?.let { throw TuiqiaoException(it) }
                    return
                } catch (_: me.rerere.rikkihub.data.ai.CliTruncated) {
                    // Generate one direction per request when the combined response was truncated.
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    task.onProgress(state.copy(failedSegment = 1, reason = e.message))
                    throw e
                }
            }
            val context = prepared.context
            val (before, after) = cli.background(context.before, context.selection, context.after, true)
            val ideas = listOf("克制简洁", "重视动作细节", "突出节奏", "保留口语感", "侧重环境烘托")
            var failure: Exception? = null
            repeat(slot.count) { index ->
                val direction = slot.role?.name ?: ideas[index]
                val notes = mutableListOf<String>()
                try {
                    val text = cli.run(prepared.original, longTextKey(slot.prompt, direction), "改写", index + 1, slot.key,
                        notes = notes, forceSplit = single && slot.count == 1, prompt = { part, done ->
                            val section = TuiqiaoContext(before, part.input, after)
                            val prompt = if (slot.role != null) TuiqiaoPrompts.buildRole(settings.tuiqiao, slot.role,
                                prepared.fileName, section, prepared.setting, prepared.format)
                            else TuiqiaoPrompts.build(settings.tuiqiao, prepared.mode, prepared.fileName, section,
                                prepared.setting, prepared.format, 1)
                            listOf(UIMessage.system("候选 ${index + 1}，方向：$direction。只改写第 ${part.number} 段，返回唯一 JSON 对象。已改末尾：${done.takeLast(400)}"),
                                UIMessage.user(prompt))
                        }, decode = { _, raw ->
                            val obj = Json.parseToJsonElement(raw).jsonObject
                            if (notes.isEmpty()) {
                                notes += obj["tone"]?.jsonPrimitive?.content ?: direction
                                notes += obj["why"]?.jsonPrimitive?.content.orEmpty()
                            }
                            obj.getValue("text").jsonPrimitive.also { check(it.isString) }.content
                        })
                    collector.offer(listOf(TuiqiaoCandidate(text, notes.firstOrNull() ?: direction, notes.getOrNull(1).orEmpty()))).forEach { emit(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                }
            }
            collector.failure()?.let { throw failure ?: TuiqiaoException(it) }
            return
        }
        val handler = usageRecorder.wrapOrSelf(providerManager.getProviderByType(provider), UsageTag(UsageSource.TUIQIAO))
        var output = ""
        var messages = listOf(UIMessage.user(slot.prompt))
        val chunks = StreamChunkHandler(model)
        handler.streamText(
            providerSetting = provider,
            messages = messages,
            params = params,
        ).collect { chunk ->
            messages = chunks.handle(messages, chunk)
            output = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.toText().orEmpty()
            collector.offer(parser.feed(output)).forEach { emit(it) }
        }
        collector.offer(parser.finish(output)).forEach { emit(it) }
        collector.failure()?.let { throw TuiqiaoException(it) }
    }

    companion object {
        /** 面板覆盖仅用于本次任务，角色与推敲默认设置保持原样。 */
        fun resolveModel(settings: Settings, role: TuiqiaoRole?, modelId: Uuid? = null): Model? =
            if (modelId != null) settings.findModelById(modelId) else role?.modelId?.let { settings.findModelById(it) }
                ?: settings.tuiqiao.defaultModelId?.let { settings.findModelById(it) }
                ?: settings.getCurrentChatModel()
    }
}

/**
 * Filters parsed candidates: drops ones equal to the original, duplicates and ones whose Markdown
 * markup fails [markup], stops at [count], blanks `why` when explanations are off and `tone` for roles.
 */
class TuiqiaoCollector(
    private val original: String,
    private val count: Int,
    private val explanation: TuiqiaoExplanation,
    private val markup: Tuiqiao.MarkupPolicy = Tuiqiao.MarkupPolicy.STRICT,
    private val keepTone: Boolean = true,
) {
    private val seen = mutableSetOf<String>()
    private var markupRejected = 0

    fun offer(found: List<TuiqiaoCandidate>): List<TuiqiaoCandidate> = buildList {
        for (candidate in found) {
            if (seen.size >= count) break
            when (Tuiqiao.reject(original, candidate, seen, markup)) {
                null -> {
                    seen += Tuiqiao.squash(candidate.text)
                    add(candidate.copy(
                        why = if (explanation == TuiqiaoExplanation.OFF) "" else candidate.why,
                        tone = if (keepTone) candidate.tone else "",
                    ))
                }
                Tuiqiao.Rejection.MARKUP -> markupRejected++
                else -> Unit
            }
        }
    }

    /** Why nothing could be shown, once the output is complete; null when at least one was accepted. */
    fun failure(): TuiqiaoException.Reason? = when {
        seen.isNotEmpty() -> null
        markupRejected > 0 -> TuiqiaoException.Reason.MARKUP_BROKEN
        else -> TuiqiaoException.Reason.NO_CANDIDATES
    }
}
