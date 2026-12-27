package me.rerere.rikkihub.data.distill

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.uuid.Uuid

/**
 * Pure engine for AI style adjustments and candidate three-way merges:
 * - UTF-16 surrogate-safe selection slicing across [DistillWholeDocument] without structural boundaries,
 * - Structured JSON prompt building and strict response parsing,
 * - Deterministic three-way candidate adoption with provable relocation and stale-force rejection.
 */
object DistillAdjustmentEngine {

    private const val CONTEXT_RADIUS_CHARS = 80
    private const val UNIQUE_CONTEXT_ANCHOR_CHARS = 24
    private const val MIN_CONTEXT_MATCH_CHARS = 4

    sealed interface SelectionSliceResult {
        data class Ready(
            val targets: List<DistillAdjustmentPartTarget>,
            val skippedLockedBlockIds: List<String> = emptyList(),
        ) : SelectionSliceResult

        data object Empty : SelectionSliceResult
        data object BoundaryOnly : SelectionSliceResult
        data object AllLocked : SelectionSliceResult
    }

    /**
     * Slice a directed [DistillBlockSelection] against [blocks] in document order.
     * Structural newlines separating adjacent blocks are never included in editable segments.
     */
    fun sliceSelection(
        blocks: List<DistillBlock>,
        selection: DistillBlockSelection,
        lockedBlockIds: Set<String> = emptySet(),
    ): SelectionSliceResult {
        if (blocks.isEmpty()) return SelectionSliceResult.Empty
        val doc = DistillWholeDocument.fromDistillBlocks(blocks)
        val bufSel = doc.toBufferSelection(selection) ?: return SelectionSliceResult.Empty
        if (bufSel.isCollapsed) return SelectionSliceResult.Empty

        val minBuf = DistillEditing.snapSurrogateOffset(doc.text, bufSel.min, biasForward = false)
        val maxBuf = DistillEditing.snapSurrogateOffset(doc.text, bufSel.max, biasForward = true)
        if (minBuf >= maxBuf) return SelectionSliceResult.Empty

        val targets = ArrayList<DistillAdjustmentPartTarget>()
        val skippedLocked = LinkedHashSet<String>()
        var touchedAnyText = false

        for (i in doc.spans.indices) {
            val span = doc.spans[i]
            val overlapStart = maxOf(minBuf, span.startOffset)
            val overlapEnd = minOf(maxBuf, span.endOffset)
            if (overlapStart >= overlapEnd) continue

            val block = blocks[i]
            val localStart = DistillEditing.snapSurrogateOffset(
                block.content,
                (overlapStart - span.startOffset).coerceIn(0, block.content.length),
                biasForward = false,
            )
            val localEnd = DistillEditing.snapSurrogateOffset(
                block.content,
                (overlapEnd - span.startOffset).coerceIn(localStart, block.content.length),
                biasForward = true,
            )
            if (localStart >= localEnd) continue
            touchedAnyText = true

            if (block.id in lockedBlockIds) {
                skippedLocked.add(block.id)
                continue
            }

            val quote = block.content.substring(localStart, localEnd)
            val prefixStart = DistillEditing.snapSurrogateOffset(
                block.content,
                (localStart - CONTEXT_RADIUS_CHARS).coerceAtLeast(0),
                biasForward = true,
            )
            val suffixEnd = DistillEditing.snapSurrogateOffset(
                block.content,
                (localEnd + CONTEXT_RADIUS_CHARS).coerceAtMost(block.content.length),
                biasForward = false,
            )
            targets.add(
                DistillAdjustmentPartTarget(
                    part = targets.size + 1,
                    itemId = Uuid.random().toString(),
                    blockId = block.id,
                    blockKey = block.key,
                    blockTitle = block.title,
                    baseBlockRevision = block.revision,
                    startOffset = localStart,
                    endOffset = localEnd,
                    editableText = quote,
                    prefixContext = block.content.substring(prefixStart, localStart),
                    suffixContext = block.content.substring(localEnd, suffixEnd),
                ),
            )
        }

        if (!touchedAnyText) return SelectionSliceResult.BoundaryOnly
        if (targets.isEmpty() && skippedLocked.isNotEmpty()) return SelectionSliceResult.AllLocked
        if (targets.isEmpty()) return SelectionSliceResult.Empty
        return SelectionSliceResult.Ready(targets, skippedLocked.toList())
    }

