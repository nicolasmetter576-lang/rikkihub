package me.rerere.rikkihub.data.distill

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkihub.utils.JsonInstant

internal object ForgeReviewSupport {

    private const val MIN_VERBATIM_LOCK_CHARS = 10
    private const val MAX_LCS_LINES = 350
    private const val PROSE_PASSAGE_TARGET_CHARS = 1200

    data class AuthorizedSlice(
        val source: Int,
        val blockId: String,
        val blockKey: String?,
        val blockTitle: String,
        val displayTitle: String,
        val start: Int,
        val end: Int,
        val text: String,
        val isFullBlock: Boolean,
    )

    data class SpanLock(
        val blockId: String,
        val start: Int,
        val end: Int,
        val text: String,
    )

    data class LockProfile(
        val wholeLockedBlockIds: Set<String>,
        val spanLocksByBlock: Map<String, List<SpanLock>>,
        val keepMarksByBlock: Map<String, List<ForgeSpan>>,
        val commentMarksByBlock: Map<String, List<ForgeSpan>>,
        val wholeDeleteBlockIds: Set<String>,
    ) {
        fun isWholeLocked(blockId: String): Boolean = blockId in wholeLockedBlockIds
        fun hasAnyLock(blockId: String): Boolean =
            blockId in wholeLockedBlockIds || !spanLocksByBlock[blockId].isNullOrEmpty()
        fun hasKeep(blockId: String): Boolean = !keepMarksByBlock[blockId].isNullOrEmpty()
    }

    data class MarkerEntry(
        val token: String,
        val number: Int,
        val blockId: String,
        val text: String,
    )

    data class MarkedSliceResult(
        val markedText: String,
        val markers: List<MarkerEntry>,
        val fullyLocked: Boolean,
    )

    data class LockRestoreResult(
        val restoredText: String,
        val violations: List<String>,
    ) {
        val valid: Boolean get() = violations.isEmpty()
    }

    // ---- Source & Scope Authorization ----

    fun validateSourcesAlign(ctx: ForgeContext) {
        if (ctx.draft.sources.isEmpty() || ctx.styles.isEmpty()) {
            throw ForgeFailure(DistillErrorCodes.EMPTY_SOURCE, 400)
        }
        if (ctx.draft.sources.size != ctx.styles.size) {
            throw ForgeFailure(DistillErrorCodes.SOURCE_MISMATCH, 400)
        }
    }

    fun isStyleSource(source: ForgeSource): Boolean =
        source.kind.isBlank() || source.kind == "style"

    fun buildDisplayTitles(blocks: List<DistillBlock>): Map<String, String> {
        val titleCounts = blocks.groupingBy { it.title.trim() }.eachCount()
        val seen = HashMap<String, Int>()
        val result = LinkedHashMap<String, String>(blocks.size)
        for (block in blocks) {
            val base = block.title.trim().ifEmpty { block.key?.let(DistillBlockKey::defaultTitle) ?: block.id }
            val count = titleCounts[block.title.trim()] ?: 1
            result[block.id] = if (count > 1) {
                val ordinal = (seen[block.title.trim()] ?: 0) + 1
                seen[block.title.trim()] = ordinal
                "$base (#$ordinal)"
            } else {
                base
            }
        }
        return result
    }

