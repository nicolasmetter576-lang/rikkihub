package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.classifyProviderFinishReason
import me.rerere.ai.ui.displayTextOf

internal enum class AgyDelivery { ANSWER, WAITING, DENIED, EMPTY, INTERNAL_ERROR, INCOMPLETE }
internal enum class AgyCause { INPUT, FILTER, OUTPUT, OTHER }
internal data class AgyStop(val reason: String?, val failure: AgyCause?)
internal data class AgyProof(
    val modelHash: String? = null,
    val terminal: AgyCause? = null,
)
internal data class AgyTail(
    val candidate: String?,
    val stripped: String = "",
) {
    fun matches(hash: String?): Boolean = candidate != null && hash != null &&
        (CliPrompts.hash(candidate) == hash ||
            (stripped.isNotEmpty() && CliPrompts.hash(stripped + candidate) == hash))
}

internal const val AGY_EXECUTOR_ERROR = "⚠ agent executor error:"
internal const val AGY_CONSTRUCTION_ERROR = "⚠ failed to construct executor:"
internal const val AGY_CONTENT_SAFETY_ERROR = "⚠ The response was blocked by content safety filters"
internal val AGY_ERROR_MARKERS = listOf(AGY_EXECUTOR_ERROR, AGY_CONSTRUCTION_ERROR, AGY_CONTENT_SAFETY_ERROR)
private val MAX_AGY_ERROR_MARKER_LENGTH = AGY_ERROR_MARKERS.maxOf { it.length }
private const val INPUT_BUDGET_PHRASE = "serializing trajectory: no messages fit within the context token budget"
private const val SAFETY_FILTER_PHRASE = "blocked by content safety filters"
private const val OUTPUT_LIMIT_PHRASE = "exceeded the output token limit"
private const val NO_INPUT_FITS = "$AGY_EXECUTOR_ERROR generating and executing: $INPUT_BUDGET_PHRASE"

internal fun String.firstNonBlankLine(): String? =
    lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)

internal fun String.isAgyInputBudgetError(): Boolean = trim() == NO_INPUT_FITS

internal fun String.isAgyErrorCandidate(): Boolean =
    hasAgyExecutorError() || isAgyContentSafetyError()

internal fun JsonElement?.isPresentAgyError(): Boolean = when (this) {
    null, JsonNull, JsonPrimitive("") -> false
    else -> true
}

internal fun diagnosticLineCause(text: String): AgyCause? {
    val first = text.firstNonBlankLine() ?: return null
    return when {
        first.contains(INPUT_BUDGET_PHRASE, ignoreCase = true) -> AgyCause.INPUT
        first.contains(SAFETY_FILTER_PHRASE, ignoreCase = true) -> AgyCause.FILTER
        first.contains(OUTPUT_LIMIT_PHRASE, ignoreCase = true) -> AgyCause.OUTPUT
        else -> null
    }
}

internal fun bareAgyCause(text: String): AgyCause {
    if (text.isAgyInputBudgetError()) return AgyCause.INPUT
    if (text.isAgyContentSafetyError()) return AgyCause.FILTER
    val first = text.firstNonBlankLine() ?: return AgyCause.OTHER
    if (!first.startsWith(AGY_EXECUTOR_ERROR) && !first.startsWith(AGY_CONSTRUCTION_ERROR)) {
        return AgyCause.OTHER
    }
    return when {
        first.contains(SAFETY_FILTER_PHRASE, ignoreCase = true) -> AgyCause.FILTER
        first.contains(OUTPUT_LIMIT_PHRASE, ignoreCase = true) -> AgyCause.OUTPUT
        else -> AgyCause.OTHER
    }
}

private fun structuredStopCause(code: String?): AgyCause? {
    val normalized = code?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        classifyProviderFinishReason(normalized) == MessageStopReason.CONTENT_FILTER -> AgyCause.FILTER
        normalized == "context_budget_exceeded" -> AgyCause.INPUT
        normalized == "max_tokens" || normalized == "max_output_tokens" -> AgyCause.OUTPUT
        else -> null
    }
}