    /**
     * Validate explicit client-provided segments against authoritative [blocks].
     * Ensures UTF-16 bounds, surrogate safety, non-overlap within each block, and optional quote check.
     */
    fun resolveExplicitSegments(
        blocks: List<DistillBlock>,
        segments: List<DistillAdjustmentSegmentInput>,
        lockedBlockIds: Set<String> = emptySet(),
    ): SelectionSliceResult {
        if (segments.isEmpty()) return SelectionSliceResult.Empty
        val blocksById = blocks.associateBy { it.id }
        val blockOrder = blocks.withIndex().associate { it.value.id to it.index }
        val normalized = ArrayList<Pair<Int, DistillAdjustmentPartTarget>>()
        val skippedLocked = LinkedHashSet<String>()
        var touchedAny = false

        for (seg in segments) {
            val block = blocksById[seg.blockId] ?: continue
            val rawStart = minOf(seg.startOffset, seg.endOffset).coerceIn(0, block.content.length)
            val rawEnd = maxOf(seg.startOffset, seg.endOffset).coerceIn(rawStart, block.content.length)
            val start = DistillEditing.snapSurrogateOffset(block.content, rawStart, biasForward = false)
            val end = DistillEditing.snapSurrogateOffset(block.content, rawEnd, biasForward = true)
            if (start >= end) continue
            touchedAny = true
            if (block.id in lockedBlockIds) {
                skippedLocked.add(block.id)
                continue
            }
            val quote = block.content.substring(start, end)
            val prefixStart = DistillEditing.snapSurrogateOffset(
                block.content,
                (start - CONTEXT_RADIUS_CHARS).coerceAtLeast(0),
                biasForward = true,
            )
            val suffixEnd = DistillEditing.snapSurrogateOffset(
                block.content,
                (end + CONTEXT_RADIUS_CHARS).coerceAtMost(block.content.length),
                biasForward = false,
            )
            normalized.add(
                (blockOrder[block.id] ?: Int.MAX_VALUE) to DistillAdjustmentPartTarget(
                    part = 0,
                    itemId = seg.itemId.ifBlank { Uuid.random().toString() },
                    blockId = block.id,
                    blockKey = block.key,
                    blockTitle = block.title,
                    baseBlockRevision = block.revision,
                    startOffset = start,
                    endOffset = end,
                    editableText = quote,
                    prefixContext = block.content.substring(prefixStart, start),
                    suffixContext = block.content.substring(end, suffixEnd),
                ),
            )
        }

        if (!touchedAny) return SelectionSliceResult.BoundaryOnly
        if (normalized.isEmpty() && skippedLocked.isNotEmpty()) return SelectionSliceResult.AllLocked
        if (normalized.isEmpty()) return SelectionSliceResult.Empty

        val ordered = normalized
            .sortedWith(compareBy<Pair<Int, DistillAdjustmentPartTarget>>({ it.first }, { it.second.startOffset ?: 0 }))
            .map { it.second }

        // Reject overlapping spans within the same block.
        val lastEndByBlock = HashMap<String, Int>()
        val deduped = ArrayList<DistillAdjustmentPartTarget>(ordered.size)
        for (target in ordered) {
            val s = target.startOffset ?: continue
            val e = target.endOffset ?: continue
            val prevEnd = lastEndByBlock[target.blockId]
            if (prevEnd != null && s < prevEnd) {
                continue
            }
            lastEndByBlock[target.blockId] = e
            deduped.add(target.copy(part = deduped.size + 1))
        }

        return if (deduped.isEmpty()) {
            SelectionSliceResult.Empty
        } else {
            SelectionSliceResult.Ready(deduped, skippedLocked.toList())
        }
    }

    /** Build whole-block or selected-block targets preserving block order and excluding locked blocks. */
    fun buildBlockTargets(
        blocks: List<DistillBlock>,
        scopeMode: DistillCandidateScopeMode,
        targetBlockIds: List<String>,
        lockedBlockIds: Set<String>,
    ): List<DistillAdjustmentPartTarget> {
        val requestedSet = targetBlockIds.filterTo(LinkedHashSet()) { it.isNotBlank() }
        val eligible = blocks.filter { block ->
            if (block.id in lockedBlockIds) return@filter false
            when (scopeMode) {
                DistillCandidateScopeMode.BLOCK -> block.id in requestedSet
                DistillCandidateScopeMode.FULL -> if (requestedSet.isEmpty()) block.enabled else block.id in requestedSet
                DistillCandidateScopeMode.SELECTION -> false
            }
        }
        return eligible.mapIndexed { idx, block ->
            DistillAdjustmentPartTarget(
                part = idx + 1,
                itemId = Uuid.random().toString(),
                blockId = block.id,
                blockKey = block.key,
                blockTitle = block.title,
                baseBlockRevision = block.revision,
                startOffset = null,
                endOffset = null,
                editableText = block.content,
            )
        }
    }

    /**
     * Reconstruct a candidate's complete effective blocks at freeze time (for continue-adjusting a
     * candidate or saving an adjusted style as a copy without depending on mutable live drafts).
     */
    fun resolveCandidateEffectiveBlocks(
        candidate: DistillCandidate,
        fallbackStyleBlocks: List<DistillBlock>,
    ): List<DistillBlock> {
        val base = candidate.baseBlocks.ifEmpty { fallbackStyleBlocks }
        val result = base.toMutableList()
        for (item in candidate.items) {
            if (item.discarded) continue
            val tid = item.targetBlockId ?: continue
            val idx = result.indexOfFirst { it.id == tid }
            if (idx >= 0) {
                val effectiveContent = if (!item.expandedToWholeBlock && item.spanEdits.isNotEmpty()) {
                    val activeSpans = item.spanEdits.filter { !it.discarded }
                    val itemBase = item.baseContent ?: result[idx].content
                    applySpanEditsDescending(itemBase, activeSpans) ?: item.content
                } else {
                    item.content
                }
                result[idx] = result[idx].copy(content = effectiveContent)
            }
        }
        return result.mapIndexed { idx, b -> b.copy(orderIndex = idx) }
    }

    /** Heuristic check for `AUTO` mode: only consult original book when the instruction explicitly asks for source evidence. */
    fun instructionNeedsOriginalSource(instruction: String): Boolean {
        val trimmed = instruction.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        val keywords = listOf(
            "原文", "原书", "原句", "原著", "书里", "书中", "摘录", "引文", "核对原文", "对照原文", "补充例句", "范例",
            "original text", "source text", "from the book", "quote", "excerpt", "verify against source",
        )
        return keywords.any { it in lower }
    }