    /**
     * Resolve strictly authorized slices for a single source.
     * Disabled blocks, unselected blockIds, and text outside explicit ranges are never emitted.
     */
    fun resolveAuthorizedSlices(
        sourceNum: Int,
        source: ForgeSource,
        style: ForgeStyle,
    ): List<AuthorizedSlice> {
        val blocks = effectiveSourceBlocks(source, style)
        if (blocks.isEmpty()) return emptyList()

        val displayTitles = buildDisplayTitles(blocks)
        val allowedBlockIds = source.blockIds?.toHashSet()
        val eligibleBlocks = if (isStyleSource(source)) {
            blocks.filter { block ->
                block.enabled && (allowedBlockIds == null || block.id in allowedBlockIds)
            }
        } else {
            blocks.filter { block ->
                allowedBlockIds == null || block.id in allowedBlockIds
            }
        }
        if (eligibleBlocks.isEmpty()) return emptyList()

        val preSlicedBySources = !isStyleSource(source) &&
            (source.materialId != null || (source.text.isEmpty() && source.styleId.isNotBlank()))

        if (source.ranges.isEmpty() || preSlicedBySources) {
            return eligibleBlocks.map { block ->
                AuthorizedSlice(
                    source = sourceNum,
                    blockId = block.id,
                    blockKey = block.key,
                    blockTitle = block.title,
                    displayTitle = displayTitles[block.id] ?: block.title,
                    start = 0,
                    end = block.content.length,
                    text = block.content,
                    isFullBlock = true,
                )
            }
        }

        val blockById = eligibleBlocks.associateBy { it.id }
        val blockOrder = eligibleBlocks.withIndex().associate { it.value.id to it.index }
        val rawByBlock = LinkedHashMap<String, MutableList<Pair<Int, Int>>>()

        for (span in source.ranges) {
            val block = resolveRangeBlock(span, source, eligibleBlocks, blockById)
                ?: throw ForgeFailure(DistillErrorCodes.RANGES_NEED_REVIEW, 400)
            val content = block.content
            val rawStart = minOf(span.start, span.end)
            val rawEnd = maxOf(span.start, span.end)
            if (rawStart < 0 || rawEnd > content.length) {
                throw ForgeFailure(DistillErrorCodes.RANGES_NEED_REVIEW, 400)
            }
            val start = DistillEditing.snapSurrogateOffset(content, rawStart, biasForward = false)
            val end = DistillEditing.snapSurrogateOffset(content, rawEnd, biasForward = true)
            if (start != rawStart || end != rawEnd || start >= end) {
                throw ForgeFailure(DistillErrorCodes.RANGES_NEED_REVIEW, 400)
            }
            val slice = content.substring(start, end)
            if (span.quote.isNotEmpty() && slice != span.quote) {
                throw ForgeFailure(DistillErrorCodes.RANGES_NEED_REVIEW, 400)
            }
            rawByBlock.getOrPut(block.id) { mutableListOf() }.add(start to end)
        }

        val orderedBlockIds = rawByBlock.keys.sortedBy { blockOrder[it] ?: Int.MAX_VALUE }
        val slices = ArrayList<AuthorizedSlice>()
        for (blockId in orderedBlockIds) {
            val block = blockById[blockId] ?: continue
            val merged = mergeRanges(rawByBlock.getValue(blockId))
            for ((start, end) in merged) {
                val text = block.content.substring(start, end)
                slices.add(
                    AuthorizedSlice(
                        source = sourceNum,
                        blockId = block.id,
                        blockKey = block.key,
                        blockTitle = block.title,
                        displayTitle = displayTitles[block.id] ?: block.title,
                        start = start,
                        end = end,
                        text = text,
                        isFullBlock = start == 0 && end == block.content.length,
                    ),
                )
            }
        }
        return slices
    }

    private fun effectiveSourceBlocks(source: ForgeSource, style: ForgeStyle): List<DistillBlock> {
        if (style.blocks.isNotEmpty()) return style.blocks
        if (!isStyleSource(source) && source.text.isNotEmpty()) {
            val id = source.kind.ifBlank { "text" }
            return listOf(
                DistillBlock(
                    id = id,
                    key = null,
                    title = source.name.ifBlank { id },
                    content = source.text,
                    enabled = true,
                    orderIndex = 0,
                ),
            )
        }
        return emptyList()
    }

    private fun resolveRangeBlock(
        span: ForgeSpan,
        source: ForgeSource,
        eligibleBlocks: List<DistillBlock>,
        blockById: Map<String, DistillBlock>,
    ): DistillBlock? {
        blockById[span.blockId]?.let { return it }
        if (!isStyleSource(source) && eligibleBlocks.size == 1 &&
            (span.blockId.isBlank() || span.blockId == source.kind)
        ) {
            return eligibleBlocks.single()
        }
        return null
    }

    /** Split long prose into paragraph-aligned passages with exact UTF-16 base offsets. */
    fun splitProsePassages(slices: List<AuthorizedSlice>): List<AuthorizedSlice> {
        val result = ArrayList<AuthorizedSlice>()
        for (slice in slices) {
            if (slice.text.length <= PROSE_PASSAGE_TARGET_CHARS) {
                if (slice.text.isNotBlank()) result.add(slice)
                continue
            }
            val text = slice.text
            var cursor = 0
            var chunkStart = 0
            while (cursor < text.length) {
                val nextBreak = text.indexOf("\n\n", cursor)
                val paraEnd = if (nextBreak < 0) text.length else nextBreak + 2
                val currentLen = paraEnd - chunkStart
                if (currentLen >= PROSE_PASSAGE_TARGET_CHARS || nextBreak < 0) {
                    val trimmedRange = trimBlankOffsets(text, chunkStart, paraEnd)
                    if (trimmedRange != null) {
                        val (localStart, localEnd) = trimmedRange
                        result.add(
                            slice.copy(
                                start = slice.start + localStart,
                                end = slice.start + localEnd,
                                text = text.substring(localStart, localEnd),
                                isFullBlock = false,
                            ),
                        )
                    }
                    chunkStart = paraEnd
                }
                cursor = paraEnd
            }
        }
        return result
    }

