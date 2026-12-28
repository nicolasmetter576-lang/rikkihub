package me.rerere.rikkihub.data.distill

import me.rerere.tavern.token.TokenCounter
import kotlin.math.roundToInt

/**
 * Pure window-aware batching helpers for long-form prose extraction and verbatim evidence lookup,
 * plus analysis-only aggregation of completed prose batches.
 */
internal object ForgeBatches {

    private const val EXACT_TOKEN_CHARS = 64_000
    private const val SAMPLE_COUNT = 64
    private const val SAMPLE_CHARS = 1_000
    private const val NARROW_CHAR_WEIGHT = 0.25
    private const val MESSAGE_OVERHEAD_TOKENS = 16
    private const val PASSAGE_HEADER_TOKENS = 10
    private const val EXCERPT_HEADER_TOKENS = 12
    private const val PROSE_PASSAGE_TARGET_CHARS = 1_200
    private const val MIN_FALLBACK_BATCH_TOKENS = 256
    private const val MIN_SPLIT_TOKENS = 64

    private val PROSE_SOURCE_REGEX = Regex("""^extract_prose:([0-9]+)(?:[:#]|$)""")
    private val BATCH_INDEX_REGEX = Regex(""":b([0-9]+)(?:[:#]|$)""")

    /**
     * Plans `extract_prose` request(s) for 1-based [sourceNum] within [maxTokens].
     * Unknown window (`maxTokens == null`) or content that fits in a single request returns one
     * original request from [ForgeReview.request] without shrinking or altering authorized scope.
     */
    fun prose(
        ctx: ForgeContext,
        sourceNum: Int,
        maxTokens: Int?,
    ): List<ForgeRequest> {
        ForgeReviewSupport.validateSourcesAlign(ctx)
        val sourceIdx = sourceNum - 1
        if (sourceIdx !in ctx.draft.sources.indices || ctx.draft.sources[sourceIdx].kind != "prose") {
            throw ForgeFailure("no_prose_source", 400)
        }

        val proseSource = ctx.draft.sources[sourceIdx]
        val proseStyle = ctx.styles[sourceIdx]
        val slices = ForgeReviewSupport.resolveAuthorizedSlices(sourceNum, proseSource, proseStyle)
            .filter { it.text.isNotBlank() }

        val baseCtx = ctx.copy(
            command = ctx.command.copy(
                action = "extract_prose",
                stepId = "source:$sourceNum",
                itemIds = emptyList(),
            ),
        )
        if (slices.isEmpty() || maxTokens == null) {
            return listOf(ForgeReview.request(baseCtx))
        }

        // Measure exact system/header overhead via a 1-codepoint probe without duplicating prompts.
        val firstSlice = slices.first()
        val (cpStart, cpEnd) = firstNonBlankCodePoint(firstSlice.text)
        val probeText = firstSlice.text.substring(cpStart, cpEnd)
        val probeSpan = ForgeSpan(
            blockId = firstSlice.blockId,
            start = firstSlice.start + cpStart,
            end = firstSlice.start + cpEnd,
            quote = probeText,
            kind = "keep",
        )
        val probeReq = buildProseBatchRequest(ctx, sourceIdx, sourceNum, listOf(probeSpan))
        val probePartTokens = estimateTokens("### part 1\n$probeText")
        val fixedOverhead = estimateTokens(probeReq.system) +
            (estimateTokens(probeReq.user) - probePartTokens).coerceAtLeast(0) +
            MESSAGE_OVERHEAD_TOKENS

        val rawTextTokens = slices.sumOf { estimateTokens(it.text) }
        if (fixedOverhead + rawTextTokens <= maxTokens) {
            val single = ForgeReview.request(baseCtx)
            if (requestTokens(single) <= maxTokens) {
                return listOf(single)
            }
        }

        val materialBudget = resolveMaterialBudget(maxTokens, fixedOverhead)
        val pieces = ArrayList<Pair<ForgeSpan, Int>>()
        for (slice in slices) {
            val ranges = splitRangeByBudget(
                baseStart = slice.start,
                text = slice.text,
                title = slice.displayTitle,
                budget = materialBudget,
                tokenCost = ::proseChunkTokens,
            )
            for (range in ranges) {
                val subText = slice.text.substring(range.start - slice.start, range.end - slice.start)
                if (subText.isBlank()) continue
                val span = ForgeSpan(
                    blockId = slice.blockId,
                    start = range.start,
                    end = range.end,
                    quote = subText,
                    kind = "keep",
                )
                pieces.add(span to proseChunkTokens(subText))
            }
        }
        if (pieces.isEmpty()) {
            return listOf(ForgeReview.request(baseCtx))
        }

        val packed = packByBudget(pieces, materialBudget)
        if (packed.size <= 1) {
            return listOf(ForgeReview.request(baseCtx))
        }
        return packed.mapIndexed { index, spans ->
            buildProseBatchRequest(ctx, sourceIdx, sourceNum, spans)
                .copy(unitKey = "extract_prose:$sourceNum:b$index")
        }
    }