internal fun stopCause(error: JsonElement?, reason: String?): AgyCause? {
    val normalizedReason = reason?.trim()?.takeIf { it.isNotEmpty() }
    val hasError = error.isPresentAgyError()
    val reasonError = normalizedReason.equals("ERROR", ignoreCase = true)
    structuredStopCause(normalizedReason)?.let { return it }
    if (!hasError && !reasonError) return null

    when (error) {
        is JsonObject -> {
            structuredStopCause(error.str("reason"))?.let { return it }
            structuredStopCause(error.str("code"))?.let { return it }
            error.str("message")?.let { msg ->
                diagnosticLineCause(msg)?.let { return it }
            }
        }
        is JsonPrimitive -> if (error.isString) {
            val first = error.content.firstNonBlankLine()
            if (first != null) {
                structuredStopCause(first)?.let { return it }
                diagnosticLineCause(first)?.let { return it }
            }
        }
        else -> Unit
    }
    return AgyCause.OTHER
}

internal fun decideAgyEnd(
    result: AcpPromptResult,
    tail: AgyTail,
    stop: AgyStop?,
    proof: AgyProof,
    handedOff: Boolean = false,
): AcpPromptResult.AgyEnd {
    val quote = tail.matches(proof.modelHash)
    fun end(kind: AcpPromptResult.AgyEnd.Kind) = AcpPromptResult.AgyEnd(kind, quote)
    val reason = result.stopReason.trim().lowercase()
    val explicit = result.hasExplicitStopReason
    val code = if (explicit) classifyProviderFinishReason(reason) else null
    if (explicit && reason == "cancelled") return end(AcpPromptResult.AgyEnd.Kind.CANCELLED)
    if (code == MessageStopReason.CONTENT_FILTER) return end(AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER)

    val hook = stop?.failure
    val disk = proof.terminal
    val diagnostic = tail.candidate?.takeUnless { quote }?.let(::bareAgyCause)
    val system = when {
        hook != null && hook != AgyCause.OTHER -> hook
        disk != null && disk != AgyCause.OTHER -> disk
        hook != null || disk != null -> diagnostic ?: AgyCause.OTHER
        else -> null
    }
    // 已严格交接的工具批只允许忽略无具体原因的旧式附带诊断。
    val cause = system ?: diagnostic?.takeIf { !handedOff || it != AgyCause.OTHER }
    if (cause != null) return end(
        when (cause) {
            AgyCause.INPUT -> AcpPromptResult.AgyEnd.Kind.INPUT_BUDGET
            AgyCause.FILTER -> AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER
            AgyCause.OUTPUT -> AcpPromptResult.AgyEnd.Kind.OUTPUT_LIMIT
            AgyCause.OTHER -> AcpPromptResult.AgyEnd.Kind.INTERNAL_ERROR
        },
    )
    if (!explicit || result.handoffUncertain) return end(AcpPromptResult.AgyEnd.Kind.INCOMPLETE)
    return end(
        when (code) {
            MessageStopReason.MAX_TOKENS -> AcpPromptResult.AgyEnd.Kind.MAX_TOKENS
            MessageStopReason.STEP_LIMIT -> AcpPromptResult.AgyEnd.Kind.STEP_LIMIT
            MessageStopReason.INCOMPLETE -> AcpPromptResult.AgyEnd.Kind.INCOMPLETE
            MessageStopReason.CONTENT_FILTER -> AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER
            null -> if (reason == "end_turn") AcpPromptResult.AgyEnd.Kind.COMPLETE else AcpPromptResult.AgyEnd.Kind.INCOMPLETE
        },
    )
}

internal fun Throwable.agyFailureStopReason(): MessageStopReason? {
    if (this is CancellationException) return null
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 8) {
        if (current is CancellationException) return null
        when (current) {
            is CliContentSafetyException -> return MessageStopReason.CONTENT_FILTER
            is CliOutputTruncatedException -> return MessageStopReason.MAX_TOKENS
            is CliStepLimitException -> return MessageStopReason.STEP_LIMIT
        }
        val next = current.cause
        if (next === current) break
        current = next
        depth++
    }
    return null
}

internal fun AcpPromptResult.AgyEnd.Kind.toStopReason(): MessageStopReason? = when (this) {
    AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER -> MessageStopReason.CONTENT_FILTER
    AcpPromptResult.AgyEnd.Kind.MAX_TOKENS,
    AcpPromptResult.AgyEnd.Kind.OUTPUT_LIMIT -> MessageStopReason.MAX_TOKENS
    AcpPromptResult.AgyEnd.Kind.STEP_LIMIT -> MessageStopReason.STEP_LIMIT
    AcpPromptResult.AgyEnd.Kind.INTERNAL_ERROR,
    AcpPromptResult.AgyEnd.Kind.INPUT_BUDGET,
    AcpPromptResult.AgyEnd.Kind.INCOMPLETE -> MessageStopReason.INCOMPLETE
    AcpPromptResult.AgyEnd.Kind.COMPLETE,
    AcpPromptResult.AgyEnd.Kind.CANCELLED -> null
}

