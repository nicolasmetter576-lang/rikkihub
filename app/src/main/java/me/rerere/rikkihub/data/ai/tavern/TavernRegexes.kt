package me.rerere.rikkihub.data.ai.tavern

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.VisualPass
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.splitRegexLiteral
import me.rerere.tavern.core.JsRegexSyntaxException
import me.rerere.tavern.macro.MacroEnvNames
import me.rerere.tavern.regex.RegexMacroHost
import me.rerere.tavern.regex.RegexParams
import me.rerere.tavern.regex.RegexPlacement
import me.rerere.tavern.regex.RegexScript
import me.rerere.tavern.regex.SubstituteFindRegex
import me.rerere.tavern.variable.VariableScope
import me.rerere.tavern.variable.Variables
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * 正则在三个时机的入口（照上游：存储时改存储，显示时只改显示，提示词时只改发出去的文本）：
 * - 用户输入：发送时，宏求值之前（[TavernInputProcessor]）；
 * - AI 输出与推理：生成结束时（[TavernRegexOutputTransformer]）；
 * - 仅显示：渲染时，不动存储（[display]）。
 * 提示词时的「仅提示词」脚本在 [PreparedTurn.build]。
 */
class TavernRegexes(private val runtime: TavernRuntime) {

    /** 渲染消息文本：只跑 `markdownOnly` 脚本，按消息离末尾的距离（[depth]，末条为 0）过滤。 */
    suspend fun display(
        text: String,
        role: MessageRole,
        depth: Int?,
        settings: Settings,
        assistant: Assistant?,
        isReasoning: Boolean = false,
        character: ActiveCharacter? = null,
    ): String {
        val scripts = RegexScripts.of(settings, assistant, character).filter { it.markdownOnly && !it.disabled }
        if (scripts.isEmpty() || text.isEmpty()) return text
        val placement = placementFor(role, isReasoning) ?: return text
        return runtime.regexEngine.getRegexedString(
            scripts, text, placement, hostFor(settings, assistant, character),
            RegexParams(isMarkdown = true, depth = depth),
        )
    }

    /** 渲染前先问一句：有没有需要跑的显示脚本（没有就别去创建协程）。 */
    fun hasDisplayScripts(settings: Settings, assistant: Assistant?, character: ActiveCharacter? = null): Boolean =
        RegexScripts.of(settings, assistant, character).any { it.markdownOnly && !it.disabled }

    /**
     * 查找串能不能编译。带「替换前先代换」的脚本，查找串里的宏要运行时才展开，这里没法判断，返回 [RegexCheck.Skipped]。
     * 不合法时尽量带上引擎的错误信息。
     */
    suspend fun checkFindRegex(findRegex: String, substituteRegex: Int): RegexCheck {
        if (findRegex.isBlank()) return RegexCheck.Empty
        if (substituteRegex != SubstituteFindRegex.NONE) return RegexCheck.Skipped
        val factory = runtime.regexFactory
        // 写成 /模式/标志 就按字面编译：酒馆对标志不合法的写法会退回「整串当普通模式」，不报错，
        // 但对写这个的人来说几乎一定是写错了，所以这里直接报引擎的错误
        val (source, flags) = splitRegexLiteral(findRegex) ?: (findRegex to "")
        return try {
            factory.compile(source, flags)
            RegexCheck.Ok
        } catch (e: JsRegexSyntaxException) {
            RegexCheck.Invalid(e.message)
        }
    }

    /**
     * 拿一段示例文本试跑一个脚本，结果和真实使用时一致（同一个引擎、同一套宏环境）。
     * 脚本被禁用也照跑，这是给用户看效果的；深度、作用点这些过滤条件不参与。
     */
    suspend fun preview(script: RegexScript, sample: String, settings: Settings, assistant: Assistant?, character: ActiveCharacter? = null): String =
        runtime.regexEngine.runRegexScript(script.copy(disabled = false), sample, hostFor(settings, assistant, character))