    /** Assemble the single-attempt adjustment prompt separating editable numbered targets from read-only context. */
    fun assemblePrompt(
        scopeMode: DistillCandidateScopeMode,
        instruction: String,
        frozenBlocks: List<DistillBlock>,
        targets: List<DistillAdjustmentPartTarget>,
        lockedBlockIds: Set<String>,
        sourceExcerptsText: String = "",
    ): DistillAssembledPrompt {
        val isSelection = scopeMode == DistillCandidateScopeMode.SELECTION
        val systemPrompt = buildString {
            appendLine("你是文风提示词修订助手。请只针对给定的编号片段或类块正文执行修改，保持未涉及部分原貌。")
            appendLine()
            appendLine("输出格式要求：")
            appendLine("1. 只返回一个 JSON 对象：{\"edits\":[{\"part\":编号,\"text\":\"修改后的纯文本\",\"reason\":\"简短说明\"}]}")
            appendLine("2. 编号必须与下方【可修改内容】中的 part 编号严格一致；不需要修改的编号直接省略。")
            appendLine("3. 如果明确要删除某个片段，将对应 text 设为空字符串 \"\"，并在 reason 中写明删除原因。")
            appendLine("4. 不要修改【只读上下文】、【锁定类块】或【参考原文】中的任何内容，不要输出多余的标题前缀或包装符号。")
            appendLine("5. 成品表述直接描写写法特征，不写适用场景、使用频率或字数要求。")
        }.trim()

        val userBuilder = StringBuilder()
        userBuilder.appendLine("【调整要求】")
        userBuilder.appendLine(instruction.trim())
        userBuilder.appendLine()

        val editableBlockIds = targets.mapTo(HashSet()) { it.blockId }
        val readOnlyBlocks = frozenBlocks.filter { b ->
            b.content.isNotBlank() && (b.id in lockedBlockIds || (!isSelection && b.id !in editableBlockIds))
        }
        if (readOnlyBlocks.isNotEmpty()) {
            userBuilder.appendLine("【只读上下文（禁止改动）】")
            for (block in readOnlyBlocks) {
                val lockTag = if (block.id in lockedBlockIds) "（已锁定）" else ""
                userBuilder.appendLine("## ${block.title}$lockTag")
                userBuilder.appendLine(block.content)
                userBuilder.appendLine()
            }
        }

        val editableStart = userBuilder.length
        userBuilder.appendLine("【可修改内容】")
        for (target in targets) {
            userBuilder.appendLine("### part ${target.part} · ${target.blockTitle}")
            if (isSelection) {
                if (target.prefixContext.isNotEmpty()) {
                    userBuilder.appendLine("前文（只读）：${target.prefixContext}")
                }
                userBuilder.appendLine("待改选区：")
                userBuilder.appendLine(target.editableText)
                if (target.suffixContext.isNotEmpty()) {
                    userBuilder.appendLine("后文（只读）：${target.suffixContext}")
                }
            } else {
                userBuilder.appendLine(target.editableText.ifEmpty { "（当前为空）" })
            }
            userBuilder.appendLine()
        }
        val editableSliceEnd = userBuilder.length

        val anchorStart: Int
        val anchorText: String
        if (sourceExcerptsText.isNotBlank()) {
            userBuilder.appendLine("【参考原文（仅作核对依据，禁止抄录长段或当成待改内容）】")
            anchorStart = userBuilder.length
            userBuilder.append(sourceExcerptsText)
            anchorText = sourceExcerptsText
            userBuilder.appendLine()
        } else {
            anchorStart = editableStart
            anchorText = userBuilder.substring(editableStart, editableSliceEnd)
        }

        val userPrompt = userBuilder.toString().trimEnd()
        val systemMessage = UIMessage.system(systemPrompt)
        val userMessage = UIMessage.user(userPrompt)
        val messages = listOf(systemMessage, userMessage)

        val slots = targets.map { target ->
            DistillPromptSlot(
                shortCode = target.part,
                blockId = target.blockId,
                blockKey = target.blockKey,
                title = target.blockTitle,
                effectiveTier = DistillTier.BRIEF,
                effectivePrompt = instruction.trim(),
            )
        }

        return DistillAssembledPrompt(
            messages = messages,
            slots = slots,
            sourceMessageId = userMessage.id,
            sourcePartIndex = 0,
            sourceTextStart = anchorStart.coerceIn(0, userPrompt.length),
            sourceText = anchorText,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            isSampleSource = false,
            isPartialExtraction = scopeMode != DistillCandidateScopeMode.FULL,
            isSelectionScope = isSelection,
            templateId = "adjustment",
            templateName = "AI Adjustment",
            tier = DistillTier.BRIEF,
        )
    }

    data class ParsedAdjustmentEdit(
        val part: Int,
        val text: String,
        val reason: String,
    )

    data class ParsedAdjustmentResult(
        val items: List<DistillCandidateBlockItem>,
        val parsedEditsCount: Int,
        val parsePartial: Boolean,
        val parseFailed: Boolean,
        val warnings: List<String>,
    )