internal fun UIMessage.withAgyFacts(
    input: List<UIMessage.CliInput>,
    notices: List<UIMessage.CliNotice>,
): UIMessage {
    if (input.isEmpty() && notices.isEmpty()) return this
    // A completed attempt can reach both the stream and its failure/stop handler.
    // Identical slots within a single attempt still belong to separate occurrences.
    val receipts = when {
        input.isEmpty() -> cliInput
        cliInput.isEmpty() -> input
        else -> (cliInput.groupBy { it.attempt } + input.groupBy { it.attempt }).values.flatten()
    }
    val merged = UIMessage.CliNotice.merge(cliNotices, notices)
    val status = when {
        cliHistoryStatus == "uncertain" -> cliHistoryStatus
        receipts.any { it.call == "initial" && it.partial } -> "input_partial"
        cliHistoryStatus == null && merged.any { it.kind == "compacted" } -> "compressed"
        else -> cliHistoryStatus
    }
    return copy(cliInput = receipts, cliNotices = merged, cliHistoryStatus = status)
}

internal fun String.hasAgyExecutorError(): Boolean {
    val first = firstNonBlankLine() ?: return false
    return first.startsWith(AGY_EXECUTOR_ERROR) || first.startsWith(AGY_CONSTRUCTION_ERROR)
}

internal fun String.isAgyContentSafetyError(): Boolean {
    var first = -1
    for (i in indices) {
        if (!this[i].isWhitespace()) {
            first = i
            break
        }
    }
    if (first < 0) return false
    if (!regionMatches(first, AGY_CONTENT_SAFETY_ERROR, 0, AGY_CONTENT_SAFETY_ERROR.length)) return false
    val end = first + AGY_CONTENT_SAFETY_ERROR.length
    for (i in end until length) {
        if (!this[i].isWhitespace() && !(i == end && this[i] == '.')) return false
    }
    return true
}

internal fun String.isAgyOutputLimitError(): Boolean {
    val first = firstNonBlankLine() ?: return false
    return (first.startsWith(AGY_EXECUTOR_ERROR) || first.startsWith(AGY_CONSTRUCTION_ERROR)) &&
        first.contains(OUTPUT_LIMIT_PHRASE, ignoreCase = true)
}

// An ACP message can split an executor warning across text chunks, even inside the marker.
internal fun String.endingAgyErrorPrefix(): String {
    val start = lastIndexOf('⚠')
    if (start < 0 || length - start >= MAX_AGY_ERROR_MARKER_LENGTH) return ""
    val suffix = substring(start)
    return if (AGY_ERROR_MARKERS.any { suffix.length < it.length && it.startsWith(suffix) }) suffix else ""
}

internal class AgyTextHead {
    enum class State { PREFIX, CANDIDATE, PROSE }

    var state: State = State.PREFIX
        private set
    val pending = StringBuilder()
    private var first = -1

    fun accept(text: String) {
        if (state == State.PROSE) {
            pending.append(text)
            return
        }
        val from = pending.length
        pending.append(text)
        if (first < 0) {
            for (i in from until pending.length) {
                if (!pending[i].isWhitespace()) {
                    first = i
                    break
                }
            }
            if (first < 0) return
        }
        val n = pending.length - first
        fun agrees(m: String) = pending.regionMatches(first, m, 0, minOf(n, m.length))
        val marker = AGY_ERROR_MARKERS.firstOrNull { agrees(it) }
        state = when {
            marker == null -> State.PROSE
            n < marker.length -> State.PREFIX
            marker != AGY_CONTENT_SAFETY_ERROR -> State.CANDIDATE
            else -> {
                val end = first + marker.length
                val extra = (maxOf(from, end) until pending.length).any { i ->
                    !pending[i].isWhitespace() && !(i == end && pending[i] == '.')
                }
                if (extra) State.PROSE else State.CANDIDATE
            }
        }
    }
}

internal fun Int.isVisibleAgyCodePoint(): Boolean {
    when (this) {
        0x115F, 0x1160, 0x2800, 0x3164, 0xFFA0, in 0x17B4..0x17B5, in 0x180B..0x180F,
        in 0xFE00..0xFE0F, in 0xFFF0..0xFFF8, in 0xE0000..0xE0FFF -> return false
    }
    return when (Character.getType(this)) {
        Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
        Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(),
        Character.SPACE_SEPARATOR.toInt(), Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt() -> false
        else -> true
    }
}