    internal fun namesFor(
        settings: Settings,
        assistant: Assistant?,
        character: ActiveCharacter? = null,
    ): MacroEnvNames = MacroEnvNames.solo(
        RikkihubMacros.userName(settings),
        character?.name ?: assistant?.let(RikkihubMacros::charName) ?: "assistant",
    )

    internal fun hostFor(settings: Settings, assistant: Assistant?, character: ActiveCharacter? = null): RegexMacroHost = MacroSession(
        engine = runtime.macroEngine,
        names = namesFor(settings, assistant, character),
        variables = Variables(global = VariableScope(settings.tavern.globalVariables)),
        model = "",
        ownMacros = emptyMap(),
    ).regexHost

    internal suspend fun displayPrepared(
        text: String,
        role: MessageRole,
        depth: Int?,
        scripts: List<RegexScript>,
        names: MacroEnvNames,
        globalVars: JsonObject,
        isReasoning: Boolean = false,
    ): String {
        if (scripts.isEmpty() || text.isEmpty()) return text
        val placement = placementFor(role, isReasoning) ?: return text
        val host = MacroSession(
            engine = runtime.macroEngine,
            names = names,
            variables = Variables(global = VariableScope(globalVars)),
            model = "",
            ownMacros = emptyMap(),
        ).regexHost
        return runtime.regexEngine.getRegexedString(
            scripts,
            text,
            placement,
            host,
            RegexParams(isMarkdown = true, depth = depth),
        )
    }

    internal fun placementFor(role: MessageRole, isReasoning: Boolean): Int? = when {
        isReasoning -> RegexPlacement.REASONING
        role == MessageRole.USER -> RegexPlacement.USER_INPUT
        role == MessageRole.ASSISTANT -> RegexPlacement.AI_OUTPUT
        else -> null
    }
}

/** 正则查找串的检查结果（编辑界面标红用）。 */
sealed interface RegexCheck {
    data object Empty : RegexCheck
    data object Ok : RegexCheck

    /** 查找串带宏（先代换），要到运行时才知道最终的模式。 */
    data object Skipped : RegexCheck
    data class Invalid(val message: String?) : RegexCheck
}

/**
 * 生成结束时作用在 AI 输出（和推理）上的正则：改存储。取代旧的助手正则输出转换器。
 * 流式过程中每个 chunk 也会走 `visualTransform` 让界面看到处理后的样子；`markdownOnly`、`promptOnly` 的脚本不在这里跑。
 */
class TavernRegexOutputTransformer(private val runtime: TavernRuntime) : OutputMessageTransformer {
    private val regexes = TavernRegexes(runtime)

    internal var timeSource: TimeSource = TimeSource.Monotonic

    private data class PreviewCacheKey(
        val scripts: List<RegexScript>,
        val hostSignature: Int,
        val placement: Int,
        val text: String,
    )

    private data class ThrottleKey(
        val messageId: Uuid,
        val partIndex: Int,
        val placement: Int,
    )

    private class ThrottleEntry(
        val scripts: List<RegexScript>,
        val hostSignature: Int,
        val lastEvalMark: TimeMark,
        val windowMs: Long,
        val lastInput: String,
        val lastOutput: String,
    )

    private val stateLock = Any()

