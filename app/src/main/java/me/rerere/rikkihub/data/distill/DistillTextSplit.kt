package me.rerere.rikkihub.data.distill

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.utils.JsonInstant
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
enum class DistillSplitMode {
    @SerialName("classify")
    CLASSIFY,

    @SerialName("rewrite")
    REWRITE,
}

@Serializable
enum class DistillSplitStatus {
    @SerialName("running")
    RUNNING,

    @SerialName("completed")
    COMPLETED,

    @SerialName("failed")
    FAILED,

    @SerialName("stopped")
    STOPPED,

    @SerialName("unconfirmed")
    UNCONFIRMED;

    val isActive: Boolean
        get() = this == RUNNING
}

@Serializable
data class DistillSplitTarget(
    val key: String? = null,
    val title: String,
)

@Serializable
data class DistillSplitRequest(
    val operationId: String,
    val mode: DistillSplitMode,
    val text: String,
    val targets: List<DistillSplitTarget>,
    val model: DistillModelSelection? = null,
)

@Serializable
data class DistillSplitSegment(
    val start: Int,
    val end: Int,
    /** Index into [DistillSplitRequest.targets], or null for unassigned. */
    val target: Int? = null,
    val conflicted: Boolean = false,
)

@Serializable
data class DistillSplitBlock(
    /** Index into [DistillSplitRequest.targets], or null for unassigned. */
    val target: Int?,
    val text: String,
)

@Serializable
data class DistillSplitState(
    val operationId: String,
    val mode: DistillSplitMode,
    val status: DistillSplitStatus,
    val segments: List<DistillSplitSegment> = emptyList(),
    val blocks: List<DistillSplitBlock> = emptyList(),
    val rawText: String = "",
    val usage: DistillJobUsage = DistillJobUsage(),
    val errorCode: String? = null,
)

internal class DistillSplitFailure(val code: String) : IllegalArgumentException(code)

private data class SplitLine(
    val start: Int,
    val contentEnd: Int,
    val end: Int,
)

private fun splitLinesWithSpans(text: String): List<SplitLine> {
    if (text.isEmpty()) return emptyList()
    val lines = ArrayList<SplitLine>()
    var i = 0
    val len = text.length
    while (i < len) {
        val start = i
        while (i < len && text[i] != '\n' && text[i] != '\r') {
            i++
        }
        val contentEnd = i
        if (i < len) {
            if (text[i] == '\r') {
                i++
                if (i < len && text[i] == '\n') i++
            } else {
                i++
            }
        }
        lines.add(SplitLine(start = start, contentEnd = contentEnd, end = i))
    }
    return lines
}