internal fun String.hasVisibleAgyText(startIndex: Int = 0): Boolean {
    var index = startIndex
    while (index < length) {
        val cp = codePointAt(index)
        index += Character.charCount(cp)
        if (cp.isVisibleAgyCodePoint()) return true
    }
    return false
}

// Before a tool the assistant can announce what it intends to do. Only the final response answers the user.
private fun UIMessage.finalAgyText(): String {
    val boundary = parts.indexOfLast { it is UIMessagePart.Tool && it.toolName != AcpParts.PLAN_TOOL || it is UIMessagePart.ServerTool }
    return parts.subList(boundary + 1, parts.size).filterIsInstance<UIMessagePart.Text>().joinToString("\n") { displayTextOf(it) }
}

internal fun UIMessage.agyDelivery(
    result: AcpPromptResult,
    verifiedModelText: Boolean = false,
    userRefusals: Set<String> = emptySet(),
): AgyDelivery {
    if (role != MessageRole.ASSISTANT || stopped != null || result.handoffUncertain ||
        (result.hasExplicitStopReason && result.stopReason.trim().lowercase() == "cancelled")
    ) return AgyDelivery.INCOMPLETE
    val end = result.agyEnd
    if (end != null) {
        when (end.kind) {
            AcpPromptResult.AgyEnd.Kind.CONTENT_FILTER,
            AcpPromptResult.AgyEnd.Kind.OUTPUT_LIMIT,
            AcpPromptResult.AgyEnd.Kind.INPUT_BUDGET,
            AcpPromptResult.AgyEnd.Kind.INTERNAL_ERROR -> return AgyDelivery.INTERNAL_ERROR
            AcpPromptResult.AgyEnd.Kind.MAX_TOKENS,
            AcpPromptResult.AgyEnd.Kind.STEP_LIMIT,
            AcpPromptResult.AgyEnd.Kind.INCOMPLETE,
            AcpPromptResult.AgyEnd.Kind.CANCELLED -> return AgyDelivery.INCOMPLETE
            AcpPromptResult.AgyEnd.Kind.COMPLETE -> if (stopReason != null) return AgyDelivery.INCOMPLETE
        }
    } else {
        if (!result.hasExplicitStopReason || result.stopReason != "end_turn" || stopReason != null) {
            return AgyDelivery.INCOMPLETE
        }
        if (!verifiedModelText && (result.cliNotices.any { it.kind == "budget_error" } ||
            toRawText().isAgyErrorCandidate() || finalAgyText().isAgyErrorCandidate())
        ) {
            return AgyDelivery.INTERNAL_ERROR
        }
    }
    val tools = getTools()
    if (result.parked || tools.any {
        it.isPending || AcpParts.status(it) == "background" && !finalAgyText().hasVisibleAgyText() ||
            it.toolName == AcpParts.ASK_QUESTION &&
            it.approvalState !is ToolApprovalState.Denied &&
            (!it.isExecuted || AcpParts.status(it) == "pending")
    }) return AgyDelivery.WAITING
    if (finalAgyText().hasVisibleAgyText()) return AgyDelivery.ANSWER
    if (userRefusals.isNotEmpty() && tools.size == userRefusals.size &&
        tools.mapTo(hashSetOf()) { it.toolCallId } == userRefusals &&
        parts.none { it is UIMessagePart.ServerTool } && tools.all {
            it.approvalState is ToolApprovalState.Denied &&
                it.isExecuted && AcpParts.status(it) == "denied"
        }
    ) return AgyDelivery.DENIED
    return AgyDelivery.EMPTY
}

private val agyGrapheme = Regex("""\X""")

internal fun UIMessage.agyNotificationPreview(verifiedModelText: Boolean = false): String? {
    if (role != MessageRole.ASSISTANT || stopReason != null || stopped != null || cliHistoryStatus == "uncertain") return null
    val text = finalAgyText()
    if (!verifiedModelText && text.isAgyErrorCandidate()) return null
    return agyGrapheme.findAll(text)
        .dropWhile { !it.value.hasVisibleAgyText() }
        .take(50)
        .joinToString("") { it.value }
        .trimEnd()
        .takeIf { it.isNotEmpty() }
}