    private fun trimBlankOffsets(text: String, start: Int, end: Int): Pair<Int, Int>? {
        var s = start
        var e = end
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        return if (s < e) s to e else null
    }

    private fun mergeRanges(ranges: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (ranges.size <= 1) return ranges
        val sorted = ranges.sortedBy { it.first }
        val merged = ArrayList<Pair<Int, Int>>(sorted.size)
        for ((start, end) in sorted) {
            val last = merged.lastOrNull()
            if (last != null && start <= last.second) {
                merged[merged.lastIndex] = last.first to maxOf(last.second, end)
            } else {
                merged.add(start to end)
            }
        }
        return merged
    }

    // ---- Locks & Mutual Exclusion ----

    private sealed interface ClassifiedMark {
        data object Whole : ClassifiedMark
        data class Span(val start: Int, val end: Int) : ClassifiedMark
    }

    private data class SourceWholeLock(
        val sourceIdx: Int,
        val targetKey: String,
        val content: String,
    )

    private data class SourceSpanLock(
        val sourceIdx: Int,
        val targetKey: String,
        val text: String,
    )

    fun checkLocks(
        sources: List<ForgeSource>,
        styles: List<ForgeStyle>,
        marks: List<ForgeSpan>,
    ) {
        for (mark in marks) {
            if (mark.kind != "lock") continue
            val index = styles.indexOfFirst { style -> style.blocks.any { it.id == mark.blockId } }
            if (index < 0) throw ForgeFailure("lock_out_of_sync", 409)
            val style = styles[index]
            val source = sources.getOrNull(index)
            val block = style.blocks.first { it.id == mark.blockId }
            if (!block.enabled || source?.blockIds?.contains(block.id) == false) continue
            val whole = mark.start == 0 && mark.end == 0
            if (!whole && mark.quote.isEmpty() && source != null && source.revision > 0 &&
                source.versionId == null && source.candidateId == null && source.revision != style.revision
            ) throw ForgeFailure("lock_out_of_sync", 409)
            val located = classifyMarkSpan(block.content, mark) ?: throw ForgeFailure("lock_out_of_sync", 409)
            if (located is ClassifiedMark.Span && source != null && source.ranges.isNotEmpty()) {
                val slices = resolveAuthorizedSlices(index + 1, source, style).filter { it.blockId == block.id }
                if (slices.any { located.start < it.end && located.end > it.start } &&
                    slices.none { located.start >= it.start && located.end <= it.end }
                ) throw ForgeFailure(DistillErrorCodes.RANGES_NEED_REVIEW, 409)
            }
        }
    }