    /**
     * Strictly parse model output into candidate items mapped back to fixed [targets].
     * Unknown, duplicate, out-of-range, or locked part numbers are rejected and never written.
     * Omitted parts remain untouched (never cleared). Empty strings are marked `deleteExplicit = true`.
     */
    fun parseAdjustmentResponse(
        rawText: String,
        scopeMode: DistillCandidateScopeMode,
        frozenBlocks: List<DistillBlock>,
        targets: List<DistillAdjustmentPartTarget>,
        lockedBlockIds: Set<String>,
    ): ParsedAdjustmentResult {
        val warnings = ArrayList<String>()
        val targetByPart = targets.associateBy { it.part }
        val blockById = frozenBlocks.associateBy { it.id }

        val jsonElement = extractStructuredJson(rawText)
        if (jsonElement == null) {
            warnings.add("unparseable_json")
            return ParsedAdjustmentResult(
                items = buildUnparsedFallbackItems(rawText),
                parsedEditsCount = 0,
                parsePartial = true,
                parseFailed = true,
                warnings = warnings,
            )
        }

        val editsArray: JsonArray? = when (jsonElement) {
            is JsonObject -> (jsonElement["edits"] as? JsonArray)
            is JsonArray -> jsonElement
            else -> null
        }

        if (editsArray == null) {
            warnings.add("missing_edits_array")
            return ParsedAdjustmentResult(
                items = buildUnparsedFallbackItems(rawText),
                parsedEditsCount = 0,
                parsePartial = true,
                parseFailed = true,
                warnings = warnings,
            )
        }

        val acceptedByPart = LinkedHashMap<Int, ParsedAdjustmentEdit>()
        for ((index, element) in editsArray.withIndex()) {
            val obj = element as? JsonObject
            if (obj == null) {
                warnings.add("invalid_entry:$index")
                continue
            }
            val part = (obj["part"] as? JsonPrimitive)?.intOrNull
            if (part == null) {
                warnings.add("missing_part:$index")
                continue
            }
            val target = targetByPart[part]
            if (target == null) {
                warnings.add("unknown_part:$part")
                continue
            }
            if (target.blockId in lockedBlockIds) {
                warnings.add("locked_part:$part")
                continue
            }
            if (part in acceptedByPart) {
                warnings.add("duplicate_part:$part")
                continue
            }
            val textPrim = obj["text"] as? JsonPrimitive
            if (textPrim == null || !textPrim.isString) {
                warnings.add("invalid_text:$part")
                continue
            }
            val reason = (obj["reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            acceptedByPart[part] = ParsedAdjustmentEdit(
                part = part,
                text = textPrim.content,
                reason = reason,
            )
        }

        if (acceptedByPart.isEmpty()) {
            val items = if (editsArray.isEmpty()) emptyList() else buildUnparsedFallbackItems(rawText)
            return ParsedAdjustmentResult(
                items = items,
                parsedEditsCount = 0,
                parsePartial = warnings.isNotEmpty(),
                parseFailed = editsArray.isNotEmpty(),
                warnings = warnings,
            )
        }

        val items = ArrayList<DistillCandidateBlockItem>()
        if (scopeMode == DistillCandidateScopeMode.SELECTION) {
            val groupedByBlock = LinkedHashMap<String, MutableList<Pair<DistillAdjustmentPartTarget, ParsedAdjustmentEdit>>>()
            for (target in targets) {
                val edit = acceptedByPart[target.part] ?: continue
                groupedByBlock.getOrPut(target.blockId) { mutableListOf() }.add(target to edit)
            }
            for ((blockId, pairs) in groupedByBlock) {
                val baseBlock = blockById[blockId] ?: continue
                val spanEdits = pairs
                    .sortedBy { it.first.startOffset ?: 0 }
                    .mapNotNull { (target, edit) ->
                        val start = target.startOffset ?: return@mapNotNull null
                        val end = target.endOffset ?: return@mapNotNull null
                        DistillCandidateTextSpanEdit(
                            editId = target.itemId,
                            partIndex = target.part,
                            blockId = blockId,
                            baseBlockRevision = target.baseBlockRevision,
                            startOffset = start,
                            endOffset = end,
                            quote = target.editableText,
                            prefixContext = target.prefixContext,
                            suffixContext = target.suffixContext,
                            replacementText = edit.text,
                            reason = edit.reason,
                            deleteExplicit = edit.text.isEmpty(),
                        )
                    }
                val previewContent = applySpanEditsDescending(baseBlock.content, spanEdits)
                if (previewContent == null) {
                    warnings.add("overlapping_spans:$blockId")
                    continue
                }
                val combinedReason = spanEdits.mapNotNull { it.reason.takeIf { r -> r.isNotBlank() } }.joinToString("；")
                items.add(
                    DistillCandidateBlockItem(
                        itemId = Uuid.random().toString(),
                        targetBlockId = blockId,
                        key = baseBlock.key,
                        heading = baseBlock.title,
                        content = previewContent,
                        baseContent = baseBlock.content,
                        matchKind = DistillCandidateMatchKind.MATCHED,
                        baseBlockRevision = baseBlock.revision,
                        spanEdits = spanEdits,
                        reason = combinedReason,
                        expandedToWholeBlock = false,
                    ),
                )
            }
        } else {
            for (target in targets) {
                val edit = acceptedByPart[target.part] ?: continue
                val baseBlock = blockById[target.blockId] ?: continue
                items.add(
                    DistillCandidateBlockItem(
                        itemId = target.itemId,
                        targetBlockId = baseBlock.id,
                        key = baseBlock.key,
                        heading = baseBlock.title,
                        content = edit.text,
                        baseContent = baseBlock.content,
                        matchKind = DistillCandidateMatchKind.MATCHED,
                        baseBlockRevision = baseBlock.revision,
                        spanEdits = emptyList(),
                        reason = edit.reason,
                        expandedToWholeBlock = false,
                    ),
                )
            }
        }

        return ParsedAdjustmentResult(
            items = items,
            parsedEditsCount = acceptedByPart.size,
            parsePartial = warnings.isNotEmpty(),
            parseFailed = false,
            warnings = warnings,
        )
    }

    /**
     * Validate that [spanEdits] are non-overlapping and within [baseContent], then apply from back
     * to front to produce the full block preview text. Returns null if any span is out-of-bounds or overlaps.
     */
    fun applySpanEditsDescending(
        baseContent: String,
        spanEdits: List<DistillCandidateTextSpanEdit>,
    ): String? {
        if (spanEdits.isEmpty()) return baseContent
        val ordered = spanEdits.sortedBy { it.startOffset }
        var prevEnd = 0
        for (edit in ordered) {
            if (edit.startOffset < 0 || edit.endOffset < edit.startOffset || edit.endOffset > baseContent.length) {
                return null
            }
            if (edit.startOffset < prevEnd) return null
            prevEnd = edit.endOffset
        }
        val builder = StringBuilder(baseContent)
        for (edit in ordered.asReversed()) {
            builder.replace(edit.startOffset, edit.endOffset, edit.replacementText)
        }
        return builder.toString()
    }

    private fun buildUnparsedFallbackItems(rawText: String): List<DistillCandidateBlockItem> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return emptyList()
        return listOf(
            DistillCandidateBlockItem(
                itemId = Uuid.random().toString(),
                targetBlockId = null,
                heading = "",
                content = trimmed,
                matchKind = DistillCandidateMatchKind.BARE_TEXT,
            ),
        )
    }