    /**
     * Plans `find_evidence` request(s) for [collected] authorized excerpts within [maxTokens].
     * Passes each batch to [ForgeCreation.request] via a temporary `materials` virtual step.
     */
    fun evidence(
        ctx: ForgeContext,
        collected: List<ForgeEvidence>,
        maxTokens: Int?,
    ): List<ForgeRequest> {
        val valid = collected.filter { it.quote.isNotBlank() }
        if (valid.isEmpty()) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
        }
        if (maxTokens == null) {
            return listOf(buildEvidenceBatchRequest(ctx, valid))
        }

        val first = valid.first()
        val (cpStart, cpEnd) = firstNonBlankCodePoint(first.quote)
        val probeEv = first.copy(
            quote = first.quote.substring(cpStart, cpEnd),
            start = -1,
            end = -1,
        )
        val probeReq = buildEvidenceBatchRequest(ctx, listOf(probeEv))
        val probePartTokens = estimateTokens("### part 1\n${probeEv.quote}")
        val fixedOverhead = estimateTokens(probeReq.system) +
            (estimateTokens(probeReq.user) - probePartTokens).coerceAtLeast(0) +
            MESSAGE_OVERHEAD_TOKENS

        val rawExcerptTokens = valid.sumOf { estimateTokens(it.quote) }
        if (fixedOverhead + rawExcerptTokens <= maxTokens) {
            val single = buildEvidenceBatchRequest(ctx, valid)
            if (requestTokens(single) <= maxTokens) {
                return listOf(single)
            }
        }

        val materialBudget = resolveMaterialBudget(maxTokens, fixedOverhead)
        val pieces = ArrayList<Pair<ForgeEvidence, Int>>(valid.size)
        for (ev in valid) {
            val headerTokens = EXCERPT_HEADER_TOKENS
            val quoteTokens = estimateTokens(ev.quote)
            if (headerTokens + quoteTokens <= materialBudget) {
                pieces.add(ev to (headerTokens + quoteTokens))
                continue
            }
            val quoteBudget = maxOf(MIN_SPLIT_TOKENS, materialBudget - headerTokens)
            val hasAnchor = ev.start >= 0 && ev.end >= ev.start && ev.end - ev.start == ev.quote.length
            val ranges = splitRangeByBudget(
                baseStart = 0,
                text = ev.quote,
                title = ev.sample,
                budget = quoteBudget,
                tokenCost = ::estimateTokens,
            )
            for (range in ranges) {
                val subText = ev.quote.substring(range.start, range.end)
                if (subText.isBlank()) continue
                val subEv = ev.copy(
                    quote = subText,
                    start = if (hasAnchor) ev.start + range.start else -1,
                    end = if (hasAnchor) ev.start + range.end else -1,
                )
                pieces.add(subEv to (headerTokens + estimateTokens(subText)))
            }
        }
        if (pieces.isEmpty()) {
            return listOf(buildEvidenceBatchRequest(ctx, valid))
        }