    fun resolveLocks(
        primaryStyle: ForgeStyle,
        marks: List<ForgeSpan>,
        secondaryStyles: List<ForgeStyle> = emptyList(),
    ): LockProfile {
        val primaryById = primaryStyle.blocks.associateBy { it.id }
        val wholeLocked = LinkedHashSet<String>()
        val rawSpanLocks = LinkedHashMap<String, MutableList<Pair<Int, Int>>>()
        val wholeDelete = LinkedHashSet<String>()
        val rawSpanDeletes = LinkedHashMap<String, MutableList<Pair<Int, Int>>>()
        val keepByBlock = LinkedHashMap<String, MutableList<ForgeSpan>>()
        val commentByBlock = LinkedHashMap<String, MutableList<ForgeSpan>>()

        for (mark in marks) {
            val block = primaryById[mark.blockId] ?: continue
            val content = block.content
            when (mark.kind) {
                "lock" -> {
                    when (val classified = classifyMarkSpan(content, mark)) {
                        ClassifiedMark.Whole -> wholeLocked.add(block.id)
                        is ClassifiedMark.Span ->
                            rawSpanLocks.getOrPut(block.id) { mutableListOf() }.add(classified.start to classified.end)
                        null -> throw ForgeFailure("lock_out_of_sync", 409)
                    }
                }
                "delete" -> {
                    when (val classified = classifyMarkSpan(content, mark)) {
                        ClassifiedMark.Whole -> wholeDelete.add(block.id)
                        is ClassifiedMark.Span ->
                            rawSpanDeletes.getOrPut(block.id) { mutableListOf() }.add(classified.start to classified.end)
                        null -> Unit
                    }
                }
                "keep" -> keepByBlock.getOrPut(block.id) { mutableListOf() }.add(mark)
                "comment" -> commentByBlock.getOrPut(block.id) { mutableListOf() }.add(mark)
            }
        }

        // Whole-block lock vs delete mutual exclusion.
        for (blockId in wholeLocked) {
            if (blockId in wholeDelete || !rawSpanDeletes[blockId].isNullOrEmpty()) {
                throw ForgeFailure("lock_delete_conflict", 400)
            }
        }

        val spanLocksByBlock = LinkedHashMap<String, List<SpanLock>>()
        for ((blockId, spans) in rawSpanLocks) {
            if (blockId in wholeLocked) continue
            if (blockId in wholeDelete) {
                throw ForgeFailure("lock_delete_conflict", 400)
            }
            val block = primaryById.getValue(blockId)
            val mergedLocks = mergeRanges(spans)
            val deletes = rawSpanDeletes[blockId].orEmpty()
            for ((ls, le) in mergedLocks) {
                if (deletes.any { (ds, de) -> ls < de && ds < le }) {
                    throw ForgeFailure("lock_delete_conflict", 400)
                }
            }
            spanLocksByBlock[blockId] = mergedLocks.map { (start, end) ->
                SpanLock(blockId = blockId, start = start, end = end, text = block.content.substring(start, end))
            }
        }

        // Cross-source mutually exclusive locks across primary and all secondary styles
        // (matching by built-in key or custom block title).
        if (secondaryStyles.isNotEmpty()) {
            val secondaryBlocksById = LinkedHashMap<String, MutableList<Pair<Int, DistillBlock>>>()
            secondaryStyles.forEachIndexed { idx, sec ->
                val sourceIdx = idx + 1
                for (block in sec.blocks) {
                    secondaryBlocksById.getOrPut(block.id) { mutableListOf() }.add(sourceIdx to block)
                }
            }

            val allWholeLocks = ArrayList<SourceWholeLock>()
            val allSpanLocks = ArrayList<SourceSpanLock>()

            for (blockId in wholeLocked) {
                val block = primaryById[blockId] ?: continue
                val key = lockTargetKey(block) ?: continue
                allWholeLocks.add(SourceWholeLock(sourceIdx = 0, targetKey = key, content = block.content))
            }
            for ((blockId, locks) in spanLocksByBlock) {
                val block = primaryById[blockId] ?: continue
                val key = lockTargetKey(block) ?: continue
                for (lock in locks) {
                    allSpanLocks.add(SourceSpanLock(sourceIdx = 0, targetKey = key, text = lock.text))
                }
            }

            val secWholeLocked = HashSet<Pair<Int, String>>()
            val secSpanLocks = LinkedHashMap<Pair<Int, String>, MutableList<Pair<Int, Int>>>()
            val secWholeDeleted = HashSet<Pair<Int, String>>()
            val secSpanDeletes = LinkedHashMap<Pair<Int, String>, MutableList<Pair<Int, Int>>>()

            for (mark in marks) {
                if (mark.blockId in primaryById) continue
                val candidates = secondaryBlocksById[mark.blockId] ?: continue
                for ((sourceIdx, secBlock) in candidates) {
                    val blockKey = sourceIdx to secBlock.id
                    when (mark.kind) {
                        "lock" -> {
                            when (val classified = classifyMarkSpan(secBlock.content, mark)) {
                                ClassifiedMark.Whole -> {
                                    secWholeLocked.add(blockKey)
                                    lockTargetKey(secBlock)?.let { tk ->
                                        allWholeLocks.add(SourceWholeLock(sourceIdx, tk, secBlock.content))
                                    }
                                }
                                is ClassifiedMark.Span -> {
                                    secSpanLocks.getOrPut(blockKey) { mutableListOf() }
                                        .add(classified.start to classified.end)
                                    lockTargetKey(secBlock)?.let { tk ->
                                        allSpanLocks.add(
                                            SourceSpanLock(
                                                sourceIdx = sourceIdx,
                                                targetKey = tk,
                                                text = secBlock.content.substring(classified.start, classified.end),
                                            ),
                                        )
                                    }
                                }
                                null -> throw ForgeFailure("lock_out_of_sync", 409)
                            }
                        }
                        "delete" -> {
                            when (val classified = classifyMarkSpan(secBlock.content, mark)) {
                                ClassifiedMark.Whole -> secWholeDeleted.add(blockKey)
                                is ClassifiedMark.Span ->
                                    secSpanDeletes.getOrPut(blockKey) { mutableListOf() }
                                        .add(classified.start to classified.end)
                                null -> Unit
                            }
                        }
                    }
                }
            }

            for (blockKey in secWholeLocked) {
                if (blockKey in secWholeDeleted || !secSpanDeletes[blockKey].isNullOrEmpty()) {
                    throw ForgeFailure("lock_delete_conflict", 400)
                }
            }
            for ((blockKey, spans) in secSpanLocks) {
                if (blockKey in secWholeDeleted) {
                    throw ForgeFailure("lock_delete_conflict", 400)
                }
                val deletes = secSpanDeletes[blockKey].orEmpty()
                for ((ls, le) in spans) {
                    if (deletes.any { (ds, de) -> ls < de && ds < le }) {
                        throw ForgeFailure("lock_delete_conflict", 400)
                    }
                }
            }

            for (i in allWholeLocks.indices) {
                val a = allWholeLocks[i]
                if (a.content.isBlank()) continue
                for (j in i + 1 until allWholeLocks.size) {
                    val b = allWholeLocks[j]
                    if (a.sourceIdx != b.sourceIdx &&
                        a.targetKey == b.targetKey &&
                        b.content.isNotBlank() &&
                        a.content.trim() != b.content.trim()
                    ) {
                        throw ForgeFailure("mutually_exclusive_locks", 409)
                    }
                }
                for (span in allSpanLocks) {
                    if (a.sourceIdx != span.sourceIdx &&
                        a.targetKey == span.targetKey &&
                        span.text.isNotBlank() &&
                        span.text !in a.content
                    ) {
                        throw ForgeFailure("mutually_exclusive_locks", 409)
                    }
                }
            }
        }

        return LockProfile(
            wholeLockedBlockIds = wholeLocked,
            spanLocksByBlock = spanLocksByBlock,
            keepMarksByBlock = keepByBlock,
            commentMarksByBlock = commentByBlock,
            wholeDeleteBlockIds = wholeDelete,
        )
    }