    internal fun extractStructuredJson(rawText: String): JsonElement? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null
        runCatching { JsonInstant.parseToJsonElement(trimmed) }.getOrNull()?.let { return it }

        val fenceRegex = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        for (match in fenceRegex.findAll(trimmed)) {
            val candidate = match.groupValues[1].trim()
            runCatching { JsonInstant.parseToJsonElement(candidate) }.getOrNull()?.let { return it }
        }

        // Scan for the first balanced JSON object `{...}`.
        var start = trimmed.indexOf('{')
        while (start >= 0) {
            val end = findBalancedJsonObjectEnd(trimmed, start)
            if (end > start) {
                val slice = trimmed.substring(start, end)
                runCatching { JsonInstant.parseToJsonElement(slice) }.getOrNull()?.let { return it }
            }
            start = trimmed.indexOf('{', start + 1)
        }
        return null
    }

    private fun findBalancedJsonObjectEnd(text: String, startIndex: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startIndex until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
        }
        return -1
    }

    // ---- Three-Way Merge Engine for Candidate Adoption ----

    sealed interface AdoptEvaluation {
        /** Adopt cleanly with [contentToWrite]; [alreadySatisfied] is true when current already equals target. */
        data class Apply(
            val contentToWrite: String,
            val createNewBlock: Boolean,
            val alreadySatisfied: Boolean = false,
            val appliedSpanEditIds: Set<String> = emptySet(),
        ) : AdoptEvaluation

        data class Conflict(
            val conflict: DistillAdoptConflict,
        ) : AdoptEvaluation
    }

    /**
     * Evaluate adoption of one [DistillAdoptItemSelection] inside the Room write transaction.
     *
     * Rules:
     * - Force-overwrite flags are rejected with [DistillAdoptConflictKind.STALE_FORCE_TARGET] when
     *   the caller's reviewed `expectedCurrentContent` or `expectedCurrentBlockRevision` no longer
     *   matches the live block.
     * - Deleted or cleared blocks are treated as conflicts (never skipped via `isNotBlank()`).
     * - Selection-mode items relocate spans ONLY when provably outside concurrent edits (prefix/suffix
     *   edit diff or unique context-anchored verbatim match); ambiguous duplicates and in-span edits
     *   always return a structured conflict without falling back to whole-block overwrite.
     */
    fun evaluateItemAdoption(
        selection: DistillAdoptItemSelection,
        item: DistillCandidateBlockItem,
        candidate: DistillCandidate,
        currentBlock: DistillBlock?,
        forced: Boolean,
    ): AdoptEvaluation {
        val targetId = selection.targetBlockId ?: item.targetBlockId
        val baseContent = item.baseContent
            ?: targetId?.let { tid -> candidate.baseBlocks.firstOrNull { it.id == tid }?.content }
        val activeSpanEdits = when {
            selection.overrideSpanEdits != null -> selection.overrideSpanEdits.filter { !it.discarded }
            !item.expandedToWholeBlock && item.spanEdits.isNotEmpty() && selection.overrideContent == null ->
                item.spanEdits.filter { !it.discarded && !it.applied }
            else -> emptyList()
        }
        val proposedFullContent = if (activeSpanEdits.isNotEmpty() && baseContent != null) {
            applySpanEditsDescending(baseContent, activeSpanEdits) ?: (selection.overrideContent ?: item.content)
        } else {
            selection.overrideContent ?: item.content
        }

        // Case 1: Explicit new block creation or unmapped item without targetId.
        if (selection.createNewBlock || targetId == null) {
            return AdoptEvaluation.Apply(
                contentToWrite = proposedFullContent,
                createNewBlock = true,
            )
        }

        // Verify force staleness before honoring any force flag.
        if (forced) {
            val contentStale = selection.expectedCurrentContent != null &&
                (currentBlock == null || currentBlock.content != selection.expectedCurrentContent)
            val revStale = selection.expectedCurrentBlockRevision != null &&
                (currentBlock == null || currentBlock.revision != selection.expectedCurrentBlockRevision)
            if (contentStale || revStale) {
                return AdoptEvaluation.Conflict(
                    DistillAdoptConflict(
                        itemId = selection.itemId,
                        targetBlockId = targetId,
                        baseContent = baseContent,
                        currentContent = currentBlock?.content.orEmpty(),
                        candidateContent = proposedFullContent,
                        kind = if (currentBlock == null) {
                            DistillAdoptConflictKind.BLOCK_DELETED
                        } else {
                            DistillAdoptConflictKind.STALE_FORCE_TARGET
                        },
                        currentBlockRevision = currentBlock?.revision,
                    ),
                )
            }
        }

        // Case 2: Target block no longer exists in live style.
        if (currentBlock == null) {
            val existedInBase = baseContent != null ||
                item.spanEdits.isNotEmpty() ||
                candidate.baseBlocks.any { it.id == targetId }
            if (existedInBase && !forced) {
                return AdoptEvaluation.Conflict(
                    DistillAdoptConflict(
                        itemId = selection.itemId,
                        targetBlockId = targetId,
                        baseContent = baseContent,
                        currentContent = "",
                        candidateContent = proposedFullContent,
                        kind = DistillAdoptConflictKind.BLOCK_DELETED,
                        currentBlockRevision = null,
                    ),
                )
            }
            return AdoptEvaluation.Apply(
                contentToWrite = proposedFullContent,
                createNewBlock = true,
            )
        }

        // Case 3: Selection-scoped item with span edits (three-way span relocation).
        if (activeSpanEdits.isNotEmpty()) {
            if (baseContent == null) {
                if (forced) {
                    return AdoptEvaluation.Apply(
                        contentToWrite = proposedFullContent,
                        createNewBlock = false,
                        appliedSpanEditIds = activeSpanEdits.mapTo(HashSet()) { it.editId },
                    )
                }
                return AdoptEvaluation.Conflict(
                    DistillAdoptConflict(
                        itemId = selection.itemId,
                        targetBlockId = targetId,
                        baseContent = null,
                        currentContent = currentBlock.content,
                        candidateContent = proposedFullContent,
                        kind = DistillAdoptConflictKind.CONTENT_DIVERGED,
                        currentBlockRevision = currentBlock.revision,
                    ),
                )
            }

            if (currentBlock.content == baseContent) {
                val merged = applySpanEditsDescending(baseContent, activeSpanEdits)
                if (merged != null) {
                    return AdoptEvaluation.Apply(
                        contentToWrite = merged,
                        createNewBlock = false,
                        alreadySatisfied = currentBlock.content == merged,
                        appliedSpanEditIds = activeSpanEdits.mapTo(HashSet()) { it.editId },
                    )
                }
            }

            if (currentBlock.content == proposedFullContent) {
                return AdoptEvaluation.Apply(
                    contentToWrite = currentBlock.content,
                    createNewBlock = false,
                    alreadySatisfied = true,
                    appliedSpanEditIds = activeSpanEdits.mapTo(HashSet()) { it.editId },
                )
            }

            if (currentBlock.content.isEmpty() && baseContent.isNotEmpty()) {
                if (forced) {
                    return AdoptEvaluation.Apply(
                        contentToWrite = selection.overrideContent ?: proposedFullContent,
                        createNewBlock = false,
                        appliedSpanEditIds = activeSpanEdits.mapTo(HashSet()) { it.editId },
                    )
                }
                return AdoptEvaluation.Conflict(
                    DistillAdoptConflict(
                        itemId = selection.itemId,
                        targetBlockId = targetId,
                        baseContent = baseContent,
                        currentContent = "",
                        candidateContent = proposedFullContent,
                        kind = DistillAdoptConflictKind.BLOCK_CLEARED,
                        currentBlockRevision = currentBlock.revision,
                        spanConflicts = activeSpanEdits.map { span ->
                            DistillAdoptSpanConflict(
                                editId = span.editId,
                                partIndex = span.partIndex,
                                startOffset = span.startOffset,
                                endOffset = span.endOffset,
                                baseQuote = span.quote,
                                currentSnippet = "",
                                candidateReplacement = span.replacementText,
                                reason = span.reason,
                                kind = DistillAdoptConflictKind.BLOCK_CLEARED,
                            )
                        },
                    ),
                )
            }

            // Attempt provable three-way relocation onto diverged current content.
            val relocation = relocateAndApplySpans(
                baseContent = baseContent,
                currentContent = currentBlock.content,
                spanEdits = activeSpanEdits,
            )
            if (relocation.mergedContent != null && relocation.conflicts.isEmpty()) {
                return AdoptEvaluation.Apply(
                    contentToWrite = relocation.mergedContent,
                    createNewBlock = false,
                    alreadySatisfied = currentBlock.content == relocation.mergedContent,
                    appliedSpanEditIds = activeSpanEdits.mapTo(HashSet()) { it.editId },
                )
            }

            if (forced) {
                return AdoptEvaluation.Apply(
                    contentToWrite = selection.overrideContent ?: proposedFullContent,
                    createNewBlock = false,
                    appliedSpanEditIds = activeSpanEdits.mapTo(HashSet()) { it.editId },
                )
            }

            val topKind = if (relocation.conflicts.any { it.kind == DistillAdoptConflictKind.AMBIGUOUS_RELOCATION }) {
                DistillAdoptConflictKind.AMBIGUOUS_RELOCATION
            } else {
                DistillAdoptConflictKind.SPAN_MODIFIED
            }
            return AdoptEvaluation.Conflict(
                DistillAdoptConflict(
                    itemId = selection.itemId,
                    targetBlockId = targetId,
                    baseContent = baseContent,
                    currentContent = currentBlock.content,
                    candidateContent = proposedFullContent,
                    kind = topKind,
                    currentBlockRevision = currentBlock.revision,
                    spanConflicts = relocation.conflicts,
                ),
            )
        }

        // Case 4: Whole-block replacement item.
        if (baseContent == null) {
            return AdoptEvaluation.Apply(
                contentToWrite = proposedFullContent,
                createNewBlock = false,
                alreadySatisfied = currentBlock.content == proposedFullContent,
            )
        }
        if (currentBlock.content == baseContent) {
            return AdoptEvaluation.Apply(
                contentToWrite = proposedFullContent,
                createNewBlock = false,
                alreadySatisfied = currentBlock.content == proposedFullContent,
            )
        }
        if (currentBlock.content == proposedFullContent) {
            return AdoptEvaluation.Apply(
                contentToWrite = currentBlock.content,
                createNewBlock = false,
                alreadySatisfied = true,
            )
        }
        if (forced) {
            return AdoptEvaluation.Apply(
                contentToWrite = proposedFullContent,
                createNewBlock = false,
            )
        }
        val kind = if (currentBlock.content.isEmpty() && baseContent.isNotEmpty()) {
            DistillAdoptConflictKind.BLOCK_CLEARED
        } else {
            DistillAdoptConflictKind.CONTENT_DIVERGED
        }
        return AdoptEvaluation.Conflict(
            DistillAdoptConflict(
                itemId = selection.itemId,
                targetBlockId = targetId,
                baseContent = baseContent,
                currentContent = currentBlock.content,
                candidateContent = proposedFullContent,
                kind = kind,
                currentBlockRevision = currentBlock.revision,
            ),
        )
    }

    private data class SpanRelocationOutcome(
        val mergedContent: String?,
        val conflicts: List<DistillAdoptSpanConflict>,
    )

    private fun relocateAndApplySpans(
        baseContent: String,
        currentContent: String,
        spanEdits: List<DistillCandidateTextSpanEdit>,
    ): SpanRelocationOutcome {
        val ordered = spanEdits.sortedBy { it.startOffset }

        // Compute common prefix & suffix to detect a single contiguous concurrent edit outside spans.
        val minLen = minOf(baseContent.length, currentContent.length)
        var commonPrefix = 0
        while (commonPrefix < minLen && baseContent[commonPrefix] == currentContent[commonPrefix]) {
            commonPrefix++
        }
        var commonSuffix = 0
        val maxSuffix = minLen - commonPrefix
        while (commonSuffix < maxSuffix &&
            baseContent[baseContent.length - 1 - commonSuffix] ==
            currentContent[currentContent.length - 1 - commonSuffix]
        ) {
            commonSuffix++
        }
        val baseDiffStart = commonPrefix
        val baseDiffEnd = baseContent.length - commonSuffix
        val delta = currentContent.length - baseContent.length

        val relocated = ArrayList<DistillCandidateTextSpanEdit>(ordered.size)
        val conflicts = ArrayList<DistillAdoptSpanConflict>()

        for (span in ordered) {
            val s = span.startOffset
            val e = span.endOffset
            val expectedQuote = span.quote.ifEmpty {
                if (s in 0..baseContent.length && e in s..baseContent.length) {
                    baseContent.substring(s, e)
                } else {
                    ""
                }
            }

            // 1. Provable offset mapping from single-region diff strictly before or after the span.
            val mappedRange: Pair<Int, Int>? = when {
                e <= baseDiffStart &&
                    e <= currentContent.length &&
                    currentContent.substring(s, e) == expectedQuote -> s to e
                s >= baseDiffEnd &&
                    (s + delta) >= 0 &&
                    (e + delta) <= currentContent.length &&
                    currentContent.substring(s + delta, e + delta) == expectedQuote -> (s + delta) to (e + delta)
                else -> null
            }

            if (mappedRange != null) {
                relocated.add(span.copy(startOffset = mappedRange.first, endOffset = mappedRange.second))
                continue
            }

            // 2. Fallback: unique context-anchored verbatim match when multiple edits occurred outside the span.
            val contextResult = relocateByUniqueContext(
                baseContent = baseContent,
                currentContent = currentContent,
                span = span,
                quote = expectedQuote,
            )
            when (contextResult) {
                is ContextRelocation.Found -> {
                    relocated.add(span.copy(startOffset = contextResult.start, endOffset = contextResult.end))
                }
                is ContextRelocation.Ambiguous -> {
                    conflicts.add(
                        DistillAdoptSpanConflict(
                            editId = span.editId,
                            partIndex = span.partIndex,
                            startOffset = s,
                            endOffset = e,
                            baseQuote = expectedQuote,
                            currentSnippet = extractCurrentSnippet(currentContent, s, e),
                            candidateReplacement = span.replacementText,
                            reason = span.reason,
                            kind = DistillAdoptConflictKind.AMBIGUOUS_RELOCATION,
                        ),
                    )
                }
                is ContextRelocation.Modified -> {
                    conflicts.add(
                        DistillAdoptSpanConflict(
                            editId = span.editId,
                            partIndex = span.partIndex,
                            startOffset = s,
                            endOffset = e,
                            baseQuote = expectedQuote,
                            currentSnippet = extractCurrentSnippet(currentContent, s, e),
                            candidateReplacement = span.replacementText,
                            reason = span.reason,
                            kind = DistillAdoptConflictKind.SPAN_MODIFIED,
                        ),
                    )
                }
            }
        }

        if (conflicts.isNotEmpty()) {
            return SpanRelocationOutcome(mergedContent = null, conflicts = conflicts)
        }

        // Verify monotonic non-overlapping order after relocation.
        var prevEnd = 0
        for (item in relocated) {
            if (item.startOffset < prevEnd || item.endOffset > currentContent.length) {
                return SpanRelocationOutcome(
                    mergedContent = null,
                    conflicts = ordered.map { span ->
                        DistillAdoptSpanConflict(
                            editId = span.editId,
                            partIndex = span.partIndex,
                            startOffset = span.startOffset,
                            endOffset = span.endOffset,
                            baseQuote = span.quote,
                            currentSnippet = extractCurrentSnippet(currentContent, span.startOffset, span.endOffset),
                            candidateReplacement = span.replacementText,
                            reason = span.reason,
                            kind = DistillAdoptConflictKind.AMBIGUOUS_RELOCATION,
                        )
                    },
                )
            }
            prevEnd = item.endOffset
        }

        val merged = applySpanEditsDescending(currentContent, relocated)
        return SpanRelocationOutcome(mergedContent = merged, conflicts = emptyList())
    }

    private sealed interface ContextRelocation {
        data class Found(val start: Int, val end: Int) : ContextRelocation
        data object Ambiguous : ContextRelocation
        data object Modified : ContextRelocation
    }

    private fun relocateByUniqueContext(
        baseContent: String,
        currentContent: String,
        span: DistillCandidateTextSpanEdit,
        quote: String,
    ): ContextRelocation {
        if (quote.isEmpty()) return ContextRelocation.Modified
        val occurrences = findAllOccurrences(currentContent, quote)
        if (occurrences.isEmpty()) return ContextRelocation.Modified

        val prefixAnchor = span.prefixContext.takeLast(UNIQUE_CONTEXT_ANCHOR_CHARS)
        val suffixAnchor = span.suffixContext.take(UNIQUE_CONTEXT_ANCHOR_CHARS)
        val atBaseStart = span.startOffset == 0
        val atBaseEnd = span.endOffset == baseContent.length

        fun matchesContext(start: Int): Boolean {
            val end = start + quote.length
            val prefixOk = when {
                prefixAnchor.isNotEmpty() -> {
                    val checkLen = minOf(prefixAnchor.length, MIN_CONTEXT_MATCH_CHARS)
                    val requiredTail = prefixAnchor.takeLast(checkLen)
                    start >= requiredTail.length && currentContent.regionMatches(
                        start - requiredTail.length,
                        requiredTail,
                        0,
                        requiredTail.length,
                    )
                }
                atBaseStart -> start == 0
                else -> false
            }
            val suffixOk = when {
                suffixAnchor.isNotEmpty() -> {
                    val checkLen = minOf(suffixAnchor.length, MIN_CONTEXT_MATCH_CHARS)
                    val requiredHead = suffixAnchor.take(checkLen)
                    end + requiredHead.length <= currentContent.length && currentContent.regionMatches(
                        end,
                        requiredHead,
                        0,
                        requiredHead.length,
                    )
                }
                atBaseEnd -> end == currentContent.length
                else -> false
            }
            return prefixOk && suffixOk
        }

        val strongMatches = occurrences.filter(::matchesContext)
        if (strongMatches.size == 1) {
            val pos = strongMatches[0]
            return ContextRelocation.Found(pos, pos + quote.length)
        }
        if (strongMatches.size > 1 || occurrences.size > 1) {
            return ContextRelocation.Ambiguous
        }
        return ContextRelocation.Modified
    }

    private fun findAllOccurrences(text: String, needle: String): List<Int> {
        if (needle.isEmpty()) return emptyList()
        val positions = ArrayList<Int>()
        var idx = text.indexOf(needle, 0)
        while (idx >= 0) {
            positions.add(idx)
            idx = text.indexOf(needle, idx + 1)
        }
        return positions
    }

    private fun extractCurrentSnippet(currentContent: String, approxStart: Int, approxEnd: Int): String {
        if (currentContent.isEmpty()) return ""
        val s = DistillEditing.snapSurrogateOffset(
            currentContent,
            (approxStart - 30).coerceIn(0, currentContent.length),
            biasForward = false,
        )
        val e = DistillEditing.snapSurrogateOffset(
            currentContent,
            (approxEnd + 30).coerceIn(s, currentContent.length),
            biasForward = true,
        )
        return currentContent.substring(s, e)
    }
}
