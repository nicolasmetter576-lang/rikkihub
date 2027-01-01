package me.rerere.rikkihub.data.ai.zaizao

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.ai.CliLongText
import me.rerere.rikkihub.data.ai.CliTruncated
import me.rerere.rikkihub.data.ai.LongTextProgress
import me.rerere.rikkihub.data.ai.LongTextTask
import me.rerere.rikkihub.data.ai.longTextKey
import me.rerere.rikkihub.data.datastore.chatEffort
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.wrapOrSelf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AgyDraftSlice
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentChatModel
import me.rerere.rikkihub.service.backgroundTextGenerationParams

/**
 * 一稿生成到目前为止的样子：思考内容、拆出的 plan 与 result、模型的完整回复（下一轮作为历史回传）。
 * [done] 为 true 的是最后一次，此时 [result] 一定非空。
 */
data class ZaizaoProgress(
    val reasoning: String,
    val plan: String,
    val result: String,
    val output: String,
    val done: Boolean = false,
)

/**
 * 调模型生成一稿。模型：再造设置里指定了且仍存在就用它，否则当前助手的对话模型（助手没指定就用全局对话模型）。
 * 不带助手系统提示词和任何工具；推理等级、温度、Top P、最大输出取再造设置。内容有变化就发一次 [ZaizaoProgress]。
 */