    private fun lockTargetKey(block: DistillBlock): String? =
        block.key?.takeIf { it.isNotBlank() }?.let { "k:$it" }
            ?: block.title.trim().takeIf { it.isNotEmpty() }?.let { "t:$it" }

    /**
     * Strictly classify a mark as whole-block or exact span.
     * - Whole-block sentinels verify [ForgeSpan.quote] against [content] when quote is non-empty.
     * - Out-of-bounds or mismatched span locks return null and are NEVER upgraded to whole-block locks.
     */
    private fun classifyMarkSpan(content: String, span: ForgeSpan): ClassifiedMark? {
        if (span.start < 0 || (span.start == 0 && span.end == 0)) {
            return if (span.quote.isEmpty() || span.quote == content) ClassifiedMark.Whole else null
        }
        val located = locateMarkSpan(content, span) ?: return null
        val (start, end) = located
        return if (start == 0 && end == content.length) {
            ClassifiedMark.Whole
        } else {
            ClassifiedMark.Span(start, end)
        }
    }

    private fun locateMarkSpan(content: String, span: ForgeSpan): Pair<Int, Int>? {
        val rawStart = minOf(span.start, span.end)
        val rawEnd = maxOf(span.start, span.end)
        if (rawStart in 0..content.length && rawEnd in rawStart..content.length) {
            val s = DistillEditing.snapSurrogateOffset(content, rawStart, biasForward = false)
            val e = DistillEditing.snapSurrogateOffset(content, rawEnd, biasForward = true)
            if (s != rawStart || e != rawEnd) return null
            if (s < e) {
                if (span.quote.isEmpty() || content.substring(s, e) == span.quote) {
                    return s to e
                }
            }
        }
        if (span.quote.isNotEmpty()) {
            val found = singleOccurrence(content, span.quote)
            if (found != null) {
                val end = found + span.quote.length
                if (DistillEditing.snapSurrogateOffset(content, found) != found ||
                    DistillEditing.snapSurrogateOffset(content, end) != end
                ) return null
                return found to end
            }
        }
        return null
    }

    // ---- Collision-Free Lock Marker Protocol (shared DistillLockMarkers) ----

    fun parseMarkerNumber(token: String, word: String): Int? =
        DistillLockMarkers.exactMarker(word).matchEntire(token)?.let(DistillLockMarkers::number)