private fun isSplitBlankChar(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\u000B' || c == '\u000C' || c == '\u3000'

private fun isBlankLineRange(text: String, start: Int, end: Int): Boolean {
    for (i in start until end) {
        if (!isSplitBlankChar(text[i])) return false
    }
    return true
}

private data class SplitFence(val char: Char, val length: Int)

private fun parseOpeningFence(text: String, start: Int, end: Int): SplitFence? {
    var i = start
    while (i < end && (text[i] == ' ' || text[i] == '\t')) i++
    if (i >= end) return null
    val ch = text[i]
    if (ch != '`' && ch != '~') return null
    var count = 0
    while (i + count < end && text[i + count] == ch) count++
    if (count < 3) return null
    if (ch == '`') {
        for (j in (i + count) until end) {
            if (text[j] == '`') return null
        }
    }
    return SplitFence(ch, count)
}

private fun isClosingFence(text: String, start: Int, end: Int, fence: SplitFence): Boolean {
    var i = start
    while (i < end && (text[i] == ' ' || text[i] == '\t')) i++
    var count = 0
    while (i + count < end && text[i + count] == fence.char) count++
    if (count < fence.length) return false
    for (j in (i + count) until end) {
        if (text[j] != ' ' && text[j] != '\t') return false
    }
    return true
}

/**
 * Pure lossless segmentation matching `W/lib/distill-split.ts#segments`.
 *
 * Every non-blank line becomes a segment; fenced code blocks stay as one segment.
 * Each segment retains its trailing newline and following blank lines, and the first segment
 * retains leading blank lines, so concatenating all ranges reproduces [text] verbatim.
 */
fun segments(text: String): List<DistillTextRange> {
    if (text.isEmpty()) return emptyList()
    val lines = splitLinesWithSpans(text)
    val ranges = ArrayList<DistillTextRange>()
    var i = 0
    val count = lines.size
    while (i < count) {
        val line = lines[i]
        if (isBlankLineRange(text, line.start, line.contentEnd)) {
            i++
            continue
        }
        val unitStart = if (ranges.isEmpty()) 0 else line.start
        val fence = parseOpeningFence(text, line.start, line.contentEnd)
        val lastContentIndex = if (fence != null) {
            var j = i + 1
            while (j < count && !isClosingFence(text, lines[j].start, lines[j].contentEnd, fence)) {
                j++
            }
            if (j < count) j else count - 1
        } else {
            i
        }
        var nextIndex = lastContentIndex + 1
        while (nextIndex < count && isBlankLineRange(text, lines[nextIndex].start, lines[nextIndex].contentEnd)) {
            nextIndex++
        }
        ranges.add(DistillTextRange(start = unitStart, end = lines[nextIndex - 1].end))
        i = nextIndex
    }
    if (ranges.isEmpty()) {
        return listOf(DistillTextRange(start = 0, end = text.length))
    }
    return ranges
}

private fun trimTrailingBlankLines(value: String): String {
    if (value.isEmpty()) return value
    val lines = splitLinesWithSpans(value)
    var lastNonBlank = lines.size - 1
    while (lastNonBlank >= 0 && isBlankLineRange(value, lines[lastNonBlank].start, lines[lastNonBlank].contentEnd)) {
        lastNonBlank--
    }
    if (lastNonBlank < 0) return value
    return value.substring(0, lines[lastNonBlank].contentEnd)
}

/**
 * Pure lossless block assembly matching `W/lib/distill-split.ts#assemble`.
 *
 * Segments assigned to the same target are concatenated in original source order, inserting a
 * single `\n` only when two non-adjacent pieces would join without a line break, then removing
 * trailing blank lines. Unassigned segments (`target == null`) are always assembled into their own
 * trailing block so nothing is silently dropped.
 */
fun assemble(text: String, segments: List<DistillSplitSegment>): List<DistillSplitBlock> {
    if (segments.isEmpty()) return emptyList()
    val ordered = segments.withIndex()
        .sortedWith(compareBy<IndexedValue<DistillSplitSegment>>({ it.value.start }, { it.value.end }, { it.index }))
        .map { it.value }

    val grouped = LinkedHashMap<Int?, ArrayList<DistillSplitSegment>>()
    for (seg in ordered) {
        grouped.getOrPut(seg.target) { ArrayList() }.add(seg)
    }

    val targetKeys = grouped.keys.filterNotNull().sorted()
    val keysInOrder = ArrayList<Int?>(grouped.size).apply {
        addAll(targetKeys)
        if (grouped.containsKey(null)) add(null)
    }

    val result = ArrayList<DistillSplitBlock>(keysInOrder.size)
    for (target in keysInOrder) {
        val group = grouped[target].orEmpty()
        val sb = StringBuilder()
        var prevEnd = -1
        for (seg in group) {
            val s = seg.start.coerceIn(0, text.length)
            val e = seg.end.coerceIn(s, text.length)
            if (e <= s) continue
            val piece = text.substring(s, e)
            if (sb.isNotEmpty() && prevEnd != s) {
                val lastChar = sb[sb.length - 1]
                val firstChar = piece[0]
                if (lastChar != '\n' && lastChar != '\r' && firstChar != '\n' && firstChar != '\r') {
                    sb.append('\n')
                }
            }
            sb.append(piece)
            prevEnd = e
        }
        if (sb.isEmpty()) continue
        result.add(DistillSplitBlock(target = target, text = trimTrailingBlankLines(sb.toString())))
    }
    return result
}

private fun isCombiningOrExtendCodePoint(cp: Int): Boolean {
    if (cp == 0x200D) return true // ZWJ
    if (cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF) return true // Variation selectors
    if (cp in 0x1F3FB..0x1F3FF) return true // Emoji skin-tone modifiers
    val type = Character.getType(cp)
    return type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt()
}

private fun isSafeSplitBoundary(text: String, pos: Int, start: Int, end: Int): Boolean {
    if (pos <= start || pos >= end) return false
    val prev = text[pos - 1]
    val next = text[pos]
    if (prev == '\r' && next == '\n') return false
    if (prev.isHighSurrogate() && next.isLowSurrogate()) return false
    if (prev == '\u200D') return false
    val nextCp = Character.codePointAt(text, pos)
    if (isCombiningOrExtendCodePoint(nextCp)) return false
    return true
}

/**
 * Snap a proposed split point strictly within `(start, end)` so it never breaks CRLF,
 * UTF-16 surrogate pairs, or combining/ZWJ grapheme sequences. Returns -1 if unsplittable.
 */
internal fun snapSplitOffset(text: String, start: Int, end: Int, rawOffset: Int): Int {
    val clampedStart = start.coerceIn(0, text.length)
    val clampedEnd = end.coerceIn(clampedStart, text.length)
    if (clampedEnd - clampedStart < 2) return -1
    val candidate = rawOffset.coerceIn(clampedStart + 1, clampedEnd - 1)
    if (isSafeSplitBoundary(text, candidate, clampedStart, clampedEnd)) return candidate
    var forward = candidate + 1
    while (forward < clampedEnd) {
        if (isSafeSplitBoundary(text, forward, clampedStart, clampedEnd)) return forward
        forward++
    }
    var backward = candidate - 1
    while (backward > clampedStart) {
        if (isSafeSplitBoundary(text, backward, clampedStart, clampedEnd)) return backward
        backward--
    }
    return -1
}

internal fun splitSegmentAt(
    text: String,
    segments: List<DistillSplitSegment>,
    index: Int,
    rawOffset: Int,
): List<DistillSplitSegment> {
    if (index !in segments.indices) return segments
    val seg = segments[index]
    val splitPos = snapSplitOffset(text, seg.start, seg.end, rawOffset)
    if (splitPos < 0) return segments
    val next = ArrayList<DistillSplitSegment>(segments.size + 1)
    for (i in segments.indices) {
        if (i == index) {
            next.add(DistillSplitSegment(start = seg.start, end = splitPos, target = seg.target, conflicted = false))
            next.add(DistillSplitSegment(start = splitPos, end = seg.end, target = seg.target, conflicted = false))
        } else {
            next.add(segments[i])
        }
    }
    return next
}

internal fun mergeAdjacentSegments(
    segments: List<DistillSplitSegment>,
    firstIndex: Int,
): List<DistillSplitSegment> {
    if (firstIndex < 0 || firstIndex + 1 >= segments.size) return segments
    val a = segments[firstIndex]
    val b = segments[firstIndex + 1]
    if (a.end != b.start) return segments
    val next = ArrayList<DistillSplitSegment>(segments.size - 1)
    for (i in segments.indices) {
        when (i) {
            firstIndex -> next.add(
                DistillSplitSegment(
                    start = a.start,
                    end = b.end,
                    target = a.target,
                    conflicted = false,
                ),
            )
            firstIndex + 1 -> Unit
            else -> next.add(segments[i])
        }
    }
    return next
}

/**
 * Application-scoped in-memory service for AI text splitting (原文归类 & 重新整理).
 *
 * Non-persistent: retains the latest 8 operations in memory keyed by `operationId` so web clients
 * can reconnect and poll without re-sending. Always sends a single independent tool-free request
 * with `sendOnce = true` and never auto-retries.
 */
class DistillTextSplitService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val repository: DistillRepository,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (runId: String, acquire: Boolean) -> Unit = { runId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, "split:$runId")
        else DistillForegroundService.release(context, "split:$runId")
    },
) {
    private data class RequestFingerprint(
        val mode: DistillSplitMode,
        val text: String,
        val targets: List<DistillSplitTarget>,
        val model: DistillModelSelection?,
    )

    private class Entry(
        val fingerprint: RequestFingerprint,
        var state: DistillSplitState,
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
        val capture: DistillAttemptCapture = DistillAttemptCapture(),
        var job: Job? = null,
        var updatedAt: Long = 0L,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val statesFlow = MutableStateFlow<Map<String, DistillSplitState>>(emptyMap())

    suspend fun start(request: DistillSplitRequest): DistillSplitState {
        val opId = request.operationId.trim()
        if (opId.isEmpty()) throw IllegalArgumentException("Missing operationId")
        if (request.text.isBlank()) throw DistillSplitFailure(DistillErrorCodes.EMPTY_SOURCE)
        val cleanTargets = request.targets.map { it.copy(title = it.title.trim()) }.filter { it.title.isNotEmpty() }
        if (cleanTargets.isEmpty()) throw DistillSplitFailure(DistillErrorCodes.NO_TARGET_BLOCKS)

        val fingerprint = RequestFingerprint(
            mode = request.mode,
            text = request.text,
            targets = cleanTargets,
            model = request.model,
        )

        synchronized(lock) {
            val existing = entries[opId]
            if (existing != null) {
                if (existing.fingerprint == fingerprint) return existing.state
                throw DistillSplitFailure(DistillErrorCodes.OPERATION_CONFLICT)
            }
        }

        val config = repository.getConfig()
        val settings = settingsStore.settingsFlow.value
        val resolution = DistillGeneration.resolveTarget(
            settings = settings,
            requestSelection = request.model,
            configDefaultSelection = config.defaultModel,
        )
        val target = when (resolution) {
            is DistillModelResolution.Ready -> resolution.target
            is DistillModelResolution.Unavailable -> throw DistillSplitFailure(resolution.errorCode)
        }

        val baseRanges = if (request.mode == DistillSplitMode.CLASSIFY) segments(request.text) else emptyList()
        val initialSegments = baseRanges.map {
            DistillSplitSegment(start = it.start, end = it.end, target = null, conflicted = false)
        }
        val initialState = DistillSplitState(
            operationId = opId,
            mode = request.mode,
            status = DistillSplitStatus.RUNNING,
            segments = initialSegments,
        )

        val entry: Entry
        synchronized(lock) {
            val existing = entries[opId]
            if (existing != null) {
                if (existing.fingerprint == fingerprint) return existing.state
                throw DistillSplitFailure(DistillErrorCodes.OPERATION_CONFLICT)
            }
            entry = Entry(
                fingerprint = fingerprint,
                state = initialState,
                updatedAt = clock(),
            )
            entries[opId] = entry
            trimRetainedLocked(protectId = opId)
            publishLocked()
        }

        val job = appScope.launch(Dispatchers.IO) {
            executeSplit(
                operationId = opId,
                entry = entry,
                request = request.copy(operationId = opId, targets = cleanTargets),
                baseRanges = baseRanges,
                resolvedTarget = target,
            )
        }
        synchronized(lock) {
            entry.job = job
            if (entry.stopRequested.get()) {
                job.cancel()
            }
        }
        return initialState
    }

    fun observe(operationId: String): Flow<DistillSplitState?> =
        statesFlow.map { it[operationId] }.distinctUntilChanged()

    fun get(operationId: String): DistillSplitState? = synchronized(lock) {
        entries[operationId]?.state
    }

    fun stop(operationId: String): DistillSplitState? = synchronized(lock) {
        val entry = entries[operationId] ?: return null
        if (!entry.state.status.isActive) return entry.state
        entry.stopRequested.set(true)
        entry.job?.cancel()
        val stopped = entry.state.copy(
            status = DistillSplitStatus.STOPPED,
            rawText = entry.capture.visibleText.ifEmpty { entry.state.rawText },
            usage = mergeNonEmptyUsage(entry.state.usage, entry.capture.usage),
            errorCode = DistillErrorCodes.STOPPED_BY_USER,
        )
        entry.state = stopped
        entry.updatedAt = clock()
        publishLocked()
        stopped
    }

    private suspend fun executeSplit(
        operationId: String,
        entry: Entry,
        request: DistillSplitRequest,
        baseRanges: List<DistillTextRange>,
        resolvedTarget: DistillResolvedTarget,
    ) {
        foregroundKeepAlive(operationId, true)
        try {
            val (systemText, userText) = when (request.mode) {
                DistillSplitMode.CLASSIFY -> buildClassifyMessages(request.text, baseRanges, request.targets)
                DistillSplitMode.REWRITE -> buildRewriteMessages(request.text, request.targets)
            }
            val systemMsg = UIMessage.system(systemText)
            val userMsg = UIMessage.user(userText)
            val outcome = DistillGeneration.executeMessages(
                target = resolvedTarget.independentRequest(),
                assembled = DistillGeneration.MessageInput(
                    messages = listOf(systemMsg, userMsg),
                    sourceMessageId = userMsg.id,
                    sourceText = userText,
                ),
                providerManager = providerManager,
                usageRecorder = usageRecorder,
                capture = entry.capture,
            )

            val finalState = buildFinalState(
                operationId = operationId,
                request = request,
                baseRanges = baseRanges,
                outcome = outcome,
            )
            synchronized(lock) {
                if (entry.stopRequested.get() || entry.state.status == DistillSplitStatus.STOPPED) {
                    entry.state = entry.state.copy(
                        status = DistillSplitStatus.STOPPED,
                        rawText = outcome.visibleText.ifEmpty { entry.capture.visibleText.ifEmpty { entry.state.rawText } },
                        usage = mergeNonEmptyUsage(entry.state.usage, outcome.usage),
                        errorCode = DistillErrorCodes.STOPPED_BY_USER,
                    )
                } else {
                    entry.state = finalState
                }
                entry.updatedAt = clock()
                publishLocked()
            }
        } catch (_: CancellationException) {
            synchronized(lock) {
                entry.state = entry.state.copy(
                    status = DistillSplitStatus.STOPPED,
                    rawText = entry.capture.visibleText.ifEmpty { entry.state.rawText },
                    usage = mergeNonEmptyUsage(entry.state.usage, entry.capture.usage),
                    errorCode = DistillErrorCodes.STOPPED_BY_USER,
                )
                entry.updatedAt = clock()
                publishLocked()
            }
        } catch (_: Exception) {
            synchronized(lock) {
                if (!entry.stopRequested.get() && entry.state.status != DistillSplitStatus.STOPPED) {
                    entry.state = entry.state.copy(
                        status = DistillSplitStatus.FAILED,
                        rawText = entry.capture.visibleText.ifEmpty { entry.state.rawText },
                        usage = mergeNonEmptyUsage(entry.state.usage, entry.capture.usage),
                        errorCode = DistillErrorCodes.UNKNOWN_ERROR,
                    )
                    entry.updatedAt = clock()
                    publishLocked()
                }
            }
        } finally {
            foregroundKeepAlive(operationId, false)
        }
    }

    private fun trimRetainedLocked(protectId: String) {
        while (entries.size > MAX_RETAINED_OPERATIONS) {
            val candidate = entries.entries.firstOrNull { (k, v) -> k != protectId && !v.state.status.isActive }
                ?: entries.entries.firstOrNull { (k, _) -> k != protectId }
                ?: break
            entries.remove(candidate.key)
        }
    }

    private fun publishLocked() {
        val snapshot = LinkedHashMap<String, DistillSplitState>(entries.size)
        for ((k, v) in entries) {
            snapshot[k] = v.state
        }
        statesFlow.value = snapshot
    }

    private fun mergeNonEmptyUsage(existing: DistillJobUsage, incoming: DistillJobUsage): DistillJobUsage =
        if (incoming.state == DistillUsageState.UNKNOWN &&
            incoming.promptTokens == null &&
            incoming.completionTokens == null &&
            incoming.totalTokens == null
        ) {
            existing
        } else {
            incoming
        }

    companion object {
        private const val MAX_RETAINED_OPERATIONS = 8

        /** Verbatim finalized system prompt for 原文归类. */
        internal const val CLASSIFY_SYSTEM_TEMPLATE =
            "请判断下面这份文风提示词的每一段属于哪个类块。只返回段落编号与类块名称，不要改写或复述原文。一段文字涉及几个类块时，归入最相关的一个。无法判断的段落标为「未归类」。\n\n类块：{类块}"

        /** Verbatim approved system prompt for 重新整理. */
        internal const val REWRITE_SYSTEM_TEMPLATE =
            "下面是一份小说文风提示词。请把它重新整理成下列类块，意思相同的内容合并成一处。\n\n只使用原文已有的写法，不增加新的内容。例句和原文独有的写法请保留。原文没有涉及的类块可以省去。不要说明使用场合。按下列类块与顺序输出：{类块}"

        private val EXPLICIT_UNASSIGNED_LABELS = setOf(
            "未归类",
            "无法归类",
            "无法判断",
            "无归属",
            "unassigned",
        )

        private val ATX_PREFIX_REGEX = Regex("""^#{1,6}[ \t]+""")
        private val NUMBER_PREFIX_REGEX = Regex("""^[0-9]+[.、:：)）][ \t]*""")
        private val BULLET_PREFIX_REGEX = Regex("""^[-*•+][ \t]+""")
        private val TABLE_SEP_REGEX = Regex("""^\|?[ \t]*:?-+:?[ \t]*(?:\|[ \t]*:?-+:?[ \t]*)+\|?$""")

        fun segments(text: String): List<DistillTextRange> =
            me.rerere.rikkihub.data.distill.segments(text)

        fun assemble(text: String, segments: List<DistillSplitSegment>): List<DistillSplitBlock> =
            me.rerere.rikkihub.data.distill.assemble(text, segments)

        internal fun buildClassifyMessages(
            text: String,
            ranges: List<DistillTextRange>,
            targets: List<DistillSplitTarget>,
        ): Pair<String, String> {
            val targetList = targets.joinToString("、") { it.title }
            val system = CLASSIFY_SYSTEM_TEMPLATE.replace("{类块}", targetList)
            val user = buildString {
                ranges.forEachIndexed { idx, range ->
                    if (idx > 0) append("\n\n")
                    val body = text.substring(range.start, range.end).trimEnd('\r', '\n')
                    append('[').append(idx + 1).append("] ").append(body)
                }
            }
            return system to user
        }

        internal fun buildRewriteMessages(
            text: String,
            targets: List<DistillSplitTarget>,
        ): Pair<String, String> {
            val targetList = targets.mapIndexed { idx, t -> "\n## ${idx + 1}. ${t.title}" }.joinToString("")
            val system = REWRITE_SYSTEM_TEMPLATE.replace("{类块}", targetList)
            return system to text
        }

        internal fun buildFinalState(
            operationId: String,
            request: DistillSplitRequest,
            baseRanges: List<DistillTextRange>,
            outcome: DistillGenerationOutcome,
        ): DistillSplitState {
            val raw = outcome.visibleText
            val isTruncatedOrUnconfirmed = outcome.status == DistillJobStatus.TRUNCATED ||
                outcome.status == DistillJobStatus.NEEDS_VERIFICATION ||
                outcome.status == DistillJobStatus.PARTIAL ||
                !outcome.outputConfirmed ||
                outcome.stopReason != null

            if (request.mode == DistillSplitMode.CLASSIFY) {
                val parsed = if (raw.isNotBlank()) {
                    parseClassifyOutput(request.text, baseRanges, request.targets, raw)
                } else {
                    null
                }
                val emptySegments = baseRanges.map {
                    DistillSplitSegment(start = it.start, end = it.end, target = null, conflicted = false)
                }

                if (outcome.canAutoApplyFirstExtract) {
                    return if (parsed != null && parsed.parsedAny) {
                        DistillSplitState(
                            operationId = operationId,
                            mode = request.mode,
                            status = DistillSplitStatus.COMPLETED,
                            segments = parsed.segments,
                            blocks = parsed.blocks,
                            rawText = raw,
                            usage = outcome.usage,
                            errorCode = null,
                        )
                    } else {
                        DistillSplitState(
                            operationId = operationId,
                            mode = request.mode,
                            status = DistillSplitStatus.FAILED,
                            segments = emptySegments,
                            blocks = emptyList(),
                            rawText = raw,
                            usage = outcome.usage,
                            errorCode = DistillErrorCodes.OUTPUT_INCOMPLETE,
                        )
                    }
                }

                if (isTruncatedOrUnconfirmed) {
                    val hasUsable = parsed != null && parsed.parsedAny
                    return DistillSplitState(
                        operationId = operationId,
                        mode = request.mode,
                        status = DistillSplitStatus.UNCONFIRMED,
                        segments = if (hasUsable) parsed.segments else emptySegments,
                        blocks = if (hasUsable) parsed.blocks else emptyList(),
                        rawText = raw,
                        usage = outcome.usage,
                        errorCode = outcome.errorCode ?: if (outcome.status == DistillJobStatus.TRUNCATED) {
                            DistillErrorCodes.OUTPUT_TRUNCATED
                        } else {
                            DistillErrorCodes.UNCONFIRMED_RESULT
                        },
                    )
                }

                return DistillSplitState(
                    operationId = operationId,
                    mode = request.mode,
                    status = DistillSplitStatus.FAILED,
                    segments = emptySegments,
                    blocks = emptyList(),
                    rawText = raw,
                    usage = outcome.usage,
                    errorCode = outcome.errorCode ?: DistillErrorCodes.UNKNOWN_ERROR,
                )
            }

            // REWRITE mode
            val rewriteBlocks = if (raw.isNotBlank()) {
                parseRewriteOutput(request.targets, raw)
            } else {
                emptyList()
            }

            if (outcome.canAutoApplyFirstExtract) {
                return if (rewriteBlocks.isNotEmpty()) {
                    DistillSplitState(
                        operationId = operationId,
                        mode = request.mode,
                        status = DistillSplitStatus.COMPLETED,
                        segments = emptyList(),
                        blocks = rewriteBlocks,
                        rawText = raw,
                        usage = outcome.usage,
                        errorCode = null,
                    )
                } else {
                    DistillSplitState(
                        operationId = operationId,
                        mode = request.mode,
                        status = DistillSplitStatus.FAILED,
                        segments = emptyList(),
                        blocks = emptyList(),
                        rawText = raw,
                        usage = outcome.usage,
                        errorCode = DistillErrorCodes.OUTPUT_INCOMPLETE,
                    )
                }
            }

            if (isTruncatedOrUnconfirmed) {
                return DistillSplitState(
                    operationId = operationId,
                    mode = request.mode,
                    status = DistillSplitStatus.UNCONFIRMED,
                    segments = emptyList(),
                    blocks = rewriteBlocks,
                    rawText = raw,
                    usage = outcome.usage,
                    errorCode = outcome.errorCode ?: if (outcome.status == DistillJobStatus.TRUNCATED) {
                        DistillErrorCodes.OUTPUT_TRUNCATED
                    } else {
                        DistillErrorCodes.UNCONFIRMED_RESULT
                    },
                )
            }

            return DistillSplitState(
                operationId = operationId,
                mode = request.mode,
                status = DistillSplitStatus.FAILED,
                segments = emptyList(),
                blocks = emptyList(),
                rawText = raw,
                usage = outcome.usage,
                errorCode = outcome.errorCode ?: DistillErrorCodes.UNKNOWN_ERROR,
            )
        }

        internal data class ClassifyParseResult(
            val segments: List<DistillSplitSegment>,
            val blocks: List<DistillSplitBlock>,
            val parsedAny: Boolean,
        )

        internal fun parseClassifyOutput(
            text: String,
            ranges: List<DistillTextRange>,
            targets: List<DistillSplitTarget>,
            rawOutput: String,
        ): ClassifyParseResult {
            val segCount = ranges.size
            if (segCount == 0) {
                return ClassifyParseResult(emptyList(), emptyList(), parsedAny = false)
            }

            val titleMap = LinkedHashMap<String, Int>()
            targets.forEachIndexed { idx, t ->
                val norm = normalizeLabel(t.title)
                if (norm.isNotEmpty() && norm !in titleMap) {
                    titleMap[norm] = idx
                }
            }

            val hasAssignment = BooleanArray(segCount)
            val assigned = arrayOfNulls<Int?>(segCount)
            val conflicted = BooleanArray(segCount)
            var recognizedCount = 0

            fun applyEntry(indices: List<Int>, rawLabel: String) {
                val cleaned = normalizeLabel(rawLabel)
                val targetIndex: Int?
                val recognized: Boolean
                val direct = titleMap[cleaned]
                if (direct != null) {
                    targetIndex = direct
                    recognized = true
                } else {
                    val strippedNum = normalizeLabel(cleaned.replaceFirst(NUMBER_PREFIX_REGEX, ""))
                    val afterNum = if (strippedNum.isNotEmpty()) titleMap[strippedNum] else null
                    if (afterNum != null) {
                        targetIndex = afterNum
                        recognized = true
                    } else if (cleaned.lowercase() in EXPLICIT_UNASSIGNED_LABELS) {
                        targetIndex = null
                        recognized = true
                    } else {
                        targetIndex = null
                        recognized = false
                    }
                }
                var hitInBounds = false
                for (oneBased in indices) {
                    if (oneBased !in 1..segCount) continue
                    hitInBounds = true
                    val idx = oneBased - 1
                    if (!hasAssignment[idx]) {
                        hasAssignment[idx] = true
                        assigned[idx] = targetIndex
                    } else if (assigned[idx] != targetIndex) {
                        conflicted[idx] = true
                        assigned[idx] = null
                    }
                }
                if (hitInBounds && recognized) {
                    recognizedCount++
                }
            }

            val jsonHandled = tryParseClassifyJson(rawOutput, segCount, ::applyEntry)
            if (!jsonHandled || recognizedCount == 0) {
                parseClassifyLines(rawOutput, segCount, ::applyEntry)
            }

            val finalSegments = ranges.mapIndexed { idx, range ->
                DistillSplitSegment(
                    start = range.start,
                    end = range.end,
                    target = if (conflicted[idx]) null else assigned[idx],
                    conflicted = conflicted[idx],
                )
            }
            val parsedAny = recognizedCount > 0
            val finalBlocks = if (parsedAny) assemble(text, finalSegments) else emptyList()
            return ClassifyParseResult(
                segments = finalSegments,
                blocks = finalBlocks,
                parsedAny = parsedAny,
            )
        }

        internal fun parseRewriteOutput(
            targets: List<DistillSplitTarget>,
            rawOutput: String,
        ): List<DistillSplitBlock> {
            if (rawOutput.isBlank()) return emptyList()
            val expected = targets.mapIndexed { idx, t ->
                DistillExpectedBlock(
                    blockId = idx.toString(),
                    key = t.key,
                    title = t.title,
                    shortIndex = idx + 1,
                )
            }
            val parsed = DistillPrompt.parseResultForExpectedBlocks(rawOutput, expected)
            val blocks = ArrayList<DistillSplitBlock>()
            val matchedByIndex = parsed.matched
                .mapNotNull { block ->
                    val idx = block.blockId.toIntOrNull() ?: return@mapNotNull null
                    val content = block.content.trim()
                    if (content.isEmpty()) null else idx to content
                }
                .sortedBy { it.first }
            for ((idx, content) in matchedByIndex) {
                blocks.add(DistillSplitBlock(target = idx, text = content))
            }
            val unassignedParts = parsed.unassigned.mapNotNull { seg ->
                val body = seg.content.trim().ifEmpty { seg.rawText.trim() }
                if (body.isEmpty()) return@mapNotNull null
                val heading = seg.heading?.trim().orEmpty()
                if (heading.isNotEmpty() && !body.startsWith(heading)) "$heading\n$body" else body
            }
            if (unassignedParts.isNotEmpty()) {
                blocks.add(DistillSplitBlock(target = null, text = unassignedParts.joinToString("\n\n")))
            }
            return blocks
        }

        private fun tryParseClassifyJson(
            rawOutput: String,
            maxIndex: Int,
            onEntry: (List<Int>, String) -> Unit,
        ): Boolean {
            val element = extractJsonElement(rawOutput) ?: return false
            when (element) {
                is JsonArray -> return consumeJsonArray(element, maxIndex, onEntry)
                is JsonObject -> {
                    val arrKey = listOf("segments", "items", "paragraphs", "results", "data")
                        .firstOrNull { element[it] is JsonArray }
                    if (arrKey != null) {
                        return consumeJsonArray(element[arrKey] as JsonArray, maxIndex, onEntry)
                    }
                    var consumed = false
                    for ((k, v) in element) {
                        val indices = parseIndexList(normalizeDigits(k), maxIndex)
                        val label = jsonLabelString(v)
                        if (indices.isNotEmpty() && label != null) {
                            onEntry(indices, label)
                            consumed = true
                        }
                    }
                    return consumed
                }
                else -> return false
            }
        }

        private fun consumeJsonArray(
            array: JsonArray,
            maxIndex: Int,
            onEntry: (List<Int>, String) -> Unit,
        ): Boolean {
            var consumed = false
            for (el in array) {
                when (el) {
                    is JsonPrimitive -> {
                        if (el.isString && parseSingleClassifyLine(el.content, maxIndex, onEntry)) {
                            consumed = true
                        }
                    }
                    is JsonObject -> {
                        val indices = extractJsonIndices(el, maxIndex)
                        val label = extractJsonLabel(el)
                        if (indices.isNotEmpty() && label != null) {
                            onEntry(indices, label)
                            consumed = true
                        }
                    }
                    else -> Unit
                }
            }
            return consumed
        }

        private fun extractJsonIndices(obj: JsonObject, maxIndex: Int): List<Int> {
            val keys = listOf(
                "index", "id", "segment", "paragraph", "line", "num", "number",
                "indices", "segments", "paragraphs", "range", "编号", "段落",
            )
            for (k in keys) {
                val v = obj[k] ?: continue
                if (v is JsonNull) continue
                when (v) {
                    is JsonPrimitive -> {
                        val list = parseIndexList(normalizeDigits(v.content), maxIndex)
                        if (list.isNotEmpty()) return list
                    }
                    is JsonArray -> {
                        val acc = ArrayList<Int>()
                        for (item in v) {
                            if (item is JsonPrimitive && item !is JsonNull) {
                                acc.addAll(parseIndexList(normalizeDigits(item.content), maxIndex))
                            }
                        }
                        if (acc.isNotEmpty()) return acc
                    }
                    else -> Unit
                }
            }
            return emptyList()
        }

        private fun extractJsonLabel(obj: JsonObject): String? {
            val keys = listOf(
                "target", "category", "block", "label", "class", "type",
                "title", "name", "类块", "分类", "归属",
            )
            for (k in keys) {
                val v = obj[k] ?: continue
                val text = jsonLabelString(v)
                if (text != null) return text
            }
            return null
        }

        private fun jsonLabelString(el: JsonElement): String? = when (el) {
            is JsonNull -> "未归类"
            is JsonPrimitive -> el.content
            else -> null
        }

        private fun extractJsonElement(raw: String): JsonElement? {
            val trimmed = raw.trim()
            if ((trimmed.startsWith('[') && trimmed.endsWith(']')) ||
                (trimmed.startsWith('{') && trimmed.endsWith('}'))
            ) {
                runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()?.let { return it }
            }
            val lines = splitLinesWithSpans(raw)
            var i = 0
            while (i < lines.size) {
                val fence = parseOpeningFence(raw, lines[i].start, lines[i].contentEnd)
                if (fence != null) {
                    var j = i + 1
                    while (j < lines.size && !isClosingFence(raw, lines[j].start, lines[j].contentEnd, fence)) {
                        j++
                    }
                    if (j > i + 1 && j < lines.size) {
                        val inner = raw.substring(lines[i + 1].start, lines[j - 1].contentEnd).trim()
                        if ((inner.startsWith('[') && inner.endsWith(']')) ||
                            (inner.startsWith('{') && inner.endsWith('}'))
                        ) {
                            runCatching { JsonInstant.parseToJsonElement(inner) }.getOrNull()?.let { return it }
                        }
                    }
                    i = j + 1
                } else {
                    i++
                }
            }
            return null
        }

        private fun parseClassifyLines(
            rawOutput: String,
            maxIndex: Int,
            onEntry: (List<Int>, String) -> Unit,
        ) {
            val lines = splitLinesWithSpans(rawOutput)
            for (line in lines) {
                val text = rawOutput.substring(line.start, line.contentEnd).trim()
                if (text.isEmpty()) continue
                if (parseOpeningFence(text, 0, text.length) != null) continue
                if (TABLE_SEP_REGEX.matches(text)) continue
                parseSingleClassifyLine(text, maxIndex, onEntry)
            }
        }

        private fun parseSingleClassifyLine(
            rawLine: String,
            maxIndex: Int,
            onEntry: (List<Int>, String) -> Unit,
        ): Boolean {
            val normalized = normalizeDigits(rawLine.trim())
            if (normalized.isEmpty()) return false

            // Handle Markdown table rows: `| [1] | 行文 |`
            if ('|' in normalized) {
                val cells = normalized.trim('|').split('|').map { it.trim() }.filter { it.isNotEmpty() }
                if (cells.size >= 2) {
                    val leftIndices = parseIndexList(stripIndexDecorators(cells[0]), maxIndex)
                    if (leftIndices.isNotEmpty()) {
                        onEntry(leftIndices, cells[1])
                        return true
                    }
                }
            }

            var line = normalized.replaceFirst(BULLET_PREFIX_REGEX, "").trim()
            // Strip optional markdown bold/code around the whole line prefix
            if (line.startsWith("**")) line = line.removePrefix("**").trimStart()
            if (line.startsWith("`")) line = line.removePrefix("`").trimStart()

            val parsed = scanIndexPrefixAndLabel(line, maxIndex) ?: return false
            onEntry(parsed.first, parsed.second)
            return true
        }

        private fun stripIndexDecorators(token: String): String {
            var s = token.trim()
            while (s.length >= 2) {
                val stripped = when {
                    s.startsWith("**") && s.endsWith("**") -> s.substring(2, s.length - 2)
                    s.startsWith("`") && s.endsWith("`") -> s.substring(1, s.length - 1)
                    s.startsWith("[") && s.endsWith("]") -> s.substring(1, s.length - 1)
                    s.startsWith("【") && s.endsWith("】") -> s.substring(1, s.length - 1)
                    s.startsWith("(") && s.endsWith(")") -> s.substring(1, s.length - 1)
                    s.startsWith("（") && s.endsWith("）") -> s.substring(1, s.length - 1)
                    else -> break
                }
                s = stripped.trim()
            }
            if (s.startsWith("段落")) s = s.removePrefix("段落").trim()
            else if (s.startsWith("第")) s = s.removePrefix("第").trim()
            else if (s.startsWith("段")) s = s.removePrefix("段").trim()
            if (s.endsWith("段")) s = s.removeSuffix("段").trim()
            return s
        }

        private fun scanIndexPrefixAndLabel(line: String, maxIndex: Int): Pair<List<Int>, String>? {
            var pos = 0
            val len = line.length

            fun skipWs() {
                while (pos < len && (line[pos] == ' ' || line[pos] == '\t')) pos++
            }

            // Optional leading word: 段落 / 第 / 段
            when {
                line.startsWith("段落", pos) -> pos += 2
                line.startsWith("第", pos) -> pos += 1
                line.startsWith("段", pos) -> pos += 1
            }
            skipWs()

            val indices = ArrayList<Int>()
            var parsedItem = false

            fun consumeOpenBracket(): Boolean {
                val startPos = pos
                while (pos < len && line[pos] in "[【(（`*") pos++
                return pos > startPos
            }

            fun consumeCloseBracket() {
                while (pos < len && line[pos] in "]】)）`*") pos++
            }

            fun readPositiveInt(): Int? {
                val start = pos
                var value = 0L
                while (pos < len && line[pos] in '0'..'9') {
                    value = (value * 10L + (line[pos] - '0')).coerceAtMost(Int.MAX_VALUE.toLong())
                    pos++
                }
                return if (pos > start) value.toInt() else null
            }

            while (pos < len) {
                val itemStart = pos
                consumeOpenBracket()
                skipWs()
                val first = readPositiveInt()
                if (first == null) {
                    pos = itemStart
                    break
                }
                skipWs()
                consumeCloseBracket()
                skipWs()

                // Check for range dash
                val afterFirst = pos
                val isDash = pos < len && line[pos] in "-–—~～至到"
                if (isDash) {
                    pos++
                    skipWs()
                    consumeOpenBracket()
                    skipWs()
                    val second = readPositiveInt()
                    if (second != null) {
                        skipWs()
                        consumeCloseBracket()
                        addRangeClamped(indices, first, second, maxIndex)
                        parsedItem = true
                    } else {
                        // Dash was actually the separator between index and label!
                        pos = afterFirst
                        indices.add(first)
                        parsedItem = true
                        break
                    }
                } else {
                    indices.add(first)
                    parsedItem = true
                }

                // Check if another index follows after a list delimiter (, ， 、 & 和)
                val afterItem = pos
                skipWs()
                if (pos < len && line[pos] in ",，、&和") {
                    val delimPos = pos
                    pos++
                    skipWs()
                    val peekPos = pos
                    while (pos < len && line[pos] in "[【(（`*") pos++
                    skipWs()
                    val hasNextDigit = pos < len && line[pos] in '0'..'9'
                    if (hasNextDigit) {
                        pos = peekPos
                        continue
                    } else {
                        // Delimiter (e.g. `1、行文`) is the separator before the label!
                        pos = delimPos
                        break
                    }
                } else {
                    pos = afterItem
                    break
                }
            }

            if (!parsedItem) return null

            skipWs()
            if (pos < len && line[pos] == '段') {
                pos++
            }
            consumeCloseBracket()

            val sepStart = pos
            skipWs()
            var consumedSep = pos > sepStart
            if (pos < len) {
                when {
                    line.startsWith("->", pos) || line.startsWith("=>", pos) -> {
                        pos += 2
                        consumedSep = true
                    }
                    line[pos] in ":：-–—→|.、)）]】" -> {
                        pos++
                        consumedSep = true
                    }
                }
            }
            skipWs()
            // Allow trailing bracket/sep combos like `[1]: 行文` or `1. - 行文`
            while (pos < len && line[pos] in ":：-–—→|") {
                pos++
                consumedSep = true
                skipWs()
            }

            if (!consumedSep || pos >= len) return null
            val label = line.substring(pos).trim()
            if (label.isEmpty()) return null
            return indices to label
        }

        private fun parseIndexList(raw: String, maxIndex: Int): List<Int> {
            val cleaned = raw.trim()
            if (cleaned.isEmpty()) return emptyList()
            val result = ArrayList<Int>()
            val parts = cleaned.split(',', '，', '、', '&', '和')
            for (part in parts) {
                val token = stripIndexDecorators(part)
                if (token.isEmpty()) return emptyList()
                val dashIdx = token.indexOfFirst { it in "-–—~～至到" }
                if (dashIdx > 0) {
                    val left = stripIndexDecorators(token.substring(0, dashIdx)).toIntOrNull() ?: return emptyList()
                    val right = stripIndexDecorators(token.substring(dashIdx + 1)).toIntOrNull() ?: return emptyList()
                    addRangeClamped(result, left, right, maxIndex)
                } else {
                    val single = token.toIntOrNull() ?: return emptyList()
                    result.add(single)
                }
            }
            return result
        }

        private fun addRangeClamped(out: MutableList<Int>, start: Int, end: Int, maxIndex: Int) {
            if (end < start || end < 1 || start > maxIndex) return
            val lo = start.coerceAtLeast(1)
            val hi = end.coerceAtMost(maxIndex)
            for (n in lo..hi) {
                out.add(n)
            }
        }

        private fun normalizeDigits(input: String): String {
            var changed = false
            for (ch in input) {
                if (ch in '\uFF10'..'\uFF19') {
                    changed = true
                    break
                }
            }
            if (!changed) return input
            val sb = StringBuilder(input.length)
            for (ch in input) {
                if (ch in '\uFF10'..'\uFF19') {
                    sb.append(('0'.code + (ch.code - 0xFF10)).toChar())
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        internal fun normalizeLabel(raw: String): String {
            var s = normalizeDigits(raw.trim())
            s = s.replaceFirst(ATX_PREFIX_REGEX, "").trim()
            while (s.isNotEmpty()) {
                val before = s
                s = s.trim()
                when {
                    s.startsWith("**") && s.endsWith("**") && s.length >= 4 -> s = s.substring(2, s.length - 2)
                    s.startsWith("__") && s.endsWith("__") && s.length >= 4 -> s = s.substring(2, s.length - 2)
                    s.startsWith("~~") && s.endsWith("~~") && s.length >= 4 -> s = s.substring(2, s.length - 2)
                    s.startsWith("`") && s.endsWith("`") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("*") && s.endsWith("*") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("_") && s.endsWith("_") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("【") && s.endsWith("】") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("「") && s.endsWith("」") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("『") && s.endsWith("』") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("[") && s.endsWith("]") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("\"") && s.endsWith("\"") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("'") && s.endsWith("'") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                    s.startsWith("“") && s.endsWith("”") && s.length >= 2 -> s = s.substring(1, s.length - 1)
                }
                s = s.trim().trim(':', '：')
                if (s == before) break
            }
            return s.trim()
        }
    }
}