        val packed = packByBudget(pieces, materialBudget)
        if (packed.size <= 1) {
            return listOf(buildEvidenceBatchRequest(ctx, valid))
        }
        return packed.mapIndexed { index, batch ->
            buildEvidenceBatchRequest(ctx, batch)
                .copy(unitKey = "find_evidence:b$index")
        }
    }

    /**
     * Aggregates completed `extract_prose` batch steps per source into a single analysis-only
     * virtual `extract_prose` step with cross-batch unique item IDs and evidence citations,
     * preserving all other steps in [history].
     */
    fun combineProse(history: List<ForgeStep>): List<ForgeStep> {
        if (history.isEmpty()) return history

        val stepsBySource = LinkedHashMap<Int, MutableList<ForgeStep>>()
        val lastIndexBySource = HashMap<Int, Int>()
        val groupedIndices = HashSet<Int>()

        history.forEachIndexed { index, step ->
            if (step.kind != "extract_prose" || step.status != "done" || step.output == null) {
                return@forEachIndexed
            }
            val sourceNum = resolveProseSourceNum(step) ?: return@forEachIndexed
            stepsBySource.getOrPut(sourceNum) { ArrayList() }.add(step)
            lastIndexBySource[sourceNum] = index
            groupedIndices.add(index)
        }
        if (stepsBySource.isEmpty()) return history

        val replacementByLastIndex = HashMap<Int, ForgeStep>(stepsBySource.size)
        for ((sourceNum, rawSteps) in stepsBySource) {
            val latestByUnitKey = LinkedHashMap<String, ForgeStep>()
            for (step in rawSteps) {
                val existing = latestByUnitKey[step.unitKey]
                if (existing == null ||
                    step.seq > existing.seq ||
                    (step.seq == existing.seq && step.attempt >= existing.attempt)
                ) {
                    latestByUnitKey[step.unitKey] = step
                }
            }

            val ordered = latestByUnitKey.values.sortedWith(
                compareBy<ForgeStep>(
                    { parseBatchIndex(it.unitKey) ?: Int.MAX_VALUE },
                    { it.seq },
                    { it.attempt },
                    { it.id },
                ),
            )
            val anchorIndex = lastIndexBySource.getValue(sourceNum)
            if (ordered.size == 1 &&
                parseBatchIndex(ordered[0].unitKey) == null &&
                ordered[0].source == sourceNum
            ) {
                replacementByLastIndex[anchorIndex] = ordered[0]
                continue
            }

            replacementByLastIndex[anchorIndex] = buildCombinedProseStep(sourceNum, ordered)
        }

        val result = ArrayList<ForgeStep>(history.size)
        history.forEachIndexed { index, step ->
            val replacement = replacementByLastIndex[index]
            when {
                replacement != null -> result.add(replacement)
                index !in groupedIndices -> result.add(step)
            }
        }
        return result
    }

    private fun buildProseBatchRequest(
        ctx: ForgeContext,
        sourceIdx: Int,
        sourceNum: Int,
        spans: List<ForgeSpan>,
    ): ForgeRequest {
        val updatedSources = ctx.draft.sources.toMutableList()
        updatedSources[sourceIdx] = updatedSources[sourceIdx].copy(ranges = spans)
        val batchCtx = ctx.copy(
            draft = ctx.draft.copy(sources = updatedSources),
            command = ctx.command.copy(
                action = "extract_prose",
                stepId = "source:$sourceNum",
                itemIds = emptyList(),
            ),
        )
        return ForgeReview.request(batchCtx)
    }

    private fun buildEvidenceBatchRequest(
        ctx: ForgeContext,
        batch: List<ForgeEvidence>,
    ): ForgeRequest {
        val materialsStep = ForgeStep(
            id = "materials",
            runId = "",
            unitKey = "materials",
            attempt = 1,
            kind = "materials",
            status = "done",
            baseRevision = ctx.command.baseRevision,
            seq = 0,
            output = ForgeOutput(
                items = listOf(
                    ForgeItem(
                        id = "materials",
                        kind = "evidence",
                        title = "materials",
                        evidence = batch,
                    ),
                ),
            ),
        )
        val enrichedCtx = ctx.copy(
            command = ctx.command.copy(action = "find_evidence"),
            history = ctx.history + materialsStep,
        )
        return ForgeCreation.request(enrichedCtx)
    }

    private fun buildCombinedProseStep(
        sourceNum: Int,
        orderedBatches: List<ForgeStep>,
    ): ForgeStep {
        val combinedItems = ArrayList<ForgeItem>()
        val usedItemIds = HashSet<String>()
        var refCounter = 0

        orderedBatches.forEachIndexed { batchOrder, batchStep ->
            val batchIndex = parseBatchIndex(batchStep.unitKey) ?: batchOrder
            val rawItems = batchStep.output?.items.orEmpty()
            for (item in rawItems) {
                if (item.proposal.isBlank()) continue
                var ordinal = combinedItems.size + 1
                var uniqueId = "prose-$sourceNum-$ordinal"
                while (!usedItemIds.add(uniqueId)) {
                    ordinal++
                    uniqueId = "prose-$sourceNum-$ordinal"
                }

                val seenEvidence = HashSet<String>()
                val normalizedEvidence = ArrayList<ForgeEvidence>(item.evidence.size)
                for (ev in item.evidence) {
                    val normalized = ev.copy(
                        source = if (ev.source > 0) ev.source else sourceNum,
                        stepId = ev.stepId?.takeIf { it.isNotBlank() } ?: batchStep.id,
                    )
                    val evKey = "${normalized.source}|${normalized.blockId}|${normalized.start}|${normalized.end}|${normalized.quote}|${normalized.stepId}"
                    if (seenEvidence.add(evKey)) {
                        normalizedEvidence.add(normalized)
                    }
                }

                val details = LinkedHashMap<String, String>(item.details.size + 3)
                details.putAll(item.details)
                details["source"] = sourceNum.toString()
                details["batchIndex"] = batchIndex.toString()
                details["batchStepId"] = batchStep.id
                if ("ref" in details) {
                    refCounter++
                    details["ref"] = refCounter.toString()
                }
                if (item.id.isNotBlank() && item.id != uniqueId) {
                    details["originItemId"] = item.id
                }

                combinedItems.add(
                    item.copy(
                        id = uniqueId,
                        evidence = normalizedEvidence,
                        details = details,
                    ),
                )
            }
        }

        val latest = orderedBatches.maxWith(compareBy<ForgeStep>({ it.seq }, { it.attempt }))
        val combinedText = orderedBatches.mapNotNull { it.output?.text?.takeIf(String::isNotBlank) }
            .joinToString("\n\n")
        val combinedUsage = orderedBatches.mapNotNull { it.output?.usage }
            .fold(DistillJobUsage()) { acc, u -> acc + u }
        val combinedWarnings = orderedBatches.flatMap { it.output?.warnings.orEmpty() }.distinct()

        return ForgeStep(
            id = "extract_prose:$sourceNum:combined",
            runId = latest.runId,
            unitKey = "extract_prose:$sourceNum",
            attempt = latest.attempt,
            kind = "extract_prose",
            status = "done",
            baseRevision = latest.baseRevision,
            seq = latest.seq,
            source = sourceNum,
            model = latest.model,
            output = ForgeOutput(
                text = combinedText,
                items = combinedItems,
                partial = orderedBatches.any { it.output?.partial == true },
                usage = combinedUsage,
                warnings = combinedWarnings,
            ),
            start = 0,
            end = combinedText.length,
            total = combinedText.length,
        )
    }

    private fun resolveProseSourceNum(step: ForgeStep): Int? =
        step.source?.takeIf { it > 0 }
            ?: PROSE_SOURCE_REGEX.find(step.unitKey)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }

    private fun parseBatchIndex(unitKey: String): Int? =
        BATCH_INDEX_REGEX.find(unitKey)?.groupValues?.get(1)?.toIntOrNull()

    private fun resolveMaterialBudget(maxTokens: Int, fixedOverhead: Int): Int {
        val remaining = maxTokens - fixedOverhead
        return if (remaining > 0) remaining else maxOf(MIN_FALLBACK_BATCH_TOKENS, maxTokens / 2)
    }

    private fun splitRangeByBudget(
        baseStart: Int,
        text: String,
        title: String,
        budget: Int,
        tokenCost: (String) -> Int,
    ): List<DistillTextRange> {
        val fullRange = DistillTextRange(baseStart, baseStart + text.length)
        val initialTokens = tokenCost(text)
        if (initialTokens <= budget || text.length <= 2) return listOf(fullRange)

        val pending = ArrayDeque<DistillTextRange>()
        pending.add(fullRange)
        val result = ArrayList<DistillTextRange>()

        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            val subText = text.substring(current.start - baseStart, current.end - baseStart)
            if (subText.isBlank()) continue
            val tokens = tokenCost(subText)
            if (tokens <= budget || current.length <= 2) {
                result.add(current)
                continue
            }
            val section = DistillMaterialSection(
                title = title,
                preview = "",
                level = 0,
                start = current.start,
                end = current.end,
                tokens = tokens,
                supplement = false,
                selected = true,
            )
            val plans = DistillBatching.planForRanges(
                sections = listOf(section),
                ranges = listOf(current),
                maxTokens = budget,
                maxChapters = null,
            ) { range ->
                text.substring(range.start - baseStart, range.end - baseStart)
            }
            val subRanges = plans.flatMap { it.ranges }.filter { !it.isEmpty }
            if (subRanges.size <= 1 || subRanges.any { it.length >= current.length }) {
                result.add(current)
            } else {
                for (i in subRanges.lastIndex downTo 0) {
                    pending.addFirst(subRanges[i])
                }
            }
        }
        return result
    }

    private fun <T> packByBudget(
        items: List<Pair<T, Int>>,
        budget: Int,
    ): List<List<T>> {
        val batches = ArrayList<List<T>>()
        var current = ArrayList<T>()
        var currentTokens = 0

        for ((item, tokens) in items) {
            if (current.isNotEmpty() && currentTokens + tokens > budget) {
                batches.add(current)
                current = ArrayList()
                currentTokens = 0
            }
            current.add(item)
            currentTokens += tokens
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }

    private fun proseChunkTokens(text: String): Int {
        val passageCount = maxOf(1, (text.length + PROSE_PASSAGE_TARGET_CHARS - 1) / PROSE_PASSAGE_TARGET_CHARS)
        return estimateTokens(text) + passageCount * PASSAGE_HEADER_TOKENS
    }

    private fun requestTokens(request: ForgeRequest): Int =
        estimateTokens(request.system) + estimateTokens(request.user) + MESSAGE_OVERHEAD_TOKENS

    private fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        if (text.length <= EXACT_TOKEN_CHARS) return TokenCounter.count(text)
        val step = text.length / SAMPLE_COUNT
        var sampledTokens = 0
        var sampledWeight = 0.0
        for (i in 0 until SAMPLE_COUNT) {
            val start = DistillEditing.snapSurrogateOffset(text, i * step, biasForward = false)
            val end = DistillEditing.snapSurrogateOffset(
                text,
                (start + SAMPLE_CHARS).coerceAtMost(text.length),
                biasForward = false,
            )
            if (end <= start) continue
            sampledTokens += TokenCounter.count(text.substring(start, end))
            sampledWeight += charWeight(text, start, end)
        }
        if (sampledWeight <= 0.0) return TokenCounter.count(text)
        val totalWeight = charWeight(text, 0, text.length)
        return (totalWeight * (sampledTokens / sampledWeight)).roundToInt().coerceAtLeast(1)
    }

    private fun charWeight(text: String, start: Int, end: Int): Double {
        var wide = 0
        for (i in start until end) {
            if (text[i].code >= 0x2E80) wide++
        }
        return wide + (end - start - wide) * NARROW_CHAR_WEIGHT
    }

    private fun firstNonBlankCodePoint(text: String): Pair<Int, Int> {
        val pos = text.indexOfFirst { !it.isWhitespace() }
        val end = if (pos + 1 < text.length && text[pos].isHighSurrogate() && text[pos + 1].isLowSurrogate()) {
            pos + 2
        } else {
            pos + 1
        }
        return pos to end
    }
}