    fun applyLockMarkers(
        slice: AuthorizedSlice,
        spanLocks: List<SpanLock>,
        word: String,
        startNumber: Int,
    ): MarkedSliceResult {
        if (spanLocks.isEmpty()) {
            return MarkedSliceResult(slice.text, emptyList(), fullyLocked = false)
        }
        val overlapping = spanLocks.filter { it.start < slice.end && it.end > slice.start }
        if (overlapping.isEmpty()) {
            return MarkedSliceResult(slice.text, emptyList(), fullyLocked = false)
        }
        if (overlapping.any { it.start <= slice.start && it.end >= slice.end }) {
            return MarkedSliceResult(slice.text, emptyList(), fullyLocked = true)
        }
        if (overlapping.any { it.start < slice.start || it.end > slice.end }) {
            throw ForgeFailure("lock_range_boundary_conflict", 409)
        }

        val markers = ArrayList<MarkerEntry>(overlapping.size)
        val out = StringBuilder(slice.text.length)
        var cursor = slice.start
        var number = startNumber
        for (lock in overlapping.sortedBy { it.start }) {
            out.append(slice.text, cursor - slice.start, lock.start - slice.start)
            val token = DistillLockMarkers.marker(word, number)
            markers.add(MarkerEntry(token = token, number = number, blockId = slice.blockId, text = lock.text))
            out.append(token)
            cursor = lock.end
            number++
        }
        out.append(slice.text, cursor - slice.start, slice.text.length)
        return MarkedSliceResult(out.toString(), markers, fullyLocked = false)
    }

    /**
     * Validate and restore lock markers for one returned block in a single non-recursive pass.
     * Any missing, duplicated, moved, or unknown marker is reported as a violation so the caller
     * refuses to silently overwrite locked text.
     */
    fun verifyAndRestoreLocks(
        rawBlockText: String,
        blockId: String,
        ownedMarkers: List<MarkerEntry>,
        allMarkersByNumber: Map<Int, MarkerEntry>,
        word: String?,
    ): LockRestoreResult {
        if (allMarkersByNumber.isEmpty() || word == null) {
            return LockRestoreResult(rawBlockText, emptyList())
        }
        val canonical = DistillLockMarkers.looseMarker(word).replace(rawBlockText) { match ->
            DistillLockMarkers.marker(word, DistillLockMarkers.number(match))
        }
        val exact = DistillLockMarkers.exactMarker(word)
        val foundNumbers = exact.findAll(canonical).map(DistillLockMarkers::number).toList()
        val counts = foundNumbers.groupingBy { it }.eachCount()
        val ownedNumbers = ownedMarkers.mapTo(HashSet()) { it.number }
        val violations = ArrayList<String>()

        for (entry in ownedMarkers) {
            when (counts[entry.number] ?: 0) {
                0 -> {
                    val verbatimOk = entry.text.length >= MIN_VERBATIM_LOCK_CHARS &&
                        singleOccurrence(canonical, entry.text) != null
                    if (!verbatimOk) {
                        violations.add("lock_missing:${entry.token}")
                    }
                }
                1 -> Unit
                else -> violations.add("lock_repeated:${entry.token}")
            }
        }
        for ((num, count) in counts) {
            val entry = allMarkersByNumber[num]
            when {
                entry == null -> violations.add("lock_unknown:${DistillLockMarkers.marker(word, num)}")
                num !in ownedNumbers -> violations.add("lock_moved:${entry.token}")
                count > 1 -> Unit
            }
        }
        if (violations.isNotEmpty()) {
            return LockRestoreResult(canonical, violations)
        }
        val ownedByNumber = ownedMarkers.associateBy { it.number }
        // Single pass: restored locked text is never re-scanned for markers.
        val restored = exact.replace(canonical) { match ->
            val num = DistillLockMarkers.number(match)
            ownedByNumber[num]?.text ?: match.value
        }
        return LockRestoreResult(restored, emptyList())
    }

    // ---- Exact UTF-16 Evidence Anchor Verification ----