    private val previewPartCache = object : LinkedHashMap<PreviewCacheKey, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PreviewCacheKey, String>?): Boolean =
            size > PREVIEW_CACHE_SLOTS
    }

    private val throttleMap = object : LinkedHashMap<ThrottleKey, ThrottleEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ThrottleKey, ThrottleEntry>?): Boolean =
            size > THROTTLE_SLOTS
    }

    override suspend fun visualTransform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        if (messages.none { it.role == MessageRole.ASSISTANT }) return messages
        // 有本回合的准备结果就用它的脚本表和宏环境（含角色自带的脚本、角色名）
        val candidateScripts = (ctx.turn?.regexScripts ?: RegexScripts.of(ctx.settings, ctx.assistant))
            .filter { !it.disabled && !it.markdownOnly && !it.promptOnly }
        if (candidateScripts.isEmpty()) return messages
        val aiOutputScripts = candidateScripts.filter { RegexPlacement.AI_OUTPUT in it.placement }
        val reasoningScripts = candidateScripts.filter { RegexPlacement.REASONING in it.placement }
        if (aiOutputScripts.isEmpty() && reasoningScripts.isEmpty()) return messages

        // 节流只在一步的连续预览之间复用：步末、中断结算与定稿帧都从当前全文重新求值。
        // 下一步的 part 从下标 0 重新切片，不清掉就会拿上一步同下标的输出顶替。
        if (ctx.visualPass != VisualPass.PREVIEW) {
            val ids = messages.mapTo(HashSet()) { it.id }
            synchronized(stateLock) { throttleMap.keys.removeAll { it.messageId in ids } }
        }

        if (ctx.visualPass == VisualPass.FINAL) {
            val host = ctx.turn?.macros?.regexHost ?: regexes.hostFor(ctx.settings, ctx.assistant)
            var anyMessageChanged = false
            val transformedMessages = messages.map { message ->
                if (message.role != MessageRole.ASSISTANT) return@map message
                var anyPartChanged = false
                val updatedParts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            if (aiOutputScripts.isEmpty() || part.text.isEmpty()) {
                                part
                            } else {
                                val next = apply(aiOutputScripts, part.text, RegexPlacement.AI_OUTPUT, host)
                                if (next == part.text) part else {
                                    anyPartChanged = true
                                    part.copy(text = next)
                                }
                            }
                        }

                        is UIMessagePart.Reasoning -> {
                            if (reasoningScripts.isEmpty() || part.reasoning.isEmpty()) {
                                part
                            } else {
                                val next = apply(reasoningScripts, part.reasoning, RegexPlacement.REASONING, host)
                                if (next == part.reasoning) part else {
                                    anyPartChanged = true
                                    part.copy(reasoning = next)
                                }
                            }
                        }

                        else -> part
                    }
                }
                if (anyPartChanged) {
                    anyMessageChanged = true
                    message.copy(parts = updatedParts)
                } else {
                    message
                }
            }
            return if (anyMessageChanged) transformedMessages else messages
        }

        val hostSignature = computeHostSignature(ctx)
        var lazyPreviewHost: RegexMacroHost? = null
        fun previewHost(): RegexMacroHost {
            lazyPreviewHost?.let { return it }
            return buildReadOnlyPreviewHost(ctx).also { lazyPreviewHost = it }
        }

        var anyMessageChanged = false
        val transformedMessages = messages.map { message ->
            if (message.role != MessageRole.ASSISTANT) return@map message
            var anyPartChanged = false
            val updatedParts = message.parts.mapIndexed { partIndex, part ->
                when (part) {
                    is UIMessagePart.Text -> {
                        if (aiOutputScripts.isEmpty() || part.text.isEmpty()) {
                            part
                        } else {
                            val next = applyStreamingPreview(
                                messageId = message.id,
                                partIndex = partIndex,
                                scripts = aiOutputScripts,
                                hostSignature = hostSignature,
                                placement = RegexPlacement.AI_OUTPUT,
                                text = part.text,
                                hostProvider = ::previewHost,
                            )
                            if (next == part.text) part else {
                                anyPartChanged = true
                                part.copy(text = next)
                            }
                        }
                    }

                    is UIMessagePart.Reasoning -> {
                        if (reasoningScripts.isEmpty() || part.reasoning.isEmpty()) {
                            part
                        } else {
                            val next = applyStreamingPreview(
                                messageId = message.id,
                                partIndex = partIndex,
                                scripts = reasoningScripts,
                                hostSignature = hostSignature,
                                placement = RegexPlacement.REASONING,
                                text = part.reasoning,
                                hostProvider = ::previewHost,
                            )
                            if (next == part.reasoning) part else {
                                anyPartChanged = true
                                part.copy(reasoning = next)
                            }
                        }
                    }

                    else -> part
                }
            }
            if (anyPartChanged) {
                anyMessageChanged = true
                message.copy(parts = updatedParts)
            } else {
                message
            }
        }
        return if (anyMessageChanged) transformedMessages else messages
    }

    private suspend fun applyStreamingPreview(
        messageId: Uuid,
        partIndex: Int,
        scripts: List<RegexScript>,
        hostSignature: Int,
        placement: Int,
        text: String,
        hostProvider: () -> RegexMacroHost,
    ): String {
        val cacheKey = PreviewCacheKey(scripts, hostSignature, placement, text)
        val throttleKey = ThrottleKey(messageId, partIndex, placement)
        synchronized(stateLock) {
            previewPartCache[cacheKey]?.let { return it }
            val entry = throttleMap[throttleKey]
            if (entry != null &&
                entry.scripts == scripts &&
                entry.hostSignature == hostSignature &&
                entry.lastEvalMark.elapsedNow().inWholeMilliseconds < entry.windowMs
            ) {
                return if (entry.lastOutput == entry.lastInput) text else entry.lastOutput
            }
        }

        val evalStart = timeSource.markNow()
        val output = apply(scripts, text, placement, hostProvider())
        val durationMs = evalStart.elapsedNow().inWholeMilliseconds
        val windowMs = (durationMs * 3L).coerceIn(MIN_THROTTLE_WINDOW_MS, MAX_THROTTLE_WINDOW_MS)
        synchronized(stateLock) {
            previewPartCache[cacheKey] = output
            throttleMap[throttleKey] = ThrottleEntry(
                scripts = scripts,
                hostSignature = hostSignature,
                lastEvalMark = evalStart,
                windowMs = windowMs,
                lastInput = text,
                lastOutput = output,
            )
        }
        return output
    }

    private fun computeHostSignature(ctx: TransformerContext): Int {
        val macros = ctx.turn?.macros
        return if (macros != null) {
            var hash = macros.names.hashCode()
            hash = 31 * hash + macros.variables.local.toJson().hashCode()
            hash = 31 * hash + macros.variables.global.toJson().hashCode()
            hash
        } else {
            var hash = RikkihubMacros.userName(ctx.settings).hashCode()
            hash = 31 * hash + RikkihubMacros.charName(ctx.assistant).hashCode()
            hash = 31 * hash + ctx.settings.tavern.globalVariables.hashCode()
            hash
        }
    }

    private fun buildReadOnlyPreviewHost(ctx: TransformerContext): RegexMacroHost {
        val macros = ctx.turn?.macros ?: return regexes.hostFor(ctx.settings, ctx.assistant)
        val snapshotVars = Variables(
            local = VariableScope(macros.variables.local.toJson()),
            global = VariableScope(macros.variables.global.toJson()),
        )
        return object : RegexMacroHost {
            override fun substitute(
                text: String,
                nameOverride: String?,
                postProcess: ((String) -> String)?,
            ): String {
                if (text.isEmpty()) return text
                val overridden = nameOverride?.let { macros.names.copy(char = it) } ?: macros.names
                val baseEnv = macros.env(text, overridden, postProcess ?: { it })
                return runtime.macroEngine.evaluate(text, baseEnv.copy(variables = snapshotVars))
            }
        }
    }

    private suspend fun apply(
        scripts: List<RegexScript>,
        text: String,
        placement: Int,
        host: RegexMacroHost,
    ): String = runtime.regexEngine.getRegexedString(scripts, text, placement, host)

    private companion object {
        const val PREVIEW_CACHE_SLOTS = 8
        const val THROTTLE_SLOTS = 8
        const val MIN_THROTTLE_WINDOW_MS = 48L
        const val MAX_THROTTLE_WINDOW_MS = 160L
    }
}