class ZaizaoHandler(
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder? = null,
) {
    fun generate(settings: Settings, prepared: ZaizaoPrepared, task: LongTextTask = LongTextTask()): Flow<ZaizaoProgress> = flow {
        val config = settings.zaizao
        val model = resolveModel(settings) ?: throw ZaizaoException(ZaizaoException.Reason.NO_MODEL)
        val provider = model.findProvider(settings.providers) ?: throw ZaizaoException(ZaizaoException.Reason.NO_MODEL)
        if (provider is ProviderSetting.AntigravityCli && prepared.request != null) {
            val params = params(model, config).copy(cliEffort = if (config.modelId == model.id) config.cliEffort else settings.chatEffort())
            val cli = CliLongText.create(providerManager, usageRecorder, UsageTag(UsageSource.ZAIZAO), provider, params, task, 600_000,
                allowGlobalArchive = true)
            val request = prepared.request
            val base = request.history.lastOrNull()?.let {
                if ("<result>" in it.output) checkedDraft(it.output).result else Zaizao.parse(it.output, true).result
            } ?: prepared.original
            check(base.isNotBlank()) { "底稿不完整" }
            val rewrite = request.round.type == ZaizaoType.REWRITE
            val single = CliLongText.fits(prepared.messages, base)
            if (single && task.resumeFromTaskId == null) {
                val state = LongTextProgress(task.taskId, "改写", 1, 1, "")
                task.onProgress(state)
                try {
                    val slice = if (request.history.isEmpty()) {
                        prepared.messages.firstOrNull()?.takeIf { prepared.original.isNotEmpty() }?.let { firstMsg ->
                            AgyDraftSlice(
                                firstMsg.id,
                                ZaizaoPrompts.selectionOffset(request.fileName, request.source.substring(0, prepared.start)),
                                prepared.original,
                            )
                        }
                    } else {
                        prepared.messages.getOrNull(prepared.messages.lastIndex - 1)?.let { draftMsg ->
                            val rawOutput = draftMsg.toRawText()
                            val tag = "<result>"
                            val tagIdx = rawOutput.indexOf(tag)
                            val start = if (tagIdx >= 0 && rawOutput.regionMatches(tagIdx + tag.length, base, 0, base.length)) {
                                tagIdx + tag.length
                            } else {
                                rawOutput.indexOf(base)
                            }
                            if (start >= 0) AgyDraftSlice(draftMsg.id, start, base) else null
                        }
                    }
                    val raw = cli.ask(prepared.messages, draftSlice = slice) { output ->
                        val part = Zaizao.parse(output, false)
                        task.onProgress(state.copy(preview = part.result))
                        emit(ZaizaoProgress("", part.plan, part.result, ""))
                    }
                    val output = checkedDraft(raw)
                    task.onProgress(state.copy(completedText = output.result, inputDelivery = cli.lastInputDelivery))
                    emit(ZaizaoProgress("", output.plan, output.result, raw, true))
                    return@flow
                } catch (_: CliTruncated) {
                    // Retry with the segment protocol and its smaller output budget.
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    task.onProgress(state.copy(failedSegment = 1, reason = e.message, inputDelivery = cli.lastInputDelivery))
                    throw e
                }
            }
            val context = Zaizao.context(request.source, prepared.start until prepared.end, request.includeAfter)
            val (before, after) = cli.background(context.before, context.selection, context.after, request.includeAfter)
            suspend fun reference(text: String): String {
                if (text.length <= 3000) return text
                val (facts, _) = cli.background(text, "", "", false)
                return facts
            }
            val history = request.history.joinToString("\n") { it.round.requirement }
            val requirements = if (history.length <= 8000) history else cli.run(
                history, longTextKey(history), "整理底稿", restore = false,
                prompt = { part, _ -> listOf(UIMessage.system("按时间顺序归纳此前各轮的写作要求，保留仍适用的约束。"),
                    UIMessage.user(part.input)) },
                decode = { _, raw -> raw.trim() + "\n" },
                originalSlice = { part, messages ->
                    if (part.original.isNotEmpty()) AgyDraftSlice(messages.last().id, part.prefix.length, part.original) else null
                },
            )
            val avoid = request.avoid.takeLast(Zaizao.MAX_AVOID).map { prior ->
                if (prior.length <= 1200) prior else {
                    val draft = Zaizao.parse(prior, true)
                    listOf(draft.plan.take(400), draft.result.take(400), draft.result.takeLast(400)).joinToString("\n")
                }
            }
            val instruction = request.round.requirement
            val signature = longTextKey(prepared.start, prepared.end, prepared.messages.map { it.toRawText() })
            val outline = if (request.round.type == ZaizaoType.MODIFY) "" else cli.plan(signature) {
                val goal = if (rewrite) "统筹整稿事件和呈现方式" else "安排增量插入位置，明确插入前后原句"
                val material = reference(base)
                val userMsg = UIMessage.user("$before\n$material\n$after\n$requirements\n$instruction\n避开：$avoid")
                val slice = if (material.isNotEmpty()) AgyDraftSlice(userMsg.id, before.length + 1, material) else null
                val planned = cli.ask(listOf(UIMessage.system("$goal。只给出简短计划，不写正文。"), userMsg), draftSlice = slice)
                    .trim().removeSurrounding("<plan>", "</plan>")
                cli.lastInputDelivery?.let { delivery ->
                    task.onProgress(LongTextProgress(task.taskId, "构思", 1, 1, "", inputDelivery = delivery))
                }
                planned
            }
            val plan = outline.takeIf { rewrite }.orEmpty()
            val text = cli.run(base, signature, "改写", forceSplit = single, prompt = { part, done ->
                val section = ZaizaoContext(before, part.input, after, request.includeAfter)
                val prompt = ZaizaoPrompts.first(config, request.fileName, section, prepared.format, request.round, avoid)
                listOf(UIMessage.system("前轮要求：$requirements\n全稿计划：$outline\n已改末尾：${done.takeLast(400)}"),
                    UIMessage.user("$prompt\n仅处理第 ${part.number} 段，按既定计划只返回一个完整 <result>正文</result>，不再输出计划。"))
            }, decode = { _, raw -> checkedDraft(raw).result },
                display = { Zaizao.parse(it, false).result }, preview = { emit(ZaizaoProgress("", plan, it, "")) },
                originalSlice = { part, messages ->
                    if (part.original.isNotEmpty()) {
                        AgyDraftSlice(
                            messages.last().id,
                            ZaizaoPrompts.selectionOffset(request.fileName, before) + part.prefix.length,
                            part.original,
                        )
                    } else null
                })
            val output = (if (rewrite) "<plan>$plan</plan>\n" else "") + "<result>$text</result>"
            emit(ZaizaoProgress("", plan, text, output, true))
            return@flow
        }
        val handler = usageRecorder.wrapOrSelf(providerManager.getProviderByType(provider), UsageTag(UsageSource.ZAIZAO))
        var messages = prepared.messages
        val chunks = StreamChunkHandler(model)
        var last: ZaizaoProgress? = null
        var dirty = false
        var hasSnapped = false
        var lastSnapshotNanos = 0L

        suspend fun emitPreview() {
            messages = chunks.snapshot()
            dirty = false
            hasSnapped = true
            lastSnapshotNanos = System.nanoTime()
            val progress = progressOf(messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }, finished = false)
            if (progress != last) {
                last = progress
                emit(progress)
            }
        }

        handler.streamText(
            providerSetting = provider,
            messages = messages,
            params = params(model, config).copy(cliEffort = if (config.modelId == model.id) config.cliEffort else settings.chatEffort()),
        ).collect { chunk ->
            chunks.ingest(messages, chunk)
            dirty = true
            val isVisibleDelta = (chunk is StreamChunk.TextDelta && chunk.text.isNotEmpty()) ||
                (chunk is StreamChunk.ReasoningDelta && chunk.text.isNotEmpty())
            val now = System.nanoTime()
            if (
                (!hasSnapped && isVisibleDelta) ||
                (hasSnapped && now - lastSnapshotNanos >= STREAM_PREVIEW_THROTTLE_NANOS)
            ) {
                emitPreview()
            }
        }
        if (dirty) {
            emitPreview()
        }
        val final = progressOf(messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }, finished = true)
        if (final.result.isEmpty()) throw ZaizaoException(ZaizaoException.Reason.EMPTY_RESULT)
        emit(final.copy(done = true))
    }.flowOn(Dispatchers.IO)

    private fun checkedDraft(raw: String): ZaizaoOutput {
        val tagged = "<result>" in raw
        if (tagged && "</result>" !in raw) throw CliTruncated()
        val draft = Zaizao.parse(raw, true)
        // 标签内的正文原样取用，整段代码的围栏属于原稿。
        val result = if (tagged) raw.substringAfter("<result>").substringBefore("</result>") else draft.result
        check(result.isNotBlank()) { "再造回复没有正文" }
        return draft.copy(result = result)
    }

    private fun progressOf(message: UIMessage?, finished: Boolean): ZaizaoProgress {
        val output = message?.toText().orEmpty()
        val reasoning = message?.parts?.filterIsInstance<UIMessagePart.Reasoning>()?.joinToString("\n") { it.reasoning }.orEmpty()
        val parsed = Zaizao.parse(output, finished)
        return ZaizaoProgress(reasoning.trim(), parsed.plan, parsed.result, output)
    }

    companion object {
        private const val STREAM_PREVIEW_THROTTLE_NANOS = 40_000_000L

        /** 指定的模型（被删了就退回）→ 当前助手的模型 → 全局对话模型。 */
        fun resolveModel(settings: Settings): Model? =
            settings.zaizao.modelId?.let { settings.findModelById(it) } ?: settings.getCurrentChatModel()

        fun params(model: Model, config: ZaizaoConfig): TextGenerationParams =
            backgroundTextGenerationParams(model, reasoningLevel = config.reasoningLevel).copy(
                temperature = config.effectiveTemperature,
                topP = config.effectiveTopP,
                maxTokens = config.effectiveMaxTokens,
            )
    }
}