    /**
     * Verify [quote] verbatim inside [part].quote.
     * Unique exact match computes exact UTF-16 [start, end); ambiguous or missing quotes keep start = -1.
     * Never performs fuzzy replacement or fabricates offsets.
     */
    fun verifyEvidence(
        part: ForgeEvidence,
        quote: String,
        contextBefore: String = "",
        contextAfter: String = "",
        sample: String = "",
        finding: String = "",
    ): ForgeEvidence {
        if (quote.isEmpty()) {
            return ForgeEvidence(
                source = part.source,
                blockId = part.blockId,
                quote = "",
                start = -1,
                end = -1,
                sample = sample,
                finding = finding,
                stepId = part.stepId,
            )
        }
        val haystack = part.quote
        val matches = allOccurrences(haystack, quote)
        val resolvedLocal = when (matches.size) {
            0 -> -1
            1 -> matches.single()
            else -> {
                val filtered = matches.filter { idx ->
                    val beforeOk = contextBefore.isEmpty() ||
                        haystack.substring(0, idx).endsWith(contextBefore)
                    val afterOk = contextAfter.isEmpty() ||
                        haystack.substring(idx + quote.length).startsWith(contextAfter)
                    beforeOk && afterOk
                }
                if (filtered.size == 1 && (contextBefore.isNotEmpty() || contextAfter.isNotEmpty())) {
                    filtered.single()
                } else {
                    -1
                }
            }
        }
        val absStart = if (resolvedLocal >= 0) part.start + resolvedLocal else -1
        val absEnd = if (resolvedLocal >= 0) absStart + quote.length else -1
        return ForgeEvidence(
            source = part.source,
            blockId = part.blockId,
            quote = quote,
            start = absStart,
            end = absEnd,
            sample = sample,
            finding = finding,
            stepId = part.stepId,
        )
    }

    fun singleOccurrence(text: String, needle: String): Int? {
        if (needle.isEmpty()) return null
        val first = text.indexOf(needle)
        return first.takeIf { it >= 0 && text.indexOf(needle, it + 1) < 0 }
    }

    fun allOccurrences(text: String, needle: String): List<Int> {
        if (needle.isEmpty()) return emptyList()
        val result = ArrayList<Int>()
        var idx = text.indexOf(needle)
        while (idx >= 0) {
            result.add(idx)
            idx = text.indexOf(needle, idx + 1)
        }
        return result
    }

    // ---- Real Local Diff (UTF-16 Surrogate-Safe) ----

    private data class LineRange(val text: String, val start: Int, val end: Int)

    fun computeBlockPatches(blockId: String, before: String, after: String): List<ForgePatch> {
        if (before == after) return emptyList()

        val beforeLines = splitLinesWithOffsets(before)
        val afterLines = splitLinesWithOffsets(after)
        val patches = if (beforeLines.size in 2..MAX_LCS_LINES && afterLines.size in 2..MAX_LCS_LINES) {
            computeLineLcsPatches(blockId, before, beforeLines, afterLines)
        } else {
            listOf(computeSingleMinimalPatch(blockId, before, after, baseOffset = 0))
        }

        return if (verifyPatchesReproduce(before, after, patches)) {
            patches
        } else {
            listOf(computeSingleMinimalPatch(blockId, before, after, baseOffset = 0))
        }
    }

    private fun computeLineLcsPatches(
        blockId: String,
        beforeFull: String,
        beforeLines: List<LineRange>,
        afterLines: List<LineRange>,
    ): List<ForgePatch> {
        val m = beforeLines.size
        val n = afterLines.size
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] = if (beforeLines[i].text == afterLines[j].text) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }

        val patches = ArrayList<ForgePatch>()
        var i = 0
        var j = 0
        while (i < m || j < n) {
            if (i < m && j < n && beforeLines[i].text == afterLines[j].text) {
                i++
                j++
                continue
            }
            val bStartIdx = i
            val aStartIdx = j
            while (i < m || j < n) {
                if (i < m && j < n && beforeLines[i].text == afterLines[j].text) break
                if (i < m && (j == n || dp[i + 1][j] >= dp[i][j + 1])) {
                    i++
                } else {
                    j++
                }
            }
            val startOffset = if (bStartIdx < m) beforeLines[bStartIdx].start else beforeFull.length
            val endOffset = if (i > bStartIdx) beforeLines[i - 1].end else startOffset
            val beforeSlice = beforeFull.substring(startOffset, endOffset)
            val afterSlice = buildString {
                for (k in aStartIdx until j) append(afterLines[k].text)
            }
            if (beforeSlice != afterSlice) {
                patches.add(computeSingleMinimalPatch(blockId, beforeSlice, afterSlice, baseOffset = startOffset))
            }
        }
        return patches
    }

    private fun computeSingleMinimalPatch(
        blockId: String,
        before: String,
        after: String,
        baseOffset: Int,
    ): ForgePatch {
        val minLen = minOf(before.length, after.length)
        var prefix = 0
        while (prefix < minLen && before[prefix] == after[prefix]) prefix++
        prefix = DistillEditing.snapSurrogateOffset(before, prefix, biasForward = false)
        prefix = minOf(prefix, DistillEditing.snapSurrogateOffset(after, prefix, biasForward = false))

        var beforeEnd = before.length
        var afterEnd = after.length
        while (beforeEnd > prefix && afterEnd > prefix && before[beforeEnd - 1] == after[afterEnd - 1]) {
            beforeEnd--
            afterEnd--
        }
        beforeEnd = DistillEditing.snapSurrogateOffset(before, beforeEnd, biasForward = true)
            .coerceIn(prefix, before.length)
        afterEnd = DistillEditing.snapSurrogateOffset(after, afterEnd, biasForward = true)
            .coerceIn(prefix, after.length)

        return ForgePatch(
            blockId = blockId,
            start = baseOffset + prefix,
            end = baseOffset + beforeEnd,
            before = before.substring(prefix, beforeEnd),
            after = after.substring(prefix, afterEnd),
        )
    }

    private fun verifyPatchesReproduce(before: String, after: String, patches: List<ForgePatch>): Boolean {
        if (patches.isEmpty()) return before == after
        val ordered = patches.sortedBy { it.start }
        var prevEnd = 0
        for (p in ordered) {
            if (p.start < prevEnd || p.end < p.start || p.end > before.length) return false
            if (before.substring(p.start, p.end) != p.before) return false
            prevEnd = p.end
        }
        val sb = StringBuilder(before)
        for (p in ordered.asReversed()) {
            sb.replace(p.start, p.end, p.after)
        }
        return sb.toString() == after
    }

    private fun splitLinesWithOffsets(text: String): List<LineRange> {
        if (text.isEmpty()) return emptyList()
        val result = ArrayList<LineRange>()
        var start = 0
        for (idx in text.indices) {
            if (text[idx] == '\n') {
                result.add(LineRange(text.substring(start, idx + 1), start, idx + 1))
                start = idx + 1
            }
        }
        if (start < text.length) {
            result.add(LineRange(text.substring(start), start, text.length))
        }
        return result
    }

    // ---- Style Rendering ----

    fun renderStyle(blocks: List<DistillBlock>, format: DistillOutputFormat): String =
        DistillFormatRenderer.renderAssistantPreview(
            blocks = blocks.map { it.toFormatInput() },
            outputFormat = format,
        ).combinedText

    // ---- Structured JSON Helpers ----

    fun extractJsonObject(rawText: String): JsonObject? =
        DistillAdjustmentEngine.extractStructuredJson(rawText) as? JsonObject

    fun jsonString(obj: JsonObject, vararg keys: String): String {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            if (prim.isString) return prim.content
            prim.contentOrNull?.let { return it }
        }
        return ""
    }

    fun suggestedName(text: String): String? {
        if ("suggestedName" !in text) return null
        val obj = wholeJsonObject(text) ?: return null
        val name = jsonExactString(obj, "suggestedName")?.trim()?.lineSequence()?.firstOrNull()
            ?.takeIf { it.isNotBlank() } ?: return null
        val count = Character.codePointCount(name, 0, name.length).coerceAtMost(12)
        return name.substring(0, Character.offsetByCodePoints(name, 0, count)).trimEnd()
    }

    /** 只认完整对象或完整围栏里的对象，前后带其他文字就不算。 */
    fun wholeJsonObject(text: String): JsonObject? {
        val trimmed = text.trim()
        val json = if (trimmed.startsWith("```") && trimmed.endsWith("```")) {
            trimmed.substringAfter('\n', "").removeSuffix("```").trim()
        } else trimmed
        if (!json.startsWith('{') || !json.endsWith('}')) return null
        return try {
            JsonInstant.parseToJsonElement(json) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun jsonExactString(obj: JsonObject, key: String): String? {
        val prim = obj[key] as? JsonPrimitive ?: return null
        return if (prim.isString) prim.content else null
    }

    fun jsonInt(obj: JsonObject, vararg keys: String): Int? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            prim.intOrNull?.let { return it }
            prim.contentOrNull?.trim()?.toIntOrNull()?.let { return it }
        }
        return null
    }

    fun jsonArray(obj: JsonObject, vararg keys: String): JsonArray? {
        for (key in keys) {
            (obj[key] as? JsonArray)?.let { return it }
        }
        return null
    }

    fun jsonStringList(obj: JsonObject, vararg keys: String): List<String> {
        val arr = jsonArray(obj, *keys) ?: return emptyList()
        return arr.mapNotNull { el ->
            (el as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    fun jsonIntList(obj: JsonObject, vararg keys: String): List<Int> {
        val arr = jsonArray(obj, *keys) ?: return emptyList()
        return arr.mapNotNull { el ->
            val prim = el as? JsonPrimitive ?: return@mapNotNull null
            prim.intOrNull ?: prim.contentOrNull?.trim()?.toIntOrNull()
        }
    }
}
